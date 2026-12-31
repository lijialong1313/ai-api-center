package com.weacsoft.aiApiCenter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.weacsoft.aiApiCenter.app.model.AiModel;
import com.weacsoft.aiApiCenter.app.scheduler.AdmissionState;
import com.weacsoft.aiApiCenter.app.scheduler.WeightedFairnessGate;
import com.weacsoft.aiApiCenter.app.service.ApiKeyService;
import com.weacsoft.aiApiCenter.app.service.BackendPoolService;
import com.weacsoft.aiApiCenter.app.service.ModelService;
import com.weacsoft.aiApiCenter.app.service.ResponseCacheService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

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

/**
 * W216 P2-1 回归测试：网关 403/404 错误响应的 message 含用户可控的模型名时，
 * 必须是<b>合法 JSON</b>——模型名里的引号 / 反斜杠 / 换行不能破坏 JSON 结构。
 * <p>
 * 修复前 {@code OpenAiGatewayController} 用裸字符串拼接 message，模型名带 {@code "}
 * 会提前闭合字符串字面量，客户端解析直接失败（或更糟，被注入额外字段）。
 * 修复后两处（403 level_insufficient 的 tierReason、404 model_unavailable 的 reason）
 * 都经 {@code jsonStr()}（Jackson 转义）输出。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestPropertySource(properties = "app.admin.auth-enabled=false")
class W216JsonEscapeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** 含引号、反斜杠、换行的模型名——三者都会破坏裸拼接的 JSON */
    private static final String QUOTED_MODEL = "q\"wen\\x\ny";

    @Autowired
    private ApiKeyService apiKeyService;
    @Autowired
    private BackendPoolService backendPoolService;
    @Autowired
    private ModelService modelService;
    @Autowired
    private ResponseCacheService responseCacheService;
    @Autowired
    private DataSource dataSource;
    @Autowired
    private AdmissionState admissionState;
    @Autowired
    private WeightedFairnessGate fairnessGate;

    @LocalServerPort
    private int port;

    private HttpServer backend;
    private final List<Long> createdKeyIds = new ArrayList<>();
    private final List<Long> createdBackendIds = new ArrayList<>();
    private final List<Long> createdModelIds = new ArrayList<>();

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    @BeforeEach
    void startBackend() throws Exception {
        responseCacheService.clear();
        cleanBusinessTables();
        // 持久化 SQLite 测试库跨测试/跨运行残留业务行，调度器侧还有跨测试共享的
        // 内存状态。两类残留都会污染本类的模型路由前提（404 分支要求「后端只挂
        // qwen、无后端承载 QUOTED_MODEL」），每个用例前必须复位。
        cleanSchedulingTables();
        admissionState.reset();
        fairnessGate.reset();

        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.setExecutor(Executors.newFixedThreadPool(2));
        String backendUrl = "http://127.0.0.1:" + backend.getAddress().getPort();
        var pool = backendPoolService.create("w216-backend", "w216-backend", backendUrl, 2, "/health");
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
        createdModelIds.forEach(id -> {
            try {
                modelService.delete(id);
            } catch (Exception ignored) {
            }
        });
        createdKeyIds.clear();
        createdBackendIds.clear();
        createdModelIds.clear();
    }

    private ApiKeyService.CreatedKey newKey(String label) {
        ApiKeyService.CreatedKey created = apiKeyService.create(label, 5);
        createdKeyIds.add(created.key().getId());
        return created;
    }

    private HttpResponse<String> postGateway(String apiKey, String modelField) throws Exception {
        // 用 Jackson 构造请求体，保证 model 字段里的特殊字符被正确转义进 JSON
        String body = MAPPER.writeValueAsString(java.util.Map.of(
                "model", modelField,
                "messages", List.of(java.util.Map.of("role", "user", "content", "hi"))));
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

    /**
     * 清掉 ai_models / backend_model_tiers 里残留的业务行。
     * <p>
     * 本类两个用例都依赖「注册表干净」这一前提：用例 1 要 selectTier 返回 null
     * 才能命中 403 分支，用例 2 要注册表里查不到 QUOTED_MODEL。测试库是持久化
     * SQLite，前序测试类或历史运行残留的 ai_models 行会让前提失效（404 分支被
     * 残留档位干扰、X-Queue-Reason 变空）。只清本类自己建的档位名与固定测试名，
     * 不动生产/其他测试类登记的真实模型。
     */
    private void cleanSchedulingTables() {
        try (java.sql.Connection conn = dataSource.getConnection();
             java.sql.Statement stmt = conn.createStatement()) {
            try {
                stmt.executeUpdate("DELETE FROM ai_models WHERE model_name = '"
                        + QUOTED_MODEL.replace("'", "''") + "'");
            } catch (Exception ignored) {
            }
            try {
                stmt.executeUpdate("DELETE FROM backend_model_tiers");
            } catch (Exception ignored) {
            }
        } catch (Exception ignored) {
        }
    }

    @Test
    @DisplayName("P2-1：403 等级不足——模型名含引号/反斜杠/换行时 body 仍是合法 JSON")
    void levelInsufficientBodyIsStillValidJson() throws Exception {
        // 注册一个 min_level=3 的档位，但用 level=0 的 Key 请求 → selectTier 返回 null，
        // 注册表有该模型 → 403 level_insufficient，message 里带模型名。
        AiModel tier = modelService.create(QUOTED_MODEL, QUOTED_MODEL + "-档",
                null, null, null, true, 131072, null, "text", "off", 3, null);
        createdModelIds.add(tier.getId());
        var key = newKey("w216-p2-1-403");
        HttpResponse<String> response = postGateway(key.plaintext(), QUOTED_MODEL);
        assertThat(response.statusCode()).as("等级不足应 403").isEqualTo(403);
        assertThat(response.headers().firstValue("X-Queue-Reason").orElse(""))
                .isEqualTo("level_insufficient");
        // 关键断言：body 必须能被 Jackson 解析，且 error.message 原样带回模型名
        JsonNode root = MAPPER.readTree(response.body());
        assertThat(root.has("error")).as("error 字段应存在").isTrue();
        assertThat(root.get("error").get("type").asText()).isEqualTo("level_insufficient");
        assertThat(root.get("error").get("message").asText()).contains(QUOTED_MODEL);
    }

    @Test
    @DisplayName("P2-1：404 模型无后端承载——模型名含引号/反斜杠/换行时 body 仍是合法 JSON")
    void modelUnavailableBodyIsStillValidJson() throws Exception {
        // 后端清单只挂 qwen（不含 QUOTED_MODEL），请求 QUOTED_MODEL → supportsModel 无后端
        // → REASON_MODEL_UNAVAILABLE，reason 里带模型名 → 404 model_unavailable。
        var backend = backendPoolService.get(createdBackendIds.get(0));
        backendPoolService.updateBackendModels(backend.getId(), List.of("qwen"));
        var key = newKey("w216-p2-1-404");
        HttpResponse<String> response = postGateway(key.plaintext(), QUOTED_MODEL);
        assertThat(response.statusCode()).as("无后端承载应 404").isEqualTo(404);
        assertThat(response.headers().firstValue("X-Queue-Reason").orElse(""))
                .isEqualTo("model_unavailable");
        JsonNode root = MAPPER.readTree(response.body());
        assertThat(root.has("error")).as("error 字段应存在").isTrue();
        assertThat(root.get("error").get("type").asText()).isEqualTo("model_unavailable");
        // message 原样带回模型名（含引号/反斜杠/换行），证明转义没有破坏结构
        assertThat(root.get("error").get("message").asText()).contains(QUOTED_MODEL);
    }
}