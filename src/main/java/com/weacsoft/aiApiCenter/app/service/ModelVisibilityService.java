package com.weacsoft.aiApiCenter.app.service;

import com.weacsoft.aiApiCenter.app.model.AiModel;
import com.weacsoft.aiApiCenter.app.model.ApiKey;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 用户可见模型视图（W199 同名模型聚合与权限，2026-12-30）。
 * <p>
 * 网关 {@code GET /v1/models} 与用户门户共用本服务，保证「用户端只能看到可用模型与
 * 上下文」这一口径统一：
 * <ul>
 *   <li>只取 {@code ai_models.enabled=1 && min_level <= key.level}；</li>
 *   <li>Key 设置了 {@code max_context_length > 0} 时，仅保留 {@code context_length <= 上限}；</li>
 *   <li>按模型名（忽略大小写）聚合，每个模型只返回一条，{@code context_length} 取该 Key
 *       可见档位中的最大值；</li>
 *   <li>输出字段仅 OpenAI 标准字段 + {@code context_length}，<b>严禁</b>泄露后端地址、
 *       后端名、并发数、档位明细、min_level、定价等管理端信息。</li>
 * </ul>
 */
@Service
public class ModelVisibilityService {

    /** 返回该 Key 可见的聚合模型清单（按模型名升序） */
    public List<Map<String, Object>> visibleModelsFor(ApiKey key) {
        int level = key == null ? 0 : key.getLevel();
        Integer maxContext = key == null ? null : key.getMaxContextLength();
        boolean hasCap = maxContext != null && maxContext > 0;
        long created = System.currentTimeMillis() / 1000L;

        Map<String, Integer> bestByModel = new LinkedHashMap<>();
        for (AiModel m : AiModel.all()) {
            if (m == null || !m.isEnabled() || m.getModelName() == null || m.getModelName().isBlank()) {
                continue;
            }
            int minLevel = m.getMinLevel() == null ? 0 : m.getMinLevel();
            if (minLevel > level) {
                continue;
            }
            Integer ctx = m.getContextLength();
            if (ctx == null || ctx <= 0) {
                continue;
            }
            if (hasCap && ctx > maxContext) {
                continue;
            }
            String name = m.getModelName().trim();
            String norm = name.toLowerCase(Locale.ROOT);
            Integer prev = bestByModel.get(norm);
            if (prev == null || ctx > prev) {
                bestByModel.put(norm, ctx);
            }
        }

        List<String> names = new ArrayList<>(bestByModel.keySet());
        names.sort(String::compareTo);
        List<Map<String, Object>> result = new ArrayList<>(names.size());
        for (String norm : names) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", norm);
            item.put("object", "model");
            item.put("created", created);
            item.put("owned_by", "ai-api-center");
            item.put("context_length", bestByModel.get(norm));
            result.add(item);
        }
        return result;
    }
}
