package com.weacsoft.aiApiCenter.app.service;

import com.weacsoft.aiApiCenter.app.model.RequestLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 请求日志服务（需求 6/7 的数据源 + 清理任务）。
 * <p>
 * 埋点原则：<b>写失败绝不阻断请求</b>（参照 {@code ApiKeyService.touch} 的尽力而为模式），
 * 全部落库方法 try/catch 吞掉异常只记日志。SQLite 单连接写竞争下高并发日志是软肋，
 * v1 同步写 + 失败静默，压测出现写锁等待再升级异步批量。
 * <p>
 * 统计口径（交付时必须向管理员声明的启发式约定）：
 * <ul>
 *   <li><b>不合法请求</b>：携带合法 API Key 但缺 {@code x-session-id}（进排队前置校验即失败，
 *       outcome=ILLEGAL_NO_SESSION）。</li>
 *   <li><b>排队置空（abandoned）</b>：客户端收到 503+Retry-After 后按指引重试，
 *       同 session 在 Retry-After 窗口内没有出现放行记录 → 视为旧请求被放弃。
 *       服务端无法直接感知客户端放弃，此为启发式推断。</li>
 *   <li><b>等待时间</b>：从准入决策点（decide 调用前）到放行（admitted）之间的毫秒数，
 *       含队列自旋等待；未放行（被拒）不产生等待值。</li>
 *   <li><b>执行时间</b>：从转发起点到响应体读完的毫秒数。</li>
 * </ul>
 */
@Service
public class RequestLogService {

    private static final Logger log = LoggerFactory.getLogger(RequestLogService.class);

    /** 7 天统计窗口（需求 6） */
    public static final int STATS_WINDOW_DAYS = 7;
    /** 14 天保留窗口（需求 7）——只清统计类数据，绝不碰业务主数据 */
    public static final int RETENTION_DAYS = 14;

    /**
     * 落一行请求日志。任何字段可空；写失败静默。
     *
     * @param apiKeyId  归属 Key 主键（可空）
     * @param ownerId   Key 归属用户（可空）
     * @param keyHash   Key 哈希（可空）
     * @param sessionId 会话 id（空 = 不合法请求判定点）
     * @param outcome   RequestLog.OUTCOME_* 常量
     * @param httpStatus 响应码（可空）
     * @param backendId 选中的后端（可空）
     * @param waitMillis 排队等待毫秒（可空）
     * @param execMillis 执行毫秒（可空）
     * @param abandoned 是否排队后放弃（可空）
     */
    public void record(Long apiKeyId, Long ownerId, String keyHash, String sessionId,
                       String outcome, Integer httpStatus, String backendId,
                       Long waitMillis, Long execMillis, Boolean abandoned) {
        record(apiKeyId, ownerId, keyHash, sessionId, outcome, httpStatus, backendId,
                waitMillis, execMillis, abandoned, null, null);
    }

    /**
     * 落一行请求日志（带 token 用量）。写失败静默。
     * <p>
     * token 用量来自上游响应的 {@code usage} 字段：非流式从响应 JSON 解析，
     * 流式从最后一块 SSE 的 usage 解析（转发前注入
     * {@code stream_options.include_usage=true}）。上游未返回 usage 时传 null，
     * 落库按 0 处理（与列默认值一致）。
     *
     * @param promptTokens     输入 token 数（可空，空=0）
     * @param completionTokens 输出 token 数（可空，空=0）
     */
    public void record(Long apiKeyId, Long ownerId, String keyHash, String sessionId,
                       String outcome, Integer httpStatus, String backendId,
                       Long waitMillis, Long execMillis, Boolean abandoned,
                       Integer promptTokens, Integer completionTokens) {
        record(apiKeyId, ownerId, keyHash, sessionId, outcome, httpStatus, backendId,
                waitMillis, execMillis, abandoned, promptTokens, completionTokens, null, null);
    }

    /**
     * 落一行请求日志（带 token 用量 + 模型 + 费用）。写失败静默。
     * <p>
     * 在 {@link #record(Long, Long, String, String, String, Integer, String, Long, Long, Boolean, Integer, Integer)}
     * 基础上追加 {@code model}（请求命中的模型名）与 {@code cost}（按模型定价计算的费用）。
     * 二者均可空：模型未指定 / 未定价时分别落 null，统计中按「未定价」单列。
     *
     * @param model 请求体 model 字段（可空）
     * @param cost  该请求费用（可空；未定价=0 计费的调用方传 0，无法计价的传 null）
     */
    public void record(Long apiKeyId, Long ownerId, String keyHash, String sessionId,
                       String outcome, Integer httpStatus, String backendId,
                       Long waitMillis, Long execMillis, Boolean abandoned,
                       Integer promptTokens, Integer completionTokens,
                       String model, Double cost) {
        record(apiKeyId, ownerId, keyHash, sessionId, outcome, httpStatus, backendId,
                waitMillis, execMillis, abandoned, promptTokens, completionTokens, model, cost, null);
    }

    /**
     * 落一行请求日志（带来源 IP，W181 调用流水）。写失败静默。
     * <p>
     * 在 {@link #record(Long, Long, String, String, String, Integer, String, Long, Long, Boolean, Integer, Integer, String, Double)}
     * 基础上追加 {@code clientIp}（请求来源 IP）。可空：解析失败或历史调用传 null，落库为 null，
     * 后台「调用流水」页显示「—」。
     *
     * @param clientIp 来源 IP（可空）
     */
    public void record(Long apiKeyId, Long ownerId, String keyHash, String sessionId,
                       String outcome, Integer httpStatus, String backendId,
                       Long waitMillis, Long execMillis, Boolean abandoned,
                       Integer promptTokens, Integer completionTokens,
                       String model, Double cost, String clientIp) {
        try {
            RequestLog entry = new RequestLog();
            entry.setApiKeyId(apiKeyId);
            entry.setOwnerId(ownerId);
            entry.setKeyHash(keyHash);
            entry.setSessionId(sessionId);
            entry.setOutcome(outcome);
            entry.setHttpStatus(httpStatus);
            entry.setBackendId(backendId);
            entry.setWaitMillis(waitMillis);
            entry.setExecMillis(execMillis);
            entry.setAbandoned(abandoned);
            entry.setPromptTokens(promptTokens == null ? 0 : promptTokens);
            entry.setCompletionTokens(completionTokens == null ? 0 : completionTokens);
            entry.setModel(model);
            entry.setCost(cost);
            entry.setClientIp(clientIp);
            entry.save();
        } catch (Exception e) {
            log.warn("[request-log] 落库失败（已静默，不影响请求）: outcome={} err={}", outcome, e.getMessage());
        }
    }

    /**
     * 清理超过 14 天的日志（需求 7；由定时任务调用）。
     * <p>
     * <b>必须物理删除</b>：jaravel 0.1.3 的 BaseModel.softDeleting() 恒为 true，
     * {@code .delete()} 只会写 deleted_at（软删除），行仍留在表里——request_logs 永不缩小，
     * 每轮 stats() 全表载入内存，量级无上限。统计日志没有审计价值，用
     * {@code .forceDelete()} 真正移除行（gaarason Execute 契约方法，绕过软删除）。
     */
    public int purgeExpired() {
        try {
            String cutoff = java.time.LocalDateTime.now()
                    .minusDays(RETENTION_DAYS)
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            int deleted = RequestLog.self().newQuery()
                    .where("created_at", "<", cutoff)
                    .forceDelete();
            if (deleted > 0) {
                log.info("[request-log] 14 天清理完成：物理删除 {} 条", deleted);
            }
            return deleted;
        } catch (Exception e) {
            log.warn("[request-log] 清理失败: {}", e.getMessage());
            return 0;
        }
    }
}
