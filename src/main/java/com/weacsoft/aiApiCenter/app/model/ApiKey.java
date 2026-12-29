package com.weacsoft.aiApiCenter.app.model;

import com.weacsoft.jaravel.vendor.database.BaseModel;
import com.weacsoft.jaravel.vendor.database.TimestampFill;
import gaarason.database.annotation.Column;
import gaarason.database.annotation.Primary;
import gaarason.database.annotation.Table;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * API Key，对齐 {@code api_keys} 表（文档 §5.2）。
 * <p>
 * 鉴权按 {@link #keyHash}（SHA-256）查询；{@code keyValue} 存明文，供后台复制。
 * 调度按 {@link #weight} 分配服务额度，按 {@link #level} 做分级过滤。
 * <p>
 * {@code enabled=false} 的 Key 直接拒绝（停用）；{@code weight=0} 表示「无额外份额」
 * 但仍参与调度（需求 8：停用由 enabled 独占，权重 0 只影响公平闸门的份额分配）。
 */
@Repository
@Table(name = "api_keys")
public class ApiKey extends BaseModel<ApiKey, Long> {

    @Primary
    @Column(name = "id")
    private Long id;

    /** Key 明文的 SHA-256（十六进制），唯一索引 */
    @Column(name = "key_hash")
    private String keyHash;

    /** 明文前 11 位（"sk-ac-" 前缀 + 4 位随机段），便于后台辨认（不足以还原明文） */
    @Column(name = "key_prefix")
    private String keyPrefix;

    @Column(name = "label")
    private String label;

    /** 相对权重，默认 1，用于按权重分配服务额度 */
    @Column(name = "weight")
    private Integer weight;

    @Column(name = "enabled")
    private Boolean enabled;

    @Column(name = "last_used_at")
    private String lastUsedAt;

    /**
     * Key 明文，供管理后台复制。
     * <p>
     * 明文存储意味着数据库泄露即可直接使用全部 Key。界面默认显示掩码，日志不输出该字段。
     * 鉴权通过 {@link #keyHash} 查询，本字段仅用于展示与复制。
     */
    @Column(name = "key_value")
    private String keyValue;

    /**
     * 等级，默认 0，数值越大等级越高。
     * <p>
     * 用于分级调度：某些 GPU 可配置「最低等级」门槛，只有达到该等级的 Key 才会被放行到它。
     */
    @Column(name = "level")
    private Integer level;

    /**
     * 该 Key 允许的最大上下文长度（W199，2026-12-30）。
     * <p>
     * {@code null} 或 {@code <= 0} 表示不限；正数时 /v1/models 只暴露
     * {@code context_length <= max_context_length} 的档位，选档也已该值为上限。
     */
    @Column(name = "max_context_length")
    private Integer maxContextLength;

    /**
     * 会话并发上限，默认 1，即同一 {@code x-session-id} 最多允许几个请求同时处于「转发到 vLLM」状态。
     * <p>
     * 1 = 严格串行（旧版语义）；N &gt; 1 时同一会话最多 N 个请求并行，超出部分被 503 拒绝并引导重试。
     */
    @Column(name = "concurrency")
    private Integer concurrency;

    /**
     * 归属用户主键（admin_users.id）。
     * <p>
     * 需求 5/8：管理员从用户看其申请的 Key；用户门户申请批准后把 Key 挂到申请人名下。
     * 可空——历史 Key 与系统 Key 无归属。
     */
    @Column(name = "owner_id")
    private Long ownerId;

    /**
     * 每 Key 日 token 配额（prompt + completion 合计），0 = 不限（功能二）。
     * <p>
     * 当日累计 token 超过该值时，后续请求返回 429 + Retry-After。
     * 累计口径：内存计数（{@code RateLimitService}）+ request_logs 按日聚合兜底。
     */
    @Column(name = "quota_tokens")
    private Integer quotaTokens;

    /** 每分钟请求数上限（RPM），0 = 不限（功能二）。超限返回 429 + Retry-After。 */
    @Column(name = "rpm_limit")
    private Integer rpmLimit;

    /** 每分钟 token 数上限（TPM），0 = 不限（功能二）。超限返回 429 + Retry-After。 */
    @Column(name = "tpm_limit")
    private Integer tpmLimit;

    @Column(name = "created_at", fill = TimestampFill.CreatedTimeStringFill.class)
    private String createdAt;

    @Column(name = "updated_at", fill = TimestampFill.UpdatedTimeStringFill.class)
    private String updatedAt;

    public static ApiKey self() {
        return BaseModel.self(ApiKey.class);
    }

    /**
     * 按主键查。
     * <p>
     * 方法名不用 {@code find}：与 gaarason {@code Model} 的实例方法同名同参会让编译失败。
     */
    public static ApiKey findById(Long id) {
        if (id == null) {
            return null;
        }
        // find() 在无匹配记录时同样返回 null
        gaarason.database.contract.eloquent.Record<ApiKey, Long> record = ApiKey.self().find(id);
        return record == null ? null : record.toObject();
    }

    /** 按 Key 哈希查（准入鉴权用） */
    public static ApiKey findByHash(String keyHash) {
        if (keyHash == null || keyHash.isBlank()) {
            return null;
        }
        // gaarason 的 first() 在无匹配记录时返回 null，不是空 Record
        gaarason.database.contract.eloquent.Record<ApiKey, Long> record =
                ApiKey.self().newQuery().where("key_hash", keyHash).first();
        return record == null ? null : record.toObject();
    }

    /** 全部 Key（管理后台列表用） */
    public static List<ApiKey> all() {
        return ApiKey.self().newQuery()
                .orderBy("id", gaarason.database.appointment.OrderBy.DESC)
                .get()
                .toObjectList();
    }

    /**
     * 可参与调度的 Key（enabled=true）。
     * <p>
     * weight=0 不再排除：停用由 {@code enabled} 独占（需求 8），weight=0 只表示
     * 「无额外份额」，公平闸门按份额为 0 自然不分配，但 Key 仍在权重表里（准入不再误判 403）。
     */
    public static List<ApiKey> schedulable() {
        return ApiKey.self().newQuery()
                .where("enabled", true)
                .get()
                .toObjectList();
    }

    /** 是否可用于调度（enabled=true 即可；weight=0 表示无额外份额但仍可调度） */
    public boolean isUsable() {
        return Boolean.TRUE.equals(enabled);
    }

    // ---------------- getter / setter ----------------

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    /** 明文 Key（可能为空：旧数据没有该列值） */
    public String getKeyValue() { return keyValue; }
    public void setKeyValue(String keyValue) { this.keyValue = keyValue; }

    /**
     * 页面展示用的打码形式。
     * <p>
     * 只露前 11 位（即 {@code sk-ac-xxxx} 前缀段）与后 4 位。
     *
     * @return 打码后的 Key；无明文时回退到前缀
     */
    public String maskedKeyValue() {
        if (keyValue == null || keyValue.isBlank()) {
            return (keyPrefix == null ? "" : keyPrefix) + "…";
        }
        String k = keyValue.trim();
        if (k.length() <= 15) {
            return k.substring(0, Math.min(11, k.length())) + "…";
        }
        return k.substring(0, 11) + "****" + k.substring(k.length() - 4);
    }

    /** 是否可复制（有明文） */
    public boolean hasKeyValue() {
        return keyValue != null && !keyValue.isBlank();
    }

    public String getKeyHash() { return keyHash; }
    public void setKeyHash(String keyHash) { this.keyHash = keyHash; }

    public String getKeyPrefix() { return keyPrefix; }
    public void setKeyPrefix(String keyPrefix) { this.keyPrefix = keyPrefix; }

    public String getLabel() { return label; }
    public void setLabel(String label) { this.label = label; }

    public Integer getLevel() { return level == null ? 0 : level; }
    public void setLevel(Integer level) { this.level = level; }

    public Integer getMaxContextLength() { return maxContextLength; }
    public void setMaxContextLength(Integer maxContextLength) { this.maxContextLength = maxContextLength; }

    /** 会话并发上限，未设置视为 1（严格串行） */
    public int getConcurrency() { return concurrency == null ? 1 : Math.max(1, concurrency); }
    public void setConcurrency(Integer concurrency) { this.concurrency = concurrency; }

    public Integer getWeight() { return weight; }
    public void setWeight(Integer weight) { this.weight = weight; }

    public Long getOwnerId() { return ownerId; }
    public void setOwnerId(Long ownerId) { this.ownerId = ownerId; }

    /** 日 token 配额，未设置视为 0（不限）。getter 空值回退 0，与列默认值一致。 */
    public int getQuotaTokens() { return quotaTokens == null ? 0 : quotaTokens; }
    public void setQuotaTokens(Integer quotaTokens) { this.quotaTokens = quotaTokens; }

    /** 每分钟请求数上限，未设置视为 0（不限） */
    public int getRpmLimit() { return rpmLimit == null ? 0 : rpmLimit; }
    public void setRpmLimit(Integer rpmLimit) { this.rpmLimit = rpmLimit; }

    /** 每分钟 token 数上限，未设置视为 0（不限） */
    public int getTpmLimit() { return tpmLimit == null ? 0 : tpmLimit; }
    public void setTpmLimit(Integer tpmLimit) { this.tpmLimit = tpmLimit; }

    /** 某用户名下的全部 Key（需求 5：管理员从用户看其 Key） */
    public static List<ApiKey> byOwner(Long ownerId) {
        if (ownerId == null) {
            return List.of();
        }
        return ApiKey.self().newQuery()
                .where("owner_id", ownerId)
                .orderBy("id", gaarason.database.appointment.OrderBy.DESC)
                .get()
                .toObjectList();
    }

    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }

    public String getLastUsedAt() { return lastUsedAt; }
    public void setLastUsedAt(String lastUsedAt) { this.lastUsedAt = lastUsedAt; }

    public String getCreatedAt() { return createdAt; }
    public void setCreatedAt(String createdAt) { this.createdAt = createdAt; }

    public String getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(String updatedAt) { this.updatedAt = updatedAt; }
}
