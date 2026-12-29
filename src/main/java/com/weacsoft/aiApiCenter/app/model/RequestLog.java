package com.weacsoft.aiApiCenter.app.model;

import com.weacsoft.jaravel.vendor.database.BaseModel;
import com.weacsoft.jaravel.vendor.database.TimestampFill;
import gaarason.database.annotation.Column;
import gaarason.database.annotation.Primary;
import gaarason.database.annotation.Table;
import gaarason.database.appointment.OrderBy;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 请求日志（需求 6/7 的数据源）：网关每次准入决策与转发落一行。
 * <p>
 * 管理员按 7 天窗口聚合（非法请求/排队置空/平均与最大等待/平均执行），
 * 按 14 天窗口物理清理。{@code sessionId} 为空即「不带 session-id 进入排队」的判定点；
 * {@code abandoned=true} 即「排队了但没用」。表带 deleted_at/updated_at 列
 * （jaravel 软删除默认启用，purgeExpired 的 UPDATE 会同时写这两列），清理仍走物理 delete。
 * <p>
 * outcome 取值：ADMITTED（放行）/ REJECTED（准入拒绝）/ QUEUE_ABANDONED（排队后放弃，
 * 保留给未来按 outcome 细分的统计——当前网关从不写该值，「排队了但没用」唯一口径是
 * {@link #abandoned} 标志位）/ FORWARD_ERROR（转发失败）/ ILLEGAL_NO_SESSION（不带 session-id）。
 */
@Repository
@Table(name = "request_logs")
public class RequestLog extends BaseModel<RequestLog, Long> {

    public static final String OUTCOME_ADMITTED = "ADMITTED";
    public static final String OUTCOME_REJECTED = "REJECTED";
    public static final String OUTCOME_QUEUE_ABANDONED = "QUEUE_ABANDONED";
    public static final String OUTCOME_FORWARD_ERROR = "FORWARD_ERROR";
    public static final String OUTCOME_ILLEGAL_NO_SESSION = "ILLEGAL_NO_SESSION";

    @Primary
    @Column(name = "id")
    private Long id;

    @Column(name = "api_key_id")
    private Long apiKeyId;

    /** Key 归属用户（admin_users.id），便于按用户聚合 */
    @Column(name = "owner_id")
    private Long ownerId;

    @Column(name = "key_hash")
    private String keyHash;

    /** 会话 id；为空即不合法请求判定点 */
    @Column(name = "session_id")
    private String sessionId;

    @Column(name = "outcome")
    private String outcome;

    @Column(name = "http_status")
    private Integer httpStatus;

    @Column(name = "backend_id")
    private String backendId;

    /** 排队等待毫秒（准入决策到放行） */
    @Column(name = "wait_millis")
    private Long waitMillis;

    /** 执行毫秒（转发到响应体读完） */
    @Column(name = "exec_millis")
    private Long execMillis;

    /** 是否「排队了但没用」 */
    @Column(name = "abandoned")
    private Boolean abandoned;

    /**
     * 输入 token 数（上游 usage.prompt_tokens）。
     * <p>
     * 非流式从响应 JSON 的 usage 字段解析；流式在转发前注入
     * {@code stream_options.include_usage=true}，从最后一块 SSE 的 usage 解析。
     * 未解析到（上游未返回 usage）时为 0。
     */
    @Column(name = "prompt_tokens")
    private Integer promptTokens;

    /** 输出 token 数（上游 usage.completion_tokens），语义同 {@link #promptTokens} */
    @Column(name = "completion_tokens")
    private Integer completionTokens;

    /**
     * 本次请求命中的模型名（请求体 {@code model} 字段，计费用）。
     * <p>
     * 由网关在准入前从请求体解析；为空表示未指定模型或解析失败。
     */
    @Column(name = "model")
    private String model;

    /**
     * 本次请求费用（按 {@link AiModel} 定价 × 实际 token 用量计算）。
     * <p>
     * 未定价模型记 {@code null}（统计中单列「未定价」），定价模型按
     * {@code prompt/1e6*单价 + completion/1e6*单价} 计，币种见 {@link AiModel#getCurrency()}。
     */
    @Column(name = "cost")
    private Double cost;

    /**
     * 来源 IP（W181 调用流水）：网关入口解析（X-Forwarded-For 最左 → X-Real-IP → remoteAddr）。
     * <p>
     * 可空：历史行与解析失败的行为 null，页面显示「—」。
     */
    @Column(name = "client_ip")
    private String clientIp;

    @Column(name = "created_at", fill = TimestampFill.CreatedTimeStringFill.class)
    private String createdAt;

    @Column(name = "updated_at", fill = TimestampFill.UpdatedTimeStringFill.class)
    private String updatedAt;

    public static RequestLog self() {
        return BaseModel.self(RequestLog.class);
    }

    public static List<RequestLog> all() {
        return RequestLog.self().newQuery()
                .orderBy("id", OrderBy.DESC)
                .limit(500)
                .get()
                .toObjectList();
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getApiKeyId() { return apiKeyId; }
    public void setApiKeyId(Long apiKeyId) { this.apiKeyId = apiKeyId; }
    public Long getOwnerId() { return ownerId; }
    public void setOwnerId(Long ownerId) { this.ownerId = ownerId; }
    public String getKeyHash() { return keyHash; }
    public void setKeyHash(String keyHash) { this.keyHash = keyHash; }
    public String getSessionId() { return sessionId; }
    public void setSessionId(String sessionId) { this.sessionId = sessionId; }
    public String getOutcome() { return outcome; }
    public void setOutcome(String outcome) { this.outcome = outcome; }
    public Integer getHttpStatus() { return httpStatus; }
    public void setHttpStatus(Integer httpStatus) { this.httpStatus = httpStatus; }
    public String getBackendId() { return backendId; }
    public void setBackendId(String backendId) { this.backendId = backendId; }
    public Long getWaitMillis() { return waitMillis; }
    public void setWaitMillis(Long waitMillis) { this.waitMillis = waitMillis; }
    public Long getExecMillis() { return execMillis; }
    public void setExecMillis(Long execMillis) { this.execMillis = execMillis; }
    public Boolean getAbandoned() { return abandoned; }
    public void setAbandoned(Boolean abandoned) { this.abandoned = abandoned; }
    public Integer getPromptTokens() { return promptTokens == null ? 0 : promptTokens; }
    public void setPromptTokens(Integer promptTokens) { this.promptTokens = promptTokens; }
    public Integer getCompletionTokens() { return completionTokens == null ? 0 : completionTokens; }
    public void setCompletionTokens(Integer completionTokens) { this.completionTokens = completionTokens; }
    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }
    public Double getCost() { return cost; }
    public void setCost(Double cost) { this.cost = cost; }
    public String getClientIp() { return clientIp; }
    public void setClientIp(String clientIp) { this.clientIp = clientIp; }
    public String getCreatedAt() { return createdAt; }
    public void setCreatedAt(String createdAt) { this.createdAt = createdAt; }
    public String getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(String updatedAt) { this.updatedAt = updatedAt; }

    @Override
    public String toString() {
        return "RequestLog{id=" + id + ", outcome='" + outcome + "', apiKeyId=" + apiKeyId + "}";
    }
}
