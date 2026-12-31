package com.weacsoft.aiApiCenter.app.service;

import com.weacsoft.aiApiCenter.app.model.ApiKey;
import com.weacsoft.aiApiCenter.app.model.RequestLog;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 调用流水与使用记录服务（W181）。
 * <p>
 * 数据源与 {@link StatsService} 同为 request_logs（14 天保留窗口，量级可控），
 * 聚合全部在内存里做，不写 SQL 聚合方言——SQLite / MySQL 双模式行为一致。
 * 与 StatsService 的分工：StatsService 是「全站 7 天窗口」的粗聚合；
 * 本服务是「按 API Key 维度」的流水聚合 + 逐条明细（带来源 IP），供后台
 * 「调用流水」页展示。
 * <p>
 * 口径与 {@link StatsService#stats()} 一致：
 * <ul>
 *   <li><b>成功</b>：outcome=ADMITTED 且 httpStatus 为 2xx；</li>
 *   <li><b>失败</b>：outcome=FORWARD_ERROR 或 httpStatus 为 4xx/5xx；</li>
 *   <li><b>超时</b>：执行毫秒 ≥ {@link #SLOW_EXEC_MILLIS}（5 分钟，流空闲看门狗阈值）
 *       ——本服务无显式超时埋点，以执行时长逼近上游超时上限为近似口径；</li>
 *   <li><b>排队中</b>：REJECTED 且 httpStatus=503（排队拒绝）。</li>
 * </ul>
 * token 与费用只累计 ADMITTED 记录（拒绝/错误无真实 usage）。
 */
@Service
public class UsageLogService {

    /** 「超时」近似阈值：执行毫秒 ≥ 5 分钟（与网关流空闲看门狗阈值一致） */
    public static final long SLOW_EXEC_MILLIS = 300_000L;

    /** 明细分页每页条数（参考站「调用流水」每页 10 条） */
    public static final int PAGE_SIZE = 10;

    /** 内存聚合的安全上限（防极端数据量拖垮页面；14 天保留窗口下正常远低于此） */
    public static final int MAX_LOAD = 200_000;

    /** 导出文件保留天数（参考站「导出记录」保留 7 天） */
    public static final int EXPORT_RETENTION_DAYS = 7;

    /**
     * 「未指定模型」筛选哨兵：下拉选项用它表示「模型为 null/空串的流水」。
     * 库里这类行的 {@code model} 是 null 或空，不能用字面量直接 equals 匹配。
     */
    public static final String MODEL_UNSPECIFIED = "(未指定模型)";

    /**
     * 按 API Key 聚合的流水摘要。
     * <p>
     * 字段口径见类注释。token/费用单位与 {@link StatsService.Stats} 一致：
     * {@code totalTokensM()} 等以百万 M 为单位的 double，杜绝模板整除化简崩溃面。
     */
    public static class KeyUsage {
        public Long apiKeyId;
        /** Key 标签（api_keys.label；Key 已删除时为 "(已删除)"） */
        public String label;
        /** Key 前缀（api_keys.key_prefix，脱敏展示用） */
        public String keyPrefix;
        /** Key 是否仍启用 */
        public Boolean enabled;
        /** 归属用户主键（可空） */
        public Long ownerId;
        /** 归属用户名（admin_users.name；无归属为 "(匿名)"） */
        public String ownerName;

        public long total;
        public long success;
        public long failure;
        public long timeout;
        public long queueing;
        public long promptTokens;
        public long completionTokens;
        public double cost;
        /** 是否产生过已定价费用（区分「未定价按 0 计」与「真实零费用」） */
        public boolean priced;
        /** 平均执行毫秒（仅 ADMITTED 且有执行时间的记录） */
        public long avgExecMillis;
        /** 最近一次调用时间（created_at，字典序即时间序） */
        public String lastUsedAt;

        public long totalTokens() {
            return promptTokens + completionTokens;
        }

        /** 总 token（百万 M 单位，double） */
        public double totalTokensM() {
            return totalTokens() / 1_000_000.0;
        }

        /** 输入 token（百万 M 单位，double） */
        public double promptTokensM() {
            return promptTokens / 1_000_000.0;
        }

        /** 输出 token（百万 M 单位，double） */
        public double completionTokensM() {
            return completionTokens / 1_000_000.0;
        }
    }

    /**
     * 按 API Key 聚合全部流水（14 天保留窗口内），支持状态/模型筛选。
     * <p>
     * 无流水的 Key 也出现在结果里（全 0），保证「每个 Key 一行」的流水表语义；
     * 筛选生效后无命中流水的 Key 仍保留（聚合表语义），但数字为 0。
     * 排序：最近调用时间倒序（无流水的 Key 排最后）。
     *
     * @param outcome 状态筛选（可空 = 全部）
     * @param model   模型筛选（可空 = 全部；哨兵 {@link #MODEL_UNSPECIFIED} 命中模型为空的流水）
     * @return apiKeyId → KeyUsage（LinkedHashMap，按最近调用时间倒序）
     */
    public Map<Long, KeyUsage> byApiKey(String outcome, String model) {
        List<RequestLog> logs = loadAll();
        Map<Long, KeyUsage> map = new LinkedHashMap<>();
        for (ApiKey key : ApiKey.all()) {
            KeyUsage u = new KeyUsage();
            u.apiKeyId = key.getId();
            u.label = key.getLabel() == null || key.getLabel().isBlank()
                    ? "(未命名 Key)" : key.getLabel();
            u.keyPrefix = key.getKeyPrefix();
            u.enabled = key.getEnabled();
            u.ownerId = key.getOwnerId();
            u.ownerName = resolveOwnerName(key.getOwnerId());
            map.put(key.getId(), u);
        }
        Map<Long, long[]> execAcc = new LinkedHashMap<>();
        for (RequestLog r : logs) {
            Long kid = r.getApiKeyId();
            KeyUsage u = kid == null ? null : map.get(kid);
            if (u == null) {
                // 无 Key 归属的记录（理论上不出现，鉴权失败不落库）：跳过
                continue;
            }
            if (outcome != null && !outcome.isBlank() && !outcome.equals(r.getOutcome())) {
                continue;
            }
            if (model != null && !model.isBlank() && !modelMatches(model, r.getModel())) {
                continue;
            }
            u.total++;
            String rowOutcome = r.getOutcome();
            Integer httpStatus = r.getHttpStatus();
            boolean admitted = RequestLog.OUTCOME_ADMITTED.equals(rowOutcome);
            if (admitted && httpStatus != null && httpStatus >= 200 && httpStatus < 300) {
                u.success++;
            } else if (RequestLog.OUTCOME_FORWARD_ERROR.equals(rowOutcome)
                    || (httpStatus != null && httpStatus >= 400)) {
                u.failure++;
            } else if (!admitted && httpStatus != null && httpStatus == 503) {
                u.queueing++;
            }
            // 超时近似：执行毫秒 ≥ 阈值（任何 outcome 都算）
            if (r.getExecMillis() != null && r.getExecMillis() >= SLOW_EXEC_MILLIS) {
                u.timeout++;
            }
            if (admitted) {
                u.promptTokens += r.getPromptTokens();
                u.completionTokens += r.getCompletionTokens();
                if (r.getCost() != null) {
                    u.priced = true;
                    u.cost += r.getCost();
                }
                if (r.getExecMillis() != null) {
                    long[] acc = execAcc.computeIfAbsent(kid, k -> new long[2]);
                    acc[0] += r.getExecMillis();
                    acc[1]++;
                }
            }
            if (r.getCreatedAt() != null
                    && (u.lastUsedAt == null || r.getCreatedAt().compareTo(u.lastUsedAt) > 0)) {
                u.lastUsedAt = r.getCreatedAt();
            }
        }
        for (Map.Entry<Long, long[]> e : execAcc.entrySet()) {
            KeyUsage u = map.get(e.getKey());
            if (u != null && e.getValue()[1] > 0) {
                u.avgExecMillis = e.getValue()[0] / e.getValue()[1];
            }
        }
        // 最近调用时间倒序（无流水的 Key 排最后）
        List<Map.Entry<Long, KeyUsage>> entries = new ArrayList<>(map.entrySet());
        entries.sort((a, b) -> {
            String ta = a.getValue().lastUsedAt;
            String tb = b.getValue().lastUsedAt;
            if (ta == null && tb == null) return 0;
            if (ta == null) return 1;
            if (tb == null) return -1;
            return tb.compareTo(ta);
        });
        Map<Long, KeyUsage> sorted = new LinkedHashMap<>();
        for (Map.Entry<Long, KeyUsage> e : entries) {
            sorted.put(e.getKey(), e.getValue());
        }
        return sorted;
    }

    /**
     * 单个 Key 的逐条请求明细（时间倒序），支持状态/模型筛选与分页。
     *
     * @param apiKeyId Key 主键
     * @param outcome  状态筛选（可空 = 全部；取值见 RequestLog.OUTCOME_*）
     * @param model    模型筛选（可空 = 全部）
     * @param page     页码（1 起）
     * @return 分页结果（当页明细 + 总条数 + 总页数）
     */
    public PageResult detail(Long apiKeyId, String outcome, String model, int page) {
        List<RequestLog> logs = loadAll();
        List<RequestLog> filtered = new ArrayList<>();
        for (RequestLog r : logs) {
            if (!apiKeyId.equals(r.getApiKeyId())) {
                continue;
            }
            if (outcome != null && !outcome.isBlank() && !outcome.equals(r.getOutcome())) {
                continue;
            }
            if (model != null && !model.isBlank() && !modelMatches(model, r.getModel())) {
                continue;
            }
            filtered.add(r);
        }
        // 时间倒序（created_at 字典序即时间序；同秒按 id 倒序）
        filtered.sort((a, b) -> {
            String ta = a.getCreatedAt() == null ? "" : a.getCreatedAt();
            String tb = b.getCreatedAt() == null ? "" : b.getCreatedAt();
            int c = tb.compareTo(ta);
            if (c != 0) return c;
            return Long.compare(b.getId() == null ? 0 : b.getId(), a.getId() == null ? 0 : a.getId());
        });
        int total = filtered.size();
        int pages = Math.max(1, (total + PAGE_SIZE - 1) / PAGE_SIZE);
        int p = Math.max(1, Math.min(page, pages));
        int from = (p - 1) * PAGE_SIZE;
        int to = Math.min(from + PAGE_SIZE, total);
        List<RequestLog> pageRows = from >= total ? List.of() : filtered.subList(from, to);
        return new PageResult(pageRows, total, pages, p);
    }

    /**
     * 全站逐条流水（时间倒序），支持状态/模型筛选与分页——「调用流水」主表。
     *
     * @param outcome 状态筛选（可空 = 全部）
     * @param model   模型筛选（可空 = 全部）
     * @param page    页码（1 起）
     * @return 分页结果
     */
    public PageResult all(String outcome, String model, int page) {
        List<RequestLog> logs = loadAll();
        List<RequestLog> filtered = new ArrayList<>();
        for (RequestLog r : logs) {
            if (outcome != null && !outcome.isBlank() && !outcome.equals(r.getOutcome())) {
                continue;
            }
            if (model != null && !model.isBlank() && !modelMatches(model, r.getModel())) {
                continue;
            }
            filtered.add(r);
        }
        filtered.sort((a, b) -> {
            String ta = a.getCreatedAt() == null ? "" : a.getCreatedAt();
            String tb = b.getCreatedAt() == null ? "" : b.getCreatedAt();
            int c = tb.compareTo(ta);
            if (c != 0) return c;
            return Long.compare(b.getId() == null ? 0 : b.getId(), a.getId() == null ? 0 : a.getId());
        });
        int total = filtered.size();
        int pages = Math.max(1, (total + PAGE_SIZE - 1) / PAGE_SIZE);
        int p = Math.max(1, Math.min(page, pages));
        int from = (p - 1) * PAGE_SIZE;
        int to = Math.min(from + PAGE_SIZE, total);
        List<RequestLog> pageRows = from >= total ? List.of() : filtered.subList(from, to);
        return new PageResult(pageRows, total, pages, p);
    }

    /**
     * W238 修复：模型下拉选项改由全保留窗口（loadAll，14 天）构建，与明细表同窗口——
     * 原来用 exportAll（仅最近 7 天）构建，8-14 天前用过的模型不在下拉里，选中也查不到。
     * 空模型归为哨兵 {@link #MODEL_UNSPECIFIED}，与 {@link #modelMatches} 的命中口径一致。
     *
     * @return 去重排序后的模型名列表（哨兵排在字面量之间按字典序）
     */
    public List<String> modelOptions() {
        List<RequestLog> logs = loadAll();
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        for (RequestLog r : logs) {
            names.add(r.getModel() == null || r.getModel().isBlank() ? MODEL_UNSPECIFIED : r.getModel());
        }
        List<String> sorted = new ArrayList<>(names);
        java.util.Collections.sort(sorted);
        return sorted;
    }

    /**
     * 导出用：按筛选条件取全部明细（不分页），供 CSV 生成。
     * <p>
     * 上限 {@link #MAX_LOAD} 条（极端数据量下保护导出响应体积）。
     */
    public List<RequestLog> exportAll(String outcome, String model) {
        // 导出只含最近 7 天（参考站「导出记录」保留 7 天，比页面 14 天保留窗口短）
        String cutoff = java.time.LocalDateTime.now()
                .minusDays(EXPORT_RETENTION_DAYS)
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        List<RequestLog> logs = RequestLog.self().newQuery()
                .where("created_at", ">=", cutoff)
                .orderBy("id", gaarason.database.appointment.OrderBy.DESC)
                .limit(MAX_LOAD)
                .get()
                .toObjectList();
        if (logs == null) {
            logs = List.of();
        }
        List<RequestLog> filtered = new ArrayList<>();
        for (RequestLog r : logs) {
            if (outcome != null && !outcome.isBlank() && !outcome.equals(r.getOutcome())) {
                continue;
            }
            if (model != null && !model.isBlank() && !modelMatches(model, r.getModel())) {
                continue;
            }
            filtered.add(r);
            if (filtered.size() >= MAX_LOAD) {
                break;
            }
        }
        filtered.sort((a, b) -> {
            String ta = a.getCreatedAt() == null ? "" : a.getCreatedAt();
            String tb = b.getCreatedAt() == null ? "" : b.getCreatedAt();
            int c = tb.compareTo(ta);
            if (c != 0) return c;
            return Long.compare(b.getId() == null ? 0 : b.getId(), a.getId() == null ? 0 : a.getId());
        });
        return filtered;
    }

    /**
     * 全站统计卡数据（14 天保留窗口内，与参考站「调用流水」顶部统计卡对应）：
     * 调用总数、成功、失败、超时、总 token、输入/输出 token、总费用。
     * <p>
     * W238：与明细表/导出同口径支持状态/模型筛选——用户一筛，统计卡随之变化，
     * 不再「纹丝不动像没生效」（b21 根因②）。
     */
    public Totals totals(String outcome, String model) {
        List<RequestLog> logs = loadAll();
        Totals t = new Totals();
        for (RequestLog r : logs) {
            if (outcome != null && !outcome.isBlank() && !outcome.equals(r.getOutcome())) {
                continue;
            }
            if (model != null && !model.isBlank() && !modelMatches(model, r.getModel())) {
                continue;
            }
            t.total++;
            String rowOutcome = r.getOutcome();
            Integer httpStatus = r.getHttpStatus();
            boolean admitted = RequestLog.OUTCOME_ADMITTED.equals(rowOutcome);
            if (admitted && httpStatus != null && httpStatus >= 200 && httpStatus < 300) {
                t.success++;
            } else if (RequestLog.OUTCOME_FORWARD_ERROR.equals(rowOutcome)
                    || (httpStatus != null && httpStatus >= 400)) {
                t.failure++;
            }
            if (r.getExecMillis() != null && r.getExecMillis() >= SLOW_EXEC_MILLIS) {
                t.timeout++;
            }
            if (admitted) {
                t.promptTokens += r.getPromptTokens();
                t.completionTokens += r.getCompletionTokens();
                if (r.getCost() != null) {
                    t.cost += r.getCost();
                }
            }
        }
        return t;
    }

    /** 全站统计卡聚合 */
    public static class Totals {
        public long total;
        public long success;
        public long failure;
        public long timeout;
        public long promptTokens;
        public long completionTokens;
        public double cost;

        public long totalTokens() {
            return promptTokens + completionTokens;
        }

        public double totalTokensM() {
            return totalTokens() / 1_000_000.0;
        }

        public double promptTokensM() {
            return promptTokens / 1_000_000.0;
        }

        public double completionTokensM() {
            return completionTokens / 1_000_000.0;
        }
    }

    /** 明细分页结果 */
    public record PageResult(List<RequestLog> rows, long total, int pages, int page) {
    }

    /** 载入全部保留窗口内日志（上限 MAX_LOAD，按 id 倒序取最近） */
    private List<RequestLog> loadAll() {
        List<RequestLog> logs = RequestLog.self().newQuery()
                .orderBy("id", gaarason.database.appointment.OrderBy.DESC)
                .limit(MAX_LOAD)
                .get()
                .toObjectList();
        return logs == null ? List.of() : logs;
    }

    /**
     * 模型筛选匹配：哨兵 {@link #MODEL_UNSPECIFIED} 命中「模型为 null/空串」的流水，
     * 其余按字面量相等匹配。修复「下拉选 (未指定模型) 恒空」的失配（b21 根因①）。
     */
    private static boolean modelMatches(String filter, String actual) {
        if (MODEL_UNSPECIFIED.equals(filter)) {
            return actual == null || actual.isBlank();
        }
        return filter.equals(actual);
    }

    /** 归属用户名（无归属返回 "(匿名)"） */
    private static String resolveOwnerName(Long ownerId) {
        if (ownerId == null) {
            return "(匿名)";
        }
        com.weacsoft.aiApiCenter.app.model.AdminUser u =
                com.weacsoft.aiApiCenter.app.model.AdminUser.findById(ownerId);
        if (u == null) {
            return "(用户" + ownerId + ")";
        }
        String name = u.getName();
        return name == null || name.isBlank() ? u.getStaffNo() : name;
    }
}
