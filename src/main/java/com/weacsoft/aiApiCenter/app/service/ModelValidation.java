package com.weacsoft.aiApiCenter.app.service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 模型清单（「编辑模型」表）的逐条结构化校验（W180b，2026-12-29）。
 * <p>
 * 照参考站 {@code providers.js cleanModel/cleanField} 口径：id 必填、contextWindow
 * 与 maxTokens 整数 &gt; 0、input 只留 text/image、id 不可重复、最多 500 条。
 * 与旧「逗号分隔模型名清单」彻底分家：这里校验的是每条结构化模型记录，
 * 字段映射到 ai_models 表（id→modelName、contextWindow→contextLength、
 * maxTokens→maxOutputTokens、input→inputTypes）。
 */
public final class ModelValidation {

    /** 模型清单条数上限（照参考站 500 条） */
    public static final int MAX_MODELS = 500;

    /** input 合法取值：只留 text / image（照参考站 cleanField 口径） */
    private static final List<String> ALLOWED_INPUTS = List.of("text", "image");

    private ModelValidation() {
    }

    /**
     * 逐条校验结构化模型清单。
     *
     * @param models 每条含 id/name/contextWindow/maxTokens/input 的映射；null 或空清单合法（=不改/清空）
     * @return 校验错误消息列表；空列表 = 通过
     */
    public static List<String> validate(List<Map<String, Object>> models) {
        List<String> errors = new ArrayList<>();
        if (models == null) {
            return errors;
        }
        if (models.isEmpty()) {
            return errors;
        }
        if (models.size() > MAX_MODELS) {
            errors.add("模型清单最多 " + MAX_MODELS + " 条");
            return errors;
        }
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < models.size(); i++) {
            Map<String, Object> m = models.get(i);
            int no = i + 1;
            if (m == null) {
                errors.add("第 " + no + " 条模型为空");
                continue;
            }
            // id 必填
            String id = str(m.get("id"));
            if (id.isEmpty()) {
                errors.add("第 " + no + " 条模型 id 必填");
                continue;
            }
            // id 不可重复（大小写不敏感，与 findByModelNameIgnoreCase 口径一致）
            if (!seen.add(id.toLowerCase())) {
                errors.add("模型 id 重复：" + id);
                continue;
            }
            // contextWindow 整数 > 0
            String ctxErr = positiveInt(m.get("contextWindow"), "contextWindow");
            if (ctxErr != null) {
                errors.add("第 " + no + " 条模型 " + ctxErr);
            }
            // maxTokens 整数 > 0
            String maxErr = positiveInt(m.get("maxTokens"), "maxTokens");
            if (maxErr != null) {
                errors.add("第 " + no + " 条模型 " + maxErr);
            }
            // input 只留 text/image（非法值静默丢弃，照参考站 cleanField；
            // 全非法或空则保留空串，服务端按 null 处理）
            String inputErr = inputs(m.get("input"));
            if (inputErr != null) {
                errors.add("第 " + no + " 条模型 " + inputErr);
            }
        }
        return errors;
    }

    /** 把校验通过的清单整理成可直接入库的结构（id 去空白、input 归一为逗号串） */
    public static List<Map<String, Object>> normalize(List<Map<String, Object>> models) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (models == null) {
            return out;
        }
        for (Map<String, Object> m : models) {
            if (m == null) {
                continue;
            }
            String id = str(m.get("id"));
            if (id.isEmpty()) {
                continue;
            }
            Map<String, Object> norm = new java.util.LinkedHashMap<>();
            norm.put("id", id);
            norm.put("contextWindow", intOrNull(m.get("contextWindow")));
            norm.put("maxTokens", intOrNull(m.get("maxTokens")));
            norm.put("input", joinedInputs(m.get("input")));
            out.add(norm);
        }
        return out;
    }

    private static String positiveInt(Object v, String field) {
        if (v == null) {
            return null;
        }
        Integer n = intOrNull(v);
        if (n == null) {
            return field + " 必须是整数";
        }
        if (n <= 0) {
            return field + " 必须大于 0";
        }
        return null;
    }

    private static String inputs(Object v) {
        if (v == null) {
            return null;
        }
        if (!(v instanceof List)) {
            return "input 必须是数组";
        }
        List<?> raw = (List<?>) v;
        for (Object o : raw) {
            String s = str(o);
            if (!ALLOWED_INPUTS.contains(s.toLowerCase())) {
                return "input 只允许 text / image";
            }
        }
        return null;
    }

    private static String joinedInputs(Object v) {
        if (v == null) {
            return "";
        }
        List<String> kept = new ArrayList<>();
        if (v instanceof List) {
            for (Object o : (List<?>) v) {
                String s = str(o);
                if (ALLOWED_INPUTS.contains(s.toLowerCase())) {
                    kept.add(s.toLowerCase());
                }
            }
        }
        return String.join(",", kept);
    }

    private static Integer intOrNull(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            String s = String.valueOf(v).trim();
            if (s.isEmpty()) {
                return null;
            }
            return Integer.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }
}