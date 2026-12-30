package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.model.AiModel;
import com.weacsoft.aiApiCenter.app.model.ApiKey;
import com.weacsoft.aiApiCenter.app.service.ApiKeyService;
import com.weacsoft.aiApiCenter.app.service.BackendModelTierService;
import com.weacsoft.aiApiCenter.app.service.ModelService;
import com.weacsoft.aiApiCenter.app.service.ModelVisibilityService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * W199 上下文档位并发与权限：可见模型视图、GET /v1/models 聚合、Key 上下文上限。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class W199VisibilityTest {

    @Autowired private ModelService modelService;
    @Autowired private ApiKeyService apiKeyService;
    @Autowired private ModelVisibilityService visibilityService;
    @Autowired private BackendModelTierService tierService;

    @org.springframework.boot.test.web.server.LocalServerPort private int port;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private final List<Long> modelIds = new ArrayList<>();
    private final List<Long> keyIds = new ArrayList<>();
    private final List<Long> tierIds = new ArrayList<>();
    private String prefix;
    private java.util.Set<String> baselineEnabledNames = java.util.Set.of();

    @BeforeEach
    void setUp() {
        prefix = "w199-" + System.nanoTime() + "-";
        // 本测试只对 prefix 内的模型做精确断言；其它测试类留下的启用模型不纳入 containsExactly。
    }

    @AfterEach
    void tearDown() {
        tierIds.forEach(id -> { try { tierService.deleteTier(id); } catch (Exception ignored) {} });
        modelIds.forEach(id -> { try { modelService.delete(id); } catch (Exception ignored) {} });
        keyIds.forEach(id -> { try { apiKeyService.delete(id); } catch (Exception ignored) {} });
    }

    private AiModel tier(String suffix, int ctx, int level) {
        AiModel m = modelService.create(prefix + suffix, suffix,
                null, null, null, true, ctx, null, "text", "off", level, null);
        modelIds.add(m.getId());
        return m;
    }

    private ApiKeyService.CreatedKey key(int level, Integer maxContext) {
        var created = apiKeyService.create("w199-key-" + System.nanoTime(), 5, level, 4);
        Long id = created.key().getId();
        keyIds.add(id);
        if (maxContext != null) {
            apiKeyService.update(id, null, null, null, null, null, null, null, null, maxContext);
        }
        return new ApiKeyService.CreatedKey(ApiKey.findById(id), created.plaintext());
    }

    @Test
    @DisplayName("三层等级过滤 + Key 上下文上限 + 同名聚合取最大可见上下文")
    void visibilityFiltersByLevelAndContextAndAggregatesByName() {
        String name = prefix + "qwen";
        tier("qwen", 32768, 0);
        tier("qwen", 131072, 1);
        tier("qwen", 524288, 2);
        tier("secret", 65536, 3);

        var k0 = key(0, null);
        List<Map<String, Object>> v0 = visibilityService.visibleModelsFor(k0.key());
        assertThat(v0).extracting(m -> m.get("id")).containsExactly(name);
        assertThat(v0.get(0).get("context_length")).isEqualTo(32768);
        assertThat(v0.get(0).get("object")).isEqualTo("model");
        assertThat(v0.get(0).keySet()).containsExactlyInAnyOrder("id", "object", "created", "owned_by", "context_length");

        var k1 = key(1, 131072);
        assertThat(visibilityService.visibleModelsFor(k1.key()))
                .hasSize(1);
        assertThat(visibilityService.visibleModelsFor(k1.key()).get(0).get("context_length")).isEqualTo(131072);

        var k2 = key(2, 200000);
        assertThat(visibilityService.visibleModelsFor(k2.key()))
                .hasSize(1);
        assertThat(visibilityService.visibleModelsFor(k2.key()).get(0).get("context_length")).isEqualTo(131072);

        var k3 = key(3, null);
        String secretName = prefix + "secret";
        assertThat(visibilityService.visibleModelsFor(k3.key()))
                .filteredOn(m -> String.valueOf(m.get("id")).startsWith(prefix))
                .extracting(m -> m.get("id"))
                .containsExactly(name, secretName);
        assertThat(visibilityService.visibleModelsFor(k3.key()).stream()
                .filter(m -> name.equals(m.get("id"))).findFirst().orElseThrow().get("context_length"))
                .isEqualTo(524288);
    }

    @Test
    @DisplayName("GET /v1/models：无 Key 401、合法 Key 只返回聚合模型且字段无管理端信息")
    void modelsEndpointReturnsAggregatedVisibility() throws Exception {
        String name = prefix + "qwen";
        tier("qwen", 32768, 0);
        tier("qwen", 131072, 2);
        var k = key(0, null);

        HttpResponse<String> unauth = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/models")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(unauth.statusCode()).isEqualTo(401);

        HttpResponse<String> ok = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/models"))
                        .header("Authorization", "Bearer " + k.plaintext()).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(ok.statusCode()).isEqualTo(200);
        String body = ok.body();
        assertThat(body).contains("\"object\":\"list\"").contains(name)
                .doesNotContain("backend", "min_level", "tier_concurrency", "level");
        com.fasterxml.jackson.databind.JsonNode root =
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
        assertThat(root.get("data")).hasSize(1);
        assertThat(root.get("data").get(0).get("context_length").asInt()).isEqualTo(32768);
    }

    @Test
    @DisplayName("请求估算 token 超过命中档位上下文时 400 context_length_exceeded")
    void requestExceedingContextIsRejected() throws Exception {
        String name = prefix + "small";
        tier("small", 1024, 0);
        var k = key(0, null);

        String body = "{\"model\":\"" + name + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                + "\"max_tokens\":2000}";
        HttpResponse<String> resp = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/chat/completions"))
                        .header("Authorization", "Bearer " + k.plaintext())
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(400);
        assertThat(resp.body()).contains("context_length_exceeded");
    }

    @Test
    @DisplayName("BackendModelTierService 三元组 upsert 与按等级/上限选档位")
    void backendTierCrudAndSelection() {
        String name = prefix + "gpu-model";
        var t1 = tierService.saveTier("w199-gpu", name.toUpperCase(), 32768, 4, 0, true);
        tierIds.add(t1.getId());
        var t2 = tierService.saveTier("w199-gpu", name, 131072, 2, 2, true);
        tierIds.add(t2.getId());
        // upsert 同名同上下文应更新而非重复插入
        var t1b = tierService.saveTier("w199-gpu", name, 32768, 6, 0, true);
        assertThat(t1b.getId()).isEqualTo(t1.getId());
        assertThat(t1b.getTierConcurrency()).isEqualTo(6);
        assertThat(tierService.tiersOf("w199-gpu")).hasSize(2);

        assertThat(tierService.selectTier("w199-gpu", name, 0, null).getContextLength()).isEqualTo(32768);
        assertThat(tierService.selectTier("w199-gpu", name, 2, null).getContextLength()).isEqualTo(131072);
        assertThat(tierService.selectTier("w199-gpu", name, 2, 65536).getContextLength()).isEqualTo(32768);
        assertThat(tierService.selectTier("w199-gpu", name, 0, 16384)).isNull();
        assertThat(tierService.deleteTier(t2.getId())).isTrue();
    }
}
