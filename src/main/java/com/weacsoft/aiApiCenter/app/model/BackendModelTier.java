package com.weacsoft.aiApiCenter.app.model;

import com.weacsoft.jaravel.vendor.database.BaseModel;
import com.weacsoft.jaravel.vendor.database.TimestampFill;
import gaarason.database.annotation.Column;
import gaarason.database.annotation.Primary;
import gaarason.database.annotation.Table;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 后端模型档位（W199 上下文档位并发与权限，2026-12-30）。
 * <p>
 * 同一后端（{@link BackendPool}）上同一个模型可按不同上下文窗口拆成多条档位，
 * 每条档位独立绑定并发配额（{@code tier_concurrency}）与最低 Key 等级（{@code min_level}）。
 * 与 {@link AiModel} 的「全局模型档位」并行：有效并发取两者与后端容量的最小值。
 * {@code model_name} 统一小写归一存储，匹配时忽略大小写。
 */
@Repository
@Table(name = "backend_model_tiers")
public class BackendModelTier extends BaseModel<BackendModelTier, Long> {

    @Primary
    @Column(name = "id")
    private Long id;

    /** 后端标识（对齐 backend_pools.backend_id） */
    @Column(name = "backend_id")
    private String backendId;

    /** 模型名（小写归一） */
    @Column(name = "model_name")
    private String modelName;

    /** 上下文窗口（token，>0） */
    @Column(name = "context_length")
    private Integer contextLength;

    /** 档位并发上限；null=不限（回退 ai_models 与后端容量） */
    @Column(name = "tier_concurrency")
    private Integer tierConcurrency;

    /** 最低 Key 等级（null 视为 0） */
    @Column(name = "min_level")
    private Integer minLevel;

    /** 是否启用（null 视为 false） */
    @Column(name = "enabled")
    private Boolean enabled;

    @Column(name = "created_at", fill = TimestampFill.CreatedTimeStringFill.class)
    private String createdAt;

    @Column(name = "updated_at", fill = TimestampFill.UpdatedTimeStringFill.class)
    private String updatedAt;

    public static BackendModelTier self() {
        return BaseModel.self(BackendModelTier.class);
    }

    public static BackendModelTier findById(Long id) {
        if (id == null) {
            return null;
        }
        gaarason.database.contract.eloquent.Record<BackendModelTier, Long> record = self().find(id);
        return record == null ? null : record.toObject();
    }

    /** 某后端全部档位（按模型名、上下文长度升序） */
    public static List<BackendModelTier> ofBackend(String backendId) {
        if (backendId == null || backendId.isBlank()) {
            return List.of();
        }
        return self().newQuery().where("backend_id", backendId.trim())
                .orderBy("model_name", gaarason.database.appointment.OrderBy.ASC)
                .orderBy("context_length", gaarason.database.appointment.OrderBy.ASC)
                .get().toObjectList();
    }

    /** 全部档位 */
    public static List<BackendModelTier> all() {
        return self().newQuery()
                .orderBy("backend_id", gaarason.database.appointment.OrderBy.ASC)
                .orderBy("model_name", gaarason.database.appointment.OrderBy.ASC)
                .orderBy("context_length", gaarason.database.appointment.OrderBy.ASC)
                .get().toObjectList();
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getBackendId() { return backendId; }
    public void setBackendId(String backendId) { this.backendId = backendId; }

    public String getModelName() { return modelName; }
    public void setModelName(String modelName) { this.modelName = modelName; }

    public Integer getContextLength() { return contextLength; }
    public void setContextLength(Integer contextLength) { this.contextLength = contextLength; }

    public Integer getTierConcurrency() { return tierConcurrency; }
    public void setTierConcurrency(Integer tierConcurrency) { this.tierConcurrency = tierConcurrency; }

    public Integer getMinLevel() { return minLevel == null ? 0 : minLevel; }
    public void setMinLevel(Integer minLevel) { this.minLevel = minLevel; }

    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }

    public boolean isEnabled() { return Boolean.TRUE.equals(enabled); }

    public String getCreatedAt() { return createdAt; }
    public void setCreatedAt(String createdAt) { this.createdAt = createdAt; }

    public String getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(String updatedAt) { this.updatedAt = updatedAt; }
}
