package com.weacsoft.aiApiCenter;

import com.sun.net.httpserver.HttpServer;
import com.weacsoft.aiApiCenter.app.model.BackendPool;
import com.weacsoft.aiApiCenter.app.service.BackendPoolService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 后端冒烟测试（真实短提示 + 非空内容校验）与流式中断终止帧回归测试。
 * <p>
 * 上游用进程内 {@link HttpServer} 模拟，不依赖真实 GPU 服务与数据库。
 */
class BackendSmokeTest {

    private HttpServer upstream;
    private final AtomicReference<String> receivedBody = new AtomicReference<>();
    private final AtomicReference<String> receivedAuth = new AtomicReference<>();
    private final AtomicReference<String> receivedUpgrade = new AtomicReference<>();
    private final AtomicReference<String> receivedH2Settings = new AtomicReference<>();

    @BeforeEach
    void setUp() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    }

    @AfterEach
    void tearDown() {
        if (upstream != null) {
            upstream.stop(0);
        }
    }

    private BackendPool pool() {
        BackendPool pool = new BackendPool();
        pool.setBaseUrl("http://127.0.0.1:" + upstream.getAddress().getPort());
        pool.setApiKey("smoke-test-key");
        return pool;
    }

    @Test
    @DisplayName("h2c 复现基准：未锁 HTTP/1.1 的 JDK HttpClient 对明文 http 会发 Upgrade: h2c（证明修复方向）")
    void unversionedClientOffersH2cUpgrade() throws Exception {
        registerChatContext(200,
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"OK\"}}]}", 0);

        // 对照组：默认（HTTP_2）客户端，不锁版本——JDK 对明文 http 先试 h2c 升级
        java.net.http.HttpClient defaultClient = java.net.http.HttpClient.newBuilder().build();
        java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create("http://127.0.0.1:"
                        + upstream.getAddress().getPort() + "/v1/chat/completions"))
                .header("Content-Type", "application/json")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                        "{\"model\":\"x\",\"messages\":[]}", StandardCharsets.UTF_8))
                .build();
        defaultClient.send(request,
                java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        assertThat(receivedUpgrade.get())
                .as("默认客户端应发出 h2c 升级探测（复现 uvicorn body=None 的根因路径）")
                .isEqualTo("h2c");
    }

    private void registerChatContext(int status, String responseBody, long delayMillis) {
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (InputStream is = exchange.getRequestBody()) {
                receivedBody.set(new String(is.readAllBytes(), StandardCharsets.UTF_8));
            }
            receivedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            receivedUpgrade.set(exchange.getRequestHeaders().getFirst("Upgrade"));
            receivedH2Settings.set(exchange.getRequestHeaders().getFirst("HTTP2-Settings"));
            if (delayMillis > 0) {
                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] bytes = responseBody == null ? new byte[0] : responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            } else {
                exchange.close();
            }
        });
        upstream.start();
    }

    @Test
    @DisplayName("smokeTest：真实短提示返回非空内容 → 成功，detail 含回复摘要与耗时，请求体与鉴权正确")
    void smokeTestSucceedsWithRealContent() {
        registerChatContext(200,
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"OK\"}}]}", 0);
        BackendPoolService service = new BackendPoolService(null);

        BackendPoolService.ModelTestResult result = service.smokeTest(pool(), "qwen-test");

        assertThat(result.ok()).isTrue();
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.detail()).contains("冒烟通过");
        assertThat(result.detail()).contains("回复：OK");
        assertThat(result.detail()).contains("ms");
        assertThat(receivedBody.get()).contains("请只回复 OK");
        assertThat(receivedBody.get()).contains("\"max_tokens\":256");
        assertThat(receivedBody.get()).contains("\"stream\":false");
        assertThat(receivedAuth.get()).isEqualTo("Bearer smoke-test-key");
    }

    @Test
    @DisplayName("smokeTest：推理模型需足够 max_tokens，预算不足时 content 为空属假阴性（qwen4 回归）")
    void smokeTestReasoningModelNeedsEnoughMaxTokens() {
        upstream.createContext("/v1/chat/completions", exchange -> {
            String req;
            try (InputStream is = exchange.getRequestBody()) {
                req = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }
            receivedBody.set(req);
            // 模拟 qwen4：思考过程先占满 16 token，预算 >= 256 才输出正文 OK
            int budget = Integer.parseInt(req.replaceAll(".*\"max_tokens\":(\\d+).*", "$1"));
            String resp = budget < 256
                    ? "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null},"
                      + "\"finish_reason\":\"length\"}],\"usage\":{\"completion_tokens\":"
                      + budget + ",\"completion_tokens_details\":{\"reasoning_tokens\":" + budget + "}}}"
                    : "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"OK\"},"
                      + "\"finish_reason\":\"stop\"}],\"usage\":{\"completion_tokens\":19,"
                      + "\"completion_tokens_details\":{\"reasoning_tokens\":16}}}";
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        upstream.start();
        BackendPoolService service = new BackendPoolService(null);

        BackendPoolService.ModelTestResult result = service.smokeTest(pool(), "qwen4-35b-a3b");

        assertThat(result.ok()).isTrue();
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.detail()).contains("回复：OK");
        assertThat(receivedBody.get()).contains("\"max_tokens\":256");
    }

    @Test
    @DisplayName("smokeTest：HTTP 200 但 choices 为空或 content 为空 → 失败（200 空内容不算通过）")
    void smokeTestRejectsEmptyContent() {
        registerChatContext(200, "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"   \"}}]}", 0);
        BackendPoolService service = new BackendPoolService(null);

        BackendPoolService.ModelTestResult blank =
                service.smokeTest(pool(), "qwen-test");
        assertThat(blank.ok()).isFalse();
        assertThat(blank.status()).isEqualTo(200);
        assertThat(blank.detail()).contains("choices[0].message.content 为空");
    }

    @Test
    @DisplayName("smokeTest：HTTP 200 但无 choices 数组 → 失败")
    void smokeTestRejectsMissingChoices() {
        registerChatContext(200, "{}", 0);
        BackendPoolService service = new BackendPoolService(null);

        BackendPoolService.ModelTestResult result = service.smokeTest(pool(), "qwen-test");
        assertThat(result.ok()).isFalse();
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.detail()).contains("choices[0].message.content 为空");
    }

    @Test
    @DisplayName("smokeTest：上游 4xx → 失败并回显状态码与原因")
    void smokeTestReportsUpstream4xx() {
        registerChatContext(401, "{\"error\":\"invalid api key\"}", 0);
        BackendPoolService service = new BackendPoolService(null);

        BackendPoolService.ModelTestResult result = service.smokeTest(pool(), "qwen-test");
        assertThat(result.ok()).isFalse();
        assertThat(result.status()).isEqualTo(401);
        assertThat(result.detail()).contains("上游返回 401");
        assertThat(result.detail()).contains("invalid api key");
    }

    @Test
    @DisplayName("smokeTest：上游读超时 → 失败并明确标注请求异常或超时")
    void smokeTestReportsTimeout() {
        registerChatContext(200,
                "{\"choices\":[{\"message\":{\"content\":\"OK\"}}]}", 1200);
        BackendPoolService service = new BackendPoolService(null);

        BackendPoolService.ModelTestResult result = service.smokeTest(pool(), "qwen-test", 200);
        assertThat(result.ok()).isFalse();
        assertThat(result.status()).isEqualTo(0);
        assertThat(result.detail()).contains("请求异常或超时");
    }

    @Test
    @DisplayName("smokeTest：请求必须纯 HTTP/1.1，不得携带 Upgrade: h2c / HTTP2-Settings（防 vLLM 收到 body=None）")
    void smokeTestDoesNotOfferH2cUpgrade() {
        registerChatContext(200,
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"OK\"}}]}", 0);
        BackendPoolService service = new BackendPoolService(null);

        BackendPoolService.ModelTestResult result = service.smokeTest(pool(), "qwen-test");

        assertThat(result.ok()).isTrue();
        // h2c 升级探测头必须缺席：uvicorn 收到后会读不到请求体，返回 400 body Field required
        assertThat(receivedUpgrade.get()).isNull();
        assertThat(receivedH2Settings.get()).isNull();
        // 请求体必须完整到达（Content-Length 形态，非 chunked 升级帧）
        assertThat(receivedBody.get()).contains("\"model\":\"qwen-test\"");
        assertThat(receivedBody.get()).contains("\"max_tokens\":256");
    }

    @Test
    @DisplayName("流式首字节后失败：补发 SSE 错误帧 + 带 finish_reason 结束块 + [DONE]")
    void streamFailureEmitsSseTerminationFrame() throws Exception {
        Method method = Class.forName("com.weacsoft.aiApiCenter.app.http.controller.OpenAiGatewayController")
                .getDeclaredMethod("emitStreamTermination", OutputStream.class, boolean.class, String.class);
        method.setAccessible(true);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        method.invoke(null, out, true, "Stream closed");

        String sse = out.toString(StandardCharsets.UTF_8);
        assertThat(sse).contains("\"code\":\"upstream_stream_interrupted\"");
        assertThat(sse).contains("上游流中断：Stream closed");
        assertThat(sse).contains("\"finish_reason\":\"stop\"");
        assertThat(sse).contains("data: [DONE]");
    }
}
