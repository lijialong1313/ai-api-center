package com.weacsoft.aiApiCenter.app.http.controller;

import com.weacsoft.aiApiCenter.app.model.ApiKey;
import com.weacsoft.aiApiCenter.app.model.BackendPool;
import com.weacsoft.aiApiCenter.app.scheduler.AdmissionScheduler;
import com.weacsoft.aiApiCenter.app.scheduler.RequestEstimator;
import com.weacsoft.aiApiCenter.app.service.ApiKeyService;
import com.weacsoft.aiApiCenter.app.service.RequestLogService;
import com.weacsoft.jaravel.vendor.http.controller.request.Request;
import com.weacsoft.jaravel.vendor.http.controller.response.Response;
import com.weacsoft.jaravel.vendor.http.controller.response.ResponseBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

/**
 * OpenAI 兼容网关 {@code /v1/**}：DSH 的唯一入口。
 * <p>
 * 走 jaravel 的路由与 {@link Response} 契约。流式与普通响应共用同一个 {@code Response} 类型：
 * <ul>
 *   <li>成功且上游返回 SSE/流：{@code ResponseBuilder.stream(...)}，边产边写；</li>
 *   <li>鉴权失败、排队中、上游错误：{@code ResponseBuilder.error(...)}，普通 JSON。</li>
 * </ul>
 * <p>
 * 准入流程（文档 §4.2）：
 * <ol>
 *   <li>鉴权：{@code Authorization: Bearer <key>}，按 SHA-256 查表；</li>
 *   <li>会话：读 {@code x-session-id}。携带时走会话串行准入（同会话并发 503 + Retry-After）；
 *       不携带时按普通 OpenAI 网关处理——立即放行，或槽位已满时 429 快速失败（§4.3）；</li>
 *   <li>准入：{@link AdmissionScheduler#decide} / {@link AdmissionScheduler#decideAnonymous}；</li>
 *   <li>转发：请求体原样送给后端，响应逐块透传；</li>
 *   <li>释放：流式写出结束后释放槽位（§9.2 第 6 条）。</li>
 * </ol>
 */
@Controller
public class OpenAiGatewayController {

    private static final Logger log = LoggerFactory.getLogger(OpenAiGatewayController.class);

    /** 转发超时：要大于「单次 Retry-After 上限 + 单次生成耗时」（客户端文档 §3.2） */
    private static final Duration FORWARD_TIMEOUT = Duration.ofMinutes(30);

    /**
     * 流空闲看门狗阈值：响应头已收到但 body 流连续 N 秒无任何字节时判定上游卡死。
     * <p>
     * {@code HttpRequest.timeout} 只覆盖到响应头，不中断 body {@code InputStream}
     * 上的阻塞读取（F2）。若上游在生成中途挂起（vLLM OOM、网络半开连接），
     * 透传线程会永久阻塞在 {@code in.read}，占死会话槽位，同会话后续请求持续 503。
     * 该看门狗在空闲超阈值时关闭底层流，令 {@code read} 抛 IOException，
     * 走既有的 finally 释放路径回收槽位。
     * <p>
     * 300 秒依据：估算服务时长上限约 1800 秒（AdmissionScheduler），但正常生成
     * 每隔数秒必有 token 输出；空闲 5 分钟基本可断定是卡死而非慢生成。
     * 长思考型模型（推理链长但无输出）可能逼近该值，故阈值取宽并留日志。
     */
    private static final long STREAM_IDLE_TIMEOUT_SECONDS = 300;

    /** 看门狗守护线程池：每个在途流一个线程，流结束即退出，不阻塞 JVM 关闭 */
    private final java.util.concurrent.ScheduledExecutorService streamWatchdog =
            java.util.concurrent.Executors.newScheduledThreadPool(2, r -> {
                Thread t = new Thread(r, "stream-watchdog");
                t.setDaemon(true);
                return t;
            });

    private final ApiKeyService apiKeyService;
    private final AdmissionScheduler scheduler;
    private final RequestLogService requestLogService;

    /**
     * 转发用 HTTP 客户端。
     * <p>
     * 必须锁定 HTTP/1.1：JDK HttpClient 默认对明文 http 尝试 h2c 升级
     * （发出 {@code Upgrade: h2c} + {@code HTTP2-Settings} 头）。vLLM 前置的
     * uvicorn/starlette 对 h2c 升级支持不完整，表现为上游读不到请求体，
     * 返回 400 {@code {"detail":[{"loc":["body"],"msg":"Field required"}]}}。
     */
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public OpenAiGatewayController(ApiKeyService apiKeyService, AdmissionScheduler scheduler,
                                   RequestLogService requestLogService) {
        this.apiKeyService = apiKeyService;
        this.scheduler = scheduler;
        this.requestLogService = requestLogService;
    }

    /**
     * 统一入口：把 {@code /v1/**} 转发到后端的同名路径。
     *
     * @param request jaravel 请求
     * @return 响应（流式或 JSON）
     */
    public Response proxy(Request request) {
        // ---------- 1. 鉴权 ----------
        String plaintextKey = extractBearer(request);
        if (plaintextKey == null) {
            return ResponseBuilder.error(401, "缺少 Authorization: Bearer <api-key>");
        }
        ApiKey apiKey = apiKeyService.resolveUsable(plaintextKey);
        if (apiKey == null) {
            return ResponseBuilder.error(401, "API Key 无效或已停用");
        }

        // ---------- 2. 会话标识（两条准入路径） ----------
        // 携带 x-session-id：会话串行 + 忙时 503 排队（DSH 等会话型客户端）。
        // 不携带：按普通 OpenAI 网关处理——有空槽立即放行，槽位已满 429 快速失败（不进排队）。
        String sessionId = request.header("x-session-id");
        if (sessionId != null && sessionId.isBlank()) {
            sessionId = null;
        }
        final boolean anonymous = sessionId == null;
        // lambda 内引用需 effectively final：sessionId 上面被重新赋值过，这里固化一份。
        final String finalSessionId = sessionId;

        // 不合法请求埋点（需求 6）：携带合法 API Key 但缺 x-session-id 的会话型请求
        // 仍按匿名网关语义放行；这里只记录 ILLEGAL 供管理员统计，不改变行为。
        if (anonymous) {
            requestLogService.record(apiKey.getId(), apiKey.getOwnerId(), apiKey.getKeyHash(),
                    null, "ILLEGAL_NO_SESSION", null, null, null, null, null);
        }

        // ---------- 3. 请求规模估算（先于准入：拒绝时的 Retry-After 依赖它） ----------
        byte[] body = readBody(request);
        int estTokens = RequestEstimator.estimateTokens(body);

        // ---------- 4. 准入 ----------
        String requestId = UUID.randomUUID().toString();
        // 等待时间埋点起点：准入决策点（decide 调用前）。放行时与放行瞬间求差即「等待毫秒」（需求 6 口径）。
        // lambda 内引用必须 effectively final：用数组承载，赋值一次后不再改。
        final long[] decisionStartAt = { System.nanoTime() };
        // 带上 Key 等级：分级调度据此过滤后端；带上估算规模：排队时长估算据此计算
        AdmissionScheduler.Decision decision = anonymous
                ? scheduler.decideAnonymous(requestId, apiKey.getKeyHash(), apiKey.getLevel(), estTokens)
                : scheduler.decide(requestId, sessionId, apiKey.getKeyHash(), apiKey.getLevel(), estTokens);
        if (!decision.admitted()) {
            // 准入拒绝埋点（需求 6）：Key 停用/权重 0 → 403 终态；其余 → 排队拒绝 503。
            int httpStatus = decision.retryAfterSeconds().isEmpty() ? 403 : 503;
            requestLogService.record(apiKey.getId(), apiKey.getOwnerId(), apiKey.getKeyHash(),
                    sessionId, "REJECTED", httpStatus, null, null, null, null);
            return anonymous ? rejected(decision) : busy(decision);
        }

        BackendPool backend = decision.backend();
        // 等待时间在此刻定格（需求 6 口径：准入决策点 → 放行）。必须早于转发——
        // 若在流式 finally（响应体读完）才算，waitMillis 会含全部执行时间，
        // 统计页「平均等待」被放大成执行耗时。放行后无论转发成败，等待值都有效。
        final long admittedWaitMillis = Math.max(0L, (System.nanoTime() - decisionStartAt[0]) / 1_000_000L);
        try {
            apiKeyService.touch(apiKey);
        } catch (Exception e) {
            log.debug("[gateway] 更新 Key 使用时间失败（忽略）: {}", e.getMessage());
        }

        // ---------- 5/6. 转发 + 流式透传 ----------
        String path = request.path();
        String query = request.getRequest() == null ? null : request.getRequest().getQueryString();
        String targetUrl = trimTrailingSlash(backend.getBaseUrl()) + path
                + (query == null || query.isBlank() ? "" : "?" + query);

        HttpRequest upstreamRequest;
        try {
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(targetUrl))
                    .timeout(FORWARD_TIMEOUT)
                    .header("Content-Type", contentTypeOf(request))
                    .header("Accept", acceptOf(request))
                    .method(methodOf(request),
                            body.length == 0 ? HttpRequest.BodyPublishers.noBody()
                                    : HttpRequest.BodyPublishers.ofByteArray(body));

            // 会话头透传给上游：便于后端日志串联（仅请求确实携带时）
            if (sessionId != null) {
                requestBuilder.header("x-session-id", sessionId);
            }

            // 上游鉴权：使用该后端自己的 Key。客户端提交的是中间件颁发的 sk-ac-*，
            // vLLM 不予识别，直接转发客户端的 Authorization 会得到 401。
            // 头名可配（默认 Authorization），值为 Bearer 形式。
            if (backend.hasApiKey()) {
                requestBuilder.header(backend.resolvedAuthHeader(),
                        "Bearer " + backend.getApiKey());
            }

            upstreamRequest = requestBuilder.build();
        } catch (Exception e) {
            scheduler.release(requestId);
            log.warn("[gateway] 构造上游请求失败 backend={} url={}: {}",
                    backend.getBackendId(), targetUrl, e.getMessage());
            long elapsed = Math.max(0L, (System.nanoTime() - decisionStartAt[0]) / 1_000_000L);
            requestLogService.record(apiKey.getId(), apiKey.getOwnerId(), apiKey.getKeyHash(),
                    sessionId, "FORWARD_ERROR", 502, backend.getBackendId(), elapsed, 0L, null);
            return ResponseBuilder.error(502, "构造转发请求失败");
        }

        // 实测服务时长起点：从向上游发出请求开始计时，到响应体读取结束。
        // 失败路径（构造请求失败、转发异常）不计时，释放时传 0，避免污染延迟模型。
        final long startedAt = System.nanoTime();

        HttpResponse<InputStream> upstreamResponse;
        try {
            upstreamResponse = httpClient.send(upstreamRequest, HttpResponse.BodyHandlers.ofInputStream());
        } catch (Exception e) {
            scheduler.release(requestId);
            log.warn("[gateway] 转发失败 backend={} url={}: {}",
                    backend.getBackendId(), targetUrl, e.getMessage());
            long elapsed = Math.max(0L, (System.nanoTime() - decisionStartAt[0]) / 1_000_000L);
            requestLogService.record(apiKey.getId(), apiKey.getOwnerId(), apiKey.getKeyHash(),
                    sessionId, "FORWARD_ERROR", 502, backend.getBackendId(), elapsed, 0L, null);
            return ResponseBuilder.error(502, "转发到后端失败：" + backend.getBackendId());
        }

        final int status = upstreamResponse.statusCode();
        final String contentType = upstreamResponse.headers().firstValue("Content-Type")
                .orElse("application/json");
        final boolean sse = contentType.contains("text/event-stream");

        log.debug("[gateway] {} -> {} ({}) status={} sse={}",
                request.method(), targetUrl, backend.getBackendId(), status, sse);

        // 流式响应：边读边写，逐块 flush（对应设计文档 §9.2 第 6 条）。
        //
        // SSE 的结束判定以协议终结标记 data: [DONE] 为准，不以读取到流末尾为准：
        // HttpRequest.timeout 不中断 body InputStream 上的阻塞读取；HTTP/1.1 keep-alive
        // 下上游发送 [DONE] 后连接可能被复用而不返回 EOF。若仅依赖 EOF，转发线程会
        // 阻塞至超时，期间会话与槽位持续占用，同会话后续请求持续返回 503。
        // 非流式响应（JSON，含 Content-Length）读取到末尾即自然结束。
        final boolean sseFinal = sse;
        // 看门狗状态：最后收到字节的时间戳 + 底层流引用。
        // volatile 保证看门狗线程可见；close 可能并发触发，用 AtomicBoolean 防重入重复关闭。
        final java.util.concurrent.atomic.AtomicLong lastByteAt =
                new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
        final java.util.concurrent.atomic.AtomicBoolean watchdogFired =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final InputStream[] streamHolder = new InputStream[1];
        java.util.concurrent.ScheduledFuture<?> watchdogFuture = streamWatchdog.scheduleAtFixedRate(() -> {
            long idleSeconds = (System.nanoTime() - lastByteAt.get()) / 1_000_000_000L;
            if (idleSeconds >= STREAM_IDLE_TIMEOUT_SECONDS && watchdogFired.compareAndSet(false, true)) {
                log.warn("[gateway] 流空闲看门狗触发 backend={} idle={}s requestId={} —— 关闭上游流释放槽位",
                        backend.getBackendId(), idleSeconds, requestId);
                try {
                    if (streamHolder[0] != null) {
                        streamHolder[0].close();   // 令阻塞中的 in.read 抛 IOException
                    }
                } catch (Exception ignore) {
                    // 流可能已被透传线程关闭；忽略重复关闭异常
                }
            }
        }, STREAM_IDLE_TIMEOUT_SECONDS, STREAM_IDLE_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);

        Response response = ResponseBuilder.stream(status, contentType, outputStream -> {
            try (InputStream in = upstreamResponse.body()) {
                streamHolder[0] = in;
                byte[] buffer = new byte[4096];
                int read;
                // 跨 4096 边界扫描 [DONE]：终结标记可能被切开
                String tail = "";
                // 跨块保留未完成的 UTF-8 多字节序列：一个字符可能被 chunk 边界切开，
                // 逐块独立 new String(...) 会把半字符替换成 U+FFFD，既污染透传字节
                // 又让 [DONE] 探测漏判。pending 累积不完整尾字节，下块拼接后再解码。
                byte[] pending = new byte[0];
                while ((read = in.read(buffer)) != -1) {
                    lastByteAt.set(System.nanoTime());   // 有字节到达，刷新空闲计时
                    // 拼接上一块残留的半字符
                    byte[] combined = pending;
                    if (pending.length > 0) {
                        combined = new byte[pending.length + read];
                        System.arraycopy(pending, 0, combined, 0, pending.length);
                        System.arraycopy(buffer, 0, combined, pending.length, read);
                    } else {
                        combined = java.util.Arrays.copyOf(buffer, read);
                    }
                    // 找出最长完整 UTF-8 边界：从尾部回看，最多回退 3 字节（UTF-8 最长 4 字节）
                    int safeLen = utf8SafeBoundary(combined, combined.length);
                    byte[] complete = java.util.Arrays.copyOf(combined, safeLen);
                    pending = java.util.Arrays.copyOfRange(combined, safeLen, combined.length);
                    outputStream.write(complete, 0, complete.length);
                    outputStream.flush();
                    if (sseFinal) {
                        String probe = tail + new String(complete, 0, complete.length,
                                java.nio.charset.StandardCharsets.UTF_8);
                        if (probe.contains("data: [DONE]")) {
                            break;   // 生成结束的协议标记已转发，不必等 EOF
                        }
                        tail = probe.length() > 16 ? probe.substring(probe.length() - 16) : probe;
                    }
                }
                // 流末尾若仍有残留半字符（上游截断），尽力写出，不丢字节
                if (pending.length > 0) {
                    outputStream.write(pending, 0, pending.length);
                    outputStream.flush();
                }
            } finally {
                watchdogFuture.cancel(false);   // 流正常结束（或异常退出），撤掉看门狗
                // 释放点：终结标记转发完毕 / EOF / 写失败（客户端断开）/ 看门狗关流四种路径都会到这里。
                // 不能提前到「收到响应头」——那时 vLLM 仍在生成，提前释放会使并发上限失效。
                // 实测时长一并上报（驱动延迟模型自校正）：读流异常路径 elapsed 依然有效，
                // 但写失败时该值可能失真，仅用于估算排队，不影响正确性。
                long elapsedMillis = Math.max(0L, (System.nanoTime() - startedAt) / 1_000_000L);
                scheduler.release(requestId, elapsedMillis);
                // 放行埋点（需求 6）：ADMITTED + 等待毫秒 + 执行毫秒。
                // waitMillis 用准入时定格的 admittedWaitMillis（决策点→放行），
                // 不在这里重算——否则会把转发执行时间也算进「等待」。
                requestLogService.record(apiKey.getId(), apiKey.getOwnerId(), apiKey.getKeyHash(),
                        finalSessionId, "ADMITTED", status, backend.getBackendId(),
                        admittedWaitMillis, elapsedMillis, false);
            }
        });

        // SSE 额外关闭代理缓冲：nginx 默认缓冲响应流，缓存满后才一次性发送
        if (sse && response instanceof ResponseBuilder.StreamResponse streamResponse) {
            streamResponse.header("Cache-Control", "no-cache");
            streamResponse.header("X-Accel-Buffering", "no");
        }
        return response;
    }

    // ==================== 工具方法 ====================

    private String extractBearer(Request request) {
        String header = request.header("Authorization");
        if (header == null) {
            return null;
        }
        String trimmed = header.trim();
        if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = trimmed.substring(7).trim();
            return token.isEmpty() ? null : token;
        }
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 取请求体原始字节。
     * <p>
     * 必须用 {@link Request#rawBody()}：{@code RequestFactory} 解析 JSON 时已经读完
     * servlet 输入流，再读只会得到空内容。代理必须转发原始字节——用
     * {@code request.input()} 重新序列化会丢字段、改变顺序与数字精度。
     *
     * @param request jaravel 请求
     * @return 原始字节；无 body 时返回空数组
     */
    private byte[] readBody(Request request) {
        byte[] cached = request.rawBody();
        return cached == null ? new byte[0] : cached;
    }

    private String methodOf(Request request) {
        String method = request.method();
        return method == null ? "POST" : method.toUpperCase();
    }

    private String contentTypeOf(Request request) {
        String contentType = request.contentType();
        return contentType == null ? "application/json" : contentType;
    }

    private String acceptOf(Request request) {
        String accept = request.header("Accept");
        return accept == null ? "application/json" : accept;
    }

    private static String trimTrailingSlash(String url) {
        if (url == null) {
            return "";
        }
        String trimmed = url.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    /**
     * 返回 {@code data[0, limit)} 内最长「UTF-8 完整字符」的边界长度：从 limit 向前回退，
     * 跳过不完整的尾字节序列（一个多字节字符被 chunk 边界切开的半截），使 {@code data}
     * 按 [0, safe) 解码不会产生 U+FFFD 替换符。limit 以内全是完整字符时返回 limit。
     * <p>
     * UTF-8 字符最长 4 字节，故最多回看 3 个续字节即可定位边界；全 ASCII（SSE 的绝大多数
     * 内容）时第一次回看即命中 ASCII、返回 limit，零开销。
     *
     * @param data  待判定的字节数组
     * @param limit 有效长度（通常是 combined.length）
     * @return 安全解码边界 [0, safe)
     */
    private static int utf8SafeBoundary(byte[] data, int limit) {
        // back = 正在回看的尾部字节数（1..3）。从最后一个字节向前找首字节。
        for (int back = 1; back <= 3 && back < limit; back++) {
            int b = data[limit - back] & 0xFF;
            if ((b & 0x80) == 0) {
                // ASCII：单字节完整字符，前面不可能有半截首字节（ASCII 非首字节），安全。
                return limit;
            }
            if ((b & 0xC0) == 0xC0) {
                // 命中首字节：判断它到 limit 之间是否凑齐了完整字符
                int seqLen;
                if ((b & 0xE0) == 0xE0) {
                    seqLen = 3;
                } else if ((b & 0xF0) == 0xF0) {
                    seqLen = 4;
                } else {
                    seqLen = 2;   // 0xC0-0xDF：2 字节
                }
                // 从首字节到 limit 已有 back 个字节
                if (back >= seqLen) {
                    return limit;       // 完整，可安全解码到 limit
                }
                return limit - back;    // 不完整：停在首字节之前，留待下块拼接
            }
            // 否则是续字节（0x80-0xBF），继续向前回看
        }
        // 回看 3 字节内未遇到首字节（理论上不会：续字节必跟随首字节）——按完整处理
        return limit;
    }

    /**
     * 匿名（无 {@code x-session-id}）请求的拒绝响应：快速失败，不引导排队。
     * <ul>
     *   <li>Key 已停用或权重为 0 → 403（终态）；</li>
     *   <li>其余（后端槽位已满、等级不足、槽位竞争）→ 429，
     *       附 {@code X-Queue-Reason} 便于诊断，但不带 {@code Retry-After}——
     *       与普通网关的忙时语义一致，客户端可自行决定退避节奏。</li>
     * </ul>
     */
    private Response rejected(AdmissionScheduler.Decision decision) {
        if (AdmissionScheduler.REASON_KEY_DISABLED.equals(decision.reason())) {
            return ResponseBuilder.error(403, decision.reason());
        }
        String code = decision.reason().contains("等级") ? "level_blocked" : "backend_full";
        ResponseBuilder.RawResponse raw = ResponseBuilder.raw()
                .status(429)
                .contentType("application/json;charset=utf-8")
                .header("X-Queue-Reason", code);
        raw.body("{\"error\":{\"message\":\"所有后端繁忙，请稍后重试\",\"type\":\"rate_limited\","
                + "\"code\":\"" + code + "\"}}");
        return raw;
    }

    /**
     * 忙时响应：{@code 503 + Retry-After}（文档 §4.5），仅用于携带 {@code x-session-id} 的请求。
     */
    private Response busy(AdmissionScheduler.Decision decision) {
        var retryAfter = decision.retryAfterSeconds();
        if (retryAfter.isEmpty()) {
            // 终态（如 Key 停用）：403，不引导客户端重试
            return ResponseBuilder.error(403, decision.reason());
        }
        int seconds = retryAfter.get();
        ResponseBuilder.RawResponse raw = ResponseBuilder.raw()
                .status(503)
                .contentType("application/json;charset=utf-8")
                .header("Retry-After", String.valueOf(seconds))
                // HTTP 头只能是 ISO-8859-1，中文原因会让容器抛编码异常，
                // 把 503 变成 500，客户端就不再按 Retry-After 重试。
                .header("X-Queue-Reason", asciiReason(decision.reason()));
        raw.body("{\"error\":{\"message\":\"排队中，请按 Retry-After 重试\","
                + "\"type\":\"queue_full\",\"retry_after\":" + seconds + "}}");
        return raw;
    }

    /** 把内部中文原因映射为 ASCII 标识，供 {@code X-Queue-Reason} 头使用 */
    private String asciiReason(String reason) {
        if (reason == null) {
            return "unknown";
        }
        if (reason.contains("会话")) {
            return "session_busy";
        }
        if (reason.contains("等级")) {
            return "level_blocked";
        }
        if (reason.contains("后端已满")) {
            return "backend_full";
        }
        if (reason.contains("由其他")) {
            return "weight_round_wait";
        }
        if (reason.contains("竞争")) {
            return "slot_race";
        }
        return "queued";
    }
}
