package com.weacsoft.aiApiCenter;

import com.sun.net.httpserver.HttpServer;
import com.weacsoft.aiApiCenter.app.service.ApiKeyService;
import com.weacsoft.aiApiCenter.app.service.BackendPoolService;
import com.weacsoft.aiApiCenter.app.service.ResponseCacheService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * W200 输入校验两项 500→400 修复的回归测试（2026-12-30）。
 * <ol>
 *   <li>D1：{@code /v1/chat/completions} 收到畸形 JSON / 非 JSON 对象 / 空 body 时，
 *       {@code GatewayBodyValidationFilter} 直接返回 400 {@code invalid_request_error}，
 *       不再是 jaravel {@code RequestFactory} 解析异常导致的 500；合法请求仍正常透传。</li>
 *   <li>D2：管理端创建后端缺 {@code baseUrl} 时按 400 拒绝，不再入库后在探测/调度时 500。</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestPropertySource(properties = "app.admin.auth-enabled=false")
@AutoConfigureMockMvc
class W200InputValidationTest {

    private static final String VALID_BODY = "{\"model\":\"qwen\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ApiKeyService apiKeyService;
    @Autowired
    private BackendPoolService backendPoolService;
    @Autowired
    private ResponseCacheService responseCacheService;
    @Autowired
    private javax.sql.DataSource dataSource;

    @LocalServerPort
    private int port;

    private HttpServer backend;
    private final List<Long> createdKeyIds = new ArrayList<>();
    private final List<Long> createdBackendIds = new ArrayList<>();

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .version(java.net.http.HttpClient.Version.HTTP_1_1)
            .build();

    @BeforeEach
    void startBackend() throws Exception {
        responseCacheService.clear();
        cleanBusinessTables();

        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.setExecutor(Executors.newFixedThreadPool(2));
        String backendUrl = "http://127.0.0.1:" + backend.getAddress().getPort();
        var pool = backendPoolService.create("w200-backend", "w200-backend", backendUrl, 2, "/health");
        createdBackendIds.add(pool.getId());

        try {
            backend.removeContext("/health");
        } catch (IllegalArgumentException ignored) {
        }
        backend.createContext("/health", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("ok".getBytes(StandardCharsets.UTF_8));
            }
        });
        backend.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"id\":\"chatcmpl-w200\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"OK\"},\"finish_reason\":\"stop\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        backend.start();
    }

    @AfterEach
    void stopBackend() {
        responseCacheService.clear();
        if (backend != null) {
            backend.stop(1);
        }
        createdKeyIds.forEach(apiKeyService::delete);
        createdBackendIds.forEach(backendPoolService::delete);
        createdKeyIds.clear();
        createdBackendIds.clear();
    }

    private ApiKeyService.CreatedKey newKey(String label) {
        ApiKeyService.CreatedKey created = apiKeyService.create(label, 5);
        createdKeyIds.add(created.key().getId());
        return created;
    }

    private HttpResponse<String> postGateway(String apiKey, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/v1/chat/completions"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (apiKey != null) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void cleanBusinessTables() {
        String[] tables = {"api_keys", "backend_pools", "settings",
                           "access_requests", "request_logs"};
        try (java.sql.Connection conn = dataSource.getConnection();
             java.sql.Statement stmt = conn.createStatement()) {
            for (String table : tables) {
                try {
                    stmt.executeUpdate("DELETE FROM " + table);
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    // ==================== D1：畸形请求体 400 ====================

    @Test
    @DisplayName("D1：非法 JSON 请求体 → 400 invalid_request_error（不再 500）")
    void malformedJsonReturns400() throws Exception {
        var key = newKey("w200-d1-malformed");
        HttpResponse<String> response = postGateway(key.plaintext(), "{not json}");
        assertThat(response.statusCode()).as("畸形 JSON 应 400").isEqualTo(400);
        assertThat(response.body()).contains("invalid_request_error");
    }

    @Test
    @DisplayName("D1：JSON 数组请求体 → 400（必须对象）")
    void jsonArrayReturns400() throws Exception {
        var key = newKey("w200-d1-array");
        HttpResponse<String> response = postGateway(key.plaintext(), "[1,2,3]");
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("invalid_request_error");
    }

    @Test
    @DisplayName("D1：空请求体 → 400")
    void emptyBodyReturns400() throws Exception {
        var key = newKey("w200-d1-empty");
        HttpResponse<String> response = postGateway(key.plaintext(), "");
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("invalid_request_error");
    }

    @Test
    @DisplayName("D1：合法请求体仍正常透传（过滤器不误伤）")
    void validBodyStillPassesThrough() throws Exception {
        var key = newKey("w200-d1-valid");
        HttpResponse<String> response = postGateway(key.plaintext(), VALID_BODY);
        assertThat(response.statusCode()).as("合法请求应正常转发").isEqualTo(200);
        assertThat(response.body()).contains("chatcmpl-w200");
    }

    // ==================== D2：缺 baseUrl 400 ====================

    @Test
    @DisplayName("D2：创建后端缺 baseUrl → 400（不再 500）")
    void createBackendWithoutBaseUrlReturns400() throws Exception {
        mockMvc.perform(post("/admin/backends")
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                        .param("backendId", "w200-no-base-url")
                        .param("name", "缺地址后端")
                        .param("capacity", "2"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("D2：创建后端 baseUrl 空白 → 400")
    void createBackendWithBlankBaseUrlReturns400() throws Exception {
        mockMvc.perform(post("/admin/backends")
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                        .param("backendId", "w200-blank-base-url")
                        .param("name", "空白地址后端")
                        .param("baseUrl", "   ")
                        .param("capacity", "2"))
                .andExpect(status().isBadRequest());
    }
}
