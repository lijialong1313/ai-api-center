package com.weacsoft.aiApiCenter.app.http.controller;

import com.weacsoft.aiApiCenter.app.model.ApiKey;
import com.weacsoft.aiApiCenter.app.model.BackendPool;
import com.weacsoft.aiApiCenter.app.scheduler.AdmissionScheduler;
import com.weacsoft.aiApiCenter.app.scheduler.AdmissionState;
import com.weacsoft.aiApiCenter.app.scheduler.RequestEstimator;
import com.weacsoft.aiApiCenter.app.service.ApiKeyService;
import com.weacsoft.aiApiCenter.app.service.BackendPoolService;
import com.weacsoft.aiApiCenter.app.service.ResponseCacheService;
import com.weacsoft.aiApiCenter.app.service.RateLimitService;
import com.weacsoft.aiApiCenter.app.service.RequestLogService;
import com.weacsoft.aiApiCenter.app.service.TokenUsageParser;
import com.weacsoft.jaravel.vendor.http.controller.request.Request;
import com.weacsoft.jaravel.vendor.http.controller.response.Response;
import com.weacsoft.jaravel.vendor.http.controller.response.ResponseBuilder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
 *   <li>限速（功能二）：{@link RateLimitService#check} 每 Key RPM/TPM/日配额，超限 429；</li>
 *   <li>转发：请求体原样送给后端，响应逐块透传；</li>
 *   <li>释放：流式写出结束后释放槽位（§9.2 第 6 条）。</li>
 * </ol>
 */
@Controller
public class OpenAiGatewayController {

    private static final Logger log = LoggerFactory.getLogger(OpenAiGatewayController.class);

    /**
     * JSON 解析器（功能一）：仅用于请求体 stream 字段判定与 stream_options 注入。
     * <p>
     * ObjectMapper 线程安全，全局共享一个实例。不用于响应解析——
     * 响应 usage 提取走 {@link TokenUsageParser} 的正则，避免整份响应反序列化。
     */
    private static final ObjectMapper MAPPER = new ObjectMapper();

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

    /**
     * 重试退避基础等待（毫秒）的默认值：配置缺失或非法时使用。
     * <p>
     * 第 i 次重试的等待为基础值 × 2^(i-1)：默认配置下第 1 次重试等 500ms、
     * 第 2 次等 1000ms（指数退避）。
     */
    private static final long DEFAULT_RETRY_BACKOFF_MILLIS = 500L;

    /** 网关接受的最大 max_tokens：挡住明显异常的超大值（如 999999999），正常场景远低于此 */
    private static final long MAX_MAX_TOKENS = 1_000_000L;

    /** 参数校验只针对对话补全端点，其它 /v1/** 端点 body 结构不同，不做 chat 校验 */
    private static final String CHAT_COMPLETIONS_PATH = "/v1/chat/completions";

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
    /** 每 Key 限速服务（功能二）：RPM/TPM/日配额，准入之后、转发之前检查 */
    private final RateLimitService rateLimitService;
    /** 精确响应缓存（功能三）：非流式 + temperature=0 的 chat/completions 命中直接回放 */
    private final ResponseCacheService responseCacheService;
    /** 重试选后端：启用且容量大于 0 的可调度后端列表（BackendPoolService#schedulable） */
    private final BackendPoolService backendPoolService;
    /** 重试选后端：各后端在途数（与准入选择一致的最少在途规则；只读，不改准入状态） */
    private final AdmissionState admissionState;
    /** 同模型多上下文档位选档（W175 2026-12-29）：按 Key 等级在启用档位中选上下文最大者 */
    private final com.weacsoft.aiApiCenter.app.service.ModelService modelService;

    /** 用户可见模型视图（W199 同名模型聚合与权限） */
    private final com.weacsoft.aiApiCenter.app.service.ModelVisibilityService modelVisibilityService;
    /** 最大重试次数（{@code app.retry.max-attempts}，默认 2）：1 次原始转发 + N 次重试 */
    private final int maxRetryAttempts;
    /** 重试退避基础等待毫秒（{@code app.retry.base-backoff-millis}，默认 500）：第 i 次重试等 base × 2^(i-1) */
    private final long retryBaseBackoffMillis;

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
                                   RequestLogService requestLogService,
                                   RateLimitService rateLimitService,
                                   ResponseCacheService responseCacheService,
                                   BackendPoolService backendPoolService,
                                   AdmissionState admissionState,
                                   com.weacsoft.aiApiCenter.app.service.ModelService modelService,
                                   @org.springframework.beans.factory.annotation.Value(
                                           "${app.retry.max-attempts:2}") int maxRetryAttempts,
                                   @org.springframework.beans.factory.annotation.Value(
                                           "${app.retry.base-backoff-millis:500}") long retryBaseBackoffMillis) {
        this(apiKeyService, scheduler, requestLogService, rateLimitService, responseCacheService,
                backendPoolService, admissionState, modelService, null,
                maxRetryAttempts, retryBaseBackoffMillis);
    }

    /** 完整构造（W199 注入 ModelVisibilityService） */
    @org.springframework.beans.factory.annotation.Autowired
    public OpenAiGatewayController(ApiKeyService apiKeyService, AdmissionScheduler scheduler,
                                   RequestLogService requestLogService,
                                   RateLimitService rateLimitService,
                                   ResponseCacheService responseCacheService,
                                   BackendPoolService backendPoolService,
                                   AdmissionState admissionState,
                                   com.weacsoft.aiApiCenter.app.service.ModelService modelService,
                                   com.weacsoft.aiApiCenter.app.service.ModelVisibilityService modelVisibilityService,
                                   @org.springframework.beans.factory.annotation.Value(
                                           "${app.retry.max-attempts:2}") int maxRetryAttempts,
                                   @org.springframework.beans.factory.annotation.Value(
                                           "${app.retry.base-backoff-millis:500}") long retryBaseBackoffMillis) {
        this.apiKeyService = apiKeyService;
        this.scheduler = scheduler;
        this.requestLogService = requestLogService;
        this.rateLimitService = rateLimitService;
        this.responseCacheService = responseCacheService;
        this.backendPoolService = backendPoolService;
        this.admissionState = admissionState;
        this.modelService = modelService;
        this.modelVisibilityService = modelVisibilityService;
        this.maxRetryAttempts = Math.max(0, maxRetryAttempts);
        this.retryBaseBackoffMillis = retryBaseBackoffMillis > 0
                ? retryBaseBackoffMillis : DEFAULT_RETRY_BACKOFF_MILLIS;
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

        // ---------- 1.5 /v1/models（W199）：按 Key 等级与上下文上限聚合返回，绝不透传后端清单 ----------
        String rawPath = request.path();
        if ("GET".equals(methodOf(request)) && rawPath != null && rawPath.trim().endsWith("/models")) {
            return modelsResponse(apiKey);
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
        // 来源 IP（W181 调用流水）：所有埋点共用，在鉴权后立即解析一次。
        final String clientIp = resolveClientIp(request);
        if (anonymous) {
            requestLogService.record(apiKey.getId(), apiKey.getOwnerId(), apiKey.getKeyHash(),
                    null, "ILLEGAL_NO_SESSION", null, null, null, null, null, null, null, null, null, clientIp);
        }

        // ---------- 3. 请求规模估算（先于准入：拒绝时的 Retry-After 依赖它） ----------
        // token 记账（功能一）：流式请求在转发前注入 stream_options.include_usage=true，
        // 使上游在最后一块 SSE 帧里附带 usage；注入后 body 变化，估算须基于注入后的 body。
        byte[] body = readBody(request);

        // ---------- 3.1 参数校验（仅 chat/completions）：畸形请求直接 400，不进准入/转发 ----------
        // 缺 model、messages 非数组、空 body、max_tokens 超上限等，按 OpenAI 兼容语义
        // 返回 invalid_request_error（400），而非透传给后端拿兜底 200。
        // 只校验 chat/completions——其它 /v1/** 端点 body 结构不同，避免误伤。
        Response invalid = validateChatRequest(request, body);
        if (invalid != null) {
            return invalid;
        }

        final boolean sseRequested = detectSseRequest(request, body);
        if (sseRequested) {
            body = injectIncludeUsage(body);
        }
        int estTokens = RequestEstimator.estimateTokens(body);

        // ---------- 3.2 请求模型解析（Bug8/计费数据源） ----------
        // 从请求体提取 model 字段：按模型路由（决定走哪些后端/在哪些机器排队）与
        // 计费（命中 ai_models 定价）都依赖它。解析失败（非法 JSON / 非 chat 端点）
        // 记 null，退化为「不限模型 / 不计费」，不影响主链路。
        final String requestModel = extractModel(body);
        // 计费模型（W175 同模型多上下文档位 2026-12-29）：按 Key 等级在启用档位中
        // 选上下文最大的那条。等级不足时 selectTier 返回 null 而注册表里其实有该模型
        // ——此时必须明确 403 拒绝（而非当未登记模型静默放行），用 findByName 区分两种 null。
        com.weacsoft.aiApiCenter.app.model.AiModel billingModel = null;
        if (requestModel != null) {
            billingModel = modelService.selectTier(requestModel, apiKey.getLevel(), apiKey.getMaxContextLength());
            if (billingModel == null
                    && com.weacsoft.aiApiCenter.app.model.AiModel.findByModelName(requestModel) != null) {
                // 注册表有该模型，但没有任何 min_level <= key.getLevel() 的启用档位 → 等级不足
                String tierReason = "模型 " + requestModel + " 需要更高的 Key 等级（当前 level="
                        + apiKey.getLevel() + "），请联系管理员提升等级或改用其他模型";
                requestLogService.record(apiKey.getId(), apiKey.getOwnerId(), apiKey.getKeyHash(),
                        sessionId, "REJECTED", 403, null, null, null, null, null, null, requestModel, null, clientIp);
                return ResponseBuilder.raw()
                        .status(403)
                        .contentType("application/json;charset=utf-8")
                        .header("X-Queue-Reason", "level_insufficient")
                        .body("{\"error\":{\"message\":" + jsonStr(tierReason)
                                + ",\"type\":\"level_insufficient\",\"code\":\"level_insufficient\"}}");
            }
        }
        // W199 上下文上限：请求估算 prompt token 超过命中档位上下文时 400 context_length_exceeded
        if (billingModel != null && billingModel.getContextLength() != null
                && estTokens > billingModel.getContextLength()) {
            String reason = "请求上下文约 " + estTokens + " tokens，超过当前可用档位上限 "
                    + billingModel.getContextLength() + " tokens（Key 等级=" + apiKey.getLevel()
                    + "，Key 上下文上限=" + apiKey.getMaxContextLength() + "）";
            requestLogService.record(apiKey.getId(), apiKey.getOwnerId(), apiKey.getKeyHash(),
                    sessionId, "REJECTED", 400, null, null, null, null, null, null, requestModel, null, clientIp);
            return ResponseBuilder.raw()
                    .status(400)
                    .contentType("application/json;charset=utf-8")
                    .header("X-Queue-Reason", "context_length_exceeded")
                    .body("{\"error\":{\"message\":\"" + reason
                            + "\",\"type\":\"invalid_request_error\",\"code\":\"context_length_exceeded\"}}");
        }
        final com.weacsoft.aiApiCenter.app.model.AiModel finalBillingModel = billingModel;

        // ---------- 3.5 精确响应缓存（功能三）：鉴权之后、准入之前 ----------
        // 命中条件：POST /v1/chat/completions + 非流式 + temperature=0（或缺失）。
        // 命中直接回放缓存响应（X-Cache: HIT），不经过准入队列、不占槽位——
        // temperature=0 输出可复现，缓存语义安全。
        // 缓存键计算失败（非法 JSON）或条件不满足时 cacheKey=null，走正常链路。
        final String cacheKey = computeCacheableKey(request, body);
        if (cacheKey != null && responseCacheService.isEnabled()) {
            byte[] cached = responseCacheService.get(cacheKey);
            if (cached != null) {
                // 缓存命中跳过准入与转发，但仍必须做限速：缓存键不含 keyHash，配额/限速
                // 耗尽的 Key 靠重复命中同一 prompt 即可绕过限额；A 的缓存也会喂给 B。
                // 命中未占准入槽位，拒绝时不要调 scheduler.release。
                RateLimitService.RateLimitResult cachedLimit = rateLimitService.check(
                        apiKey.getId(), apiKey.getRpmLimit(), apiKey.getTpmLimit(), apiKey.getQuotaTokens());
                if (!cachedLimit.allowed()) {
                    requestLogService.record(apiKey.getId(), apiKey.getOwnerId(), apiKey.getKeyHash(),
                            sessionId, "REJECTED", 429, null, null, null, null, null, null, null, null, clientIp);
                    return rateLimited(cachedLimit);
                }
                // check 放行时预占了 RPM 名额（token=0），必须回填真实 usage——
                // 否则 TPM 窗口与日配额不计数，命中缓存的请求在限速上完全不计账。
                TokenUsageParser.TokenUsage cachedUsage = TokenUsageParser.parseNonStreaming(
                        new String(cached, java.nio.charset.StandardCharsets.UTF_8));
                rateLimitService.recordUsage(cachedLimit, apiKey.getId(), cachedUsage.total(), apiKey.getQuotaTokens());
                log.debug("[gateway] 缓存命中 key={}（跳过准入与转发，限速已计账）", cacheKey);
                ResponseBuilder.RawResponse raw = ResponseBuilder.raw()
                        .status(200)
                        .contentType("application/json")
                        .header("X-Cache", "HIT");
                raw.body(cached);
                return raw;
            }
        }

        // ---------- 4. 准入 ----------
        String requestId = UUID.randomUUID().toString();
        // 等待时间埋点起点：准入决策点（decide 调用前）。放行时与放行瞬间求差即「等待毫秒」（需求 6 口径）。
        // lambda 内引用必须 effectively final：用数组承载，赋值一次后不再改。
        final long[] decisionStartAt = { System.nanoTime() };
        // 带上 Key 等级：分级调度据此过滤后端；带上估算规模：排队时长估算据此计算；
        // 带上请求模型：按模型路由只在能承载该模型的后端里选（Bug8）
        AdmissionScheduler.Decision decision = anonymous
                ? scheduler.decideAnonymous(requestId, apiKey.getKeyHash(), apiKey.getLevel(),
                        estTokens, requestModel, apiKey.getMaxContextLength())
                : scheduler.decide(requestId, sessionId, apiKey.getKeyHash(), apiKey.getLevel(),
                        estTokens, requestModel, apiKey.getMaxContextLength());
        if (!decision.admitted()) {
            // 准入拒绝埋点（需求 6）：Key 停用/权重 0 → 403 终态；模型无后端 → 404 终态；
            // 其余 → 排队拒绝 503。模型不可用是终态（重试也不会变出后端），不引导客户端重试。
            int httpStatus = terminalRejectionStatus(decision);
            requestLogService.record(apiKey.getId(), apiKey.getOwnerId(), apiKey.getKeyHash(),
                    sessionId, "REJECTED", httpStatus, null, null, null, null,
                    null, null, requestModel, null, clientIp);
            return anonymous ? rejected(decision) : busy(decision);
        }

        // ---------- 4.5 限速（功能二）：准入之后、转发之前，不占准入槽位 ----------
        // RPM/TPM/日配额在此检查，任一超限返回 429 + Retry-After（响应体复用错误格式）。
        // 此时准入已分配后端槽位，拒绝前必须释放——请求不会转发，不释放会空占槽位。
        RateLimitService.RateLimitResult limitResult = rateLimitService.check(
                apiKey.getId(), apiKey.getRpmLimit(), apiKey.getTpmLimit(), apiKey.getQuotaTokens());
        if (!limitResult.allowed()) {
            scheduler.release(requestId);
            requestLogService.record(apiKey.getId(), apiKey.getOwnerId(), apiKey.getKeyHash(),
                    sessionId, "REJECTED", 429, null, null, null, null,
                    null, null, requestModel, null, clientIp);
            return rateLimited(limitResult);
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

        // ---------- 5/6. 转发 + 流式透传（失败自动重试） ----------
        //
        // 重试语义（硬约束）：
        //   1. 不重新准入：本请求的会话名额与后端槽位在准入时已取得，重试只是换后端转发，
        //      不再进入 AdmissionScheduler#decide——否则同会话的在途计数会被多算一次；
        //   2. 最多重试 maxRetryAttempts 次（1 次原始 + N 次重试，默认 2 即最多转发 3 次），
        //      指数退避：第 i 次重试等 retryBaseBackoffMillis × 2^(i-1)（默认 500ms、1000ms）；
        //   3. 可重试失败：上游 5xx、连接类失败（拒绝 / 超时 / 中断）；
        //      4xx 等客户端错误直接透传，不重试；
        //   4. 流式：仅在向客户端写出第一个字节之前可重试——一旦开始写出，
        //      客户端已收到部分内容，重试会导致重复（见流式分支的 wroteToClient 判定）；
        //   5. 重试后端：排除上次失败的后端，在其余可用后端中选在途最少者
        //      （selectRetryBackend），不重新检查准入槽位——槽位在准入时已占。
        String path = request.path();
        String query = request.getRequest() == null ? null : request.getRequest().getQueryString();
        final int keyLevel = apiKey.getLevel();
        // 重试状态：currentBackend 为本轮要转发的后端（重试时切换）；attemptsUsed 为已用重试次数；
        // lastFailureDetail 记录最近一次失败原因（仅用于最终 502 埋点日志）。
        BackendPool currentBackend = backend;
        int attemptsUsed = 0;
        String lastFailureDetail = null;
        HttpResponse<InputStream> upstreamResponse = null;
        // 实测服务时长起点：每次转发前重置（退避等待不计入服务时长）。
        // 数组承载以跨越流式 lambda 的 effectively-final 约束，finally 读取最终尝试的起点。
        final long[] attemptStartedAt = { System.nanoTime() };

        while (true) {
            HttpRequest upstreamRequest;
            try {
                upstreamRequest = buildUpstreamRequest(request, currentBackend, body, sessionId, path, query);
            } catch (Exception e) {
                // 构造请求失败（URL 非法等）：确定性错误，不可重试——释放槽位直接 502
                scheduler.release(requestId);
                log.warn("[gateway] 构造上游请求失败 backend={}: {}",
                        currentBackend.getBackendId(), e.getMessage());
                long elapsed = Math.max(0L, (System.nanoTime() - decisionStartAt[0]) / 1_000_000L);
                requestLogService.record(apiKey.getId(), apiKey.getOwnerId(), apiKey.getKeyHash(),
                        sessionId, "FORWARD_ERROR", 502, currentBackend.getBackendId(), elapsed, 0L, null,
                        null, null, requestModel, null, clientIp);
                return ResponseBuilder.error(502, "构造转发请求失败");
            }

            attemptStartedAt[0] = System.nanoTime();
            // 每次尝试前清空响应引用：避免残留上一次已关闭的失败响应被误当作有效响应
            upstreamResponse = null;
            try {
                upstreamResponse = httpClient.send(upstreamRequest, HttpResponse.BodyHandlers.ofInputStream());
                int sendStatus = upstreamResponse.statusCode();
                if (sendStatus >= 500 && attemptsUsed < maxRetryAttempts) {
                    // 上游 5xx：选重试后端（排除刚失败的后端）；无剩余可用后端则放弃重试（5xx 原样透传）
                    BackendPool next = selectRetryBackend(currentBackend.getBackendId(), keyLevel);
                    if (next == null) {
                        log.warn("[gateway] 放弃重试（无剩余可用后端）: failedBackend={} status={}",
                                currentBackend.getBackendId(), sendStatus);
                        break;
                    }
                    logRetry(currentBackend, next, attemptsUsed + 1, "upstream HTTP " + sendStatus);
                    if (!sleepBackoffMillis(attemptsUsed + 1)) {
                        break;   // 退避期间被中断：放弃重试，当前 5xx 原样透传
                    }
                    closeQuietly(upstreamResponse.body());   // 释放失败连接，不带入重试
                    currentBackend = next;
                    attemptsUsed++;
                    continue;
                }
                break;   // 成功或不可重试（4xx / 重试耗尽）：原样透传
            } catch (java.io.IOException e) {
                // 连接类失败（拒绝 / 超时 / 中断）：可重试
                lastFailureDetail = e.getClass().getSimpleName() + ": " + e.getMessage();
                if (attemptsUsed < maxRetryAttempts) {
                    BackendPool next = selectRetryBackend(currentBackend.getBackendId(), keyLevel);
                    if (next == null) {
                        break;   // 无剩余后端：走下方 502 失败路径
                    }
                    logRetry(currentBackend, next, attemptsUsed + 1, lastFailureDetail);
                    if (!sleepBackoffMillis(attemptsUsed + 1)) {
                        break;
                    }
                    currentBackend = next;
                    attemptsUsed++;
                    continue;
                }
                break;   // 重试耗尽：走下方 502 失败路径
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                lastFailureDetail = "interrupted";
                break;   // 线程被中断：放弃重试，走下方 502 失败路径
            } catch (Exception e) {
                // 非连接类异常（编程错误等）：不可重试，走下方 502 失败路径
                lastFailureDetail = e.getClass().getSimpleName() + ": " + e.getMessage();
                break;
            }
        }

        if (upstreamResponse == null) {
            // 连接类失败且无可用响应（重试耗尽或无剩余后端）：502，与既有语义一致
            scheduler.release(requestId);
            log.warn("[gateway] 转发失败 backend={}: {}",
                    currentBackend.getBackendId(), lastFailureDetail);
            long elapsed = Math.max(0L, (System.nanoTime() - decisionStartAt[0]) / 1_000_000L);
            requestLogService.record(apiKey.getId(), apiKey.getOwnerId(), apiKey.getKeyHash(),
                    sessionId, "FORWARD_ERROR", 502, currentBackend.getBackendId(), elapsed, 0L, null,
                    null, null, requestModel, null, clientIp);
            return ResponseBuilder.error(502, "转发到后端失败：" + currentBackend.getBackendId());
        }

        final int status = upstreamResponse.statusCode();
        final String contentType = upstreamResponse.headers().firstValue("Content-Type")
                .orElse("application/json");
        final boolean sse = contentType.contains("text/event-stream");

        log.debug("[gateway] {} -> {} ({}) status={} sse={} attempts={}",
                request.method(), currentBackend.getBackendId(), status, sse, attemptsUsed + 1);

        // ---------- 非流式响应：整体读取 → 解析 token → 落库 → 一次性写出 ----------
        // 非流式响应体是一次性 JSON（含 Content-Length），读取到末尾即自然结束。
        // token 记账（功能一）：从响应 JSON 的 usage 字段解析 prompt_tokens / completion_tokens，
        // 随 ADMITTED 埋点一并落库。解析失败（上游未返回 usage）记 0，不影响放行。
        // 非流式响应不走下面的流式透传路径，也不启动看门狗（无阻塞读流风险）。
        if (!sse) {
            final byte[] bodyBytes;
            try (InputStream in = upstreamResponse.body()) {
                bodyBytes = in.readAllBytes();
            } catch (Exception e) {
                log.warn("[gateway] 读取非流式响应失败 backend={}: {}", currentBackend.getBackendId(), e.getMessage());
                long elapsed = Math.max(0L, (System.nanoTime() - attemptStartedAt[0]) / 1_000_000L);
                scheduler.release(requestId, elapsed);
                requestLogService.record(apiKey.getId(), apiKey.getOwnerId(), apiKey.getKeyHash(),
                        sessionId, "FORWARD_ERROR", 502, currentBackend.getBackendId(), elapsed, 0L, null,
                        null, null, requestModel, null, clientIp);
                return ResponseBuilder.error(502, "读取上游响应失败");
            }
            long elapsedMillis = Math.max(0L, (System.nanoTime() - attemptStartedAt[0]) / 1_000_000L);
            TokenUsageParser.TokenUsage usage = TokenUsageParser.parseNonStreaming(
                    new String(bodyBytes, java.nio.charset.StandardCharsets.UTF_8));
            scheduler.release(requestId, elapsedMillis);
            // 计费（Bug9 数据源）：命中 ai_models 定价才计费用，未定价模型费用 null
            Double cost = finalBillingModel == null ? null
                    : finalBillingModel.computeCost(usage.promptTokens(), usage.completionTokens());
            requestLogService.record(apiKey.getId(), apiKey.getOwnerId(), apiKey.getKeyHash(),
                    finalSessionId, "ADMITTED", status, currentBackend.getBackendId(),
                    admittedWaitMillis, elapsedMillis, false,
                    usage.promptTokens(), usage.completionTokens(), requestModel, cost, clientIp);
            // token 用量回填（功能二）：TPM 窗口与日配额累计真实 token 数（功能一解析值）
            rateLimitService.recordUsage(limitResult, apiKey.getId(), usage.total(), apiKey.getQuotaTokens());
            // 响应写入缓存（功能三）：仅满足缓存条件（cacheKey 非 null）且 2xx 时缓存
            if (cacheKey != null && status >= 200 && status < 300) {
                responseCacheService.put(cacheKey, bodyBytes);
            }
            ResponseBuilder.RawResponse raw = ResponseBuilder.raw()
                    .status(status)
                    .contentType(contentType);
            raw.body(bodyBytes);
            return raw;
        }

        // ---------- 流式响应：边读边写，逐块 flush（对应设计文档 §9.2 第 6 条） ----------
        //
        // SSE 的结束判定以协议终结标记 data: [DONE] 为准，不以读取到流末尾为准：
        // HttpRequest.timeout 不中断 body InputStream 上的阻塞读取；HTTP/1.1 keep-alive
        // 下上游发送 [DONE] 后连接可能被复用而不返回 EOF。若仅依赖 EOF，转发线程会
        // 阻塞至超时，期间会话与槽位持续占用，同会话后续请求持续返回 503。
        final boolean sseFinal = sse;
        // 流式重试锚点：send 阶段确定的后端与初始响应；servedBackend 为最终实际服务的后端
        // （重试时更新，供看门狗日志与释放埋点使用）。
        final BackendPool streamBackend = currentBackend;
        final HttpResponse<InputStream> initialStreamResponse = upstreamResponse;
        final BackendPool[] servedBackend = { streamBackend };
        // 重连用的转发请求体字节（body 因 stream_options 注入被重新赋值过，非 effectively final，固化一份）
        final byte[] forwardBody = body;
        // 看门狗状态：最后收到字节的时间戳 + 底层流引用。
        // volatile 保证看门狗线程可见；close 可能并发触发，用 AtomicBoolean 防重入重复关闭。
        final java.util.concurrent.atomic.AtomicLong lastByteAt =
                new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
        final java.util.concurrent.atomic.AtomicBoolean watchdogFired =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final InputStream[] streamHolder = new InputStream[1];
        // token 记账载体（流式）：[0]=prompt_tokens，[1]=completion_tokens。
        // 透传循环内写入，finally 落库时读取。数组承载以跨越 lambda 的 effectively-final 约束。
        final int[] usageHolder = new int[2];
        Response response = ResponseBuilder.stream(status, contentType, outputStream -> {
            // 看门狗在 writeTo 内调度：只有真正开始消费流时才注册定时任务，
            // 避免「响应已构造但客户端未消费流」或构造失败时 ScheduledFuture 永不取消而累积泄漏。
            java.util.concurrent.ScheduledFuture<?> watchdogFuture = streamWatchdog.scheduleAtFixedRate(() -> {
                long idleSeconds = (System.nanoTime() - lastByteAt.get()) / 1_000_000_000L;
                if (idleSeconds >= STREAM_IDLE_TIMEOUT_SECONDS && watchdogFired.compareAndSet(false, true)) {
                    log.warn("[gateway] 流空闲看门狗触发 backend={} idle={}s requestId={} —— 关闭上游流释放槽位",
                            servedBackend[0].getBackendId(), idleSeconds, requestId);
                    try {
                        if (streamHolder[0] != null) {
                            streamHolder[0].close();   // 令阻塞中的 in.read 抛 IOException
                        }
                    } catch (Exception ignore) {
                        // 流可能已被透传线程关闭；忽略重复关闭异常
                    }
                }
            }, STREAM_IDLE_TIMEOUT_SECONDS, STREAM_IDLE_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            // 流式重试状态机：wroteToClient 为首字节边界——一旦向客户端写出任何字节，
            // 客户端已收到部分内容，此后失败不再重试（重试会导致重复内容）。
            HttpResponse<InputStream> currentStream = initialStreamResponse;
            BackendPool streamCurrentBackend = streamBackend;
            boolean wroteToClient = false;
            int streamRetries = 0;
            boolean completed = false;
            try {
                while (!completed) {
                    java.io.IOException streamFailure = null;
                    try (InputStream in = currentStream.body()) {
                        streamHolder[0] = in;
                        byte[] buffer = new byte[4096];
                        int read;
                        // 跨 4096 边界扫描 [DONE]：终结标记可能被切开
                        String tail = "";
                        // 跨块保留未完成的 UTF-8 多字节序列：一个字符可能被 chunk 边界切开，
                        // 逐块独立 new String(...) 会把半字符替换成 U+FFFD，既污染透传字节
                        // 又让 [DONE] 探测漏判。pending 累积不完整尾字节，下块拼接后再解码。
                        byte[] pending = new byte[0];
                        // token 记账（功能一，流式）：逐块扫描 usage 字段，取最后一个非零值。
                        // usage 只出现在注入 stream_options.include_usage=true 后的最后一块 SSE 帧，
                        // 但逐块扫描可防御上游把 usage 放在任意位置的实现差异。
                        int promptTokens = 0;
                        int completionTokens = 0;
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
                            wroteToClient = true;   // 首字节边界：客户端已收到内容，此后失败不再重试
                            if (sseFinal) {
                                String probe = tail + new String(complete, 0, complete.length,
                                        java.nio.charset.StandardCharsets.UTF_8);
                                // token 解析：本块含 usage 时更新累计值（取最后一个非零帧）
                                TokenUsageParser.TokenUsage usage = TokenUsageParser.parseFrame(probe);
                                if (usage.total() > 0) {
                                    promptTokens = usage.promptTokens();
                                    completionTokens = usage.completionTokens();
                                }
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
                            wroteToClient = true;
                        }
                        // token 记账收尾（流式）：把解析到的用量写入累计变量，供 finally 落库
                        final int finalPromptTokens = promptTokens;
                        final int finalCompletionTokens = completionTokens;
                        usageHolder[0] = finalPromptTokens;
                        usageHolder[1] = finalCompletionTokens;
                        completed = true;
                    } catch (Exception e) {
                        // 流失败（读异常 / 写失败 / 资源关闭异常）：记录后进入重试判定。
                        // 归一为 IOException：writeTo 契约只声明受检 IOException，
                        // 捕获到的任意异常都以其为因包装，保证可抛出。
                        streamFailure = e instanceof java.io.IOException ioe
                                ? ioe : new java.io.IOException(e.getMessage(), e);
                    }
                    if (completed) {
                        break;   // 流正常结束（[DONE] / EOF）
                    }
                    // ---- 流失败：仅在客户端尚未收到任何字节且重试有余量时可重试 ----
                    if (wroteToClient) {
                        // 首字节已写出：客户端已收到部分内容，重试会造成重复内容。
                        // 不抛异常也不静默截断：补发明确的 SSE 错误帧 + 带 finish_reason
                        // 的结束块 + data: [DONE]，让客户端拿到明确失败原因，而不是
                        // 报 "Stream ended without finish_reason"（上游断流或看门狗触发）。
                        log.warn("[gateway] 流首字节后失败，补发 SSE 终止帧（不重试）: backend={} requestId={} reason={}",
                                streamCurrentBackend.getBackendId(), requestId, streamFailure.getMessage());
                        emitStreamTermination(outputStream, sseFinal, streamFailure.getMessage());
                        break;
                    }
                    if (streamRetries >= maxRetryAttempts) {
                        throw streamFailure;   // 重试耗尽且未写客户端：抛出（响应未提交，Tomcat 可干净返回错误）
                    }
                    BackendPool next = selectRetryBackend(streamCurrentBackend.getBackendId(), keyLevel);
                    if (next == null) {
                        throw streamFailure;   // 无剩余可用后端：放弃重试（响应未提交，同上）
                    }
                    streamRetries++;
                    log.info("[gateway] 流式首字节前失败重试: failedBackend={} retryAttempt={}/{} reason={} → retryBackend={}",
                            streamCurrentBackend.getBackendId(), streamRetries, maxRetryAttempts,
                            streamFailure.getMessage(), next.getBackendId());
                    if (!sleepBackoffMillis(streamRetries)) {
                        throw streamFailure;   // 退避期间被中断：放弃重试
                    }
                    streamCurrentBackend = next;
                    servedBackend[0] = next;
                    // 向重试后端建新连接；建连失败或重试后端也返回 5xx 时放弃（抛出原始流失败）
                    HttpResponse<InputStream> retryResponse = null;
                    try {
                        HttpRequest retryRequest = buildUpstreamRequest(
                                request, streamCurrentBackend, forwardBody, finalSessionId, path, query);
                        retryResponse = httpClient.send(retryRequest, HttpResponse.BodyHandlers.ofInputStream());
                    } catch (Exception connectEx) {
                        log.info("[gateway] 流式重试建连失败: backend={} reason={}",
                                streamCurrentBackend.getBackendId(), connectEx.getMessage());
                    }
                    if (retryResponse == null || retryResponse.statusCode() >= 500) {
                        closeQuietly(retryResponse == null ? null : retryResponse.body());
                        throw streamFailure;
                    }
                    currentStream = retryResponse;
                }
            } finally {
                watchdogFuture.cancel(false);   // 流正常结束（或异常退出），撤掉看门狗
                // 释放点：终结标记转发完毕 / EOF / 写失败（客户端断开）/ 看门狗关流 /
                // 首字节前重试耗尽五种路径都会到这里。
                // 不能提前到「收到响应头」——那时 vLLM 仍在生成，提前释放会使并发上限失效。
                // 实测时长一并上报（驱动延迟模型自校正）：读流异常路径 elapsed 依然有效，
                // 但写失败时该值可能失真，仅用于估算排队，不影响正确性。
                long elapsedMillis = Math.max(0L, (System.nanoTime() - attemptStartedAt[0]) / 1_000_000L);
                scheduler.release(requestId, elapsedMillis);
                // 放行埋点（需求 6）：ADMITTED + 等待毫秒 + 执行毫秒 + token 用量 + 模型 + 费用。
                // waitMillis 用准入时定格的 admittedWaitMillis（决策点→放行），
                // 不在这里重算——否则会把转发执行时间也算进「等待」。
                // 后端 ID 记最终实际服务的后端（含重试切换）。
                Double streamCost = finalBillingModel == null ? null
                        : finalBillingModel.computeCost(usageHolder[0], usageHolder[1]);
                requestLogService.record(apiKey.getId(), apiKey.getOwnerId(), apiKey.getKeyHash(),
                        finalSessionId, "ADMITTED", status, servedBackend[0].getBackendId(),
                        admittedWaitMillis, elapsedMillis, false,
                        usageHolder[0], usageHolder[1], requestModel, streamCost, clientIp);
                // token 用量回填（功能二 × 功能一）：TPM 窗口与日配额累计真实 token 数
                rateLimitService.recordUsage(limitResult, apiKey.getId(),
                        usageHolder[0] + usageHolder[1], apiKey.getQuotaTokens());
            }
        });

        // SSE 额外关闭代理缓冲：nginx 默认缓冲响应流，缓存满后才一次性发送
        if (sse && response instanceof ResponseBuilder.StreamResponse streamResponse) {
            streamResponse.header("Cache-Control", "no-cache");
            streamResponse.header("X-Accel-Buffering", "no");
        }
        return response;
    }

    /**
     * 首字节后流失败时补发 SSE 终止序列（2026-12-24 用户报 Stream ended without finish_reason）。
     * <p>
     * 上游断流或 {@link #STREAM_IDLE_TIMEOUT_SECONDS} 看门狗关闭上游流时，客户端已收到
     * 半截 SSE；若直接正常返回，适配层 flush 后流无终结标记，客户端 SDK 报
     * "Stream ended without finish_reason"。这里在客户端仍可写时依次补发：
     * <ol>
     *   <li>标准 OpenAI 错误帧 {@code data: {"error":{...}}}（明确失败原因）；</li>
     *   <li>带 {@code finish_reason} 的结束块（满足 OpenAI 兼容客户端的流结束校验）；</li>
     *   <li>{@code data: [DONE]} 协议终结标记。</li>
     * </ol>
     * 非 SSE 流仅尽力 flush；客户端已断开导致写失败时静默忽略。
     * 保留「首字节后不重试」的既有设计，不改变槽位/日志释放路径。
     */
    private static void emitStreamTermination(java.io.OutputStream out, boolean sse, String failureMessage) {
        try {
            if (!sse) {
                out.flush();
                return;
            }
            String safeReason = failureMessage == null ? "上游流中断" : failureMessage;
            if (safeReason.length() > 300) {
                safeReason = safeReason.substring(0, 300) + "…";
            }
            ObjectNode error = MAPPER.createObjectNode();
            ObjectNode errorBody = error.putObject("error");
            errorBody.put("message", "上游流中断：" + safeReason);
            errorBody.put("type", "server_error");
            errorBody.put("code", "upstream_stream_interrupted");
            ObjectNode endChunk = MAPPER.createObjectNode();
            endChunk.put("id", "chatcmpl-stream-interrupted");
            endChunk.put("object", "chat.completion.chunk");
            ObjectNode choice = endChunk.putArray("choices").addObject();
            choice.put("index", 0);
            choice.putObject("delta");
            // 用 stop 作为终止原因，让只校验 finish_reason 存在性的客户端能正常结束流；
            // 明确的失败语义由前面的 error 帧承载。
            choice.put("finish_reason", "stop");
            String termination = "data: " + error.toString() + "\n\n"
                    + "data: " + endChunk.toString() + "\n\n"
                    + "data: [DONE]\n\n";
            out.write(termination.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.flush();
        } catch (Exception ignore) {
            // 客户端已断开：写失败不影响槽位释放与记账的 finally 路径
        }
    }

    // ==================== 失败重试辅助 ====================

    /**
     * 准入拒绝的终态判定：Key 停用 / 模型无后端 → 403/404（不重试）；
     * 其余（会话忙 / 后端满 / 权重轮候 / 竞争）→ 503 排队。
     * <p>
     * 模型不可用是终态：重试不会变出能跑该模型的后端，必须引导客户端改模型而非空转。
     */
    private int terminalRejectionStatus(AdmissionScheduler.Decision decision) {
        if (decision.retryAfterSeconds().isPresent()) {
            return 503;
        }
        String reason = decision.reason();
        if (reason != null && reason.startsWith(AdmissionScheduler.REASON_MODEL_UNAVAILABLE)) {
            return 404;
        }
        return 403;
    }

    /**
     * 从请求体字节提取 {@code model} 字段（Bug8 模型路由 + 计费数据源）。
     * <p>
     * 仅对 JSON 对象体有效；解析失败 / 非对象 / 无 model 字段返回 null
     * （退化为「不限模型 / 不计费」，不影响主链路）。流式注入 stream_options
     * 不改 model 字段，注入前后提取结果一致。
     */
    private String extractModel(byte[] body) {
        if (body == null || body.length == 0) {
            return null;
        }
        try {
            JsonNode root = MAPPER.readTree(body);
            if (root == null || !root.isObject()) {
                return null;
            }
            JsonNode model = root.get("model");
            if (model == null || model.isNull()) {
                return null;
            }
            String text = model.asText();
            return (text == null || text.isBlank()) ? null : text.trim();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 为指定后端构造上游转发请求。
     * <p>
     * 重试时按候选后端逐一重建：各后端的 baseUrl 与上游 Key 可能不同。
     * 头语义与单次转发路径一致：
     * <ul>
     *   <li>会话头透传（仅请求确实携带时）；</li>
     *   <li>上游鉴权用该后端自己的 Key（客户端的 sk-ac-* 不被 vLLM 识别）；</li>
     *   <li>HTTP/1.1 锁定（httpClient 构建时配置，见字段注释）。</li>
     * </ul>
     *
     * @param request   jaravel 请求
     * @param backend   目标后端
     * @param body      请求体字节（已经 stream_options 注入）
     * @param sessionId 会话 id（null 表示请求未携带，不透传）
     * @param path      请求路径
     * @param query     查询串（null / 空白表示无）
     * @return 构造完成的上游请求
     */
    private HttpRequest buildUpstreamRequest(Request request, BackendPool backend, byte[] body,
                                             String sessionId, String path, String query) {
        String targetUrl = trimTrailingSlash(backend.getBaseUrl()) + path
                + (query == null || query.isBlank() ? "" : "?" + query);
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
        // 上游鉴权：使用该后端自己的 Key
        if (backend.hasApiKey()) {
            requestBuilder.header(backend.resolvedAuthHeader(),
                    "Bearer " + backend.getApiKey());
        }
        return requestBuilder.build();
    }

    /**
     * 选择重试后端：排除指定后端后，在其余可用后端中选在途最少者。
     * <p>
     * 选择规则与准入时的后端选择一致（{@code schedulable()} 按 id 升序、
     * 在途最少者优先、平局取前者），但<b>不重新检查准入槽位</b>——本请求的
     * 会话名额与后端槽位在准入时已取得，重试只是换后端转发，重新准入会把
     * 同会话的在途计数多算一次。「可用」指启用且容量大于 0
     * （{@link BackendPool#isUsable()}），Key 等级门槛仍然生效。
     *
     * @param excludeBackendId 刚失败的后端标识（排除；null 表示不排除）
     * @param keyLevel         请求 Key 的等级
     * @return 选中的重试后端；null 表示无剩余可用后端（调用方应放弃重试）
     */
    private BackendPool selectRetryBackend(String excludeBackendId, int keyLevel) {
        return selectRetryBackendExcluding(
                excludeBackendId == null ? java.util.Set.<String>of() : java.util.Set.of(excludeBackendId),
                keyLevel);
    }

    /**
     * 选择重试后端（排除一组后端）。语义同 {@link #selectRetryBackend(String, int)}。
     *
     * @param excludeBackendIds 需排除的后端标识集合
     * @param keyLevel          请求 Key 的等级
     * @return 选中的重试后端；null 表示无剩余可用后端
     */
    private BackendPool selectRetryBackendExcluding(java.util.Set<String> excludeBackendIds, int keyLevel) {
        BackendPool best = null;
        for (BackendPool candidate : backendPoolService.schedulable()) {
            if (!candidate.isUsable() || !candidate.allowsLevel(keyLevel)) {
                continue;
            }
            if (excludeBackendIds.contains(candidate.getBackendId())) {
                continue;
            }
            if (best == null
                    || admissionState.inflightOf(candidate.getBackendId())
                       < admissionState.inflightOf(best.getBackendId())) {
                best = candidate;
            }
        }
        return best;
    }

    /** 重试 INFO 日志：记录原后端、重试序号与失败原因 */
    private void logRetry(BackendPool failed, BackendPool next, int retryAttempt, String reason) {
        log.info("[gateway] 转发失败重试: failedBackend={} retryAttempt={}/{} reason={} → retryBackend={}",
                failed.getBackendId(), retryAttempt, maxRetryAttempts, reason, next.getBackendId());
    }

    /**
     * 指数退避等待：第 i 次重试等待 {@code retryBaseBackoffMillis × 2^(i-1)}
     * （默认配置：第 1 次 500ms、第 2 次 1000ms）。
     *
     * @param retryIndex 重试序号（从 1 起）
     * @return true 表示等待完成；false 表示等待期间被中断
     *         （线程中断位已恢复，调用方应放弃重试）
     */
    private boolean sleepBackoffMillis(int retryIndex) {
        long millis = retryBaseBackoffMillis * (1L << Math.max(0, retryIndex - 1));
        if (millis <= 0) {
            return true;
        }
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 静默关闭（重试放弃时释放上游连接；关闭异常忽略） */
    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignore) {
            // 忽略关闭异常
        }
    }

    // ==================== 工具方法 ====================

    /**
     * 判定请求是否期望流式（SSE）响应。
     * <p>
     * 两个判据，任一命中即为流式：
     * <ol>
     *   <li>请求体 JSON 的 {@code stream} 字段为 {@code true}（OpenAI 协议标准判据）；</li>
     *   <li>请求头 {@code Accept} 含 {@code text/event-stream}。</li>
     * </ol>
     * 判据 1 需要 JSON 解析：仅在 body 含 {@code "stream"} 子串时才走完整解析，
     * 避免对绝大多数非流式请求付出解析成本。解析失败（非法 JSON）返回 false，
     * 按非流式处理——与现状一致，不因记账需求改变准入语义。
     *
     * @param request jaravel 请求
     * @param body    原始请求体字节
     * @return 是否流式请求
     */
    private boolean detectSseRequest(Request request, byte[] body) {
        String accept = request.header("Accept");
        if (accept != null && accept.contains("text/event-stream")) {
            return true;
        }
        if (body == null || body.length == 0) {
            return false;
        }
        String text = new String(body, java.nio.charset.StandardCharsets.UTF_8);
        if (!text.contains("\"stream\"")) {
            return false;
        }
        try {
            JsonNode node = MAPPER.readTree(text);
            JsonNode streamNode = node.get("stream");
            return streamNode != null && streamNode.asBoolean(false);
        } catch (Exception e) {
            // 非法 JSON：按非流式处理（与现状一致），不因记账需求阻断请求
            return false;
        }
    }

    /**
     * 判定请求是否可进精确响应缓存（功能三），并产出缓存键。
     * <p>
     * 三条件缺一不可：
     * <ol>
     *   <li>路径 {@code /v1/chat/completions}（缓存语义只对对话补全成立）；</li>
     *   <li>非流式（复用 {@link #detectSseRequest}：body stream=true 或 Accept SSE 均判流式）；</li>
     *   <li>{@code temperature == 0} 或缺失（缺失时后端默认 0，输出同样可复现）。</li>
     * </ol>
     * 满足则返回 SHA-256 键（{@link ResponseCacheService#computeKey}），否则返回 null。
     *
     * @param request jaravel 请求
     * @param body    原始请求体字节
     * @return 缓存键；不满足缓存条件或解析失败返回 null
     */
    private String computeCacheableKey(Request request, byte[] body) {
        // 条件 1：仅 chat/completions
        String path = request.path();
        if (path == null || !path.endsWith("/v1/chat/completions")) {
            return null;
        }
        // 条件 2：非流式
        if (detectSseRequest(request, body)) {
            return null;
        }
        if (body == null || body.length == 0) {
            return null;
        }
        String bodyText = new String(body, java.nio.charset.StandardCharsets.UTF_8);
        try {
            JsonNode root = MAPPER.readTree(bodyText);
            if (!(root instanceof com.fasterxml.jackson.databind.node.ObjectNode)) {
                return null;
            }
            // 条件 3：temperature == 0 或缺失
            JsonNode temp = root.get("temperature");
            if (temp != null && !temp.isNull()) {
                if (!temp.isNumber() || temp.asDouble() != 0.0) {
                    return null;   // temperature>0（或非数值）：输出不可复现，不缓存
                }
            }
        } catch (Exception e) {
            return null;   // 非法 JSON：不缓存
        }
        return responseCacheService.computeKey(bodyText);
    }

    /**
     * 向流式请求体注入 {@code stream_options: {"include_usage": true}}。
     * <p>
     * OpenAI 协议默认不在流式响应里返回 usage；注入该选项后上游会在最后一块
     * SSE 帧附带 {@code usage}，网关得以逐请求记账（功能一）。客户端已显式传
     * {@code stream_options} 时不覆盖——尊重客户端意图（可能主动关闭 usage）。
     * <p>
     * 解析/注入失败时原样返回 body：记账是增强，绝不因注入失败改变转发语义。
     *
     * @param body 原始请求体字节
     * @return 注入后的请求体字节；无需注入或注入失败时原样返回
     */
    private byte[] injectIncludeUsage(byte[] body) {
        if (body == null || body.length == 0) {
            return body;
        }
        try {
            JsonNode root = MAPPER.readTree(body);
            if (!(root instanceof ObjectNode obj)) {
                return body;   // 非对象 JSON（理论上不会），原样转发
            }
            if (obj.has("stream_options")) {
                return body;   // 客户端已显式指定，尊重其意图
            }
            obj.putObject("stream_options").put("include_usage", true);
            return MAPPER.writeValueAsBytes(obj);
        } catch (Exception e) {
            log.debug("[gateway] 注入 stream_options 失败（原样转发）: {}", e.getMessage());
            return body;
        }
    }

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
     * 解析请求来源 IP（W181 调用流水的「IP」列）。
     * <p>
     * 优先级与 {@link com.weacsoft.aiApiCenter.app.http.controller.LoginController} 的
     * 反代转发头处理一致：{@code X-Forwarded-For} 可能是逗号分隔链（多级代理），
     * 取最左侧 token（客户端侧原始值）；其次 {@code X-Real-IP}；最后
     * {@code remoteAddr}。生产部署在 nginx 反代后，真实客户端 IP 在转发头里。
     * servlet 不可用或全部缺失时返回 null（落库 null，页面显示「—」）。
     */
    private static String resolveClientIp(Request request) {
        try {
            jakarta.servlet.http.HttpServletRequest servletRequest = request.getRequest();
            if (servletRequest == null) {
                return null;
            }
            String xff = servletRequest.getHeader("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                String first = xff.split(",")[0].trim();
                if (!first.isEmpty()) {
                    return first;
                }
            }
            String xri = servletRequest.getHeader("X-Real-IP");
            if (xri != null && !xri.isBlank()) {
                return xri.trim();
            }
            String remote = servletRequest.getRemoteAddr();
            return remote == null || remote.isBlank() ? null : remote.trim();
        } catch (Exception e) {
            log.debug("[gateway] 解析来源 IP 失败（忽略）: {}", e.getMessage());
            return null;
        }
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

    /**
     * chat/completions 请求参数校验（网关入口）：畸形请求直接返回 400，不进准入/限速/转发。
     *
     * <p>OpenAI 兼容网关对明显畸形的请求应在入口就以 {@code invalid_request_error} 拒绝，
     * 而不是透传给后端、由后端兜底成 200。校验四条：空 body、非法 JSON、缺/非法的
     * {@code model}、缺/非数组的 {@code messages}、超上限的 {@code max_tokens}。
     * 只校验 chat/completions——其它 {@code /v1/**} 端点 body 结构不同，避免误伤。
     *
     * @return {@code null} 表示参数合法；非 null 为应直接返回的 400 响应
     */
    private Response validateChatRequest(Request request, byte[] body) {
        String rawPath = request.path();
        if (rawPath == null) {
            return null;
        }
        int q = rawPath.indexOf('?');
        String path = q >= 0 ? rawPath.substring(0, q) : rawPath;
        if (!CHAT_COMPLETIONS_PATH.equals(path)) {
            return null;
        }
        if (body == null || body.length == 0) {
            return invalidRequest("请求体为空");
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(body);
        } catch (Exception e) {
            return invalidRequest("请求体不是合法 JSON");
        }
        if (root == null || !root.isObject()) {
            return invalidRequest("请求体必须是 JSON 对象");
        }
        JsonNode model = root.get("model");
        if (model == null || !model.isTextual() || model.asText().isBlank()) {
            return invalidRequest("缺少或非法的 model 参数");
        }
        JsonNode messages = root.get("messages");
        if (messages == null || !messages.isArray()) {
            return invalidRequest("缺少或非法的 messages 参数");
        }
        JsonNode maxTokens = root.get("max_tokens");
        if (maxTokens != null && maxTokens.isNumber() && maxTokens.asLong() > MAX_MAX_TOKENS) {
            return invalidRequest("max_tokens 超过上限");
        }
        return null;
    }

    /** OpenAI 兼容的 400 参数错误体：{@code invalid_request_error} */
    private static Response invalidRequest(String message) {
        ResponseBuilder.RawResponse raw = ResponseBuilder.raw()
                .status(400)
                .contentType("application/json;charset=utf-8");
        raw.body("{\"error\":{\"message\":\"" + message
                + "\",\"type\":\"invalid_request_error\"}}");
        return raw;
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
     *   <li>Key 已停用 → 403（终态）；</li>
     *   <li>请求模型无任何后端承载 → 404（终态，引导换模型）；</li>
     *   <li>其余（后端槽位已满、等级不足、槽位竞争）→ 429，
     *       附 {@code X-Queue-Reason} 便于诊断，但不带 {@code Retry-After}——
     *       与普通网关的忙时语义一致，客户端可自行决定退避节奏。</li>
     * </ul>
     */
    private Response rejected(AdmissionScheduler.Decision decision) {
        String reason = decision.reason();
        if (AdmissionScheduler.REASON_KEY_DISABLED.equals(reason)) {
            return ResponseBuilder.error(403, reason);
        }
        // 模型无后端承载：终态 404——重试不会变出能跑该模型的后端，
        // 引导客户端换模型而不是空转排队。
        if (reason != null && reason.startsWith(AdmissionScheduler.REASON_MODEL_UNAVAILABLE)) {
            return ResponseBuilder.raw()
                    .status(404)
                    .contentType("application/json;charset=utf-8")
                    .header("X-Queue-Reason", "model_unavailable")
                    .body("{\"error\":{\"message\":" + jsonStr(reason)
                            + ",\"type\":\"model_unavailable\",\"code\":\"model_unavailable\"}}");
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
     * 限速拒绝响应（功能二）：{@code 429 + Retry-After}。
     * <p>
     * 复用 {@link #busy} 的响应结构（错误体 + Retry-After + ASCII 诊断头）。
     * 响应体的 {@code code} 为触发的限制类型（rpm / tpm / quota），
     * 便于客户端与运维区分具体阈值；message 为中文说明（UTF-8 体，安全）。
     *
     * @param limitResult {@link RateLimitService#check} 的拒绝结果
     * @return 429 响应
     */
    private Response rateLimited(RateLimitService.RateLimitResult limitResult) {
        int seconds = Math.max(1, limitResult.retryAfterSeconds());
        String code = limitResult.limitType() == null ? "rate_limited" : limitResult.limitType();
        ResponseBuilder.RawResponse raw = ResponseBuilder.raw()
                .status(429)
                .contentType("application/json;charset=utf-8")
                .header("Retry-After", String.valueOf(seconds))
                .header("X-Queue-Reason", code);
        raw.body("{\"error\":{\"message\":\"" + limitResult.reason() + "\",\"type\":\"rate_limited\","
                + "\"code\":\"" + code + "\"}}");
        return raw;
    }

    /**
     * 忙时响应：{@code 503 + Retry-After}（文档 §4.5），仅用于携带 {@code x-session-id} 的请求。
     */
    private Response busy(AdmissionScheduler.Decision decision) {
        var retryAfter = decision.retryAfterSeconds();
        if (retryAfter.isEmpty()) {
            // 终态（Key 停用 / 模型无后端）：403/404，不引导客户端重试
            String reason = decision.reason();
            if (reason != null && reason.startsWith(AdmissionScheduler.REASON_MODEL_UNAVAILABLE)) {
                ResponseBuilder.RawResponse raw = ResponseBuilder.raw()
                        .status(404)
                        .contentType("application/json;charset=utf-8")
                        .header("X-Queue-Reason", "model_unavailable");
                raw.body("{\"error\":{\"message\":\"" + asciiReason(reason)
                        + "\",\"type\":\"model_unavailable\",\"code\":\"model_unavailable\"}}");
                return raw;
            }
            return ResponseBuilder.error(403, reason);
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
        if (reason.contains("承载模型")) {
            return "model_unavailable";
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

    /** W216 P2-1：把任意字符串安全转义为 JSON 字符串字面量（含外层引号），防止用户输入破坏 JSON 结构 */
    private static String jsonStr(String s) {
        if (s == null) {
            return "\"\"";
        }
        try {
            return MAPPER.writeValueAsString(s);
        } catch (Exception e) {
            return "\"\"";
        }
    }

    /** W199：GET /v1/models 按 Key 等级与上下文上限返回聚合后的可见模型清单 */
    private Response modelsResponse(ApiKey apiKey) {
        if (modelVisibilityService == null) {
            return ResponseBuilder.error(503, "模型目录不可用");
        }
        try {
            java.util.List<java.util.Map<String, Object>> data = modelVisibilityService.visibleModelsFor(apiKey);
            java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
            body.put("object", "list");
            body.put("data", data);
            return ResponseBuilder.raw()
                    .status(200)
                    .contentType("application/json;charset=utf-8")
                    .body(MAPPER.writeValueAsString(body));
        } catch (Exception e) {
            log.error("[models] 构建可见模型清单失败", e);
            return ResponseBuilder.error(500, "模型目录读取失败");
        }
    }
}
