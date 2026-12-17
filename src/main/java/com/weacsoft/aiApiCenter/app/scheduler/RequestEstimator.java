package com.weacsoft.aiApiCenter.app.scheduler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 请求规模估算：把 OpenAI 兼容请求体折算为「估算 token 数」，供排队时长估算使用。
 * <p>
 * 采用字符启发式而非真实分词器：中文（CJK）字符约 1 字符 = 1 token，
 * 其余字符约 4 字符 = 1 token（英文与代码的常见比例）。精度不需要很高——
 * {@link BackendLatencyModel} 会用实测时长自校正，估算偏差会被校正因子吸收。
 * <p>
 * 同时读取 {@code max_tokens}（请求若显式给出，作为生成长度的上界提示）。
 * 无法解析 JSON 时（如 GET /v1/models）按空请求处理，估算为 0。
 */
public final class RequestEstimator {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private RequestEstimator() {
    }

    /**
     * 估算请求体的 token 规模。
     *
     * @param body 请求体原始字节（可为 null）
     * @return 估算 token 数（输入 + max_tokens 上界提示）；空 body 返回 0，
     *         调用方（AdmissionScheduler）对 0 走「无估算」回退路径
     */
    public static int estimateTokens(byte[] body) {
        if (body == null || body.length == 0) {
            return 0;
        }
        int cjk = 0;
        int other = 0;
        for (byte b : body) {
            // 按 UTF-8 多字节字符折算：非 ASCII 字节多数属于多字节字符（CJK 每字符 3 字节），
            // 按 3 字节/字符近似。ASCII 字符按 4 字符/ token 近似。
            if (b >= 0 && b < 128) {
                other++;
            } else {
                cjk++;
            }
        }
        int inputTokens = cjk / 3 + other / 4;

        int maxTokens = 0;
        try {
            JsonNode root = MAPPER.readTree(body);
            JsonNode mt = root.get("max_tokens");
            if (mt == null) {
                mt = root.get("max_completion_tokens");
            }
            if (mt != null && mt.isNumber()) {
                maxTokens = Math.max(0, mt.asInt());
            }
        } catch (Exception ignored) {
            // 非 JSON 或解析失败：不影响输入侧估算
        }
        return Math.max(1, inputTokens + maxTokens);
    }
}