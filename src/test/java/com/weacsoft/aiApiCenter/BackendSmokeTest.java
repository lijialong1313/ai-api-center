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

    private void registerChatContext(int status, String responseBody, long delayMillis) {
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (InputStream is = exchange.getRequestBody()) {
                receivedBody.set(new String(is.readAllBytes(), StandardCharsets.UTF_8));
            }
            receivedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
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
        assertThat(receivedBody.get()).contains("\"max_tokens\":16");
        assertThat(receivedBody.get()).contains("\"stream\":false");
        assertThat(receivedAuth.get()).isEqualTo("Bearer smoke-test-key");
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
