package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.model.RequestLog;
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
 * 功能一（逐请求 token 用量记账）端到端测试。
 * <p>
 * 验证三条链路：
 * <ol>
 *   <li>非流式请求：上游响应 JSON 的 {@code usage} 字段被解析并落库到
 *       {@code request_logs.prompt_tokens / completion_tokens}；</li>
 *   <li>流式请求：网关在转发前注入 {@code stream_options.include_usage=true}，
 *       上游最后一块 SSE 帧的 usage 被解析落库；</li>
 *   <li>上游未返回 usage：记账为 0，不影响请求放行。</li>
 * </ol>
 * 上游用进程内 {@link HttpServer} 模拟，与 {@link OpenAiGatewayEndToEndTest} 同一模式。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@org.springframework.test.context.ActiveProfiles("test")
class TokenUsageAccountingTest {
    private static final String VALID_BODY = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
    private static final String VALID_STREAM_BODY = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"stream\":true}";

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private BackendPoolService backendPoolService;

    @Autowired
    private AdmissionState admissionState;

    @Autowired
    private ResponseCacheService responseCacheService;

    @org.springframework.boot.test.web.server.LocalServerPort
    private int port;

    private HttpServer upstream;
    private final List<Long> createdKeyIds = new ArrayList<>();
    private final List<Long> createdBackendIds = new ArrayList<>();

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    /** 上游收到的最后一次请求体，用于断言 stream_options 注入 */
    private final AtomicReference<String> lastUpstreamBody = new AtomicReference<>();

    @BeforeEach
    void startUpstream() throws Exception {
        admissionState.reset();
        // 功能三引入进程内缓存单例：本类用例发送相同请求验证记账，
        // 不清缓存会被缓存回放绕过上游与埋点（与 ResponseCacheTest 隔离同理）。
        responseCacheService.clear();
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.setExecutor(Executors.newFixedThreadPool(4));
        upstream.start();

        var pool = backendPoolService.create("token-usage-gpu", "token-usage",
                "http://127.0.0.1:" + upstream.getAddress().getPort(), 2, "/health");
        createdBackendIds.add(pool.getId());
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

    // ---------------- 上游行为切换 ----------------

    private void resetChatContext() {
        try {
            upstream.removeContext("/v1/chat/completions");
        } catch (IllegalArgumentException ignored) {
            // 该路径尚不存在
        }
    }

    /** 非流式：响应 JSON 含 usage（prompt_tokens=10, completion_tokens=5）。 */
    private void upstreamReturnsJsonWithUsage() {
        resetChatContext();
        upstream.createContext("/v1/chat/completions", exchange -> {
            lastUpstreamBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = ("{\"id\":\"chatcmpl-usage\",\"choices\":[{\"message\":{\"content\":\"hi\"}}],"
                    + "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
    }

    /** 非流式：响应 JSON 不含 usage（上游未返回）。 */
    private void upstreamReturnsJsonWithoutUsage() {
        resetChatContext();
        upstream.createContext("/v1/chat/completions", exchange -> {
            lastUpstreamBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = "{\"id\":\"chatcmpl-nousage\",\"choices\":[{\"message\":{\"content\":\"hi\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
    }

    /** 流式：SSE 最后一块帧含 usage（模拟 include_usage 生效）。 */
    private void upstreamReturnsSseWithUsage() {
        resetChatContext();
        upstream.createContext("/v1/chat/completions", exchange -> {
            lastUpstreamBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("data: {\"chunk\":0}\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                out.write(("data: {\"chunk\":1,\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":3,"
                        + "\"total_tokens\":10}}\n\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        });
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

    /** 取该 Key 最近一条 ADMITTED 日志（按 id 倒序首条）。 */
    private RequestLog latestAdmittedLog(Long apiKeyId) {
        return RequestLog.self().newQuery()
                .where("api_key_id", "=", apiKeyId)
                .where("outcome", "=", RequestLog.OUTCOME_ADMITTED)
                .orderBy("id", gaarason.database.appointment.OrderBy.DESC)
                .limit(1)
                .get()
                .toObjectList()
                .stream()
                .findFirst()
                .orElse(null);
    }

    // ==================== 测试用例 ====================

    @Test
    @DisplayName("非流式请求：usage 解析落库（prompt=10, completion=5）")
    void nonStreamingUsageIsRecorded() throws Exception {
        upstreamReturnsJsonWithUsage();
        var key = newKey("tok-非流式");

        HttpResponse<String> response = post("/v1/chat/completions", key.plaintext(), "tok-sess-1",
                "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("chatcmpl-usage");

        RequestLog log = latestAdmittedLog(key.key().getId());
        assertThat(log).as("应有 ADMITTED 日志").isNotNull();
        assertThat(log.getPromptTokens()).as("prompt_tokens 应落库 10").isEqualTo(10);
        assertThat(log.getCompletionTokens()).as("completion_tokens 应落库 5").isEqualTo(5);
    }

    @Test
    @DisplayName("上游未返回 usage：记账为 0，不影响放行")
    void missingUsageRecordsZero() throws Exception {
        upstreamReturnsJsonWithoutUsage();
        var key = newKey("tok-无usage");

        HttpResponse<String> response = post("/v1/chat/completions", key.plaintext(), "tok-sess-2",
                VALID_BODY);

        assertThat(response.statusCode()).as("无 usage 不应阻断请求").isEqualTo(200);

        RequestLog log = latestAdmittedLog(key.key().getId());
        assertThat(log).isNotNull();
        assertThat(log.getPromptTokens()).as("无 usage 记 0").isEqualTo(0);
        assertThat(log.getCompletionTokens()).as("无 usage 记 0").isEqualTo(0);
    }

    @Test
    @DisplayName("流式请求：注入 include_usage 并解析最后一块 SSE 的 usage")
    void streamingUsageIsInjectedAndRecorded() throws Exception {
        upstreamReturnsSseWithUsage();
        var key = newKey("tok-流式");

        HttpResponse<String> response = post("/v1/chat/completions", key.plaintext(), "tok-sess-3",
                VALID_STREAM_BODY);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("[DONE]");

        // 断言网关注入了 stream_options.include_usage=true
        assertThat(lastUpstreamBody.get())
                .as("流式请求应注入 stream_options.include_usage=true")
                .contains("stream_options")
                .contains("include_usage");

        RequestLog log = latestAdmittedLog(key.key().getId());
        assertThat(log).as("应有 ADMITTED 日志").isNotNull();
        assertThat(log.getPromptTokens()).as("流式 prompt_tokens 应落库 7").isEqualTo(7);
        assertThat(log.getCompletionTokens()).as("流式 completion_tokens 应落库 3").isEqualTo(3);
    }

    @Test
    @DisplayName("非流式请求不注入 stream_options（body 原样转发）")
    void nonStreamingDoesNotInjectStreamOptions() throws Exception {
        upstreamReturnsJsonWithUsage();
        var key = newKey("tok-不注入");
        String payload = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

        post("/v1/chat/completions", key.plaintext(), "tok-sess-4", payload);

        assertThat(lastUpstreamBody.get())
                .as("非流式请求体应原样转发，不注入 stream_options")
                .isEqualTo(payload);
    }
}