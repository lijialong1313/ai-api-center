package com.weacsoft.aiApiCenter.app.service;

import com.weacsoft.aiApiCenter.app.model.AiModel;
import com.weacsoft.jaravel.vendor.database.TimestampFill;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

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
        String name = modelName == null ? null : modelName.trim();
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("模型名必填");
        }
        if (AiModel.findByModelName(name) != null) {
            throw new IllegalArgumentException("模型已存在：" + name);
        }
        AiModel m = new AiModel();
        m.setModelName(name);
        m.setDisplayName(displayName == null || displayName.isBlank() ? null : displayName.trim());
        m.setPromptPricePerM(promptPricePerM);
        m.setCompletionPricePerM(completionPricePerM);
        m.setCurrency(normalizeCurrency(currency));
        m.setEnabled(enabled != null && enabled);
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