package com.weacsoft.aiApiCenter.app.service;

import com.weacsoft.aiApiCenter.app.model.AiModel;
import com.weacsoft.aiApiCenter.app.model.BackendModelTier;
import com.weacsoft.aiApiCenter.app.model.BackendPool;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * W199：同名模型多档位聚合与复制（2026-12-30）。
 * <p>
 * 与 {@link ModelService} 分工：本服务负责「按模型名聚合全部档位」「一键复制同名档位」
 * 与「从各 GPU 后端模型清单和档位配置汇总入库候选（只读、不写库）」。
 */
@Service
public class AiModelService {

    private final ModelService modelService;
    private final BackendPoolService backendPoolService;
    private final BackendModelTierService backendModelTierService;

    public AiModelService(ModelService modelService,
                          BackendPoolService backendPoolService,
                          BackendModelTierService backendModelTierService) {
        this.modelService = modelService;
        this.backendPoolService = backendPoolService;
        this.backendModelTierService = backendModelTierService;
    }

    /** 某模型名下的全部档位（大小写不敏感，按上下文降序）。 */
    public List<AiModel> tiersByNameIgnoreCase(String modelName) {
        List<AiModel> tiers = new ArrayList<>(modelService.tiersByNameIgnoreCase(modelName));
        tiers.sort((a, b) -> Integer.compare(
                b.getContextLength() == null ? -1 : b.getContextLength(),
                a.getContextLength() == null ? -1 : a.getContextLength()));
        return tiers;
    }

    /**
     * 复制同名模型的档位记录，可覆盖上下文长度与最低等级；其余字段沿用源档位。
     *
     * @param id             源档位主键
     * @param contextLength  新上下文长度（null=沿用源值）
     * @param minLevel       新最低等级（null=沿用源值）
     * @return 新落盘的档位；源不存在返回 null
     * @throws IllegalArgumentException 新 (model_name, context_length) 与已有档位冲突
     */
    public AiModel duplicateTier(Long id, Integer contextLength, Integer minLevel) {
        AiModel src = modelService.get(id);
        if (src == null) {
            return null;
        }
        int ctx = contextLength != null ? contextLength : (src.getContextLength() == null ? 0 : src.getContextLength());
        if (ctx <= 0) {
            throw new IllegalArgumentException("contextLength 必须大于 0");
        }
        int level = minLevel != null ? minLevel : (src.getMinLevel() == null ? 0 : src.getMinLevel());
        if (level < 0) {
            throw new IllegalArgumentException("minLevel 不能小于 0");
        }
        for (AiModel tier : modelService.tiersByNameIgnoreCase(src.getModelName())) {
            Integer existingCtx = tier.getContextLength();
            if (existingCtx != null && existingCtx.intValue() == ctx) {
                throw new IllegalArgumentException("该模型上下文档位已存在：" + src.getModelName()
                        + "（上下文 " + ctx + "）");
            }
        }
        AiModel copy = new AiModel();
        copy.setModelName(src.getModelName());
        copy.setDisplayName(src.getDisplayName());
        copy.setPromptPricePerM(src.getPromptPricePerM());
        copy.setCompletionPricePerM(src.getCompletionPricePerM());
        copy.setCurrency(src.getCurrency());
        copy.setEnabled(Boolean.TRUE.equals(src.isEnabled()));
        copy.setContextLength(ctx);
        copy.setMaxOutputTokens(src.getMaxOutputTokens());
        copy.setInputTypes(src.getInputTypes());
        copy.setReasoningLevel(src.getReasoningLevel());
        copy.setMinLevel(level);
        copy.setTierConcurrency(src.getTierConcurrency());
        return copy.save();
    }

    /**
     * 从各后端模型清单与 backend_model_tiers 汇总候选档位（只读，绝不写库）。
     * 已存在于 ai_models 的 (model_name, context_length) 组合自动排除。
     * W216 P2-4：只汇总 {@code enabled} 后端；后端模型清单里的纯模型名（无档位上下文）
     * 补默认上下文（ai_models 已登记档位的最大上下文，退而求其次用后端自身 context_length），
     * 不再因 ctx 为 null 被整体丢弃。
     * 返回 Map 列表，键：modelName / contextLength / tierConcurrency / minLevel / backends。
     */
    public List<Map<String, Object>> aggregateFromBackends() {
        Map<String, Map<String, Object>> byKey = new LinkedHashMap<>();
        for (BackendPool pool : backendPoolService.list()) {
            if (pool == null || pool.getBackendId() == null
                    || !Boolean.TRUE.equals(pool.getEnabled())) {
                continue;
            }
            String backendId = pool.getBackendId();
            for (String name : ModelNameList.parse(pool.getModelsJson())) {
                if (name == null || name.isBlank()) {
                    continue;
                }
                // 纯模型名（后端清单里的裸名）：补默认上下文，避免被 ctx==null 过滤丢弃
                addCandidate(byKey, name.toLowerCase(Locale.ROOT),
                        defaultContextFor(name, pool.getContextLength()), null, 0, backendId);
            }
            for (BackendModelTier tier : backendModelTierService.tiersOf(backendId)) {
                if (!Boolean.FALSE.equals(tier.getEnabled())) {
                    addCandidate(byKey, tier.getModelName(), tier.getContextLength(),
                            tier.getTierConcurrency(), tier.getMinLevel(), backendId);
                }
            }
        }
        // 已在 ai_models 登记的同名同上下文档位不再作为候选
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : byKey.values()) {
            String name = String.valueOf(row.get("modelName"));
            Object ctxObj = row.get("contextLength");
            Integer ctx = ctxObj instanceof Number n ? n.intValue() : null;
            if (ctx == null || ctx <= 0) {
                continue;
            }
            boolean exists = false;
            for (AiModel m : modelService.tiersByNameIgnoreCase(name)) {
                if (m.getContextLength() != null && m.getContextLength().intValue() == ctx.intValue()) {
                    exists = true;
                    break;
                }
            }
            if (!exists) {
                // 模板侧直接渲染 backends（jblade 的 { } 语句块不支持 is_array/implode），
                // 这里统一归一成逗号串，避免模板再判类型。
                row.put("backends", String.join(", ", (List<String>) row.get("backends")));
                result.add(row);
            }
        }
        result.sort((a, b) -> {
            int cmp = String.valueOf(a.get("modelName")).compareToIgnoreCase(String.valueOf(b.get("modelName")));
            if (cmp != 0) {
                return cmp;
            }
            return Integer.compare((Integer) b.get("contextLength"), (Integer) a.get("contextLength"));
        });
        return result;
    }

    /**
     * W216 P2-4：为后端清单里的纯模型名推默认上下文——优先取 ai_models 已登记同名档位的
     * 最大上下文，其次取后端自身 context_length，都没有则返回 null（仍会被 ctx 过滤丢弃）。
     */
    private Integer defaultContextFor(String modelName, Integer poolContext) {
        int maxRegistered = 0;
        for (AiModel m : modelService.tiersByNameIgnoreCase(modelName)) {
            Integer ctx = m.getContextLength();
            if (ctx != null && ctx > maxRegistered) {
                maxRegistered = ctx;
            }
        }
        if (maxRegistered > 0) {
            return maxRegistered;
        }
        return poolContext != null && poolContext > 0 ? poolContext : null;
    }

    private static void addCandidate(Map<String, Map<String, Object>> byKey, String modelName,
                                     Integer contextLength, Integer tierConcurrency,
                                     Integer minLevel, String backendId) {
        String key = modelName + "@" + (contextLength == null ? 0 : contextLength);
        Map<String, Object> row = byKey.computeIfAbsent(key, k -> {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("modelName", modelName);
            r.put("contextLength", contextLength);
            r.put("tierConcurrency", tierConcurrency);
            r.put("minLevel", minLevel == null ? 0 : minLevel);
            r.put("backends", new ArrayList<String>());
            return r;
        });
        if (contextLength != null && contextLength > 0) {
            row.put("contextLength", contextLength);
        }
        if (tierConcurrency != null && tierConcurrency > 0) {
            row.put("tierConcurrency", tierConcurrency);
        }
        if (minLevel != null && minLevel > 0) {
            row.put("minLevel", minLevel);
        }
        @SuppressWarnings("unchecked")
        List<String> backends = (List<String>) row.get("backends");
        if (!backends.contains(backendId)) {
            backends.add(backendId);
        }
    }
}
