package com.weacsoft.aiApiCenter.app.model;

import com.weacsoft.jaravel.vendor.database.BaseModel;
import com.weacsoft.jaravel.vendor.database.TimestampFill;
import gaarason.database.annotation.Column;
import gaarason.database.annotation.Primary;
import gaarason.database.annotation.Table;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 模型注册表（模型管理 / 定价 / 计费 / 用量统计的核心实体）。
 * <p>
 * 一台 GPU 后端（{@link BackendPool}）可同时承载多个模型；本表以「模型名」为唯一键
 * 登记每个模型，并承载两类信息：
 * <ul>
 *   <li><b>计费属性</b>：{@code prompt_price_per_m} / {@code completion_price_per_m}
 *       （每百万 token 单价）与 {@code currency}。计费口径为
 *       {@code cost = prompt_tokens/1e6 * prompt_price + completion_tokens/1e6 * completion_price}。</li>
 *   <li><b>路由属性</b>：{@code enabled} 决定该模型是否对调度开放。按模型路由时，
 *       请求体 {@code model} 字段先在本表查到模型，再筛出 {@link BackendPool#supportsModel}
 *       命中的后端参与调度。</li>
 * </ul>
 * 单价为 {@code null} 表示「未定价」：照常记账 token 用量，但费用按 0 计并在统计中单列。
 */
@Repository
@Table(name = "ai_models")
public class AiModel extends BaseModel<AiModel, Long> {

    public static final String CURRENCY_CNY = "CNY";
    public static final String CURRENCY_USD = "USD";

    @Primary
    @Column(name = "id")
    private Long id;

    /** 模型名（对外暴露、请求体 model 字段匹配用），唯一 */
    @Column(name = "model_name")
    private String modelName;

    /** 展示名（可空，缺省回退 modelName） */
    @Column(name = "display_name")
    private String displayName;

    /** 每百万输入（prompt）token 单价；null=未定价 */
    @Column(name = "prompt_price_per_m")
    private Double promptPricePerM;

    /** 每百万输出（completion）token 单价；null=未定价 */
    @Column(name = "completion_price_per_m")
    private Double completionPricePerM;

    /** 币种：CNY / USD */
    @Column(name = "currency")
    private String currency;

    /** 上下文长度（token）；健康探测 /v1/models 可回填，也可手工设置 */
    @Column(name = "context_length")
    private Integer contextLength;

    /**
     * 最大输出 token（服务商卡片式界面「最大输出」，2026-12-23）。
     * <p>
     * 当前仅登记展示用：网关转发 vLLM 时不覆写该值（vLLM 自身有默认上限）。null=未设置。
     */
    @Column(name = "max_output_tokens")
    private Integer maxOutputTokens;

    /**
     * 输入类型（服务商卡片式界面「输入」，2026-12-23）。
     * <p>
     * 逗号分隔集合：{@code text} / {@code text,image}（截图「文字 / 图片」）。
     * 空值按 {@code text} 处理。当前仅登记展示用。
     */
    @Column(name = "input_types")
    private String inputTypes;

    /**
     * 推理档位（服务商卡片式界面「推理」开关+档位，2026-12-23）。
     * <p>
     * 取值：off / minimal / low / medium / high / xhigh / max；空值按 off 处理。
     * 当前仅登记展示用：网关不向 vLLM 注入 reasoning 参数。
     */
    @Column(name = "reasoning_level")
    private String reasoningLevel;

    /**
     * 最低 Key 等级门槛（W175 同模型多上下文档位，2026-12-29）。
     * <p>
     * 同一底层模型可登记多条不同 {@link #contextLength} 的档位记录，每条带一个
     * {@code min_level}；网关按 Key 等级选档：只放行 {@code min_level <= key.level}
     * 的档位，数值越大档位越高。默认 0 表示不限制（与既有数据兼容）。
     */
    @Column(name = "min_level")
    private Integer minLevel;

    /**
     * 档位并发配额（W176 上下文换并发，2026-12-29）。
     * <p>
     * 同一底层模型的每个「上下文档位」（context_length + min_level 组合）可单独绑定一个
     * 并发上限：上下文窗口调小 → KV cache 显存占用小 → 该档位允许的同时请求数更高。
     * 准入调度按命中档位的该配额分配并发名额（小上下文档多放、大上下文档少放）。
     * <p>
     * null=未设置：回退后端自身容量（不启用档位配额，保持 W175 行为）。
     * 上游 vLLM 的 max-num-seqs 是启动参数，中间件改不了；本字段只控中间件侧准入名额。
     */
    @Column(name = "tier_concurrency")
    private Integer tierConcurrency;

    /** 是否参与调度与计费 */
    @Column(name = "enabled")
    private Boolean enabled;

    @Column(name = "created_at", fill = TimestampFill.CreatedTimeStringFill.class)
    private String createdAt;

    @Column(name = "updated_at", fill = TimestampFill.UpdatedTimeStringFill.class)
    private String updatedAt;

    public static AiModel self() {
        return BaseModel.self(AiModel.class);
    }

    /**
     * 按主键查。方法名避开 {@code find} 以防与 gaarason {@code Model} 实例方法冲突。
     */
    public static AiModel findById(Long id) {
        if (id == null) {
            return null;
        }
        gaarason.database.contract.eloquent.Record<AiModel, Long> record = AiModel.self().find(id);
        return record == null ? null : record.toObject();
    }

    /**
     * 按模型名查（请求体 {@code model} 字段通常就是本值）。
     *
     * @return 无匹配返回 {@code null}
     */
    public static AiModel findByModelName(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return null;
        }
        gaarason.database.contract.eloquent.Record<AiModel, Long> record =
                AiModel.self().newQuery().where("model_name", modelName.trim()).first();
        return record == null ? null : record.toObject();
    }

    /**
     * 按模型名查，<b>大小写不敏感</b>。与 {@link #findByModelName}（精确匹配）区分：
     * 上游 /v1/models 的命名与客户端上送大小写可能不一致，调度侧
     * {@link com.weacsoft.aiApiCenter.app.model.BackendPool#supportsModel} 已用
     * {@code equalsIgnoreCase}，注册表查询侧统一大小写不敏感以免「清单里有、注册表查不到」。
     * 大小写不敏感比较在 Java 侧做（SQLite 默认 BINARY 区分大小写，不能靠 SQL COLLATE）；
     * 多条匹配（仅大小写不同）时取首条。
     *
     * @return 无匹配返回 {@code null}
     */
    public static AiModel findByModelNameIgnoreCase(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return null;
        }
        String target = modelName.trim();
        for (AiModel m : AiModel.self().newQuery().get().toObjectList()) {
            if (m.modelName != null && m.modelName.trim().equalsIgnoreCase(target)) {
                return m;
            }
        }
        return null;
    }

    /** 全部模型（按名升序，管理列表用） */
    public static List<AiModel> all() {
        return AiModel.self().newQuery()
                .orderBy("model_name", gaarason.database.appointment.OrderBy.ASC)
                .get()
                .toObjectList();
    }

    /** 参与调度的模型（enabled=true） */
    public static List<AiModel> enabled() {
        return AiModel.self().newQuery()
                .where("enabled", true)
                .orderBy("model_name", gaarason.database.appointment.OrderBy.ASC)
                .get()
                .toObjectList();
    }

    /** 展示名（空则回退模型名） */
    public String resolvedDisplayName() {
        return (displayName == null || displayName.isBlank()) ? modelName : displayName;
    }

    /** 币种（空则 CNY） */
    public String resolvedCurrency() {
        return (currency == null || currency.isBlank()) ? CURRENCY_CNY : currency.trim();
    }

    /** 是否已定价（两个单价都非空） */
    public boolean isPriced() {
        return promptPricePerM != null && completionPricePerM != null;
    }

    /**
     * 计算一次请求的费用。
     *
     * @param promptTokens     输入 token 数
     * @param completionTokens 输出 token 数
     * @return 费用；未定价返回 {@code null}（调用方据此单列「未定价」用量）
     */
    public Double computeCost(long promptTokens, long completionTokens) {
        if (!isPriced()) {
            return null;
        }
        double cost = promptTokens / 1_000_000.0 * promptPricePerM
                + completionTokens / 1_000_000.0 * completionPricePerM;
        // 归一到 6 位小数，避免浮点尾差在统计里放大
        return Math.round(cost * 1_000_000.0) / 1_000_000.0;
    }

    /** 是否参与调度 */
    public boolean isEnabled() {
        return Boolean.TRUE.equals(enabled);
    }

    // ---------------- getter / setter ----------------

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getModelName() { return modelName; }
    public void setModelName(String modelName) { this.modelName = modelName; }

    public String getDisplayName() { return displayName; }
    public void setDisplayName(String displayName) { this.displayName = displayName; }

    public Double getPromptPricePerM() { return promptPricePerM; }
    public void setPromptPricePerM(Double promptPricePerM) { this.promptPricePerM = promptPricePerM; }

    public Double getCompletionPricePerM() { return completionPricePerM; }
    public void setCompletionPricePerM(Double completionPricePerM) { this.completionPricePerM = completionPricePerM; }

    public String getCurrency() { return currency; }
    public void setCurrency(String currency) { this.currency = currency; }

    public Integer getContextLength() { return contextLength; }
    public void setContextLength(Integer contextLength) { this.contextLength = contextLength; }

    public Integer getMaxOutputTokens() { return maxOutputTokens; }
    public void setMaxOutputTokens(Integer maxOutputTokens) { this.maxOutputTokens = maxOutputTokens; }

    public Integer getMinLevel() { return minLevel; }
    public void setMinLevel(Integer minLevel) { this.minLevel = minLevel; }

    public Integer getTierConcurrency() { return tierConcurrency; }
    public void setTierConcurrency(Integer tierConcurrency) { this.tierConcurrency = tierConcurrency; }

    public String getInputTypes() { return inputTypes; }
    public void setInputTypes(String inputTypes) { this.inputTypes = inputTypes; }

    public String getReasoningLevel() { return reasoningLevel; }
    public void setReasoningLevel(String reasoningLevel) { this.reasoningLevel = reasoningLevel; }

    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }

    public String getCreatedAt() { return createdAt; }
    public void setCreatedAt(String createdAt) { this.createdAt = createdAt; }

    public String getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(String updatedAt) { this.updatedAt = updatedAt; }
}