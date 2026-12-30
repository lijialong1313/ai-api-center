package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.scheduler.AdmissionState;
import com.weacsoft.aiApiCenter.app.service.ApiKeyService;
import com.weacsoft.aiApiCenter.app.service.BackendPoolService;
import com.weacsoft.aiApiCenter.app.service.ResponseCacheService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code /v1/**} 网关端到端测试。
 * <p>
 * 其余测试类验证调度决策，这里验证整条链路：
 * 真实 HTTP 请求 → 路由 → 鉴权 → 准入 → 转发到上游 → 响应回传。
 * <p>
 * 上游用进程内 {@link HttpServer} 模拟 vLLM，可控制其返回内容
 * （正常 JSON / SSE 流 / 500 / 慢响应），用于验证流式透传与错误透传。
 * <p>
 * 网关把 {@code /v1/<path>} 原样转发到上游的同一路径，因此各测试通过重设
 * {@code /v1/chat/completions} 的 context 来切换上游行为，不新建其他路径。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@org.springframework.test.context.ActiveProfiles("test")
class OpenAiGatewayEndToEndTest {
    private static final String VALID_BODY = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
    private static final String VALID_STREAM_BODY = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"stream\":true}";

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private BackendPoolService backendPoolService;

    /**
     * 准入状态是单例，测试之间必须显式重置，否则上一个用例残留的会话与槽位
     * 会让下一个用例拿到 503。
     */
    @Autowired
    private AdmissionState admissionState;

    @Autowired
    private ResponseCacheService responseCacheService;

    @Autowired
    private javax.sql.DataSource dataSource;

    @org.springframework.boot.test.web.server.LocalServerPort
    private int port;

    private HttpServer upstream;
    private final List<Long> createdKeyIds = new ArrayList<>();
    private final List<Long> createdBackendIds = new ArrayList<>();

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    /** 上游收到的最后一次请求，用于断言内容确实被转发 */
    private final AtomicReference<String> lastUpstreamBody = new AtomicReference<>();
    private final AtomicReference<String> lastUpstreamPath = new AtomicReference<>();
    private final AtomicReference<String> lastUpstreamSessionHeader = new AtomicReference<>();

    @BeforeEach
    void startUpstream() throws Exception {
        admissionState.reset();
        // 功能三引入进程内缓存单例：本类多个用例发送相同请求（如匿名 429 的
        // 占槽请求与探测请求），不清缓存会被缓存回放绕过上游与准入埋点。
        responseCacheService.clear();
        // 测试库跨测试类共享：前一个测试类留下的后端/Key 记录会污染本类的后端选择
        // 与容量计算。每用例启动前清空业务表，确保本类从干净状态开始。
        cleanBusinessTables();
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.setExecutor(Executors.newFixedThreadPool(4));
        upstreamReturnsJson();
        upstream.start();

        var pool = backendPoolService.create("e2e-gpu", "e2e",
                "http://127.0.0.1:" + upstream.getAddress().getPort(), 2, "/health");
        createdBackendIds.add(pool.getId());
    }

    // ---------------- 上游行为切换 ----------------

    /** 默认：返回一段 OpenAI 风格的 JSON。 */
    private void upstreamReturnsJson() {
        resetChatContext();
        upstream.createContext("/v1/chat/completions", exchange -> {
            lastUpstreamBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            lastUpstreamPath.set(exchange.getRequestURI().getPath());
            lastUpstreamSessionHeader.set(exchange.getRequestHeaders().getFirst("x-session-id"));
            byte[] body = "{\"id\":\"chatcmpl-test\",\"choices\":[{\"message\":{\"content\":\"hi\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
    }

    /** 返回 SSE 流（chunked，边发边 flush）。 */
    private void upstreamReturnsSse() {
        resetChatContext();
        upstream.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);   // 0 = chunked，长度未知
            try (OutputStream out = exchange.getResponseBody()) {
                for (int i = 0; i < 3; i++) {
                    out.write(("data: {\"chunk\":" + i + "}\n\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        });
    }

    /** 返回 500。 */
    private void upstreamReturns500() {
        resetChatContext();
        upstream.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"error\":{\"message\":\"upstream internal error\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
    }

    /** 慢响应：用于占用会话，制造在途请求。 */
    private void upstreamIsSlow(long millis) {
        resetChatContext();
        upstream.createContext("/v1/chat/completions", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                Thread.sleep(millis);
                byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            } catch (Exception ignored) {
            }
        });
    }

    @AfterEach
    void stopUpstream() {
        admissionState.reset();
        responseCacheService.clear();
        if (upstream != null) {
            upstream.stop(0);
        }
        createdKeyIds.forEach(id -> apiKeyService.delete(id));
        createdBackendIds.forEach(id -> backendPoolService.delete(id));
        createdKeyIds.clear();
        createdBackendIds.clear();
    }

    /**
     * 清除 /v1/chat/completions 的旧 context。
     * <p>
     * {@code HttpServer.removeContext} 对不存在的路径会抛
     * {@code IllegalArgumentException}，首次调用时该路径尚未注册，需忽略该异常。
     */
    private void resetChatContext() {
        try {
            upstream.removeContext("/v1/chat/completions");
        } catch (IllegalArgumentException ignored) {
            // 该路径尚不存在
        }
    }

    /**
     * 清空业务表数据（保留 schema 与 migrations 表）。
     * <p>
     * 测试库跨测试类共享，前一个测试类留下的后端/Key 记录会污染本类的后端选择
     * 与容量计算。每用例启动前调用，确保本类从干净状态开始。
     */
    private void cleanBusinessTables() {
        // admin_users 不清：AdminBaseIntegrationTest 创建的 admin 账号被
        // PortalIntegrationTest 等后续测试类依赖（测试顺序耦合），删了会破坏隔离。
        String[] tables = {"api_keys", "backend_pools", "settings",
                           "access_requests", "request_logs"};
        try (java.sql.Connection conn = dataSource.getConnection();
             java.sql.Statement stmt = conn.createStatement()) {
            for (String table : tables) {
                try {
                    stmt.executeUpdate("DELETE FROM " + table);
                } catch (Exception ignored) {
                    // 表可能不存在（首次启动 schema 未建好），忽略
                }
            }
        } catch (Exception ignored) {
            // 连接失败不影响测试运行
        }
    }

    private ApiKeyService.CreatedKey newKey(String label) {
        ApiKeyService.CreatedKey created = apiKeyService.create(label, 5);
        createdKeyIds.add(created.key().getId());
        return created;
    }

    private String gatewayUrl(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    private HttpResponse<String> post(String path, String apiKey, String sessionId, String body)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(gatewayUrl(path)))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body == null ? VALID_BODY : body));
        if (apiKey != null) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
        if (sessionId != null) {
            builder.header("x-session-id", sessionId);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    // ==================== 正常转发 ====================

    @Test
    @DisplayName("合法 Key + session-id：转发到上游并原样返回结果")
    void forwardsToUpstreamAndReturnsBody() throws Exception {
        var key = newKey("e2e-正常");
        String payload = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}";

        HttpResponse<String> response =
                post("/v1/chat/completions", key.plaintext(), "e2e-sess-1", payload);

        assertThat(response.statusCode()).as("应转发成功").isEqualTo(200);
        assertThat(response.body()).as("应原样返回上游 body").contains("chatcmpl-test");
        assertThat(lastUpstreamPath.get()).as("请求应到达上游").isEqualTo("/v1/chat/completions");
        assertThat(lastUpstreamBody.get()).as("请求体应原样转发").isEqualTo(payload);
        assertThat(lastUpstreamSessionHeader.get()).as("session 头应透传给上游")
                .isEqualTo("e2e-sess-1");
    }

    @Test
    @DisplayName("SSE 流式响应可被完整透传（含 [DONE]）")
    void streamsSseResponseThrough() throws Exception {
        upstreamReturnsSse();
        var key = newKey("e2e-流式");

        HttpResponse<String> response =
                post("/v1/chat/completions", key.plaintext(), "e2e-sess-stream", VALID_STREAM_BODY);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElse(""))
                .as("SSE 的 Content-Type 应保留").contains("text/event-stream");
        assertThat(response.body())
                .as("三个 chunk 与结束标记都应到达客户端")
                .contains("chunk\":0").contains("chunk\":1").contains("chunk\":2").contains("[DONE]");
    }

    @Test
    @DisplayName("上游 5xx 原样透传")
    void passesUpstreamErrorStatusThrough() throws Exception {
        upstreamReturns500();
        var key = newKey("e2e-错误");

        HttpResponse<String> response =
                post("/v1/chat/completions", key.plaintext(), "e2e-sess-boom", VALID_BODY);

        assertThat(response.statusCode()).as("上游 500 应原样透传").isEqualTo(500);
        assertThat(response.body()).contains("upstream internal error");
    }

    // ==================== 鉴权与会话校验 ====================

    @Test
    @DisplayName("缺少 API Key 返回 401")
    void missingApiKeyReturns401() throws Exception {
        assertThat(post("/v1/chat/completions", null, "sess", VALID_BODY).statusCode()).isEqualTo(401);
    }

    @Test
    @DisplayName("无效 API Key 返回 401")
    void invalidApiKeyReturns401() throws Exception {
        assertThat(post("/v1/chat/completions", "sk-ac-not-a-real-key", "sess", VALID_BODY).statusCode())
                .isEqualTo(401);
    }

    @Test
    @DisplayName("不带 x-session-id：有空槽时按普通网关转发（不再 400），且不把该头传给上游")
    void anonymousNoSessionIdForwardsWhenSlotFree() throws Exception {
        var key = newKey("e2e-匿名");
        String payload = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

        HttpResponse<String> response = post("/v1/chat/completions", key.plaintext(), null, payload);

        assertThat(response.statusCode()).as("匿名请求有空槽应直接放行").isEqualTo(200);
        assertThat(response.body()).contains("chatcmpl-test");
        assertThat(lastUpstreamSessionHeader.get())
                .as("请求未携带 x-session-id，上游不应收到该头").isNull();
    }

    @Test
    @DisplayName("不带 x-session-id：槽位已满时返回 429（不进排队、无 Retry-After）")
    void anonymousNoSessionIdGets429WhenFull() throws Exception {
        upstreamIsSlow(1500);
        var key = newKey("e2e-匿名满");

        // 后端容量 2：用两个不同会话的慢请求占满全部槽位
        Thread h1 = new Thread(() -> {
            try { post("/v1/chat/completions", key.plaintext(), "fill-a", VALID_BODY); }
            catch (Exception ignored) { }
        });
        Thread h2 = new Thread(() -> {
            try { post("/v1/chat/completions", key.plaintext(), "fill-b", VALID_BODY); }
            catch (Exception ignored) { }
        });
        h1.start();
        h2.start();
        Thread.sleep(600);   // 等待两者都进入转发并占用槽位

        HttpResponse<String> response = post("/v1/chat/completions", key.plaintext(), null, VALID_BODY);

        assertThat(response.statusCode()).as("槽位满的匿名请求应快速失败 429").isEqualTo(429);
        assertThat(response.headers().firstValue("Retry-After"))
                .as("429 不引导排队重试").isNotPresent();
        assertThat(response.headers().firstValue("X-Queue-Reason"))
                .as("附带诊断原因").contains("backend_full");
        assertThat(response.body()).contains("rate_limited");

        h1.join(6000);
        h2.join(6000);
    }

    // ==================== 忙时 503 + Retry-After ====================

    @Test
    @DisplayName("同会话并发：后到者收到 503 + Retry-After（不是 429）")
    void concurrentSameSessionGets503WithRetryAfter() throws Exception {
        upstreamIsSlow(1200);
        var key = newKey("e2e-503");

        // 先发一个请求占用该会话（异步，不等待返回）
        Thread holder = new Thread(() -> {
            try {
                post("/v1/chat/completions", key.plaintext(), "e2e-busy-sess", VALID_BODY);
            } catch (Exception ignored) {
            }
        });
        holder.start();
        Thread.sleep(400);   // 等待其进入转发阶段

        HttpResponse<String> second =
                post("/v1/chat/completions", key.plaintext(), "e2e-busy-sess", VALID_BODY);

        assertThat(second.statusCode())
                .as("同会话并发应返回 503（文档 §9.2 第 2 条：不使用 429）")
                .isEqualTo(503);
        var retryAfterHeader = second.headers().firstValue("Retry-After");
        assertThat(retryAfterHeader)
                .as("应携带 Retry-After 头").isPresent();
        assertThat(Integer.parseInt(retryAfterHeader.orElse("0")))
                .as("Retry-After 应为正数秒").isGreaterThan(0);

        holder.join(6000);
    }

    @Test
    @DisplayName("Key 会话并发上限 2：同会话第二个请求不再 503，直接放行")
    void concurrentSameSessionPassesWhenConcurrencyIsTwo() throws Exception {
        upstreamIsSlow(1500);
        var created = newKey("e2e-并发2");
        // 后台把该 Key 的会话并发上限从 1 调到 2（DSH 首请求场景：主请求 + 自动起标题）
        apiKeyService.update(created.key().getId(), null, null, null, null, 2);

        Thread holder = new Thread(() -> {
            try {
                post("/v1/chat/completions", created.plaintext(), "e2e-cc2-sess", VALID_BODY);
            } catch (Exception ignored) {
            }
        });
        holder.start();
        Thread.sleep(400);   // 等待其进入转发阶段，占用该会话的一个名额

        HttpResponse<String> second =
                post("/v1/chat/completions", created.plaintext(), "e2e-cc2-sess", VALID_BODY);

        assertThat(second.statusCode())
                .as("会话在途 1 < 上限 2，第二个请求应放行 200")
                .isEqualTo(200);

        holder.join(8000);
    }

    @Test
    @DisplayName("不同会话可并行进入（会话锁只锁同一会话）")
    void differentSessionsCanRunConcurrently() throws Exception {
        upstreamIsSlow(600);
        var key = newKey("e2e-并行");

        // 两个不同 session 同时打，后端容量 2，两个都应放行
        Thread a = new Thread(() -> {
            try {
                post("/v1/chat/completions", key.plaintext(), "sess-A", VALID_BODY);
            } catch (Exception ignored) {
            }
        });
        a.start();
        Thread.sleep(200);
        HttpResponse<String> b = post("/v1/chat/completions", key.plaintext(), "sess-B", VALID_BODY);
        a.join(6000);

        assertThat(b.statusCode())
                .as("不同会话之间不应互相阻塞").isEqualTo(200);
    }

    // ==================== 畸形请求参数校验（400） ====================

    /**
     * 参数校验在鉴权之后、缓存与准入之前执行，因此这里用合法 Key 通过鉴权，
     * 再把 body 换成各种畸形 payload，断言统一返回 400 OpenAI 兼容错误体。
     * 畸形请求不会占用槽位、也不会被缓存回放。
     */
    private void assertInvalidRequest(String malformedBody, int expectedStatus) throws Exception {
        var key = newKey("e2e-畸形");
        HttpResponse<String> response =
                post("/v1/chat/completions", key.plaintext(), "e2e-invalid-sess", malformedBody);
        assertThat(response.statusCode()).as("畸形请求应返回 " + expectedStatus).isEqualTo(expectedStatus);
        if (expectedStatus == 400) {
            assertThat(response.body()).as("应返回 OpenAI 兼容错误体")
                    .contains("invalid_request_error");
        }
        assertThat(lastUpstreamPath.get()).as("畸形请求不应转发到上游").isNull();
    }

    private void assertInvalidRequest(String malformedBody) throws Exception {
        assertInvalidRequest(malformedBody, 400);
    }

    @Test
    @DisplayName("参数校验：空 body 返回 400，且不转发上游")
    void emptyBodyReturns400() throws Exception {
        assertInvalidRequest("");
    }

    @Test
    @DisplayName("非法 JSON：GatewayBodyValidationFilter 前置拦截返回 400 invalid_request_error（不再 500）")
    void malformedJsonReturns400() throws Exception {
        // W200 D1：jaravel vendor 的 RequestFactory.handleJsonRequest 会在进 Controller 前
        // 把 body 解析为 Map，非法 JSON 抛异常变 500。GatewayBodyValidationFilter
        // （HIGHEST_PRECEDENCE+1）在请求进框架前读完 body，非法 JSON / 非对象直接
        // 400 invalid_request_error，Controller 的 validateChatRequest 根本来不及执行。
        assertInvalidRequest("not-a-json", 400);
    }

    @Test
    @DisplayName("顶层非对象 JSON：GatewayBodyValidationFilter 前置拦截返回 400（不再 500）")
    void nonObjectBodyReturns400() throws Exception {
        // 同上：[] 不是 JSON 对象，过滤器直接 400，不再透传 vendor 解析的 500。
        assertInvalidRequest("[]", 400);
    }

    @Test
    @DisplayName("参数校验：缺 model 返回 400")
    void missingModelReturns400() throws Exception {
        assertInvalidRequest("{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
    }

    @Test
    @DisplayName("参数校验：messages 非数组返回 400")
    void messagesNotArrayReturns400() throws Exception {
        assertInvalidRequest("{\"model\":\"qwen\",\"messages\":\"not-an-array\"}");
    }

    @Test
    @DisplayName("参数校验：max_tokens 超上限返回 400")
    void maxTokensOverLimitReturns400() throws Exception {
        assertInvalidRequest("{\"model\":\"qwen\","
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                + "\"max_tokens\":99999999999999}");
    }
}
