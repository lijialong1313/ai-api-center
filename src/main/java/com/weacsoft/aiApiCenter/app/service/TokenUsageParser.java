package com.weacsoft.aiApiCenter.app.service;

import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 上游响应 {@code usage} 字段的 token 用量解析（功能一：逐请求 token 记账）。
 * <p>
 * OpenAI 兼容协议在响应 JSON 的顶层 {@code usage} 对象里返回
 * {@code prompt_tokens} / {@code completion_tokens}。流式请求（SSE）在转发前
 * 注入 {@code stream_options.include_usage=true}，上游会在最后一块
 * {@code data: {...}} 帧里附带 usage，其后跟 {@code data: [DONE]}。
 * <p>
 * 解析策略（全部基于正则，不引入 JSON 依赖，避免解析整份响应）：
 * <ul>
 *   <li><b>非流式</b>：在响应体里定位顶层 {@code "usage"} 对象，取其中两个计数字段；</li>
 *   <li><b>流式</b>：扫描全部 {@code data:} 帧，取最后一个含 {@code usage} 的帧。
 *       逐帧扫描而非只看最后一帧，是因为 usage 可能出现在任意帧位置，
 *       且最后一帧（含 usage）之后必然紧跟 {@code [DONE]}。</li>
 * </ul>
 * 解析失败（上游未返回 usage、格式异常）一律返回 {@link TokenUsage#ZERO}，
 * 记账语义为「0 token」，不影响请求放行——与 {@link RequestLogService} 的
 * 「写失败静默」原则一致：记账是统计增强，绝不阻断主流程。
 */
public final class TokenUsageParser {

    /** 顶层 usage 对象：匹配 "usage":{...} 并捕获对象体（非贪婪到第一个 }） */
    private static final Pattern USAGE_OBJECT =
            Pattern.compile("\"usage\"\\s*:\\s*\\{([^}]*)\\}");

    /** prompt_tokens 计数（容忍空白与引号缺失的异常格式） */
    private static final Pattern PROMPT_TOKENS =
            Pattern.compile("\"prompt_tokens\"\\s*:\\s*(\\d+)");

    /** completion_tokens 计数 */
    private static final Pattern COMPLETION_TOKENS =
            Pattern.compile("\"completion_tokens\"\\s*:\\s*(\\d+)");

    /** SSE 数据帧（一行一帧，帧内为 JSON） */
    private static final Pattern SSE_DATA_LINE =
            Pattern.compile("^data:\\s*(.*)$", Pattern.MULTILINE);

    private TokenUsageParser() {
    }

    /**
     * 解析结果。{@code ZERO} 为解析失败/上游未返回 usage 时的兜底。
     *
     * @param promptTokens     输入 token 数（&ge;0）
     * @param completionTokens 输出 token 数（&ge;0）
     */
    public record TokenUsage(int promptTokens, int completionTokens) {

        /** 解析失败兜底：0 token（记账不阻断主流程） */
        public static final TokenUsage ZERO = new TokenUsage(0, 0);

        /** 总 token 数（prompt + completion），供配额与限速累计 */
        public int total() {
            return promptTokens + completionTokens;
        }
    }

    /**
     * 解析非流式响应体的 token 用量。
     * <p>
     * 在响应体（JSON 文本）里定位顶层 {@code "usage":{...}} 对象，
     * 再从中提取两个计数字段。对象体用非贪婪 {@code [^}]*} 捕获——
     * usage 对象内只有数字字段，不含嵌套花括号，该假设安全。
     *
     * @param body 响应体文本（UTF-8 解码后）
     * @return 解析结果；未找到 usage 或字段缺失返回 {@link TokenUsage#ZERO}
     */
    public static TokenUsage parseNonStreaming(String body) {
        if (body == null || body.isEmpty()) {
            return TokenUsage.ZERO;
        }
        Matcher usage = USAGE_OBJECT.matcher(body);
        // 取最后一个 usage 对象：响应体理论上只有一个，但防御性取最后一个
        String usageBody = null;
        while (usage.find()) {
            usageBody = usage.group(1);
        }
        if (usageBody == null) {
            return TokenUsage.ZERO;
        }
        return extract(usageBody);
    }

    /**
     * 解析流式（SSE）响应体的 token 用量。
     * <p>
     * 逐行扫描 {@code data:} 帧，取最后一个含 {@code usage} 的帧解析。
     * 流式响应可能很大（数千帧），但正则逐行扫描的开销可控；
     * 不做提前返回，因为 usage 帧的位置不可预知。
     *
     * @param sseBody 完整 SSE 响应体文本（UTF-8 解码后）
     * @return 解析结果；未找到 usage 返回 {@link TokenUsage#ZERO}
     */
    public static TokenUsage parseStreaming(String sseBody) {
        if (sseBody == null || sseBody.isEmpty()) {
            return TokenUsage.ZERO;
        }
        TokenUsage last = TokenUsage.ZERO;
        Matcher dataLine = SSE_DATA_LINE.matcher(sseBody);
        while (dataLine.find()) {
            String frame = dataLine.group(1);
            if (frame.contains("\"usage\"")) {
                Matcher usage = USAGE_OBJECT.matcher(frame);
                String usageBody = null;
                while (usage.find()) {
                    usageBody = usage.group(1);
                }
                if (usageBody != null) {
                    TokenUsage parsed = extract(usageBody);
                    // usage 帧之后不应再有更晚的 usage；但逐帧覆盖保证取到最后一个。
                    // 「last 是否仍为兜底值」必须按值比较（TokenUsage 是 record，== 只在
                    // 同一引用时成立；parsed 可能是新对象，引用比较会漏更新）。
                    if (parsed.total() > 0 || (last.promptTokens() == 0 && last.completionTokens() == 0)) {
                        last = parsed;
                    }
                }
            }
        }
        return last;
    }

    /**
     * 解析流式响应中的单个 SSE 帧文本，提取 token 用量。
     * <p>
     * 供转发循环使用：每写出一块即尝试解析，命中 usage 帧时更新累计值。
     * 与 {@link #parseStreaming} 同一提取逻辑，但作用域是单帧。
     *
     * @param frame 单个 SSE 帧（{@code data:} 之后的 JSON 文本，或整块原始文本）
     * @return 解析结果；本帧无 usage 返回 {@link TokenUsage#ZERO}
     */
    public static TokenUsage parseFrame(String frame) {
        if (frame == null || frame.isEmpty() || !frame.contains("\"usage\"")) {
            return TokenUsage.ZERO;
        }
        Matcher usage = USAGE_OBJECT.matcher(frame);
        String usageBody = null;
        while (usage.find()) {
            usageBody = usage.group(1);
        }
        if (usageBody == null) {
            return TokenUsage.ZERO;
        }
        return extract(usageBody);
    }

    /** 从 usage 对象体提取两个计数字段 */
    private static TokenUsage extract(String usageBody) {
        int prompt = 0;
        int completion = 0;
        Matcher p = PROMPT_TOKENS.matcher(usageBody);
        if (p.find()) {
            prompt = safeParseInt(p.group(1));
        }
        Matcher c = COMPLETION_TOKENS.matcher(usageBody);
        if (c.find()) {
            completion = safeParseInt(c.group(1));
        }
        return new TokenUsage(prompt, completion);
    }

    /** 安全解析：溢出或异常返回 0 */
    private static int safeParseInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 字节数组按 UTF-8 解码（转发循环的透传字节复用） */
    public static String decode(byte[] bytes) {
        return bytes == null || bytes.length == 0 ? "" : new String(bytes, StandardCharsets.UTF_8);
    }
}