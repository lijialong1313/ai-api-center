package com.weacsoft.aiApiCenter;

import com.sun.net.httpserver.HttpServer;
import com.weacsoft.aiApiCenter.app.model.AiModel;
import com.weacsoft.aiApiCenter.app.model.BackendPool;
import com.weacsoft.aiApiCenter.app.service.BackendPoolService;
import com.weacsoft.aiApiCenter.app.service.ModelService;
import com.weacsoft.aiApiCenter.config.AdminAccessProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * G605 第三批缺陷修复回归测试（2026-12-24，接 {@link BugBatch20261224Test}）。
 * <p>
 * 覆盖 5 处修复，每条打到真实源码路径（MockMvc 路由或服务层直调），不写只断言模板字符串的假测试：
 * <ol>
 *   <li><b>apiKey 留空丢 Key</b>：apiKey 移出 {@code ConvertEmptyStringsToNullMiddleware} 例外后，
 *       编辑表单留空提交被转 null＝不改，已存 Key 不被抹掉；清空只能走显式 clearApiKey=1。</li>
 *   <li><b>discover-models 路径参数</b>：{@code /admin/backends/discover-models/<id>} 走 routeParam，
 *       基址式 + 表单 id 兜底，两种入口都能定位后端。</li>
 *   <li><b>卡片四输入保存按钮</b>：backends 页每张卡片有 {@code form=backendForm-<id>} 的提交按钮，
 *       名字/apiKey/接口地址/协议改了能保存。</li>
 *   <li><b>⚡ 测试空 model 回退</b>：{@code /admin/backends/test-model} 不传 model 时回退
 *       主模型→清单第一个，不再必返「模型名必填」。</li>
 *   <li><b>冒烟测试</b>：{@code /admin/backends/smoke-test} 真实短提示校验返回内容非空，
 *       与只判 HTTP 2xx 的模型测试并列。</li>
 * </ol>
 * 骨架照 {@link BugBatch20261224Test}：免认证模式 + 共享 SQLite 测试库，建的行 @AfterEach 清理。
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = "app.admin.auth-enabled=false")
class BugBatch3G605Test {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ModelService modelService;

    @Autowired
    private BackendPoolService backendPoolService;

    @Autowired
    private AdminAccessProperties properties;

    private final List<Long> createdBackendIds = new ArrayList<>();
    private final List<String> createdModelNames = new ArrayList<>();

    private HttpServer upstream;

    @BeforeEach
    void confirmAuthDisabledMode() {
        assertThat(properties.isAuthEnabled()).isFalse();
    }

    @AfterEach
    void cleanUpRows() {
        if (upstream != null) {
            upstream.stop(0);
            upstream = null;
        }
        createdBackendIds.forEach(backendPoolService::delete);
        createdModelNames.forEach(name -> {
            AiModel m = AiModel.findByModelName(name);
            if (m != null) {
                modelService.delete(m.getId());
            }
        });
        createdBackendIds.clear();
        createdModelNames.clear();
    }

    // ==================== 1. apiKey 留空不丢 Key ====================

    @Test
    @DisplayName("① 编辑表单 apiKey 留空提交 → 转 null＝不改，已存 Key 保留（用户急报修复）")
    void updateWithBlankApiKeyKeepsExistingKey() throws Exception {
        Long id = createBackendWithKey("g605-key-1", "sk-secret-keep-me");
        assertThat(backendPoolService.get(id).getApiKey()).isEqualTo("sk-secret-keep-me");

        // 提交空串 apiKey（模拟「只改别的字段、Key 框没填」）——经中间件转 null，服务层不改 Key
        mockMvc.perform(post("/admin/backends/update")
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id))
                        .param("name", "改名后的名字")
                        .param("apiKey", ""))
                .andExpect(status().is3xxRedirection());

        BackendPool after = backendPoolService.get(id);
        assertThat(after.getApiKey()).as("留空不应清空已存 Key").isEqualTo("sk-secret-keep-me");
        assertThat(after.getName()).as("其他字段正常更新").isEqualTo("改名后的名字");
    }

    @Test
    @DisplayName("① 显式 clearApiKey=1 → 控制器传空串，服务层清空 Key")
    void updateWithClearApiKeyFlagClearsKey() throws Exception {
        Long id = createBackendWithKey("g605-key-2", "sk-secret-to-clear");

        mockMvc.perform(post("/admin/backends/update")
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id))
                        .param("name", "只改名")
                        .param("clearApiKey", "1"))
                .andExpect(status().is3xxRedirection());

        BackendPool after = backendPoolService.get(id);
        assertThat(after.getApiKey()).as("clearApiKey=1 应清空 Key").isBlank();
        assertThat(after.getName()).as("其他字段正常更新").isEqualTo("只改名");
    }

    @Test
    @DisplayName("① 表单填新 Key → 覆盖旧值")
    void updateWithNewApiKeyOverwrites() throws Exception {
        Long id = createBackendWithKey("g605-key-3", "sk-old");

        mockMvc.perform(post("/admin/backends/update")
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id))
                        .param("apiKey", "sk-new"))
                .andExpect(status().is3xxRedirection());

        assertThat(backendPoolService.get(id).getApiKey()).isEqualTo("sk-new");
    }

    // ==================== 2. discover-models 路径参数 ====================

    @Test
    @DisplayName("② discover-models：路径参数式 /discover-models/<id> 能定位后端（routeParam 优先）")
    void discoverModelsAcceptsRouteParam() throws Exception {
        // 上游回一个固定模型清单，供 discoverForAdmin 解析
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/models", exchange -> {
            byte[] body = "{\"data\":[{\"id\":\"g605-model-a\"},{\"id\":\"g605-model-b\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        upstream.start();
        Long id = createBackendAtUpstream("g605-disc-1");

        // 路径参数式入口（页面 action 形态）
        String out = new String(mockMvc.perform(post("/admin/backends/discover-models/" + id))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
        assertThat(out).contains("\"success\":true");
        assertThat(out).contains("g605-model-a");
    }

    // ==================== 3. 卡片四输入保存按钮 ====================

    @Test
    @DisplayName("③ backends 页每张卡片有 form=backendForm-<id> 的提交按钮（四输入可保存）")
    void cardHasSaveButtonBoundToBackendForm() throws Exception {
        Long id = createBackend("g605-save-1");
        String html = page("/admin/backends");

        // 存在把卡片四输入（name/apiKey/baseUrl/protocol）关联到 backendForm-<id> 的提交按钮
        String marker = "form=\"backendForm-" + id + "\">保存连接</button>";
        assertThat(html).as("卡片应有绑定 backendForm-<id> 的保存按钮").contains(marker);
        // 多个控件（四输入 + 保存按钮）共享同一 backendForm-<id> 表单
        String formTag = "form=\"backendForm-" + id + "\"";
        assertThat(countOccurrences(html, formTag)).as("多个控件共享同一卡片表单").isGreaterThan(1);
    }

    // ==================== 4. ⚡ 测试空 model 回退 ====================

    @Test
    @DisplayName("④ test-model：不传 model 时回退主模型 defaultModel，不再必返「模型名必填」")
    void testModelFallsBackToDefaultModel() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final String[] receivedModel = new String[1];
        upstream.createContext("/v1/chat/completions", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            com.fasterxml.jackson.databind.JsonNode node =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(reqBody);
            receivedModel[0] = node.get("model").asText();
            byte[] body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"pong\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        upstream.start();
        Long id = createBackendAtUpstream("g605-test-1");
        // 设主模型
        BackendPool reloaded = BackendPool.findById(id);
        reloaded.setDefaultModel("g605-primary");
        reloaded.save();

        // 不传 model（卡片 ⚡ 测试按钮的形态）
        String out = new String(mockMvc.perform(post("/admin/backends/test-model")
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);

        assertThat(out).as("不应再报模型名必填").doesNotContain("模型名必填");
        assertThat(out).contains("\"success\":true");
        assertThat(receivedModel[0]).as("应回退到主模型").isEqualTo("g605-primary");
    }

    @Test
    @DisplayName("④ test-model：无主模型时回退清单第一个模型")
    void testModelFallsBackToFirstListedModel() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final String[] receivedModel = new String[1];
        upstream.createContext("/v1/chat/completions", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            com.fasterxml.jackson.databind.JsonNode node =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(reqBody);
            receivedModel[0] = node.get("model").asText();
            byte[] body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"pong\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        upstream.start();
        Long id = createBackendAtUpstream("g605-test-2");
        BackendPool reloaded = BackendPool.findById(id);
        reloaded.setModelsJson(com.weacsoft.aiApiCenter.app.service.ModelNameList
                .toJson(List.of("g605-first", "g605-second")));
        reloaded.save();

        String out = new String(mockMvc.perform(post("/admin/backends/test-model")
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);

        assertThat(out).contains("\"success\":true");
        assertThat(receivedModel[0]).as("无主模型应回退清单第一个").isEqualTo("g605-first");
    }

    // ==================== 5. 冒烟测试 ====================

    @Test
    @DisplayName("⑤ smoke-test：真实短提示返回非空内容 → success=true，detail 含回复摘要")
    void smokeTestSucceedsWithRealContent() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final String[] receivedContent = new String[1];
        upstream.createContext("/v1/chat/completions", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            com.fasterxml.jackson.databind.JsonNode node =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(reqBody);
            receivedContent[0] = node.get("messages").get(0).get("content").asText();
            byte[] body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"OK\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        upstream.start();
        Long id = createBackendAtUpstream("g605-smoke-1");

        String out = new String(mockMvc.perform(post("/admin/backends/smoke-test")
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id))
                        .param("model", "g605-smoke-model"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);

        assertThat(out).contains("\"success\":true");
        assertThat(out).contains("冒烟通过");
        assertThat(out).contains("OK");
        assertThat(receivedContent[0]).as("应发真实短提示").isEqualTo("请只回复 OK");
    }

    @Test
    @DisplayName("⑤ smoke-test：HTTP 200 但 content 为空 → success=false（200 空内容不算通过）")
    void smokeTestRejectsEmptyContent() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", exchange -> {
            byte[] body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        upstream.start();
        Long id = createBackendAtUpstream("g605-smoke-2");

        String out = new String(mockMvc.perform(post("/admin/backends/smoke-test")
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id))
                        .param("model", "g605-smoke-model"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);

        assertThat(out).contains("\"success\":false");
        assertThat(out).contains("为空");
    }

    @Test
    @DisplayName("⑤ smoke-test：模型名与主模型都为空 → 模型名必填（回退链全空）")
    void smokeTestWithoutAnyModelReportsRequired() throws Exception {
        Long id = createBackend("g605-smoke-3");
        String out = new String(mockMvc.perform(post("/admin/backends/smoke-test")
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
        assertThat(out).contains("模型名必填");
    }

    @Test
    @DisplayName("⑤ backends 页有冒烟测试按钮与 mdSmokeTestBackend JS（20s 超时）")
    void backendsPageHasSmokeTestButton() throws Exception {
        Long id = createBackend("g605-smoke-4");
        String html = page("/admin/backends");
        assertThat(html).contains("mdSmokeTestBackend(" + id + ")");
        assertThat(html).contains("smoke-test");
        assertThat(html).contains("mdSmokeTestBackend = function");
    }

    // ==================== 工具方法 ====================

    private int freePort() {
        try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
            return s.getLocalPort();
        } catch (Exception e) {
            return 1;
        }
    }

    private Long createBackend(String backendId) {
        BackendPool pool = backendPoolService.create(
                backendId, backendId, "http://127.0.0.1:" + freePort(), 1, "/health");
        createdBackendIds.add(pool.getId());
        return pool.getId();
    }

    private Long createBackendWithKey(String backendId, String apiKey) {
        BackendPool pool = backendPoolService.create(
                backendId, backendId, "http://127.0.0.1:" + freePort(), 1, "/health", apiKey, null);
        createdBackendIds.add(pool.getId());
        return pool.getId();
    }

    /** baseUrl 指向真实监听的上游端口（test-model / smoke-test / discover 都要打上游） */
    private Long createBackendAtUpstream(String backendId) {
        int port = upstream.getAddress().getPort();
        BackendPool pool = backendPoolService.create(
                backendId, backendId, "http://127.0.0.1:" + port, 1, "/health");
        createdBackendIds.add(pool.getId());
        return pool.getId();
    }

    private String page(String url) throws Exception {
        return new String(mockMvc.perform(get(url))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) != -1) {
            count++;
            idx += needle.length();
        }
        return count;
    }
}