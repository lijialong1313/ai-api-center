package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.model.ApiKey;
import com.weacsoft.aiApiCenter.app.model.RequestLog;
import com.weacsoft.aiApiCenter.app.scheduler.AdmissionState;
import com.weacsoft.aiApiCenter.app.service.ApiKeyService;
import com.weacsoft.aiApiCenter.app.service.BackendPoolService;
import com.weacsoft.aiApiCenter.app.service.RateLimitService;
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
 * 功能二（每 Key 日 token 配额 + RPM/TPM 限速）端到端测试。
 * <p>
 * 验证四条链路：
 * <ol>
 *   <li>RPM 超限：60 秒窗口内请求数达上限后，后续请求 429 + Retry-After，
 *       且埋点为 REJECTED（不占准入槽位）；</li>
 *   <li>TPM 超限：窗口内 token 累计达上限后，后续请求 429；</li>
 *   <li>日配额超限：当日 token 累计达配额后，后续请求 429；</li>
 *   <li>三阈值全 0（不限）：连续请求全部放行，行为与改动前一致。</li>
 * </ol>
 * 上游用进程内 {@link HttpServer} 模拟（响应含 usage，token 记账链路完整）。
 * 限速计数器是进程内单例，用例间用 {@link RateLimitService#resetForTest()} 隔离。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@org.springframework.test.context.ActiveProfiles("test")
class RateLimitQuotaTest {
    private static final String VALID_BODY = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
    private static final String VALID_STREAM_BODY = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"stream\":true}";

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private BackendPoolService backendPoolService;

    @Autowired
    private AdmissionState admissionState;

    @Autowired
    private RateLimitService rateLimitService;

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

    /** 上游收到的请求计数：RPM 用例验证「请求确实到达上游」的次数 */
    private final AtomicInteger upstreamHits = new AtomicInteger();

    /**
     * 上游 handler 线程池：与 HttpServer 同生命周期，@AfterEach 显式关闭。
     * <p>
     * 原先用 {@code Executors.newFixedThreadPool(4)} 默认线程工厂——非守护线程，
     * 且不 shutdown 就永不退出，JVM 退出被拖住（测试进程挂起风险）。
     */
    private java.util.concurrent.ExecutorService upstreamExecutor;

    @BeforeEach
    void startUpstream() throws Exception {
        admissionState.reset();
        rateLimitService.resetForTest();
        // 功能三引入进程内缓存单例：本类用例以「同一请求重复发送」为手段，
        // 缓存键只看影响输出的参数（相同请求体跨请求命中），回放会绕过限速
        // 检查与上游计数——本类验证限速语义，禁用缓存隔离（ResponseCacheTest
        // 已单独验证缓存链路）。
        responseCacheService.clear();
        responseCacheService.setEnabled(false);
        upstreamHits.set(0);
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstreamExecutor = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "rl-upstream");
            t.setDaemon(true);   // 守护线程：即使漏 shutdown 也不拖住 JVM 退出
            return t;
        });
        upstream.setExecutor(upstreamExecutor);
        // 上游行为：非流式 JSON，含 usage（prompt=10, completion=5，total=15）。
        // 注册与 HttpServer 创建在同一方法内，避免两个 @BeforeEach 的顺序依赖。
        upstream.createContext("/v1/chat/completions", exchange -> {
            upstreamHits.incrementAndGet();
            byte[] body = ("{\"id\":\"chatcmpl-rl\",\"choices\":[{\"message\":{\"content\":\"hi\"}}],"
                    + "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        upstream.start();

        // 等待上游套接字真正可接受连接：HttpServer.start() 返回时 bind 已完成，
        // 但偶发 Windows 上首次连接仍可能 RST（表现为 ConnectException → 网关 502）。
        // 轻量探测一次（忽略失败，最多重试 10 次 × 50ms），消除该环境性抖动。
        waitForUpstreamReady();

        var pool = backendPoolService.create("rate-limit-gpu", "rate-limit",
                "http://127.0.0.1:" + upstream.getAddress().getPort(), 8, "/health");
        createdBackendIds.add(pool.getId());
    }

    /** 轮询等待上游可连接（最多 ~500ms）：消除 HttpServer 启动后首连 RST 的环境抖动 */
    private void waitForUpstreamReady() {
        int urlPort = upstream.getAddress().getPort();
        for (int i = 0; i < 10; i++) {
            try (java.net.Socket socket = new java.net.Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", urlPort), 100);
                return;   // 可连接
            } catch (Exception ignore) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        // 10 次仍不可连：放弃等待，让测试自然暴露问题（不掩盖故障）
    }

    @AfterEach
    void stopUpstream() {
        admissionState.reset();
        rateLimitService.resetForTest();
        responseCacheService.clear();
        responseCacheService.setEnabled(true);
        if (upstream != null) {
            upstream.stop(0);
        }
        if (upstreamExecutor != null) {
            upstreamExecutor.shutdownNow();
            upstreamExecutor = null;
        }
        createdKeyIds.forEach(id -> apiKeyService.delete(id));
        createdBackendIds.forEach(id -> backendPoolService.delete(id));
        createdKeyIds.clear();
        createdBackendIds.clear();
    }

    /** 新建 Key（不限配额与限速），登记 id 供清理。 */
    private ApiKeyService.CreatedKey newKey(String label) {
        ApiKeyService.CreatedKey created = apiKeyService.create(label, 5);
        createdKeyIds.add(created.key().getId());
        return created;
    }

    /** 新建带阈值的 Key（功能二 create 全量重载）。 */
    private ApiKeyService.CreatedKey newKeyWithLimits(String label, int quotaTokens, int rpmLimit, int tpmLimit) {
        ApiKeyService.CreatedKey created = apiKeyService.create(label, 5, 0, 1, null,
                quotaTokens, rpmLimit, tpmLimit);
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

    /** 该 Key 最近一条 REJECTED 日志的 HTTP 状态（无则 null）。 */
    private Integer latestRejectedStatus(Long apiKeyId) {
        return RequestLog.self().newQuery()
                .where("api_key_id", "=", apiKeyId)
                .where("outcome", "=", "REJECTED")
                .orderBy("id", gaarason.database.appointment.OrderBy.DESC)
                .limit(1)
                .get()
                .toObjectList()
                .stream()
                .map(RequestLog::getHttpStatus)
                .findFirst()
                .orElse(null);
    }

    private static final String BODY = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

    // ==================== 测试用例 ====================

    @Test
    @DisplayName("RPM 超限：窗口内请求数达上限后返回 429 + Retry-After，埋点 REJECTED")
    void rpmLimitRejectsWithRetryAfter() throws Exception {
        // RPM=2：前两次放行，第三次超限
        var key = newKeyWithLimits("rl-rpm", 0, 2, 0);

        HttpResponse<String> first = post("/v1/chat/completions", key.plaintext(), "rl-sess-rpm", BODY);
        HttpResponse<String> second = post("/v1/chat/completions", key.plaintext(), "rl-sess-rpm", BODY);
        assertThat(first.statusCode()).as("第 1 次应放行").isEqualTo(200);
        assertThat(second.statusCode()).as("第 2 次应放行").isEqualTo(200);

        HttpResponse<String> third = post("/v1/chat/completions", key.plaintext(), "rl-sess-rpm", BODY);
        assertThat(third.statusCode()).as("第 3 次应触发 RPM 429").isEqualTo(429);
        assertThat(third.headers().firstValue("Retry-After"))
                .as("429 应携带 Retry-After")
                .isPresent()
                .get()
                .isEqualTo("60");
        assertThat(third.body()).as("错误体应含 rate_limited 与 rpm 类型").contains("rate_limited").contains("rpm");
        // 超限请求不应到达上游（上游只收到 2 次）
        assertThat(upstreamHits.get()).as("超限请求不应转发到上游").isEqualTo(2);
        // 埋点：REJECTED + 429
        assertThat(latestRejectedStatus(key.key().getId())).as("应有 REJECTED 埋点 429").isEqualTo(429);
    }

    @Test
    @DisplayName("TPM 超限：窗口内 token 累计达上限后返回 429")
    void tpmLimitRejectsWhenWindowTokensExhausted() throws Exception {
        // 注入窗口累计 token = 15（= 每请求 15 × tpmLimit=15 的 1 条记录），tpmLimit=15
        var key = newKeyWithLimits("rl-tpm", 0, 0, 15);
        rateLimitService.injectWindowTokensForTest(key.key().getId(), 15);

        HttpResponse<String> response = post("/v1/chat/completions", key.plaintext(), "rl-sess-tpm", BODY);

        assertThat(response.statusCode()).as("TPM 超限应 429").isEqualTo(429);
        assertThat(response.headers().firstValue("Retry-After")).isPresent().get().isEqualTo("60");
        assertThat(response.body()).contains("rate_limited").contains("tpm");
        assertThat(upstreamHits.get()).as("超限请求不应转发到上游").isEqualTo(0);
        assertThat(latestRejectedStatus(key.key().getId())).as("应有 REJECTED 埋点").isEqualTo(429);
    }

    @Test
    @DisplayName("日配额超限：当日 token 累计达配额后返回 429")
    void dailyQuotaRejectsWhenExhausted() throws Exception {
        // 注入当日累计 token = 100（配额 100），日配额已用尽
        var key = newKeyWithLimits("rl-quota", 100, 0, 0);
        rateLimitService.injectDailyTokensForTest(key.key().getId(), 100);

        HttpResponse<String> response = post("/v1/chat/completions", key.plaintext(), "rl-sess-quota", BODY);

        assertThat(response.statusCode()).as("日配额用尽应 429").isEqualTo(429);
        assertThat(response.headers().firstValue("Retry-After")).isPresent().get().isEqualTo("3600");
        assertThat(response.body()).contains("rate_limited").contains("quota");
        assertThat(upstreamHits.get()).as("超限请求不应转发到上游").isEqualTo(0);
        assertThat(latestRejectedStatus(key.key().getId())).as("应有 REJECTED 埋点").isEqualTo(429);
    }

    @Test
    @DisplayName("三阈值全 0（不限）：连续请求全部放行，行为与改动前一致")
    void zeroLimitsAllowEverything() throws Exception {
        var key = newKey("rl-不限");

        for (int i = 0; i < 5; i++) {
            HttpResponse<String> response = post("/v1/chat/completions", key.plaintext(), "rl-sess-zero", BODY);
            assertThat(response.statusCode()).as("第 %d 次应放行（不限）", i + 1).isEqualTo(200);
        }

        assertThat(upstreamHits.get()).as("5 次请求都应到达上游").isEqualTo(5);
        // 无 REJECTED 埋点
        assertThat(latestRejectedStatus(key.key().getId())).as("不应有 REJECTED 埋点").isNull();
    }

    @Test
    @DisplayName("正常请求后日配额累计生效：配额 15 时两次请求后第三次超限")
    void dailyQuotaAccumulatesAcrossRequests() throws Exception {
        // 配额 15：每次请求 total=15，第 1 次放行后累计 15，第 2 次即超限
        var key = newKeyWithLimits("rl-quota-acc", 15, 0, 0);

        HttpResponse<String> first = post("/v1/chat/completions", key.plaintext(), "rl-sess-acc", BODY);
        assertThat(first.statusCode()).as("第 1 次应放行").isEqualTo(200);

        HttpResponse<String> second = post("/v1/chat/completions", key.plaintext(), "rl-sess-acc", BODY);
        assertThat(second.statusCode()).as("累计达配额后第 2 次应 429").isEqualTo(429);
        assertThat(second.body()).contains("quota");
        assertThat(upstreamHits.get()).as("只有第 1 次到达上游").isEqualTo(1);
    }

    @Test
    @DisplayName("ApiKey 模型三字段往返：create 带阈值 → 落库 → get 读回一致")
    void quotaFieldsRoundTrip() {
        var created = apiKeyService.create("rl-roundtrip", 5, 0, 1, null, 12345, 30, 9000);
        createdKeyIds.add(created.key().getId());

        ApiKey saved = apiKeyService.get(created.key().getId());
        assertThat(saved).isNotNull();
        assertThat(saved.getQuotaTokens()).as("quota_tokens 应往返 12345").isEqualTo(12345);
        assertThat(saved.getRpmLimit()).as("rpm_limit 应往返 30").isEqualTo(30);
        assertThat(saved.getTpmLimit()).as("tpm_limit 应往返 9000").isEqualTo(9000);

        // 负值归一为 0
        ApiKeyService.CreatedKey neg = apiKeyService.create("rl-neg", 5, 0, 1, null, -1, -2, -3);
        createdKeyIds.add(neg.key().getId());
        ApiKey negSaved = apiKeyService.get(neg.key().getId());
        assertThat(negSaved.getQuotaTokens()).as("负配额应归一 0").isEqualTo(0);
        assertThat(negSaved.getRpmLimit()).as("负 RPM 应归一 0").isEqualTo(0);
        assertThat(negSaved.getTpmLimit()).as("负 TPM 应归一 0").isEqualTo(0);
    }

    @Test
    @DisplayName("update 三阈值：null=不改语义，改后生效")
    void updateKeepsNullSemantics() {
        var created = apiKeyService.create("rl-update", 5, 0, 1, null, 100, 10, 200);
        createdKeyIds.add(created.key().getId());

        // 只改名称与 RPM，配额与 TPM 传 null（不改）
        apiKeyService.update(created.key().getId(), "rl-update-改名", null, null, null, null,
                null, 50, null);

        ApiKey saved = apiKeyService.get(created.key().getId());
        assertThat(saved.getLabel()).as("名称应已改").isEqualTo("rl-update-改名");
        assertThat(saved.getQuotaTokens()).as("quota 传 null 应保持 100").isEqualTo(100);
        assertThat(saved.getRpmLimit()).as("RPM 应已改为 50").isEqualTo(50);
        assertThat(saved.getTpmLimit()).as("TPM 传 null 应保持 200").isEqualTo(200);
    }

    @Test
    @DisplayName("缓存命中也要过限速：配额耗尽后同 prompt 命中缓存仍应 429（中危回归）")
    void cacheHitStillEnforcesRateLimit() throws Exception {
        // 本类默认关闭缓存（避免限速用例互相污染），本用例显式开启以覆盖缓存命中路径。
        responseCacheService.clear();
        responseCacheService.setEnabled(true);

        // BODY 无 temperature（视为 0，满足缓存条件）；配额 100，每次 total=15。
        var key = newKeyWithLimits("rl-cache-limit", 100, 0, 0);

        // 第 1 次：放行并写入缓存（MISS）
        HttpResponse<String> first = post("/v1/chat/completions", key.plaintext(), "rl-sess-cache", BODY);
        assertThat(first.statusCode()).as("第 1 次应放行").isEqualTo(200);
        assertThat(first.headers().firstValue("X-Cache")).as("第 1 次应为 MISS").isEmpty();
        assertThat(upstreamHits.get()).as("第 1 次应到达上游").isEqualTo(1);

        // 把日配额打满（100/100），模拟配额耗尽
        rateLimitService.injectDailyTokensForTest(key.key().getId(), 100);

        // 第 2 次：同 prompt 会命中缓存，但配额已耗尽，必须 429 而非 X-Cache: HIT
        HttpResponse<String> second = post("/v1/chat/completions", key.plaintext(), "rl-sess-cache", BODY);
        assertThat(second.statusCode()).as("配额耗尽后即使命中缓存也应 429").isEqualTo(429);
        assertThat(second.body()).as("错误体应含 quota").contains("quota");
        assertThat(second.headers().firstValue("X-Cache"))
                .as("被限速拒绝时不应标记 X-Cache: HIT")
                .isEmpty();
        assertThat(upstreamHits.get()).as("被拒请求不应到达上游，仍只 1 次").isEqualTo(1);
        assertThat(latestRejectedStatus(key.key().getId())).as("应有 REJECTED 埋点 429").isEqualTo(429);
    }
}
