package com.weacsoft.aiApiCenter;

import com.sun.net.httpserver.HttpServer;
import com.weacsoft.aiApiCenter.app.scheduler.AdmissionState;
import com.weacsoft.aiApiCenter.app.service.ApiKeyService;
import com.weacsoft.aiApiCenter.app.service.BackendPoolService;
import com.weacsoft.aiApiCenter.app.service.ResponseCacheService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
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
 * 失败自动重试端到端测试（转发链路重试语义）。
 * <p>
 * 验证目标：上游 5xx / 连接类失败时自动换健康后端重试（最多 2 次、指数退避），
 * 重试不重复占准入槽位；4xx 不重试直接透传；流式仅在向客户端写出首字节之前可重试。
 * <p>
 * 后端选择确定性依据：{@code BackendPool.schedulable()} 按自增主键 id 升序返回，
 * 重试选后端在「在途最少」平局时取列表前者——因此先创建的后端必然首先被选中。
 * 两个后端 id 固定为 {@code retry-a} / {@code retry-b}，且 A 先于 B 创建，
 * 保证原始尝试与首次重试的目标后端确定。
 * <p>
 * 用例的退避等待不做计时断言（默认 500ms/1000ms，计时脆弱且拖慢测试），
 * 以各后端的实际命中次数断言重试路径。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@org.springframework.test.context.ActiveProfiles("test")
class OpenAiGatewayRetryTest {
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

    @Autowired
    private javax.sql.DataSource dataSource;

    @LocalServerPort
    private int port;

    /** 后端 A（先创建，id 升序在前）：按用例配置为 500 / 400 / SSE / 正常 */
    private HttpServer backendA;
    /** 后端 B：正常返回，用作重试目标 */
    private HttpServer backendB;
    private String backendBUrl;

    /** 流式异常断连用例的手写 HTTP server（关闭时发 RST） */
    private ServerSocket rstSocket;
    private Thread rstThread;

    private final List<Long> createdKeyIds = new ArrayList<>();
    private final List<Long> createdBackendIds = new ArrayList<>();

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .version(java.net.http.HttpClient.Version.HTTP_1_1)
            .build();

    private final AtomicInteger hitsA = new AtomicInteger();
    private final AtomicInteger hitsB = new AtomicInteger();

    @BeforeEach
    void startBackends() throws Exception {
        admissionState.reset();
        // 响应缓存单例跨用例共享：不清缓存会让相同请求命中缓存回放，绕过上游与重试链路
        responseCacheService.clear();
        // 测试库跨测试类共享：前一个测试类留下的后端/Key 记录会污染本类的后端选择
        // 与容量计算。每用例启动前清空业务表，确保本类从干净状态开始。
        cleanBusinessTables();
        hitsA.set(0);
        hitsB.set(0);

        backendA = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backendA.setExecutor(Executors.newFixedThreadPool(4));
        backendB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backendB.setExecutor(Executors.newFixedThreadPool(4));
        String backendAUrl = "http://127.0.0.1:" + backendA.getAddress().getPort();
        backendBUrl = "http://127.0.0.1:" + backendB.getAddress().getPort();

        // A 先创建：自增 id 更小，schedulable() 升序列表在前 → 原始尝试必打 A
        var poolA = backendPoolService.create("retry-a", "retry-a", backendAUrl, 2, "/health");
        createdBackendIds.add(poolA.getId());
        var poolB = backendPoolService.create("retry-b", "retry-b", backendBUrl, 2, "/health");
        createdBackendIds.add(poolB.getId());

        // 注册 /health 端点：HealthCheckScheduler 定期探测，未注册则探测 Read timed out
        // → 后端被标记失败 → selectRetryBackend 找不到可用后端 → 请求挂起
        registerHealthEndpoint(backendA);
        registerHealthEndpoint(backendB);

        // 启动监听：HttpServer.create 只创建不启动，必须调 start() 才开始接受连接。
        // 未启动时所有请求（含 /health 探测与转发）都 Read timed out。
        backendA.start();
        backendB.start();
    }

    @AfterEach
    void stopBackends() {
        admissionState.reset();
        responseCacheService.clear();
        // stop(1) 强制关闭在途连接；stop(0) 只停 listener 不关连接，
        // RST/连接被拒用例留下的半开连接会让下一个用例的 send 挂起。
        if (backendA != null) {
            backendA.stop(1);
        }
        if (backendB != null) {
            backendB.stop(1);
        }
        stopRstServer();
        createdKeyIds.forEach(id -> apiKeyService.delete(id));
        createdBackendIds.forEach(id -> backendPoolService.delete(id));
        createdKeyIds.clear();
        createdBackendIds.clear();
    }

    // ---------------- 后端行为（按用例配置） ----------------

    /**
     * 注册 /health 健康检查端点（返回 200）。
     * <p>
     * {@code backendPoolService.create} 的 healthPath 默认 /health，
     * HealthCheckScheduler 定期探测该路径。若后端未注册 /health context，
     * HttpServer 无 handler 匹配 → 探测 Read timed out → 后端被标记失败 →
     * 网关 {@code selectRetryBackend} 找不到可用后端 → 请求挂起。
     */
    private void registerHealthEndpoint(HttpServer server) {
        try {
            server.removeContext("/health");
        } catch (IllegalArgumentException ignored) {
            // 首次注册时路径不存在
        }
        server.createContext("/health", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("ok".getBytes(StandardCharsets.UTF_8));
            }
        });
    }

    /** A 恒返回 500（可重试失败）。 */
    private void backendAReturns500() {
        resetChatContext(backendA);
        backendA.createContext("/v1/chat/completions", exchange -> {
            hitsA.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"error\":{\"message\":\"A 内部错误\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
    }

    /** A 恒返回 400（客户端错误，不可重试）。 */
    private void backendAReturns400() {
        resetChatContext(backendA);
        backendA.createContext("/v1/chat/completions", exchange -> {
            hitsA.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"error\":{\"message\":\"A 参数错误\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(400, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
    }

    /** B 恒返回 200（重试目标）。 */
    private void backendBReturns200() {
        resetChatContext(backendB);
        backendB.createContext("/v1/chat/completions", exchange -> {
            hitsB.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"id\":\"chatcmpl-retry\",\"choices\":[{\"message\":{\"content\":\"ok\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
    }

    /** B 恒返回 500（重试耗尽用例：两个后端都失败）。 */
    private void backendBReturns500() {
        resetChatContext(backendB);
        backendB.createContext("/v1/chat/completions", exchange -> {
            hitsB.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"error\":{\"message\":\"B 内部错误\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
    }

    /** B 返回 SSE 流（流式重试目标）。 */
    private void backendBReturnsSse() {
        resetChatContext(backendB);
        backendB.createContext("/v1/chat/completions", exchange -> {
            hitsB.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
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

    /**
     * A 启动手写 HTTP server：收到请求后返回 SSE 响应头 + 第一个 chunk，
     * 随即以 {@code SO_LINGER=0} 关闭连接（发出 RST）。
     * <p>
     * HttpServer 正常关闭对已 flush 的 chunked 流只会让客户端读到 EOF——
     * 那是「流正常结束」而非失败，无法触发首字节后的失败分支。
     * RST 才使 {@code InputStream.read} 抛 IOException（流失败）。
     *
     * @return 已绑定的端口（调用方把后端 A 的 baseUrl 指向它）
     */
    private int startRstServerOnA() throws IOException {
        ServerSocket server = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"));
        rstSocket = server;
        rstThread = new Thread(() -> {
            try (Socket accepted = server.accept()) {
                accepted.setSoLinger(true, 0);   // 关闭时发 RST 而非 FIN
                InputStream in = accepted.getInputStream();
                // 读到请求头结束（空行）。body 可能未发完，不深究——
                // 网关的 send 已在响应头到达时返回。
                byte[] buf = new byte[8192];
                int read;
                while ((read = in.read(buf)) != -1) {
                    String soFar = new String(buf, 0, read, StandardCharsets.UTF_8);
                    if (soFar.contains("\r\n\r\n")) {
                        break;   // 请求头已完整
                    }
                }
                OutputStream out = accepted.getOutputStream();
                hitsA.incrementAndGet();
                out.write(("HTTP/1.1 200 OK\r\n"
                        + "Content-Type: text/event-stream\r\n"
                        + "Transfer-Encoding: chunked\r\n"
                        + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                byte[] chunk = "data: {\"chunk\":0}\n\n".getBytes(StandardCharsets.UTF_8);
                out.write((Integer.toHexString(chunk.length) + "\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(chunk);
                out.write("\r\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                // 等待网关真正消费首块（wroteToClient 置位）后再 RST。
                // 不等待则全量测试时 RST 可能先于网关 read 到达，网关在 wroteToClient=false
                // 状态下进入「首字节前失败重试」分支，换到 B 拿到完整 SSE，断言不稳定。
                // sleep 200ms 足够网关完成首次 read+write+flush（本地回环毫秒级）。
                try { Thread.sleep(200); } catch (InterruptedException ignored) { }
                // accepted 关闭时因 setSoLinger(true,0) 发 RST：网关 read 抛 IOException，
                // 但 wroteToClient 已为 true → 补发 SSE 错误帧 + 结束块 + [DONE]（不重试）。
            } catch (IOException ignored) {
                // 客户端可能已断开
            }
        }, "rst-backend");
        rstThread.setDaemon(true);
        rstThread.start();
        return server.getLocalPort();
    }

    /** 停止手写 RST server（关闭监听与在途连接）。 */
    private void stopRstServer() {
        if (rstSocket != null) {
            try {
                rstSocket.close();
            } catch (IOException ignored) {
            }
            rstSocket = null;
        }
        if (rstThread != null) {
            try {
                rstThread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            rstThread = null;
        }
    }

    /** 清除指定 server 的 /v1/chat/completions 旧 context（首次未注册时抛 IAE，忽略）。 */
    private void resetChatContext(HttpServer server) {
        try {
            server.removeContext("/v1/chat/completions");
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

    private HttpResponse<String> post(String apiKey, String sessionId, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/v1/chat/completions"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body == null ? VALID_BODY : body));
        if (apiKey != null) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
        if (sessionId != null) {
            builder.header("x-session-id", sessionId);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    // ==================== 用例 ====================

    @Test
    @DisplayName("上游 5xx：自动换后端重试并成功（A 打 1 次、B 打 1 次）")
    void retriesOn5xxAndSucceeds() throws Exception {
        backendAReturns500();
        backendBReturns200();
        var key = newKey("retry-5xx");

        HttpResponse<String> response = post(key.plaintext(), "retry-sess-1", VALID_BODY);

        assertThat(response.statusCode()).as("重试到健康后端应 200").isEqualTo(200);
        assertThat(response.body()).contains("chatcmpl-retry");
        assertThat(hitsA.get()).as("A 只应被打 1 次（失败后不再回退）").isEqualTo(1);
        assertThat(hitsB.get()).as("B 应被打 1 次（重试目标）").isEqualTo(1);
    }

    @Test
    @DisplayName("两个后端都 5xx：重试 2 次耗尽后原样透传 500（共转发 3 次）")
    void exhaustsRetriesAndPasses5xxThrough() throws Exception {
        backendAReturns500();
        backendBReturns500();
        var key = newKey("retry-耗尽");

        HttpResponse<String> response = post(key.plaintext(), "retry-sess-2", VALID_BODY);

        assertThat(response.statusCode()).as("重试耗尽应透传上游 500").isEqualTo(500);
        assertThat(response.body()).contains("内部错误");
        // 转发共 3 次：原始 1 次 + 重试 2 次。第 1 次重试排除 A 选 B；
        // 第 2 次重试排除 B——A/B 在途相同（平局取 id 升序前者）又回到 A。
        assertThat(hitsA.get() + hitsB.get()).as("总转发应为 3 次").isEqualTo(3);
        assertThat(hitsA.get()).as("A 应被打 2 次（原始 + 第 2 次重试）").isEqualTo(2);
        assertThat(hitsB.get()).as("B 应被打 1 次（第 1 次重试）").isEqualTo(1);
    }

    @Test
    @DisplayName("上游 4xx：不重试直接透传（B 命中 0 次）")
    void doesNotRetry4xx() throws Exception {
        backendAReturns400();
        backendBReturns200();
        var key = newKey("retry-4xx");

        HttpResponse<String> response = post(key.plaintext(), "retry-sess-3", VALID_BODY);

        assertThat(response.statusCode()).as("400 应原样透传").isEqualTo(400);
        assertThat(response.body()).contains("参数错误");
        assertThat(hitsA.get()).as("A 应被打 1 次").isEqualTo(1);
        assertThat(hitsB.get()).as("4xx 不触发重试，B 不应被调用").isEqualTo(0);
    }

    @Test
    @DisplayName("流式：首字节前失败（send 阶段 5xx）可重试，重试后完整透传 SSE")
    void streamRetriesBeforeFirstByte() throws Exception {
        backendAReturns500();
        backendBReturnsSse();
        var key = newKey("retry-流式前");

        HttpResponse<String> response = post(key.plaintext(), "retry-sess-stream",
                VALID_STREAM_BODY);

        assertThat(response.statusCode()).as("重试后应 200").isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElse(""))
                .contains("text/event-stream");
        assertThat(response.body())
                .as("B 的完整 SSE 流应到达客户端")
                .contains("chunk\":0").contains("chunk\":1").contains("chunk\":2").contains("[DONE]");
        assertThat(hitsA.get()).as("A 只应被打 1 次").isEqualTo(1);
        assertThat(hitsB.get()).as("B 应被打 1 次").isEqualTo(1);
    }

    @Test
    @DisplayName("流式：首字节写出后失败不重试（B 命中 0 次，客户端收到部分流）")
    void streamDoesNotRetryAfterFirstByte() throws Exception {
        // 先把 A 的 HttpServer 停掉（释放端口），改用 RST server 接管：
        // 该用例要制造「首字节已写出后的流失败」，HttpServer 正常关闭给不了 RST。
        // stop(1) 强制关闭在途连接，避免残留连接挂起后续用例的 send。
        backendA.stop(1);
        int rstPort = startRstServerOnA();
        long backendAId = backendPoolService.schedulable().stream()
                .filter(b -> "retry-a".equals(b.getBackendId()))
                .findFirst().orElseThrow().getId();
        backendPoolService.update(backendAId, null, "http://127.0.0.1:" + rstPort,
                null, null, null);
        var key = newKey("retry-流式后");

        HttpResponse<String> response = post(key.plaintext(), "retry-sess-stream2",
                VALID_STREAM_BODY);

        // 首字节已写出：失败不再重试，客户端收到已写出的部分流（chunk:0），
        // 网关补发明确 SSE 错误帧 + 带 finish_reason 的结束块 + [DONE]，
        // 避免客户端报 "Stream ended without finish_reason"。
        assertThat(response.statusCode()).as("响应头已发出，状态应为 200").isEqualTo(200);
        assertThat(response.body()).as("已写出的首块应到达客户端").contains("chunk\":0");
        assertThat(response.body()).as("应补发上游中断错误帧").contains("upstream_stream_interrupted");
        assertThat(response.body()).as("应补发带 finish_reason 的结束块").contains("finish_reason");
        assertThat(response.body()).as("应补发 [DONE] 终结标记").contains("[DONE]");
        assertThat(hitsA.get()).as("A 应被打 1 次").isEqualTo(1);
        assertThat(hitsB.get()).as("首字节后失败不重试，B 不应被调用").isEqualTo(0);
    }

    @Test
    @DisplayName("连接类失败（连接被拒）：自动重试换后端成功")
    void retriesOnConnectionFailure() throws Exception {
        // A 换成一个「绑定后立即关闭」的端口：connect 得到 RST（连接被拒），
        // HttpClient send 抛 ConnectException（IOException 子类）——与真实
        // 「vLLM 进程挂掉/端口未监听」语义一致，且失败是毫秒级的。
        // stop(1) 强制关闭在途连接，避免残留连接挂起后续用例的 send。
        backendA.stop(1);
        ServerSocket dead = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"));
        int deadPort = dead.getLocalPort();
        dead.close();   // 关闭监听：此后 connect 该端口即被拒
        long backendAId = backendPoolService.schedulable().stream()
                .filter(b -> "retry-a".equals(b.getBackendId()))
                .findFirst().orElseThrow().getId();
        backendPoolService.update(backendAId, null, "http://127.0.0.1:" + deadPort,
                null, null, null);
        backendBReturns200();
        var key = newKey("retry-连接");

        HttpResponse<String> response = post(key.plaintext(), "retry-sess-conn", VALID_BODY);

        assertThat(response.statusCode()).as("重试到健康后端应 200").isEqualTo(200);
        assertThat(response.body()).contains("chatcmpl-retry");
        assertThat(hitsB.get()).as("B 应被打 1 次（重试目标）").isEqualTo(1);
    }
}
