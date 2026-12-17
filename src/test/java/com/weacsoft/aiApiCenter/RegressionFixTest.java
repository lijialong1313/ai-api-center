package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.service.ApiKeyService;
import com.weacsoft.aiApiCenter.app.service.BackendPoolService;
import com.weacsoft.aiApiCenter.config.AdminAccessProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 缺陷修复回归测试：数值校验 400、删除结果如实回显、空串清空语义、/admin/forbidden 可达性。
 * <p>
 * 骨架照 {@link AdminAuthDisabledTest}：免认证模式（{@code app.admin.auth-enabled=false}）
 * 下保护组中间件换成 {@code LocalDevAdminShim}（注入虚拟管理员），可直接打 POST 路由。
 * 与认证开启的 {@link AdminBaseIntegrationTest} 上下文互斥，故独立成类。
 * <p>
 * 测试库 {@code data/test-ai-api-center.db} 跨运行持久化，每个用例建的行
 * 必须在 {@link AfterEach} 里清掉（照 {@code OpenAiGatewayEndToEndTest} 的清单模式）。
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = "app.admin.auth-enabled=false")
class RegressionFixTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private BackendPoolService backendPoolService;

    @Autowired
    private AdminAccessProperties properties;

    /** 本类建的行，@AfterEach 统一清理（共享 SQLite 跨运行持久化，不能留残留） */
    private final List<Long> createdKeyIds = new ArrayList<>();
    private final List<Long> createdBackendIds = new ArrayList<>();

    @BeforeEach
    void confirmAuthDisabledMode() {
        assertThat(properties.isAuthEnabled())
                .as("本类应在免认证模式下运行")
                .isFalse();
    }

    @AfterEach
    void cleanUpRows() {
        createdKeyIds.forEach(apiKeyService::delete);
        createdBackendIds.forEach(backendPoolService::delete);
        createdKeyIds.clear();
        createdBackendIds.clear();
    }

    // ==================== 1. 非法数值 400 ====================

    @Test
    @DisplayName("新建 Key：weight=abc 返回 400「weight 必须是整数」，不落库")
    void createApiKeyRejectsNonIntegerWeight() throws Exception {
        // 库是跨运行持久化的共享 SQLite：不断言整表为空，以调用前计数为基线
        int before = apiKeyService.list().size();
        MvcResult result = mockMvc.perform(post("/admin/api-keys")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("label", "回归测试")
                        .param("weight", "abc"))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(body(result)).contains("weight 必须是整数");
        // 400 发生在 service 调用之前：不应有新增行
        assertThat(apiKeyService.list()).hasSize(before);
    }

    @Test
    @DisplayName("新建后端：capacity=xyz 返回 400「capacity 必须是整数」，不落库")
    void createBackendRejectsNonIntegerCapacity() throws Exception {
        int before = backendPoolService.list().size();
        MvcResult result = mockMvc.perform(post("/admin/backends")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("backendId", "x")
                        .param("baseUrl", "http://127.0.0.1:9")
                        .param("capacity", "xyz"))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(body(result)).contains("capacity 必须是整数");
        assertThat(backendPoolService.list()).hasSize(before);
    }

    @Test
    @DisplayName("更新 Key：level=high 返回 400「level 必须是整数」")
    void updateApiKeyRejectsNonIntegerLevel() throws Exception {
        MvcResult result = mockMvc.perform(post("/admin/api-keys/update")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", "999999")
                        .param("level", "high"))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(body(result)).contains("level 必须是整数");
    }

    @Test
    @DisplayName("合法对照：weight=3 新建成功，302 到 /admin/api-keys?newKey=...")
    void createApiKeyWithValidWeightRedirectsWithNewKey() throws Exception {
        MvcResult result = mockMvc.perform(post("/admin/api-keys")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("label", "回归测试")
                        .param("weight", "3"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location",
                        org.hamcrest.Matchers.startsWith("/admin/api-keys?newKey=")))
                .andReturn();

        // 解析重定向带回的明文，登记后由 @AfterEach 清理
        String location = result.getResponse().getHeader("Location");
        String plaintext = location.substring(location.indexOf("newKey=") + "newKey=".length());
        ApiKeyService.CreatedKey resolved = null;
        for (com.weacsoft.aiApiCenter.app.model.ApiKey key : apiKeyService.list()) {
            if (plaintext.equals(key.getKeyValue())) {
                resolved = new ApiKeyService.CreatedKey(key, plaintext);
                break;
            }
        }
        assertThat(resolved).as("合法 weight 应真的建出 Key").isNotNull();
        assertThat(resolved.key().getWeight()).isEqualTo(3);
        createdKeyIds.add(resolved.key().getId());
    }

    // ==================== 2. delete 假成功修复 ====================

    @Test
    @DisplayName("删除不存在的 Key：302 且 message=「Key 不存在或删除失败」（URL 编码）")
    void deleteMissingApiKeyRedirectsWithFailureMessage() throws Exception {
        mockMvc.perform(post("/admin/api-keys/delete")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", "999999"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location",
                        org.hamcrest.Matchers.containsString(
                                "message=" + encode("Key 不存在或删除失败"))));
    }

    @Test
    @DisplayName("删除不存在的后端：302 且 message=「后端不存在或删除失败」（URL 编码）")
    void deleteMissingBackendRedirectsWithFailureMessage() throws Exception {
        mockMvc.perform(post("/admin/backends/delete")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", "999999"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location",
                        org.hamcrest.Matchers.containsString(
                                "message=" + encode("后端不存在或删除失败"))));
    }

    @Test
    @DisplayName("删除真实 Key：302 且 message=「已删除」（URL 编码），行确实消失")
    void deleteRealApiKeyRedirectsWithSuccessMessage() throws Exception {
        ApiKeyService.CreatedKey created = apiKeyService.create("删除回归", 1);
        Long id = created.key().getId();

        mockMvc.perform(post("/admin/api-keys/delete")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id)))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location",
                        org.hamcrest.Matchers.containsString("message=" + encode("已删除"))));

        assertThat(apiKeyService.get(id)).as("删除后应查不到").isNull();
    }

    @Test
    @DisplayName("删除真实后端：302 且 message=「后端已删除」（URL 编码），行确实消失")
    void deleteRealBackendRedirectsWithSuccessMessage() throws Exception {
        com.weacsoft.aiApiCenter.app.model.BackendPool pool = backendPoolService.create(
                "reg-delete", "删除回归后端", "http://127.0.0.1:9", 1, null);
        Long id = pool.getId();

        mockMvc.perform(post("/admin/backends/delete")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id)))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location",
                        org.hamcrest.Matchers.containsString("message=" + encode("后端已删除"))));

        assertThat(backendPoolService.get(id)).as("删除后应查不到").isNull();
    }

    // ==================== 3. F4 清空语义 ====================

    @Test
    @DisplayName("更新 Key 传空串 label：302，列表页不再出现旧名称")
    void emptyLabelParamClearsTheLabel() throws Exception {
        ApiKeyService.CreatedKey created = apiKeyService.create("待改名", 1);
        Long id = created.key().getId();

        // 建完先确认页面里出现旧名称（清空断言的前提）
        String before = page("/admin/api-keys");
        assertThat(before).contains("待改名");

        // 空串参数必须用 .param("label","") 显式提交：nullEmpty 中间件对 label 走例外，
        // 空串得以保留，控制器才能区分「没传（不改）」与「传了空串（清空）」
        mockMvc.perform(post("/admin/api-keys/update")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id))
                        .param("label", ""))
                .andExpect(status().is3xxRedirection());

        String after = page("/admin/api-keys");
        assertThat(after).doesNotContain("待改名");
        assertThat(apiKeyService.get(id).getLabel())
                .as("空串名称应存为 null").isNull();
    }

    // ==================== 4. forbidden 可达性 ====================

    @Test
    @DisplayName("/admin/forbidden 在保护组之外：免认证下 200 且渲染无权限页特征文案")
    void forbiddenPageIsReachableOutsideProtectedGroup() throws Exception {
        MvcResult result = mockMvc.perform(get("/admin/forbidden"))
                .andExpect(status().isOk())
                .andReturn();
        String html = body(result);
        assertThat(html).contains("无访问权限");
        assertThat(html).contains("没有管理后台权限");
    }

    // ==================== 工具方法 ====================

    /** 读取响应体为 UTF-8 字符串（页面含中文，不能用平台默认字符集） */
    private static String body(MvcResult result) throws Exception {
        return new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    /** GET 一个管理页面并按 UTF-8 读回 */
    private String page(String url) throws Exception {
        return body(mockMvc.perform(get(url))
                .andExpect(status().isOk())
                .andReturn());
    }

    /** 与控制器 AdminController.urlEncode 相同的编码（URLEncoder + UTF-8） */
    private static String encode(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
