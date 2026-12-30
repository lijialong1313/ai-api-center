package com.weacsoft.aiApiCenter.app.service;

import com.weacsoft.aiApiCenter.app.model.AiModel;
import com.weacsoft.aiApiCenter.app.model.BackendPool;
import com.weacsoft.jaravel.vendor.database.TimestampFill;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 模型注册服务（模型管理 / 定价 / 计费 / 用量统计的数据入口）。
 * <p>
 * 复用 {@link AiModel}（ai_models 表）以「模型名」为唯一键登记模型，承载两类职责：
 * <ul>
 *   <li><b>计费属性</b>：每百万 token 单价（prompt / completion）+ 币种，供计费埋点算 cost；</li>
 *   <li><b>路由属性</b>：{@code enabled} 决定模型是否对调度开放，并作为「可选模型」来源。</li>
 * </ul>
 * 与 {@link AccessRequestService#availableModels()} 不同：后者只看后端池的 default_model，
 * 本服务以模型注册表为准，保证「注册了才能选、能选即可计费」的一致口径。
 */
@Service
public class ModelService {

    private static final Logger log = LoggerFactory.getLogger(ModelService.class);

    /** W199 聚合后端模型候选用（可选注入，离线单测时可为 null） */
    @Autowired(required = false)
    private BackendPoolService backendPoolService;

    /** 全部模型（按名升序，管理列表用） */
    public List<AiModel> list() {
        return AiModel.all();
    }

    /** 参与调度的模型（enabled=true） */
    public List<AiModel> enabled() {
        return AiModel.enabled();
    }

    /** 按主键查 */
    public AiModel get(Long id) {
        return AiModel.findById(id);
    }

    /** 按模型名查（计费埋点用；无匹配返回 null） */
    public AiModel findByName(String modelName) {
        return AiModel.findByModelName(modelName);
    }

    /**
     * 按 Key 等级为请求模型选档（W175 同模型多上下文档位，2026-12-29）。
     * <p>
     * 同一底层模型可登记多条不同 {@code contextLength} 的档位记录（大小写不敏感匹配），
     * 每条带 {@code min_level} 门槛。网关调用本方法：在「启用」且 {@code min_level <= keyLevel}
     * 的档位中，选上下文长度最大的那条（等级越高可用档位越多、上下文越大）；
     * 一条都不满足时返回 {@code null}，调用方据此返回「等级不足」明确拒绝。
     *
     * @param requestModel 请求体 model 字段（大小写不敏感）
     * @param keyLevel     Key 等级（{@code api_keys.level}）
     * @return 命中的档位记录；无匹配（含该模型未登记）返回 {@code null}
     */
    public AiModel selectTier(String requestModel, int keyLevel) {
        return selectTier(requestModel, keyLevel, null);
    }

    /**
     * 按 Key 等级与上下文上限选档（W199，2026-12-30）。
     *
     * @param maxContextLength Key 的最大上下文长度；null / <=0 = 不限。
     *                         设置上限时仅考虑 {@code context_length <= 上限} 的档位。
     */
    public AiModel selectTier(String requestModel, int keyLevel, Integer maxContextLength) {
        if (requestModel == null || requestModel.isBlank()) {
            return null;
        }
        String target = requestModel.trim();
        boolean capped = maxContextLength != null && maxContextLength > 0;
        AiModel best = null;
        for (AiModel m : AiModel.all()) {
            if (m.getModelName() == null || !m.getModelName().trim().equalsIgnoreCase(target)) {
                continue;
            }
            if (!m.isEnabled()) {
                continue;
            }
            int minLevel = m.getMinLevel() == null ? 0 : m.getMinLevel();
            if (minLevel > keyLevel) {
                continue;
            }
            Integer ctx = m.getContextLength();
            if (capped) {
                // 上限存在时，上下文未知（null）的旧档位不暴露，避免超上限误放行
                if (ctx == null || ctx <= 0 || ctx > maxContextLength) {
                    continue;
                }
            }
            // 多档合规时取上下文最大的（未设上下文的档排在最后）
            if (best == null) {
                best = m;
                continue;
            }
            int bestCtx = best.getContextLength() == null ? -1 : best.getContextLength();
            int candidateCtx = ctx == null ? -1 : ctx;
            if (candidateCtx > bestCtx) {
                best = m;
            }
        }
        return best;
    }

    /**
     * 取某模型名下的全部档位记录（W176 上下文换并发，2026-12-29）。
     * <p>
     * 调度器登记「后端 + 档位」并发配额用：同一底层模型可能有多条不同
     * {@code context_length} 的档位，每条可带各自的 {@code tierConcurrency}。
     * 大小写不敏感匹配，含禁用档（禁用档的配额登记了也不会被 selectTier 命中）。
     *
     * @param modelName 模型名（大小写不敏感）
     * @return 该模型名下所有档位记录（按 id 升序，即登记顺序）；无匹配返回空列表
     */
    public java.util.List<AiModel> tiersOf(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return java.util.List.of();
        }
        String target = modelName.trim();
        java.util.List<AiModel> result = new java.util.ArrayList<>();
        for (AiModel m : AiModel.all()) {
            if (m.getModelName() == null || !m.getModelName().trim().equalsIgnoreCase(target)) {
                continue;
            }
            result.add(m);
        }
        return result;
    }

    /** 按模型名（忽略大小写）取全部档位（W199 管理端统一契约） */
    public List<AiModel> tiersByNameIgnoreCase(String modelName) {
        return tiersOf(modelName);
    }

    /**
     * 复制一条同名模型档位（W199：从已有档位复制并改上下文/等级/权限，不丢定价与卡片属性）。
     *
     * @param id            源档位 id
     * @param contextLength 新档位上下文（>0，必填）
     * @param minLevel      新档位最低等级（null 沿用源档位，<0 归一为 0）
     * @return 新建档位
     */
    public AiModel duplicateTier(Long id, Integer contextLength, Integer minLevel) {
        AiModel source = AiModel.findById(id);
        if (source == null) {
            throw new IllegalArgumentException("源模型档位不存在：" + id);
        }
        if (contextLength == null || contextLength <= 0) {
            throw new IllegalArgumentException("新档位上下文长度必须大于 0");
        }
        String name = source.getModelName();
        if (findTierConflict(name, contextLength, null) != null) {
            throw new IllegalArgumentException("模型已存在：" + name + "（上下文 " + contextLength + "）");
        }
        AiModel copy = new AiModel();
        copy.setModelName(name);
        copy.setDisplayName(source.getDisplayName());
        copy.setPromptPricePerM(source.getPromptPricePerM());
        copy.setCompletionPricePerM(source.getCompletionPricePerM());
        copy.setCurrency(source.getCurrency());
        copy.setEnabled(source.isEnabled());
        copy.setContextLength(contextLength);
        copy.setMaxOutputTokens(source.getMaxOutputTokens());
        copy.setInputTypes(source.getInputTypes());
        copy.setReasoningLevel(source.getReasoningLevel());
        copy.setMinLevel(minLevel == null ? source.getMinLevel() : Math.max(0, minLevel));
        copy.setTierConcurrency(source.getTierConcurrency());
        copy.save();
        log.info("[model] 复制同名档位: source={}, newId={}, model={}, ctx={}, minLevel={}",
                id, copy.getId(), name, contextLength, copy.getMinLevel());
        return copy;
    }

    /**
     * 聚合后端模型候选（W199：只读探测，不写库）。
     * <p>
     * 逐后端探测 {@code /v1/models}（失败则退化为该后端已保存的 models_json），
     * 按小写模型名汇总去重，给出上下文长度与承载后端列表、以及当前注册档位数。
     */
    public List<Map<String, Object>> aggregateFromBackends() {
        Map<String, Map<String, Object>> merged = new LinkedHashMap<>();
        List<BackendPool> pools = BackendPool.all();
        for (BackendPool pool : pools) {
            if (pool == null || pool.getBackendId() == null || pool.getBackendId().isBlank()) {
                continue;
            }
            List<String> names = new ArrayList<>();
            Integer ctx = null;
            if (backendPoolService != null) {
                BackendPoolService.DiscoveryResult r = backendPoolService.fetchModelsForPreview(pool);
                if (r.ok() && r.names() != null) {
                    names = new ArrayList<>(r.names());
                    ctx = r.contextLength();
                }
            }
            if (names.isEmpty()) {
                names = new ArrayList<>(ModelNameList.parse(pool.getModelsJson()));
                if (ctx == null) {
                    ctx = pool.getContextLength();
                }
            }
            final Integer backendCtx = ctx;
            for (String raw : names) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                String name = raw.trim();
                String norm = name.toLowerCase(Locale.ROOT);
                Map<String, Object> entry = merged.computeIfAbsent(norm, k -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("modelName", name);
                    m.put("contextLength", backendCtx);
                    m.put("backends", new ArrayList<String>());
                    return m;
                });
                @SuppressWarnings("unchecked")
                List<String> sources = (List<String>) entry.get("backends");
                sources.add(pool.getBackendId());
                if (ctx != null && ctx > 0) {
                    Integer prev = (Integer) entry.get("contextLength");
                    if (prev == null || ctx > prev) {
                        entry.put("contextLength", ctx);
                    }
                }
            }
        }
        List<Map<String, Object>> result = new ArrayList<>(merged.values());
        for (Map<String, Object> entry : result) {
            String name = (String) entry.get("modelName");
            entry.put("registeredTiers", tiersByNameIgnoreCase(name).size());
        }
        return result;
    }

    /**
     * (model_name, context_length) 组合唯一校验（W175 同模型多上下文档位）。
     * <p>
     * SQLite 唯一索引对 NULL 视为互异，DB 层拦不住「同名且上下文均为 NULL」的多行，
     * 服务层兜底：同模型名 + 同上下文长度（含均为空）视为同一档位，已存在则拒绝。
     * 大小写不敏感。
     *
     * @return 冲突的既有记录；无冲突返回 {@code null}
     */
    private AiModel findTierConflict(String modelName, Integer contextLength, Long excludeId) {
        if (modelName == null) {
            return null;
        }
        String target = modelName.trim();
        Integer ctx = contextLength != null && contextLength > 0 ? contextLength : null;
        for (AiModel m : AiModel.all()) {
            if (m.getModelName() == null || !m.getModelName().trim().equalsIgnoreCase(target)) {
                continue;
            }
            if (excludeId != null && excludeId.equals(m.getId())) {
                continue;
            }
            Integer mCtx = m.getContextLength() != null && m.getContextLength() > 0 ? m.getContextLength() : null;
            if (java.util.Objects.equals(mCtx, ctx)) {
                return m;
            }
        }
        return null;
    }

    /** 数量（概览用） */
    public int count() {
        return AiModel.all().size();
    }

    /**
     * 新建模型。模型名唯一：已存在时抛 {@link IllegalArgumentException}，由调用方转 400。
     *
     * @param modelName  模型名（必填，去空白）
     * @param displayName 展示名（可空）
     * @param promptPricePerM    每百万输入 token 单价（可空=未定价）
     * @param completionPricePerM 每百万输出 token 单价（可空=未定价）
     * @param currency  币种（空回退 CNY）
     * @param enabled   是否参与调度
     * @return 已持久化实体
     */
    public AiModel create(String modelName, String displayName,
                          Double promptPricePerM, Double completionPricePerM,
                          String currency, Boolean enabled) {
        return create(modelName, displayName, promptPricePerM, completionPricePerM,
                currency, enabled, null, null, null, null);
    }

    /**
     * 新建模型（含卡片配置字段，服务商卡片式 2026-12-23）。
     *
     * @param contextLength    上下文长度（空=未探测）
     * @param maxOutputTokens  最大输出（空=未探测）
     * @param inputTypes       输入类型（text / text,image）
     * @param reasoningLevel   推理档位（空=关）
     * @return 已持久化实体
     */
    public AiModel create(String modelName, String displayName,
                          Double promptPricePerM, Double completionPricePerM,
                          String currency, Boolean enabled,
                          Integer contextLength, Integer maxOutputTokens,
                          String inputTypes, String reasoningLevel) {
        return create(modelName, displayName, promptPricePerM, completionPricePerM,
                currency, enabled, contextLength, maxOutputTokens, inputTypes, reasoningLevel, null);
    }

    /**
     * 新建模型（含档位字段 minLevel，W175 同模型多上下文档位 2026-12-29）。
     * <p>
     * 唯一口径从「model_name 单列唯一」改为「(model_name, context_length) 组合唯一」：
     * 同一底层模型允许登记多条不同上下文长度的档位记录；同组合已存在时抛
     * {@link IllegalArgumentException}，由调用方转 400。
     *
     * @param minLevel 该档位要求的最低 Key 等级（可空=0 不限制）
     * @return 已持久化实体
     */
    public AiModel create(String modelName, String displayName,
                          Double promptPricePerM, Double completionPricePerM,
                          String currency, Boolean enabled,
                          Integer contextLength, Integer maxOutputTokens,
                          String inputTypes, String reasoningLevel,
                          Integer minLevel) {
        return create(modelName, displayName, promptPricePerM, completionPricePerM,
                currency, enabled, contextLength, maxOutputTokens, inputTypes, reasoningLevel,
                minLevel, null);
    }

    /**
     * 新建模型（含档位并发配额 tierConcurrency，W176 上下文换并发 2026-12-29）。
     * <p>
     * 同一底层模型的每个上下文档位可单独绑定一个并发上限：上下文调小的档位
     * KV cache 占用小、可塞更多并发，配额就调高；反之调低。null/0 = 不限制
     * （回退到后端总容量，原有行为）。
     *
     * @param tierConcurrency 该档位的并发上限（null/0=不限制）
     * @return 已持久化实体
     */
    public AiModel create(String modelName, String displayName,
                          Double promptPricePerM, Double completionPricePerM,
                          String currency, Boolean enabled,
                          Integer contextLength, Integer maxOutputTokens,
                          String inputTypes, String reasoningLevel,
                          Integer minLevel, Integer tierConcurrency) {
        String name = modelName == null ? null : modelName.trim();
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("模型名必填");
        }
        Integer ctx = contextLength != null && contextLength > 0 ? contextLength : null;
        if (findTierConflict(name, ctx, null) != null) {
            throw new IllegalArgumentException("模型已存在：" + name
                    + (ctx != null ? "（上下文 " + ctx + "）" : ""));
        }
        AiModel m = new AiModel();
        m.setModelName(name);
        m.setDisplayName(displayName == null || displayName.isBlank() ? null : displayName.trim());
        m.setPromptPricePerM(promptPricePerM);
        m.setCompletionPricePerM(completionPricePerM);
        m.setCurrency(normalizeCurrency(currency));
        m.setEnabled(enabled != null && enabled);
        m.setContextLength(ctx);
        m.setMaxOutputTokens(maxOutputTokens != null && maxOutputTokens > 0 ? maxOutputTokens : null);
        m.setInputTypes(inputTypes == null || inputTypes.isBlank() ? null : inputTypes.trim());
        m.setReasoningLevel(reasoningLevel == null || reasoningLevel.isBlank() ? null : reasoningLevel.trim().toLowerCase());
        m.setMinLevel(minLevel != null && minLevel > 0 ? minLevel : 0);
        m.setTierConcurrency(tierConcurrency != null && tierConcurrency > 0 ? tierConcurrency : null);
        m.save();
        return m;
    }

    /**
     * 更新模型。仅更新传入的非 null 字段（价格字段传 null 表示「不改」；
     * 需要显式清空单价时，调用方应先 {@link #clearPrices} 或单独走清空语义）。
     *
     * @return 更新后的实体；id 不存在返回 null
     */
    public AiModel update(Long id, String displayName,
                          Double promptPricePerM, Double completionPricePerM,
                          String currency, Integer contextLength, Boolean enabled) {
        AiModel m = AiModel.findById(id);
        if (m == null) {
            return null;
        }
        if (displayName != null) {
            m.setDisplayName(displayName.isBlank() ? null : displayName.trim());
        }
        if (promptPricePerM != null) {
            m.setPromptPricePerM(promptPricePerM);
        }
        if (completionPricePerM != null) {
            m.setCompletionPricePerM(completionPricePerM);
        }
        if (currency != null) {
            m.setCurrency(normalizeCurrency(currency));
        }
        if (contextLength != null) {
            m.setContextLength(contextLength > 0 ? contextLength : null);
        }
        if (enabled != null) {
            m.setEnabled(enabled);
        }
        m.save();
        return m;
    }

    /**
     * 更新模型（含卡片配置字段，服务商卡片式 2026-12-23）。
     * <p>
     * 语义：{@code null} = 不改。maxOutputTokens / inputTypes / reasoningLevel
     * 传空串 = 清空；contextLength 传 null = 不改（与旧语义一致）。
     * <p>
     * W175 同模型多上下文档位：改了 contextLength 时校验新组合
     * (model_name, context_length) 是否与其他档位记录冲突。
     *
     * @return 更新后的实体；id 不存在返回 null
     */
    public AiModel update(Long id, String displayName,
                          Double promptPricePerM, Double completionPricePerM,
                          String currency, Integer contextLength, Boolean enabled,
                          Integer maxOutputTokens, String inputTypes, String reasoningLevel) {
        return update(id, displayName, promptPricePerM, completionPricePerM,
                currency, contextLength, enabled, maxOutputTokens, inputTypes, reasoningLevel, null);
    }

    /**
     * 更新模型（含档位字段 minLevel，W175 2026-12-29）。
     *
     * @param minLevel 该档位要求的最低 Key 等级（null=不改）
     * @return 更新后的实体；id 不存在返回 null
     */
    public AiModel update(Long id, String displayName,
                          Double promptPricePerM, Double completionPricePerM,
                          String currency, Integer contextLength, Boolean enabled,
                          Integer maxOutputTokens, String inputTypes, String reasoningLevel,
                          Integer minLevel) {
        return update(id, displayName, promptPricePerM, completionPricePerM,
                currency, contextLength, enabled, maxOutputTokens, inputTypes, reasoningLevel,
                minLevel, null);
    }

    /**
     * 更新模型（含档位并发配额 tierConcurrency，W176 上下文换并发 2026-12-29）。
     *
     * @param tierConcurrency 该档位的并发上限（null=不改；0=不限制）
     * @return 更新后的实体；id 不存在返回 null
     */
    public AiModel update(Long id, String displayName,
                          Double promptPricePerM, Double completionPricePerM,
                          String currency, Integer contextLength, Boolean enabled,
                          Integer maxOutputTokens, String inputTypes, String reasoningLevel,
                          Integer minLevel, Integer tierConcurrency) {
        AiModel m = AiModel.findById(id);
        if (m == null) {
            return null;
        }
        if (displayName != null) {
            m.setDisplayName(displayName.isBlank() ? null : displayName.trim());
        }
        if (promptPricePerM != null) {
            m.setPromptPricePerM(promptPricePerM);
        }
        if (completionPricePerM != null) {
            m.setCompletionPricePerM(completionPricePerM);
        }
        if (currency != null) {
            m.setCurrency(normalizeCurrency(currency));
        }
        if (contextLength != null) {
            // 改了上下文长度：校验新组合 (model_name, context_length) 是否与其他档位冲突
            Integer newCtx = contextLength > 0 ? contextLength : null;
            AiModel conflict = findTierConflict(m.getModelName(), newCtx, id);
            if (conflict != null) {
                throw new IllegalArgumentException("模型已存在：" + m.getModelName()
                        + "（上下文 " + (newCtx != null ? newCtx : "未设置") + "）");
            }
            m.setContextLength(newCtx);
        }
        if (maxOutputTokens != null) {
            m.setMaxOutputTokens(maxOutputTokens > 0 ? maxOutputTokens : null);
        }
        if (inputTypes != null) {
            m.setInputTypes(inputTypes.isBlank() ? null : inputTypes.trim());
        }
        if (reasoningLevel != null) {
            m.setReasoningLevel(reasoningLevel.isBlank() ? null : reasoningLevel.trim().toLowerCase());
        }
        if (minLevel != null) {
            m.setMinLevel(minLevel > 0 ? minLevel : 0);
        }
        if (tierConcurrency != null) {
            m.setTierConcurrency(tierConcurrency > 0 ? tierConcurrency : null);
        }
        if (enabled != null) {
            m.setEnabled(enabled);
        }
        m.save();
        return m;
    }

    /**
     * 清空单价（回到「未定价」）。用于「把定价删掉」这个显式动作，
     * 与 {@link #update} 的「null=不改」语义区分开。
     *
     * @return 更新后的实体；id 不存在返回 null
     */
    public AiModel clearPrices(Long id) {
        AiModel m = AiModel.findById(id);
        if (m == null) {
            return null;
        }
        m.setPromptPricePerM(null);
        m.setCompletionPricePerM(null);
        m.save();
        return m;
    }

    /** 启用 / 禁用模型 */
    public AiModel setEnabled(Long id, boolean enabled) {
        AiModel m = AiModel.findById(id);
        if (m == null) {
            return null;
        }
        m.setEnabled(enabled);
        m.save();
        return m;
    }

    /**
     * 删除模型。
     * <p>
     * <b>必须物理删除</b>：jaravel BaseModel 默认软删除，模型注册表没有审计价值，
     * 用 {@code forceDelete()} 真正移除行（与 {@link RequestLogService#purgeExpired} 同口径）。
     *
     * @return 是否删除成功（id 不存在返回 false）
     */
    public boolean delete(Long id) {
        AiModel m = AiModel.findById(id);
        if (m == null) {
            return false;
        }
        try {
            int deleted = AiModel.self().newQuery()
                    .where("id", id)
                    .forceDelete();
            return deleted > 0;
        } catch (Exception e) {
            log.warn("[model] 删除失败 id={}: {}", id, e.getMessage());
            return false;
        }
    }

    /**
     * 一键自动创建：汇总所有 GPU 后端已登记 / 探测到的模型，批量注册进 ai_models。
     * <p>
     * 汇总口径（与按模型路由的 {@code BackendPool.supportsModel} 一致）：
     * <ol>
     *   <li>每个后端的 {@code models_json} 清单（「获取模型列表」/健康检查探测回填的结果）；</li>
     *   <li>清单为空的后端回退 {@code default_model}（主模型）。</li>
     * </ol>
     * 新建记录默认<b>未定价</b>（两个单价 null，费用按 0 记）、<b>启用</b>，
     * 用户随后只需逐条改定价，不必一个个手填。上下文长度取贡献后端已回填的值
     * （{@code context_length}），没有则留空。
     * <p>
     * <b>幂等</b>：model_name 已存在（大小写不敏感）一律跳过、不覆盖——用户手工
     * 改过的定价 / 展示名不会被本操作冲掉。重复执行结果一致。
     *
     * @return 汇总结果（created / skipped 数量与名单）
     */
    public AutoCreateResult autoCreateDiscovered() {
        List<String> created = new java.util.ArrayList<>();
        List<String> skipped = new java.util.ArrayList<>();
        // 已有模型（小写 → 实体），做大小写不敏感的存在性判断
        java.util.Map<String, AiModel> existing = new java.util.HashMap<>();
        for (AiModel m : AiModel.all()) {
            if (m.getModelName() != null) {
                existing.put(m.getModelName().trim().toLowerCase(), m);
            }
        }
        for (com.weacsoft.aiApiCenter.app.model.BackendPool pool
                : com.weacsoft.aiApiCenter.app.model.BackendPool.all()) {
            List<String> names = ModelNameList.parse(pool.getModelsJson());
            if (names.isEmpty() && pool.getDefaultModel() != null && !pool.getDefaultModel().isBlank()) {
                names = List.of(pool.getDefaultModel().trim());
            }
            for (String name : names) {
                if (name == null || name.isBlank()) {
                    continue;
                }
                String trimmed = name.trim();
                if (existing.containsKey(trimmed.toLowerCase())) {
                    if (!skipped.contains(trimmed)) {
                        skipped.add(trimmed);
                    }
                    continue;
                }
                AiModel m = new AiModel();
                m.setModelName(trimmed);
                m.setPromptPricePerM(null);
                m.setCompletionPricePerM(null);
                m.setCurrency(AiModel.CURRENCY_CNY);
                m.setEnabled(true);
                if (pool.getContextLength() != null && pool.getContextLength() > 0) {
                    m.setContextLength(pool.getContextLength());
                }
                m.save();
                existing.put(trimmed.toLowerCase(), m);
                created.add(trimmed);
                log.info("[model] 自动创建: name={}, fromBackend={}", trimmed, pool.getBackendId());
            }
        }
        log.info("[model] 一键自动创建完成: created={}, skipped={}", created.size(), skipped.size());
        return new AutoCreateResult(created, skipped);
    }

    /**
     * 更新服务商卡片「模型展开配置」的展示 / 能力字段（定价字段不在这里，仍走
     * {@link #update}：卡片页不碰价格，价格统一在模型管理页改）。
     * <p>
     * 仅更新传入的非 null 字段；{@code modelName} 只读（唯一键）。
     *
     * @return 更新后的实体；id 不存在返回 null
     */
    public AiModel updateCardConfig(Long id, String displayName, Integer contextLength,
                                    Integer maxOutputTokens, String inputTypes, String reasoningLevel) {
        return updateCardConfig(id, displayName, contextLength, maxOutputTokens, inputTypes, reasoningLevel, null);
    }

    /**
     * 更新服务商卡片「模型展开配置」（含模型名同步，2026-12-23）。
     * <p>
     * {@code modelName} 传非空值时同步改名（唯一键校验：与其他模型重名则抛
     * {@link IllegalArgumentException}，控制器转 400）。
     *
     * @return 更新后的实体；id 不存在返回 null
     */
    public AiModel updateCardConfig(Long id, String displayName, Integer contextLength,
                                    Integer maxOutputTokens, String inputTypes, String reasoningLevel,
                                    String modelName) {
        return updateCardConfig(id, displayName, contextLength, maxOutputTokens, inputTypes, reasoningLevel,
                modelName, null);
    }

    /**
     * 更新服务商卡片「模型展开配置」（含档位字段 minLevel，W175 2026-12-29）。
     * <p>
     * 组合唯一校验同 {@link #update}：改了上下文长度时校验新组合
     * (model_name, context_length) 是否与其他档位冲突；改名时按新名 + 当前/新上下文
     * 组合查冲突。
     *
     * @param minLevel 该档位要求的最低 Key 等级（null=不改）
     * @return 更新后的实体；id 不存在返回 null
     */
    public AiModel updateCardConfig(Long id, String displayName, Integer contextLength,
                                    Integer maxOutputTokens, String inputTypes, String reasoningLevel,
                                    String modelName, Integer minLevel) {
        return updateCardConfig(id, displayName, contextLength, maxOutputTokens, inputTypes, reasoningLevel,
                modelName, minLevel, null);
    }

    /**
     * 更新服务商卡片「模型展开配置」（含档位并发配额 tierConcurrency，W176 2026-12-29）。
     * <p>
     * 组合唯一校验同 {@link #update}；{@code tierConcurrency} null=不改、0=不限制。
     *
     * @param tierConcurrency 该档位的并发上限（null=不改）
     * @return 更新后的实体；id 不存在返回 null
     */
    public AiModel updateCardConfig(Long id, String displayName, Integer contextLength,
                                    Integer maxOutputTokens, String inputTypes, String reasoningLevel,
                                    String modelName, Integer minLevel, Integer tierConcurrency) {
        AiModel m = AiModel.findById(id);
        if (m == null) {
            return null;
        }
        String effectiveName = m.getModelName();
        Integer effectiveCtx = m.getContextLength();
        if (modelName != null) {
            String name = modelName.trim();
            if (name.isEmpty()) {
                throw new IllegalArgumentException("模型名必填");
            }
            effectiveName = name;
            m.setModelName(name);
        }
        if (displayName != null) {
            m.setDisplayName(displayName.isBlank() ? null : displayName.trim());
        }
        if (contextLength != null) {
            effectiveCtx = contextLength > 0 ? contextLength : null;
            m.setContextLength(effectiveCtx);
        }
        // 组合唯一校验：(effectiveName, effectiveCtx) 不得与其他档位记录冲突
        AiModel conflict = findTierConflict(effectiveName, effectiveCtx, id);
        if (conflict != null) {
            throw new IllegalArgumentException("模型已存在：" + effectiveName
                    + (effectiveCtx != null ? "（上下文 " + effectiveCtx + "）" : ""));
        }
        if (maxOutputTokens != null) {
            m.setMaxOutputTokens(maxOutputTokens > 0 ? maxOutputTokens : null);
        }
        if (inputTypes != null) {
            m.setInputTypes(inputTypes.isBlank() ? null : inputTypes.trim());
        }
        if (reasoningLevel != null) {
            m.setReasoningLevel(reasoningLevel.isBlank() ? null : reasoningLevel.trim().toLowerCase());
        }
        if (minLevel != null) {
            m.setMinLevel(minLevel > 0 ? minLevel : 0);
        }
        if (tierConcurrency != null) {
            m.setTierConcurrency(tierConcurrency > 0 ? tierConcurrency : null);
        }
        m.save();
        return m;
    }

    /**
     * 一键自动创建结果。
     *
     * @param created 本次新建的模型名（按汇总顺序）
     * @param skipped 已存在而跳过的模型名（去重）
     */
    public record AutoCreateResult(List<String> created, List<String> skipped) {
        public int createdCount() {
            return created.size();
        }

        public int skippedCount() {
            return skipped.size();
        }
    }

    /** 币种归一：空回退 CNY，仅接受 CNY / USD（大写） */
    private static String normalizeCurrency(String currency) {
        if (currency == null || currency.isBlank()) {
            return AiModel.CURRENCY_CNY;
        }
        String c = currency.trim().toUpperCase();
        if (AiModel.CURRENCY_USD.equals(c)) {
            return AiModel.CURRENCY_USD;
        }
        return AiModel.CURRENCY_CNY;
    }
}
