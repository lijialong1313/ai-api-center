package com.weacsoft.aiApiCenter.app.service;

import com.weacsoft.aiApiCenter.app.model.BackendModelTier;
import com.weacsoft.jaravel.vendor.database.TimestampFill;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;

/**
 * 后端模型档位服务（W199 按上下文控制后端并发与权限，2026-12-30）。
 * <p>
 * 每个 GPU 后端可对同一个模型名登记多个上下文档位，各自独立设置
 * {@code tier_concurrency}、{@code min_level} 与 {@code enabled}。
 * 唯一键 {@code (backend_id, model_name, context_length)}，模型名统一小写归一。
 */
@Service
public class BackendModelTierService {

    private static final Logger log = LoggerFactory.getLogger(BackendModelTierService.class);

    /** 某后端全部档位 */
    public List<BackendModelTier> tiersOf(String backendId) {
        return BackendModelTier.ofBackend(backendId);
    }

    /** 全部后端档位 */
    public List<BackendModelTier> all() {
        return BackendModelTier.all();
    }

    public BackendModelTier get(Long id) {
        return BackendModelTier.findById(id);
    }

    /** 按三元组查单条档位（忽略模型名大小写） */
    public BackendModelTier find(String backendId, String modelName, Integer contextLength) {
        if (backendId == null || backendId.isBlank() || modelName == null || modelName.isBlank()
                || contextLength == null || contextLength <= 0) {
            return null;
        }
        String bid = backendId.trim();
        String name = modelName.trim().toLowerCase(Locale.ROOT);
        for (BackendModelTier tier : BackendModelTier.ofBackend(bid)) {
            if (name.equalsIgnoreCase(tier.getModelName())
                    && contextLength.equals(tier.getContextLength())) {
                return tier;
            }
        }
        return null;
    }

    /**
     * 新增或更新一条后端模型档位（三元组 upsert）。
     *
     * @param backendId       后端标识（对齐 backend_pools.backend_id，必填）
     * @param modelName       模型名（写入前小写归一，必填）
     * @param contextLength   上下文窗口（必须 > 0）
     * @param tierConcurrency 档位并发上限（null / <=0 视为不限）
     * @param minLevel        最低 Key 等级（null 视为 0，负数归一为 0）
     * @param enabled         是否启用（null 视为 false）
     * @return 已持久化的档位
     */
    public BackendModelTier saveTier(String backendId, String modelName, Integer contextLength,
                                     Integer tierConcurrency, Integer minLevel, Boolean enabled) {
        if (backendId == null || backendId.isBlank()) {
            throw new IllegalArgumentException("后端标识必填");
        }
        if (modelName == null || modelName.isBlank()) {
            throw new IllegalArgumentException("模型名必填");
        }
        if (contextLength == null || contextLength <= 0) {
            throw new IllegalArgumentException("上下文长度必须大于 0");
        }
        if (tierConcurrency != null && tierConcurrency <= 0) {
            throw new IllegalArgumentException("档位并发必须大于 0 或留空不限");
        }
        if (minLevel != null && minLevel < 0) {
            throw new IllegalArgumentException("最低等级不能为负数");
        }
        String bid = backendId.trim();
        String name = modelName.trim().toLowerCase(Locale.ROOT);
        Integer concurrency = tierConcurrency != null && tierConcurrency > 0 ? tierConcurrency : null;
        int level = minLevel == null ? 0 : minLevel;
        boolean on = Boolean.TRUE.equals(enabled);

        BackendModelTier tier = find(bid, name, contextLength);
        if (tier == null) {
            // W216 P3-6：同 BackendPoolService 的软删恢复语义——三元组唯一键 + BaseModel 软删除，
            // 被软删的同名档位行仍在表里占用唯一索引；重建时先恢复旧行再刷新字段，避免撞唯一键。
            BackendModelTier trashed = findTrashed(bid, name, contextLength);
            if (trashed != null) {
                reviveTier(trashed, concurrency, level, on);
                log.info("[backend-tier] 复用软删除的同名档位: id={}, backend={}, model={}, ctx={}",
                        trashed.getId(), bid, name, contextLength);
                return trashed;
            }
            tier = new BackendModelTier();
            tier.setBackendId(bid);
            tier.setModelName(name);
            tier.setContextLength(contextLength);
            tier.setCreatedAt(TimestampFill.nowString());
        }
        tier.setTierConcurrency(concurrency);
        tier.setMinLevel(level);
        tier.setEnabled(on);
        tier.setUpdatedAt(TimestampFill.nowString());
        BackendModelTier saved = tier.save();
        log.info("[backend-tier] 保存档位: backend={}, model={}, ctx={}, concurrency={}, minLevel={}, enabled={}",
                bid, name, contextLength, concurrency, level, on);
        return saved != null ? saved : tier;
    }

    /** 删除档位；不存在返回 false */
    public boolean deleteTier(Long id) {
        BackendModelTier tier = BackendModelTier.findById(id);
        if (tier == null) {
            return false;
        }
        // W216 P3-6：.delete() 经 BaseModel 软删作用域只写 deleted_at（行仍在表里），
        // 与 BackendPoolService.delete / Migration_2026_12_30_000004 的软删口径一致。
        BackendModelTier.self().newQuery().where("id", id).delete();
        log.info("[backend-tier] 删除档位: id={}, backend={}, model={}, ctx={}",
                id, tier.getBackendId(), tier.getModelName(), tier.getContextLength());
        return true;
    }

    /** 按三元组查被软删的档位（含 deleted_at 非空行；唯一键约束下重建同名档位需要） */
    private BackendModelTier findTrashed(String backendId, String modelName, Integer contextLength) {
        if (backendId == null || backendId.isBlank() || modelName == null || modelName.isBlank()
                || contextLength == null || contextLength <= 0) {
            return null;
        }
        gaarason.database.contract.eloquent.Record<BackendModelTier, Long> record =
                BackendModelTier.self().onlyTrashed()
                .where("backend_id", backendId.trim())
                .where("model_name", modelName.trim().toLowerCase(Locale.ROOT))
                .where("context_length", contextLength)
                .first();
        return record == null ? null : record.toObject();
    }

    /** 恢复一条被软删的档位并刷新并发/等级/启用字段（复用唯一三元组的旧行） */
    private BackendModelTier reviveTier(BackendModelTier trashed, Integer concurrency, int level, boolean on) {
        BackendModelTier.self().withTrashed()
                .where("id", trashed.getId())
                .restore();
        trashed.setTierConcurrency(concurrency);
        trashed.setMinLevel(level);
        trashed.setEnabled(on);
        trashed.setUpdatedAt(TimestampFill.nowString());
        BackendModelTier saved = trashed.save();
        return saved != null ? saved : trashed;
    }

    /**
     * 命中某后端上「等级达标、且上下文不超过 Key 上限」的最优档位。
     * <p>
     * 取上下文最大的达标档位；返回 null 表示该后端上无可用档位（由调用方决定是否
     * 回退到后端总容量）。
     */
    public BackendModelTier selectTier(String backendId, String modelName, int keyLevel, Integer maxContextLength) {
        if (backendId == null || modelName == null) {
            return null;
        }
        String bid = backendId.trim();
        String name = modelName.trim().toLowerCase(Locale.ROOT);
        BackendModelTier best = null;
        for (BackendModelTier tier : BackendModelTier.ofBackend(bid)) {
            if (!tier.isEnabled() || !name.equalsIgnoreCase(tier.getModelName())) {
                continue;
            }
            if (tier.getMinLevel() > keyLevel) {
                continue;
            }
            Integer ctx = tier.getContextLength();
            if (ctx == null || ctx <= 0) {
                continue;
            }
            if (maxContextLength != null && maxContextLength > 0 && ctx > maxContextLength) {
                continue;
            }
            if (best == null || ctx > best.getContextLength()) {
                best = tier;
            }
        }
        return best;
    }
}
