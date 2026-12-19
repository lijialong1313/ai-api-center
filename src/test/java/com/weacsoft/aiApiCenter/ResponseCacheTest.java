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
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 功能三（精确响应缓存）端到端测试。
 * <p>
 * 验证四条链路：
 * <ol>
 *   <li>相同请求（非流式 + temperature=0）第二次命中缓存：X-Cache: HIT，
 *       上游只收到 1 次请求；</li>
 *   <li>不同 temperature 不命中（各自独立缓存，第二次仍 MISS）；</li>
 *   <li>流式请求不缓存（即使参数相同）；</li>
 *   <li>开关关闭时不缓存（全部 MISS）。</li>
 * </ol>
 * 缓存是进程内单例，用例间用 {@link ResponseCacheService#clear()} 隔离；
 * 开关状态在用例内显式设置并恢复，避免跨用例泄漏。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@org.springframework.test.context.ActiveProfiles("test")
class ResponseCacheTest {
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

    /** 上游收到的请求计数：验证「命中缓存时上游不再被调用」 */
    private final AtomicInteger upstreamHits = new AtomicInteger();

    @BeforeEach
    void startUpstream() throws Exception {
        admissionState.reset();
        responseCacheService.clear();
        responseCacheService.setEnabled(true);
        upstreamHits.set(0);
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.setExecutor(Executors.newFixedThreadPool(4));
        // 上游行为：非流式 JSON（id 固定，便于断言「回放的是同一份响应」）
        upstream.createContext("/v1/chat/completions", exchange -> {
            upstreamHits.incrementAndGet();
            byte[] body = ("{\"id\":\"chatcmpl-cache\",\"choices\":[{\"message\":{\"content\":\"cached-hi\"}}],"
                    + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        upstream.start();

        var pool = backendPoolService.create("cache-gpu", "cache",
                "http://127.0.0.1:" + upstream.getAddress().getPort(), 4, "/health");
        createdBackendIds.add(pool.getId());
    }

    @AfterEach
    void stopUpstream() {
        admissionState.reset();
        responseCacheService.clear();
        responseCacheService.setEnabled(true);   // 恢复默认开关，不泄漏到其他用例
        if (upstream != null) {
            upstream.stop(0);
        }
        createdKeyIds.forEach(id -> apiKeyService.delete(id));
        createdBackendIds.forEach(id -> backendPoolService.delete(id));
        createdKeyIds.clear();
        createdBackendIds.clear();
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

    // ==================== 测试用例 ====================

    @Test
    @DisplayName("相同请求第二次命中缓存：X-Cache: HIT，上游只收到 1 次")
    void identicalRequestHitsCache() throws Exception {
        var key = newKey("cache-hit");
        // temperature=0（显式），非流式
        String payload = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"temperature\":0}";

        HttpResponse<String> first = post("/v1/chat/completions", key.plaintext(), "cache-sess-1", payload);
        assertThat(first.statusCode()).as("第 1 次应放行").isEqualTo(200);
        assertThat(first.headers().firstValue("X-Cache"))
                .as("第 1 次应为 MISS（无 X-Cache 头）")
                .isEmpty();
        assertThat(upstreamHits.get()).as("第 1 次应到达上游").isEqualTo(1);

        HttpResponse<String> second = post("/v1/chat/completions", key.plaintext(), "cache-sess-1", payload);
        assertThat(second.statusCode()).as("第 2 次应 200").isEqualTo(200);
        assertThat(second.headers().firstValue("X-Cache"))
                .as("第 2 次应命中缓存 X-Cache: HIT")
                .isPresent()
                .get()
                .isEqualTo("HIT");
        assertThat(second.body()).as("回放体应与首次一致").isEqualTo(first.body());
        assertThat(upstreamHits.get()).as("命中缓存时上游不应再被调用").isEqualTo(1);
        assertThat(responseCacheService.hitCount()).as("命中计数应 ≥1").isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("不同 temperature 不命中：temperature=0 与 temperature=1 各自独立")
    void differentTemperatureDoesNotHit() throws Exception {
        var key = newKey("cache-temp");
        String payloadT0 = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"temperature\":0}";
        String payloadT1 = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"temperature\":1}";

        HttpResponse<String> t0 = post("/v1/chat/completions", key.plaintext(), "cache-sess-2", payloadT0);
        assertThat(t0.statusCode()).isEqualTo(200);
        assertThat(t0.headers().firstValue("X-Cache")).isEmpty();

        // temperature=1 不满足缓存条件：即使 messages/model 相同，也不命中、不写缓存
        HttpResponse<String> t1 = post("/v1/chat/completions", key.plaintext(), "cache-sess-2", payloadT1);
        assertThat(t1.statusCode()).as("temperature=1 应正常放行").isEqualTo(200);
        assertThat(t1.headers().firstValue("X-Cache"))
                .as("temperature=1 不应命中缓存")
                .isEmpty();
        assertThat(upstreamHits.get()).as("两次都应到达上游").isEqualTo(2);

        // temperature=0 再发一次：应命中（首请求已写缓存）
        HttpResponse<String> t0Again = post("/v1/chat/completions", key.plaintext(), "cache-sess-2", payloadT0);
        assertThat(t0Again.headers().firstValue("X-Cache"))
                .as("temperature=0 重发应命中")
                .isPresent()
                .get()
                .isEqualTo("HIT");
        assertThat(upstreamHits.get()).as("命中时上游不再被调用").isEqualTo(2);
    }

    @Test
    @DisplayName("流式请求不缓存：即使参数满足其他条件，流式一律 MISS")
    void streamingIsNotCached() throws Exception {
        var key = newKey("cache-stream");
        String payload = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"temperature\":0,\"stream\":true}";

        HttpResponse<String> first = post("/v1/chat/completions", key.plaintext(), "cache-sess-3", payload);
        assertThat(first.statusCode()).as("流式第 1 次应放行").isEqualTo(200);
        assertThat(first.headers().firstValue("X-Cache")).isEmpty();

        HttpResponse<String> second = post("/v1/chat/completions", key.plaintext(), "cache-sess-3", payload);
        assertThat(second.statusCode()).as("流式第 2 次应放行").isEqualTo(200);
        assertThat(second.headers().firstValue("X-Cache"))
                .as("流式请求不应命中缓存")
                .isEmpty();
        assertThat(upstreamHits.get()).as("两次流式都应到达上游").isEqualTo(2);
    }

    @Test
    @DisplayName("开关关闭时不缓存：全部 MISS，上游每次都收到请求")
    void disabledCacheNeverHits() throws Exception {
        responseCacheService.setEnabled(false);
        var key = newKey("cache-off");
        String payload = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"temperature\":0}";

        HttpResponse<String> first = post("/v1/chat/completions", key.plaintext(), "cache-sess-4", payload);
        assertThat(first.statusCode()).isEqualTo(200);

        HttpResponse<String> second = post("/v1/chat/completions", key.plaintext(), "cache-sess-4", payload);
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(second.headers().firstValue("X-Cache"))
                .as("开关关闭时不应命中")
                .isEmpty();
        assertThat(upstreamHits.get()).as("开关关闭时两次都应到达上游").isEqualTo(2);
    }

    @Test
    @DisplayName("temperature 缺失视为 0：可缓存可命中（后端默认 0 语义）")
    void missingTemperatureIsCacheable() throws Exception {
        var key = newKey("cache-default-temp");
        String payload = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

        HttpResponse<String> first = post("/v1/chat/completions", key.plaintext(), "cache-sess-5", payload);
        assertThat(first.statusCode()).isEqualTo(200);

        HttpResponse<String> second = post("/v1/chat/completions", key.plaintext(), "cache-sess-5", payload);
        assertThat(second.headers().firstValue("X-Cache"))
                .as("temperature 缺失应可缓存并命中")
                .isPresent()
                .get()
                .isEqualTo("HIT");
        assertThat(upstreamHits.get()).as("命中时上游不再被调用").isEqualTo(1);
    }

    @Test
    @DisplayName("缓存键对 messages 敏感：不同 messages 不命中")
    void differentMessagesDoNotHit() throws Exception {
        var key = newKey("cache-msg");
        String payloadA = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"A\"}],\"temperature\":0}";
        String payloadB = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"B\"}],\"temperature\":0}";

        post("/v1/chat/completions", key.plaintext(), "cache-sess-6", payloadA);
        HttpResponse<String> b = post("/v1/chat/completions", key.plaintext(), "cache-sess-6", payloadB);
        assertThat(b.headers().firstValue("X-Cache"))
                .as("不同 messages 不应命中")
                .isEmpty();
        assertThat(upstreamHits.get()).as("两次都应到达上游").isEqualTo(2);
    }
}