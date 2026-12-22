package com.weacsoft.aiApiCenter.app.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 后端模型清单（{@code backend_pools.models_json}）的解析 / 序列化工具。
 * <p>
 * 清单以 JSON 字符串数组存储（如 {@code ["qwen3-8b","qwen3-32b"]}）。解析失败、
 * 空串或 {@code null} 一律返回空列表（调用方据此退化为「不限模型」），绝不抛异常——
 * 路由判断是热路径，脏数据只应让该后端退回兼容行为，而不是中断调度。
 * <p>
 * 序列化时去空白、去重、保持插入顺序；空集合序列化为 {@code null}（而非 {@code "[]"}），
 * 让「未登记」与「登记了空清单」在存储上可区分。
 */
public final class ModelNameList {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ModelNameList() {
    }

    /** 解析 JSON 数组字符串为模型名列表；任何异常 / 空值都返回空列表 */
    public static List<String> parse(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> raw = MAPPER.readValue(json, new TypeReference<List<String>>() {
            });
            if (raw == null) {
                return List.of();
            }
            List<String> cleaned = new ArrayList<>(raw.size());
            for (String item : raw) {
                if (item != null && !item.isBlank()) {
                    cleaned.add(item.trim());
                }
            }
            return cleaned;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 把模型名列表序列化为存储字符串；去空白去重，空集合返回 {@code null} */
    public static String toJson(List<String> models) {
        if (models == null || models.isEmpty()) {
            return null;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String m : models) {
            if (m != null && !m.isBlank()) {
                seen.add(m.trim());
            }
        }
        if (seen.isEmpty()) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(new ArrayList<>(seen));
        } catch (Exception e) {
            return null;
        }
    }

    /** 把逗号 / 空白 / 换行分隔的模型名串解析为列表（管理界面手工输入用） */
    public static List<String> parseDelimited(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String[] parts = text.split("[,，\\s]+");
        List<String> cleaned = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String p : parts) {
            String t = p.trim();
            if (!t.isEmpty() && seen.add(t)) {
                cleaned.add(t);
            }
        }
        return cleaned;
    }
}