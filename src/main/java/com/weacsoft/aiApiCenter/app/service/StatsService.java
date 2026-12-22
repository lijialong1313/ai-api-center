package com.weacsoft.aiApiCenter.app.service;

import com.weacsoft.aiApiCenter.app.model.AccessRequest;
import com.weacsoft.aiApiCenter.app.model.AdminUser;
import com.weacsoft.aiApiCenter.app.model.ApiKey;
import com.weacsoft.aiApiCenter.app.model.RequestLog;
import com.weacsoft.jaravel.vendor.database.TimestampFill;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用量统计服务（需求 6/7）。
 * <p>
 * 7 天窗口聚合 request_logs（非法请求 / 排队置空 / 平均与最大等待 / 平均执行），
 * 14 天窗口定时物理清理（只清统计类数据，绝不碰 api_keys / admin_users 主数据）。
 * <p>
 * 聚合全部在内存里做（request_logs 有 14 天清理上限，量级可控），不写 SQL 聚合方言——
 * SQLite / MySQL 双模式行为一致。
 */
@Service
public class StatsService {

    private static final Logger log = LoggerFactory.getLogger(StatsService.class);

    private final RequestLogService requestLogService;

    public StatsService(RequestLogService requestLogService) {
        this.requestLogService = requestLogService;
    }

    /**
     * 7 天窗口统计（需求 6）。
     *
     * @return 聚合结果
     */
    public Stats stats() {
        String cutoff = java.time.LocalDateTime.now()
                .minusDays(RequestLogService.STATS_WINDOW_DAYS)
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        List<RequestLog> logs = RequestLog.self().newQuery()
                .where("created_at", ">=", cutoff)
                .get()
                .toObjectList();

        long illegal = 0;          // 不合法请求（无 session-id 进排队）
        long abandoned = 0;        // 排队置空（abandoned=true 或 503 后未放行）
        long admitted = 0;         // 放行
        long rejected = 0;         // 准入拒绝
        long forwardError = 0;     // 转发失败
        long waitSum = 0;          // 等待毫秒累计（仅放行记录）
        long waitCount = 0;
        long waitMax = 0;
        long execSum = 0;          // 执行毫秒累计（仅放行记录）
        long execCount = 0;
        long execMax = 0;
        long promptTokenSum = 0;   // 输入 token 累计（功能一：7 天总 token 消耗）
        long completionTokenSum = 0; // 输出 token 累计

        for (RequestLog r : logs) {
            String outcome = r.getOutcome();
            if (RequestLog.OUTCOME_ILLEGAL_NO_SESSION.equals(outcome)) {
                illegal++;
            } else if (RequestLog.OUTCOME_ADMITTED.equals(outcome)) {
                admitted++;
                if (r.getWaitMillis() != null) {
                    waitSum += r.getWaitMillis();
                    waitCount++;
                    waitMax = Math.max(waitMax, r.getWaitMillis());
                }
                if (r.getExecMillis() != null) {
                    execSum += r.getExecMillis();
                    execCount++;
                    execMax = Math.max(execMax, r.getExecMillis());
                }
                // token 累计（功能一）：仅放行记录有真实 usage；拒绝/错误记录为 0
                promptTokenSum += r.getPromptTokens();
                completionTokenSum += r.getCompletionTokens();
            } else if (RequestLog.OUTCOME_REJECTED.equals(outcome)) {
                rejected++;
            } else if (RequestLog.OUTCOME_FORWARD_ERROR.equals(outcome)) {
                forwardError++;
            }
            if (Boolean.TRUE.equals(r.getAbandoned())) {
                abandoned++;
            }
        }

        long avgWait = waitCount == 0 ? 0 : waitSum / waitCount;
        long avgExec = execCount == 0 ? 0 : execSum / execCount;
        return new Stats(logs.size(), illegal, abandoned, admitted, rejected, forwardError,
                avgWait, waitMax, avgExec, execMax, promptTokenSum, completionTokenSum);
    }

    /**
     * 按用户聚合（需求 6：管理员看每个用户的用量）。
     *
     * @return userId → 简要用量
     */
    public Map<Long, UserUsage> byUser() {
        String cutoff = java.time.LocalDateTime.now()
                .minusDays(RequestLogService.STATS_WINDOW_DAYS)
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        List<RequestLog> logs = RequestLog.self().newQuery()
                .where("created_at", ">=", cutoff)
                .get()
                .toObjectList();
        Map<Long, UserUsage> map = new LinkedHashMap<>();
        for (RequestLog r : logs) {
            Long uid = r.getOwnerId();
            if (uid == null) {
                continue;
            }
            UserUsage u = map.computeIfAbsent(uid, k -> new UserUsage());
            u.total++;
            if (RequestLog.OUTCOME_ADMITTED.equals(r.getOutcome())) {
                u.admitted++;
            } else if (RequestLog.OUTCOME_ILLEGAL_NO_SESSION.equals(r.getOutcome())) {
                u.illegal++;
            }
            // abandoned 是独立标志位（与 outcome 分支无关）：与 stats() 口径一致，
            // 任何 outcome 的记录只要 abandoned=true 都计入。
            if (Boolean.TRUE.equals(r.getAbandoned())) {
                u.abandoned++;
            }
        }
        // 补用户名
        for (Map.Entry<Long, UserUsage> e : map.entrySet()) {
            AdminUser u = AdminUser.findById(e.getKey());
            e.getValue().userName = u != null ? u.getName() : "(用户" + e.getKey() + ")";
        }
        return map;
    }

    /**
     * 按模型聚合（计费功能：模型管理页「用量 / 费用」列）。
     * <p>
     * 口径与 {@link #stats()} 一致：token 只累计 ADMITTED 记录（拒绝/错误无真实 usage）；
     * cost 同样只累计 ADMITTED 且已落 cost 的记录（未定价模型 cost=null 不计入费用，
     * 但其 token 仍计入 token 累计）。7 天窗口内按 model 字段分组，model 为空的记录
     * 归入「(未指定模型)」一组。
     *
     * @return modelName → 用量聚合
     */
    public Map<String, ModelUsage> byModel() {
        String cutoff = java.time.LocalDateTime.now()
                .minusDays(RequestLogService.STATS_WINDOW_DAYS)
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        List<RequestLog> logs = RequestLog.self().newQuery()
                .where("created_at", ">=", cutoff)
                .get()
                .toObjectList();
        Map<String, ModelUsage> map = new LinkedHashMap<>();
        for (RequestLog r : logs) {
            if (!RequestLog.OUTCOME_ADMITTED.equals(r.getOutcome())) {
                continue;
            }
            String model = (r.getModel() == null || r.getModel().isBlank())
                    ? "(未指定模型)" : r.getModel();
            ModelUsage u = map.computeIfAbsent(model, k -> new ModelUsage());
            u.requests++;
            u.promptTokens += r.getPromptTokens();
            u.completionTokens += r.getCompletionTokens();
            if (r.getCost() != null) {
                u.priced = true;
                u.cost += r.getCost();
            }
        }
        return map;
    }

    /**
     * 7 天总费用（所有已定价模型 cost 之和）。
     *
     * @return 总费用；无任何已定价放行记录返回 0
     */
    public double totalCost() {
        double sum = 0.0;
        for (ModelUsage u : byModel().values()) {
            sum += u.cost;
        }
        return Math.round(sum * 1_000_000.0) / 1_000_000.0;
    }

    /** 14 天清理（需求 7；定时任务调用） */
    @Scheduled(fixedDelay = 3600_000L, initialDelay = 60_000L)
    public void scheduledPurge() {
        try {
            requestLogService.purgeExpired();
        } catch (Exception e) {
            log.warn("[stats] 定时清理异常（忽略）: {}", e.getMessage());
        }
    }

    /** 手动清理（管理员按钮） */
    public int purgeNow() {
        return requestLogService.purgeExpired();
    }

    /**
     * 7 天聚合结果。
     * <p>
     * {@code promptTokenSum / completionTokenSum} 为功能一新增的 token 消耗聚合：
     * 仅统计 ADMITTED 记录（拒绝/错误记录无真实 usage），二者之和即 7 天总 token 消耗。
     */
    public record Stats(long total, long illegal, long abandoned, long admitted, long rejected,
                        long forwardError, long avgWaitMillis, long maxWaitMillis,
                        long avgExecMillis, long maxExecMillis,
                        long promptTokenSum, long completionTokenSum) {

        /** 7 天总 token 消耗（prompt + completion），供统计页展示 */
        public long totalTokens() {
            return promptTokenSum + completionTokenSum;
        }

        /**
         * 7 天总 token 消耗（百万 M 单位，double）。
         * <p>
         * 模板 {@code sprintf('%.2f', ...)} 只接受 Float/Double/BigDecimal；
         * 若用 {@code totalTokens()/1000000.0} 经 jblade 的 {@code div()} 在整除时
         * 会被 {@code simplify()} 化简成 Long，%f 遇 Long 抛 IllegalFormatConversionException。
         * 故显式返回 double，杜绝整除路径。
         */
        public double totalTokensM() {
            return totalTokens() / 1_000_000.0;
        }

        /** 7 天输入 token（百万 M 单位，double），杜绝整除化简成 Long 的 %f 崩溃面 */
        public double promptTokensM() {
            return promptTokenSum / 1_000_000.0;
        }

        /** 7 天输出 token（百万 M 单位，double），杜绝整除化简成 Long 的 %f 崩溃面 */
        public double completionTokensM() {
            return completionTokenSum / 1_000_000.0;
        }
    }

    /** 单用户用量 */
    public static class UserUsage {
        public String userName = "";
        public long total;
        public long admitted;
        public long illegal;
        public long abandoned;
    }

    /**
     * 单模型用量（7 天窗口，仅 ADMITTED 记录）。
     * <p>
     * {@code cost} 只累计已定价模型的放行记录费用；{@code priced} 标记该模型是否产生过费用，
     * 便于管理页区分「未定价（费用按 0 计）」与「真实零费用」。
     */
    public static class ModelUsage {
        public long requests;
        public long promptTokens;
        public long completionTokens;
        public double cost;
        public boolean priced;

        public long totalTokens() {
            return promptTokens + completionTokens;
        }

        /**
         * 单模型总 token（百万 M 单位，double）。
         * <p>
         * 模板 {@code sprintf('%.2f', ...)} 只接受 Float/Double/BigDecimal；
         * 用 {@code totalTokens()/1000000.0} 经 jblade {@code div()} 整除时会被
         * {@code simplify()} 化简成 Long，%f 遇 Long 抛 IllegalFormatConversionException。
         * 显式返回 double 杜绝整除路径。
         */
        public double totalTokensM() {
            return totalTokens() / 1_000_000.0;
        }
    }
}