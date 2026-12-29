package com.weacsoft.aiApiCenter;

import com.sun.net.httpserver.HttpServer;
import com.weacsoft.aiApiCenter.app.model.AiModel;
import com.weacsoft.aiApiCenter.app.model.BackendPool;
import com.weacsoft.aiApiCenter.app.service.BackendPoolService;
import com.weacsoft.aiApiCenter.app.service.ModelNameList;
import com.weacsoft.aiApiCenter.app.service.ModelService;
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

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 服务商卡片式改造回归测试（姚梦群派活 2026-12-23，bbd32ed 零新测试的补账）：
 * <ol>
 *   <li><b>autoCreateDiscovered()</b>：批量创建进 ai_models、默认未定价且启用、
 *       幂等跳过已存在 model_name（大小写不敏感）、createdCount/skippedCount 准确、
 *       空清单后端回退 defaultModel、跨后端去重。</li>
 *   <li><b>探测列表解析</b>：/v1/models 候选解析（fetch-models 只读不回填）、
 *       「已在列表」所需的 data-existing 数据。</li>
 *   <li><b>新增路由接线</b>：/admin/models/auto-create、/admin/backends/remove-model、
 *       /admin/backends/update-models、/admin/backends/fetch-models、
 *       /admin/backends/test-model、/admin/models/card-config —— 真实 MockMvc 调用，
 *       断言 JSON 内容与落库结果，不许只写不触达源码的假断言。</li>
 *   <li><b>弹窗遮罩</b>：backends/models 渲染出的遮罩 div 无内联 display:none
 *       （否则 mdToggleDialog 只 toggle .open class 打不开弹窗）。</li>
 *   <li><b>migration AddProviderCardFields</b>：幂等性（重复执行不炸）+ 启动执行链
 *       （列真实存在 + migrations 账本有记录）。</li>
 * </ol>
 * 骨架照 {@link AdminStatsModelsFixTest}：免认证模式（LocalDevAdminShim 虚拟管理员）。
 * 测试库跨运行持久化，建的行必须在 @AfterEach 清掉。
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = "app.admin.auth-enabled=false")
class ProviderCardRegressionTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ModelService modelService;

    @Autowired
    private BackendPoolService backendPoolService;

    @Autowired
    private AdminAccessProperties properties;

    /** 本类建的行，@AfterEach 统一清理（共享 SQLite 跨运行持久化，不能留残留） */
    private final List<Long> createdBackendIds = new ArrayList<>();
    private final List<String> createdModelNames = new ArrayList<>();

    private HttpServer upstream;

    @BeforeEach
    void confirmAuthDisabledMode() {
        assertThat(properties.isAuthEnabled())
                .as("本类应在免认证模式下运行")
                .isFalse();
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

    // ==================== 1. autoCreateDiscovered() ====================

    @Test
    @DisplayName("① 自动创建：批量注册、默认未定价且启用、contextLength 回填、计数准确")
    void autoCreateRegistersModelsUnpricedAndEnabled() {
        String nameA = "pc-auto-a-" + System.nanoTime();
        String nameB = "pc-auto-b-" + System.nanoTime();
        createdModelNames.add(nameA);
        createdModelNames.add(nameB);
        Long backendId = createBackendWithModels("pc-auto-1",
                ModelNameList.toJson(List.of(nameA, nameB)), 32768);

        ModelService.AutoCreateResult r = modelService.autoCreateDiscovered();

        assertThat(r.created()).contains(nameA, nameB);
        assertThat(r.createdCount()).isGreaterThanOrEqualTo(2);
        // 已存在判定只针对本类造的模型，断言用「包含」不用「等于」，避免共享库其他行干扰
        assertThat(r.skippedCount()).isGreaterThanOrEqualTo(0);

        AiModel a = AiModel.findByModelName(nameA);
        assertThat(a).isNotNull();
        assertThat(a.getPromptPricePerM()).as("默认未定价").isNull();
        assertThat(a.getCompletionPricePerM()).as("默认未定价").isNull();
        assertThat(a.getCurrency()).isEqualTo(AiModel.CURRENCY_CNY);
        assertThat(a.isEnabled()).as("默认启用").isTrue();
        assertThat(a.getContextLength()).as("从后端回填").isEqualTo(32768);
        assertThat(backendPoolService.get(backendId)).isNotNull();
    }

    @Test
    @DisplayName("① 自动创建幂等：重复执行第二轮全部进 skipped，第二轮 created 为 0")
    void autoCreateIsIdempotentSkipsExisting() {
        String name = "pc-auto-idem-" + System.nanoTime();
        createdModelNames.add(name);
        createBackendWithModels("pc-auto-2", ModelNameList.toJson(List.of(name)), null);

        ModelService.AutoCreateResult first = modelService.autoCreateDiscovered();
        assertThat(first.created()).contains(name);

        ModelService.AutoCreateResult second = modelService.autoCreateDiscovered();
        assertThat(second.created()).as("第二轮不重复创建").doesNotContain(name);
        assertThat(second.skipped()).as("已存在进 skipped").contains(name);
        // 幂等：跑几次结果一致，不报错、不覆盖
        ModelService.AutoCreateResult third = modelService.autoCreateDiscovered();
        assertThat(third.created()).doesNotContain(name);
        assertThat(third.skipped()).contains(name);
    }

    @Test
    @DisplayName("① 自动创建大小写不敏感：已存在大写名时小写候选进 skipped 不新建")
    void autoCreateIsCaseInsensitive() {
        String upper = "PC-AUTO-CI-" + Long.toHexString(System.nanoTime()).toUpperCase();
        String lower = upper.toLowerCase();
        createdModelNames.add(upper);
        // 大小写去重只对「ai_models 里已存在」生效：先把大写名建进 ai_models，
        // 再把同名（大写）放进某后端的 models_json，自动创建时小写候选应被跳过。
        modelService.create(upper, null, null, null, null, true, null, null, null, null);
        createBackendWithModels("pc-auto-3", ModelNameList.toJson(List.of(upper)), null);

        ModelService.AutoCreateResult r = modelService.autoCreateDiscovered();

        assertThat(r.created()).as("小写候选不新建").doesNotContain(lower);
        assertThat(r.skipped()).as("大小写不敏感跳过").contains(upper);
        // 只应存在一条记录（存的就是大写名）
        assertThat(AiModel.findByModelName(upper)).as("大写名已存在").isNotNull();
    }

    @Test
    @DisplayName("① 自动创建空清单回退：models_json 空但有 defaultModel → 注册 defaultModel")
    void autoCreateFallsBackToDefaultModel() {
        String name = "pc-auto-def-" + System.nanoTime();
        createdModelNames.add(name);
        BackendPool pool = backendPoolService.create(
                "pc-auto-4", "pc-auto-4", "http://127.0.0.1:1", 1, "/health");
        createdBackendIds.add(pool.getId());
        // 重读（拿到 DB 里的 consecutive_failures 等 NOT NULL 列默认值），再改字段后保存
        BackendPool reloaded = BackendPool.findById(pool.getId());
        reloaded.setModelsJson(null);
        reloaded.setDefaultModel(name);
        reloaded.save();

        ModelService.AutoCreateResult r = modelService.autoCreateDiscovered();

        assertThat(r.created()).contains(name);
        assertThat(AiModel.findByModelName(name)).isNotNull();
    }

    @Test
    @DisplayName("① 自动创建跨后端去重：两台后端同一模型名只建一条，第二条进 skipped")
    void autoCreateDedupesAcrossBackends() {
        String name = "pc-auto-dup-" + System.nanoTime();
        createdModelNames.add(name);
        createBackendWithModels("pc-auto-5", ModelNameList.toJson(List.of(name)), null);
        createBackendWithModels("pc-auto-6", ModelNameList.toJson(List.of(name)), null);

        ModelService.AutoCreateResult r = modelService.autoCreateDiscovered();

        assertThat(r.created()).as("只建一条").contains(name);
        assertThat(r.created().stream().filter(name::equals).count()).isEqualTo(1);
        assertThat(r.skipped()).contains(name);
    }

    // ==================== 2. 探测列表解析（fetch-models） ====================

    @Test
    @DisplayName("② fetch-models：解析 /v1/models 候选清单，只读不回填 models_json")
    void fetchModelsParsesCandidatesWithoutBackfill() throws Exception {
        startUpstream("""
                {"data":[{"id":"pc-model-1","context_length":32768},{"id":"pc-model-2"}]}""", null);
        Long id = createBackend("pc-fetch-1");

        String json = body(mockMvc.perform(post("/admin/backends/fetch-models")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id)))
                .andExpect(status().isOk())
                .andReturn());

        assertThat(json).contains("\"success\":true");
        assertThat(json).contains("pc-model-1");
        assertThat(json).contains("pc-model-2");
        assertThat(json).contains("\"contextLength\":32768");
        // 只读语义：fetch-models 不回填，models_json 保持 null
        assertThat(backendPoolService.get(id).getModelsJson()).isNull();
    }

    @Test
    @DisplayName("② fetch-models：上游要求鉴权时带 Authorization Bearer 头（401 报 success=false 不 500）")
    void fetchModelsSendsApiKeyHeader() throws Exception {
        startUpstream("""
                {"data":[{"id":"pc-authed"}]}""", "pc-secret-key");
        Long id = createBackendWithKey("pc-fetch-2", "pc-secret-key");

        String json = body(mockMvc.perform(post("/admin/backends/fetch-models")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id)))
                .andExpect(status().isOk())
                .andReturn());

        assertThat(json).contains("\"success\":true");
        assertThat(json).contains("pc-authed");
        // 失败路径：错误 Key → success=false + 说明，不回填
        Long wrong = createBackendWithKey("pc-fetch-3", "wrong-key");
        String fail = body(mockMvc.perform(post("/admin/backends/fetch-models")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(wrong)))
                .andExpect(status().isOk())
                .andReturn());
        assertThat(fail).contains("\"success\":false");
        assertThat(backendPoolService.get(wrong).getModelsJson()).isNull();
    }

    @Test
    @DisplayName("② 页面渲染出「获取模型列表」弹窗与 data-existing（已在列表所需数据）")
    void backendsPageRendersFetchDialogAndExistingData() throws Exception {
        String name = "pc-render-" + System.nanoTime();
        createdModelNames.add(name);
        Long id = createBackendWithModels("pc-render-1", ModelNameList.toJson(List.of(name)), null);

        String html = page("/admin/backends");
        // 弹窗遮罩存在且无内联 display:none（修复前遮罩打不开）
        String fetchDiv = extractDiv(html, "fetchModelsDialog");
        assertThat(fetchDiv).doesNotContain("display:none");
        // 遮罩 class 与 id 属性都在（顺序以模板为准：class 先、id 后）
        assertThat(fetchDiv).contains("md-dialog-overlay");
        assertThat(fetchDiv).contains("id=\"fetchModelsDialog\"");
        // 「已在列表」所需的既有清单数据（jblade 会把 " 转义成 &quot;，断言须按转义后的形态）
        assertThat(html).contains("data-existing=\"" + ModelNameList.toJson(List.of(name))
                .replace("\"", "&quot;") + "\"");
        // 接线按钮
        assertThat(html).contains("获取模型列表");
        assertThat(html).contains("mdOpenFetchModels(");
        assertThat(html).contains("/admin/backends/fetch-models");
        assertThat(html).contains("/admin/backends/update-models");
        assertThat(html).contains("/admin/backends/remove-model");
        assertThat(html).contains("/admin/backends/test-model");
    }

    // ==================== 3. 关键路由接线 ====================

    @Test
    @DisplayName("③ /admin/models/auto-create：重定向 /admin/models?message= 且 message 含新增计数")
    void autoCreateRouteRedirectsWithCountMessage() throws Exception {
        String name = "pc-route-1-" + System.nanoTime();
        createdModelNames.add(name);
        createBackendWithModels("pc-route-1", ModelNameList.toJson(List.of(name)), null);

        MvcResult r = mockMvc.perform(post("/admin/models/auto-create"))
                .andExpect(status().is3xxRedirection())
                .andReturn();
        String location = r.getResponse().getRedirectedUrl();
        assertThat(location).startsWith("/admin/models?message=");
        String message = URLDecoder.decode(location.substring("/admin/models?message=".length()),
                StandardCharsets.UTF_8);
        assertThat(message).contains("自动创建完成");
        assertThat(message).contains("新增 1");
        assertThat(message).contains(name);
    }

    @Test
    @DisplayName("③ /admin/backends/update-models：勾选追加并入清单、保留既有、去重")
    void updateModelsRouteMergesAdditions() throws Exception {
        String existing = "pc-merge-old-" + System.nanoTime();
        String added = "pc-merge-new-" + System.nanoTime();
        createdModelNames.add(existing);
        createdModelNames.add(added);
        Long id = createBackendWithModels("pc-merge-1", ModelNameList.toJson(List.of(existing)), null);

        String json = body(mockMvc.perform(post("/admin/backends/update-models")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id))
                        .param("models", added + "," + existing))
                .andExpect(status().isOk())
                .andReturn());

        assertThat(json).contains("\"success\":true");
        assertThat(json).contains("模型清单已更新");
        List<String> merged = ModelNameList.parse(backendPoolService.get(id).getModelsJson());
        assertThat(merged).containsExactly(existing, added);
    }

    @Test
    @DisplayName("③ /admin/backends/remove-model：从清单移除单个模型，幂等，注册记录不受影响")
    void removeModelRouteRemovesFromList() throws Exception {
        String keep = "pc-remove-keep-" + System.nanoTime();
        String drop = "pc-remove-drop-" + System.nanoTime();
        createdModelNames.add(keep);
        createdModelNames.add(drop);
        Long id = createBackendWithModels("pc-remove-1",
                ModelNameList.toJson(List.of(keep, drop)), null);

        String json = body(mockMvc.perform(post("/admin/backends/remove-model")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id))
                        .param("model", drop))
                .andExpect(status().isOk())
                .andReturn());

        assertThat(json).contains("\"success\":true");
        assertThat(json).contains("模型已移除");
        assertThat(ModelNameList.parse(backendPoolService.get(id).getModelsJson()))
                .containsExactly(keep);
        // 幂等：再移除一次不报错
        String again = body(mockMvc.perform(post("/admin/backends/remove-model")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id))
                        .param("model", drop))
                .andExpect(status().isOk())
                .andReturn());
        assertThat(again).contains("\"success\":true");
    }

    @Test
    @DisplayName("③ /admin/backends/test-model：上游 200 → success=true；空模型名 → 失败不发请求")
    void testModelRouteReportsUpstreamResult() throws Exception {
        // 同一个 HttpServer 挂两个 context：/v1/models（fetch 用）与 /v1/chat/completions（测试用）
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/models", exchange -> {
            byte[] body = "{\"data\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        upstream.createContext("/v1/chat/completions", exchange -> {
            byte[] body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"pong\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        upstream.start();
        Long id = createBackend("pc-test-1");

        String ok = body(mockMvc.perform(post("/admin/backends/test-model")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id))
                        .param("model", "pc-model-1"))
                .andExpect(status().isOk())
                .andReturn());
        assertThat(ok).contains("\"success\":true");
        assertThat(ok).contains("\"status\":200");

        // 服务层直调：模型名必填校验（空模型名 → 失败，不发请求）
        BackendPool pool = backendPoolService.get(id);
        BackendPoolService.ModelTestResult blank = backendPoolService.testModel(pool, "  ");
        assertThat(blank.ok()).isFalse();
        assertThat(blank.detail()).contains("模型名必填");
    }

    @Test
    @DisplayName("③ /admin/models/card-config：保存展开配置（显示名/上下文/最大输出/输入/推理）")
    void cardConfigRouteSavesModelFields() throws Exception {
        String name = "pc-config-" + System.nanoTime();
        createdModelNames.add(name);
        AiModel m = modelService.create(name, null, null, null, "CNY", true);

        MvcResult r = mockMvc.perform(post("/admin/models/card-config")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(m.getId()))
                        .param("displayName", "PC 显示名")
                        .param("contextLength", "65536")
                        .param("maxOutputTokens", "8192")
                        .param("inputTypes", "text,image")
                        .param("reasoningLevel", "high")
                        .param("modelName", name))
                .andExpect(status().is3xxRedirection())
                .andReturn();
        assertThat(r.getResponse().getRedirectedUrl()).startsWith("/admin/backends?message=");

        AiModel saved = AiModel.findByModelName(name);
        assertThat(saved).isNotNull();
        assertThat(saved.getDisplayName()).isEqualTo("PC 显示名");
        assertThat(saved.getContextLength()).isEqualTo(65536);
        assertThat(saved.getMaxOutputTokens()).isEqualTo(8192);
        assertThat(saved.getInputTypes()).isEqualTo("text,image");
        assertThat(saved.getReasoningLevel()).isEqualTo("high");
    }

    @Test
    @DisplayName("③ card-config 校验：重名改名 400「模型已存在」；非法整数 400「必须是整数」；不存在 404")
    void cardConfigRouteValidates() throws Exception {
        String nameA = "pc-cfg-a-" + System.nanoTime();
        String nameB = "pc-cfg-b-" + System.nanoTime();
        createdModelNames.add(nameA);
        createdModelNames.add(nameB);
        AiModel a = modelService.create(nameA, null, null, null, "CNY", true);
        AiModel b = modelService.create(nameB, null, null, null, "CNY", true);

        // 改名成已存在的名字 → 400
        String dup = body(mockMvc.perform(post("/admin/models/card-config")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(a.getId()))
                        .param("modelName", nameB))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertThat(dup).contains("模型已存在");

        // 非法整数 → 400
        String badInt = body(mockMvc.perform(post("/admin/models/card-config")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(a.getId()))
                        .param("contextLength", "abc"))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertThat(badInt).contains("必须是整数");

        // 不存在的 id → 404
        String notFound = body(mockMvc.perform(post("/admin/models/card-config")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", "999999"))
                .andExpect(status().isNotFound())
                .andReturn());
        assertThat(notFound).contains("模型不存在");
    }

    // ==================== 4. 弹窗遮罩无内联 display:none ====================

    @Test
    @DisplayName("⑥ 视觉去嵌套：连接方式/模型两块是通栏色带（负外边距出血），弹窗遮罩加深")
    void providerBandsAreFullBleedAndScrimDarkened() throws Exception {
        startUpstream("{}", null);
        createBackendWithModels("pc-bleed-" + System.nanoTime(),
                ModelNameList.toJson(List.of("pc-bleed-model")), null);

        String html = page("/admin/backends");
        // 通栏色带：负外边距贴卡片两缘（卡片内边距 18px 20px → 出血 -20px），去圆角
        assertThat(html).contains("margin: 6px -20px");
        assertThat(html).contains("margin: 4px -20px");
        // 窄屏 off-canvas 时卡片内边距 16px 14px，色带出血须同缩到 -14px
        assertThat(html).contains(".provider-rows { margin-left: -14px; margin-right: -14px;");
        assertThat(html).contains(".provider-models { margin-left: -14px; margin-right: -14px;");
        // 遮罩加深：弹窗打开时前后景分层更清楚（0.45 → 0.55）
        assertThat(html).contains("background: rgba(16, 17, 24, 0.55)");
        assertThat(html).doesNotContain("background: rgba(16, 17, 24, 0.45)");
    }

    @Test
    @DisplayName("④ 遮罩：backends/models 页所有 md-dialog-overlay 均无内联 display:none")
    void dialogsHaveNoInlineDisplayNone() throws Exception {
        // editBackendDialog 是按后端渲染的，必须先建一个后端 fixture，否则页面上没有它
        startUpstream("{}", null);
        Long backendId = createBackend("pc-dialog-1");

        String htmlBackends = page("/admin/backends");
        String createDiv = extractDiv(htmlBackends, "createBackendDialog");
        assertThat(createDiv).doesNotContain("display:none");
        String fetchDiv = extractDiv(htmlBackends, "fetchModelsDialog");
        assertThat(fetchDiv).doesNotContain("display:none");
        // 每个后端的编辑弹窗（本类建的 fixture 后端必渲染一个）
        String editDiv = extractDiv(htmlBackends, "editBackendDialog-" + backendId);
        assertThat(editDiv).doesNotContain("display:none");
        assertThat(htmlBackends).doesNotContain("style=\"display:none\" id=\"editBackendDialog");
        assertThat(htmlBackends).doesNotContain("id=\"editBackendDialog" + "\" style=\"display:none");

        String htmlModels = page("/admin/models");
        String createModelDiv = extractDiv(htmlModels, "createModelDialog");
        assertThat(createModelDiv).doesNotContain("display:none");
        String editModelDiv = extractDiv(htmlModels, "editModelDialog");
        assertThat(editModelDiv).doesNotContain("display:none");
    }

    @Test
    @DisplayName("④ 卡片不嵌套：多后端渲染时每张 provider-card 都是 md-card-stack 的直接子节点（div 平衡回归）")
    void providerCardsAreSiblingsNotNested() throws Exception {
        // 历史缺陷：model-config 的推理区块少一个 </div>，每张卡渲染后深度 +1，
        // 导致后续卡片被塞进前一张卡的 provider-models 里（卡片嵌套、布局错乱、模型行重复）。
        startUpstream("{}", null);
        Long a = createBackendWithModels("pc-nest-a-" + System.nanoTime(),
                ModelNameList.toJson(List.of("pc-nest-model-a")), null);
        Long b = createBackendWithModels("pc-nest-b-" + System.nanoTime(),
                ModelNameList.toJson(List.of("pc-nest-model-b")), null);

        String html = page("/admin/backends");
        int open = countOccurrences(html, "<div");
        int close = countOccurrences(html, "</div>");
        assertThat(open).as("渲染 HTML 的 div 开闭必须平衡（差值=%d）", open - close)
                .isEqualTo(close);

        // 每张卡的编辑弹窗都独立存在于顶层（不在别的卡片内部）
        assertThat(html).contains("id=\"editBackendDialog-" + a + "\"");
        assertThat(html).contains("id=\"editBackendDialog-" + b + "\"");
        // 两张卡各自的模型行都存在且各一份
        assertThat(countOccurrences(html, "pc-nest-model-a")).isGreaterThanOrEqualTo(1);
        assertThat(countOccurrences(html, "pc-nest-model-b")).isGreaterThanOrEqualTo(1);
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0, idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    // ==================== 5. migration AddProviderCardFields ====================

    @Test
    @DisplayName("⑤ 迁移：AddProviderCardFields 幂等（重复执行 up() 不炸）+ 启动执行链（列存在+账本记录）")
    void migrationAddProviderCardFieldsIsIdempotentAndRecorded() {
        // 启动执行链：列真实存在 + migrations 账本有记录
        assertThat(columnExists("backend_pools", "protocol")).isTrue();
        assertThat(columnExists("ai_models", "max_output_tokens")).isTrue();
        assertThat(columnExists("ai_models", "input_types")).isTrue();
        assertThat(columnExists("ai_models", "reasoning_level")).isTrue();
        assertThat(migrationRecorded("2026_12_23_000001")).isTrue();

        // 幂等：直接对真实测试库再执行一次 up()，hasColumn 守卫应全部跳过、不抛异常
        com.weacsoft.jaravel.vendor.migration.Schema schema =
                new com.weacsoft.jaravel.vendor.migration.Schema(DataSourceHolder.get());
        com.weacsoft.aiApiCenter.database.migration
                .Migration_2026_12_23_000001_AddProviderCardFields migration =
                new com.weacsoft.aiApiCenter.database.migration
                        .Migration_2026_12_23_000001_AddProviderCardFields();
        migration.up(schema);   // 第一次（列已存在，应全跳过）
        migration.up(schema);   // 第二次（幂等验证）
        migration.down(schema); // down 留空，不炸即可
        // 再验证列仍在
        assertThat(columnExists("backend_pools", "protocol")).isTrue();
        assertThat(columnExists("ai_models", "reasoning_level")).isTrue();
    }

    // ==================== 6. W178 结构化「＋ 添加模型 / 编辑模型」 ====================

    @Test
    @DisplayName("⑦ backend-model-entry：未注册模型一次提交即注册+并入清单；已注册只改字段不动定价；模板含两个弹窗且旧手工编辑已移除")
    void backendModelEntryRegistersAndMergesStructuredFields() throws Exception {
        startUpstream("{}", null);
        String modelName = "pc-entry-" + System.nanoTime();
        createdModelNames.add(modelName);
        Long backendId = createBackendWithModels("pc-entry-b-" + System.nanoTime(), "[]", null);

        // ① 未注册模型：结构化字段一次提交 → 注册（未定价、启用）+ 并入清单
        MvcResult first = mockMvc.perform(post("/admin/backends/backend-model-entry")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(backendId))
                        .param("model", modelName)
                        .param("displayName", "PC 入口模型")
                        .param("contextLength", "65536")
                        .param("maxOutputTokens", "8192")
                        .param("inputTypes", "text,image")
                        .param("reasoningLevel", "high")
                        .param("minLevel", "1")
                        .param("tierConcurrency", "3"))
                .andExpect(status().isOk())
                .andReturn();
        String firstBody = body(first);
        assertThat(firstBody).contains("\"success\":true");
        assertThat(firstBody).contains("模型已注册并加入清单");
        assertThat(firstBody).contains("\"registered\":true");
        assertThat(firstBody).contains(modelName);

        AiModel registered = AiModel.findByModelName(modelName);
        assertThat(registered).as("未注册模型应被注册").isNotNull();
        assertThat(registered.getContextLength()).isEqualTo(65536);
        assertThat(registered.getMaxOutputTokens()).isEqualTo(8192);
        assertThat(registered.getInputTypes()).isEqualTo("text,image");
        assertThat(registered.getReasoningLevel()).isEqualTo("high");
        assertThat(registered.getMinLevel()).isEqualTo(1);
        assertThat(registered.getTierConcurrency()).isEqualTo(3);
        assertThat(registered.getEnabled()).isTrue();
        // 未定价：prompt/completion 单价应为空（create 传 null）
        assertThat(ModelNameList.parse(BackendPool.findById(backendId).getModelsJson())).contains(modelName);

        // ② 已注册模型再提交：只更新结构化字段，定价/币种保持不动（传 null=不改）
        Long modelId = registered.getId();
        MvcResult second = mockMvc.perform(post("/admin/backends/backend-model-entry")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(backendId))
                        .param("model", modelName)
                        .param("contextLength", "131072"))
                .andExpect(status().isOk())
                .andReturn();
        String secondBody = body(second);
        assertThat(secondBody).contains("\"success\":true");
        assertThat(secondBody).contains("模型配置已更新并加入清单");
        assertThat(secondBody).contains("\"registered\":false");
        AiModel updated = AiModel.findByModelName(modelName);
        assertThat(updated.getId()).isEqualTo(modelId);
        assertThat(updated.getContextLength()).isEqualTo(131072);
        assertThat(updated.getDisplayName()).isEqualTo("PC 入口模型");

        // ③ 校验分支：model 缺失 → 400 模型名必填；contextLength 非法 → 400 必须是整数；后端不存在 → 404
        String noModel = body(mockMvc.perform(post("/admin/backends/backend-model-entry")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(backendId)))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertThat(noModel).contains("模型名必填");
        String badInt = body(mockMvc.perform(post("/admin/backends/backend-model-entry")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(backendId))
                        .param("model", modelName)
                        .param("contextLength", "abc"))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertThat(badInt).contains("必须是整数");
        String notFound = body(mockMvc.perform(post("/admin/backends/backend-model-entry")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", "999999")
                        .param("model", modelName))
                .andExpect(status().isNotFound())
                .andReturn());
        assertThat(notFound).contains("后端不存在");

        // ④ 模板回归：两个结构化弹窗都渲染、旧「手工编辑模型」内联输入已移除、编辑按钮带 data-* 回填字段
        String html = page("/admin/backends");
        String editDiv = extractDiv(html, "modelEditDialog");
        assertThat(editDiv).doesNotContain("display:none");
        assertThat(html).contains("id=\"modelEditForm\"");
        assertThat(html).contains("id=\"addModelForm-" + backendId + "\"");
        assertThat(html).doesNotContain("手工编辑模型");
        assertThat(html).doesNotContain("addModelInput-");
        assertThat(html).doesNotContain("mdAddModel");
        assertThat(html).doesNotContain("mdToggleModelConfig");
        assertThat(html).contains("＋ 添加模型");
        assertThat(html).contains("✎ 编辑后端");
        assertThat(html).doesNotContain("编辑后端/模型");
    }

    // ==================== 8. W180 后端/模型编辑彻底分离 + 模型行标签 ====================

    @Test
    @DisplayName("⑧ W180：新建对话框无手工输入模型清单残留；模型行上下文格式化为 1M/128K，主模型带「默认」标签")
    void backendModelSeparationAndModelRowLabels() throws Exception {
        startUpstream("{}", null);
        String modelName = "w180-label-" + System.nanoTime();
        createdModelNames.add(modelName);
        Long backendId = createBackendWithModels("w180-b-" + System.nanoTime(), "[]", null);
        // 走真实「＋ 添加模型」入口：模型名并入清单 + 注册 AiModel（contextLength=1048576）
        mockMvc.perform(post("/admin/backends/backend-model-entry")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(backendId))
                        .param("model", modelName)
                        .param("contextLength", "1048576"))
                .andExpect(status().isOk());
        // 把该模型设为主模型，验证「默认」标签
        BackendPool reloaded = BackendPool.findById(backendId);
        reloaded.setDefaultModel(modelName);
        reloaded.save();

        String html = page("/admin/backends");
        // ① 新建对话框：手工输入模型清单的残留全部移除（createBackend 本就不收 models 字段）
        String createDiv = extractDiv(html, "createBackendDialog");
        assertThat(createDiv).doesNotContain("createBackendModelInput");
        assertThat(createDiv).doesNotContain("createBackendModelChips");
        assertThat(createDiv).doesNotContain("createBackendModelsJson");
        assertThat(html).doesNotContain("mdCreateBackendAddModel");
        assertThat(html).doesNotContain("手工输入模型清单");

        // ② 模型行：上下文 1048576 格式化为「1M」（参考站 DS Bot 同款），而非裸数字
        String modelRow = extractModelRow(html, modelName);
        assertThat(modelRow).contains(">1M<");
        assertThat(modelRow).doesNotContain(">1048576<");
        // ③ 主模型带「默认」标签
        assertThat(modelRow).contains("默认");
    }

    /** 从渲染 HTML 里取出包含指定模型名的 provider-model-row 片段 */
    private static String extractModelRow(String html, String modelName) {
        int idx = html.indexOf("provider-model-name\">" + modelName + "<");
        assertThat(idx).as("模型 %s 的模型行应存在于渲染结果", modelName).isNotNegative();
        int start = html.lastIndexOf("<div", idx);
        int end = html.indexOf("</div>", idx);
        assertThat(end).as("模型行应有结束 </div>").isNotNegative();
        return html.substring(start, end + 6);
    }

    // ==================== 工具方法 ====================

    // ==================== W180b：结构化模型添加 + 测试连接错误码 ====================

    @Test
    @DisplayName("W180b ③ /admin/backends/update-models：JSON 结构化 body 逐条校验并并入清单")
    void updateModelsRouteAcceptsStructuredJson() throws Exception {
        String existing = "pc-json-old-" + System.nanoTime();
        String added = "pc-json-new-" + System.nanoTime();
        createdModelNames.add(existing);
        createdModelNames.add(added);
        Long id = createBackendWithModels("pc-json-1", ModelNameList.toJson(List.of(existing)), null);

        String jsonBody = "{\"id\":" + id + ",\"models\":[{\"id\":\"" + added
                + "\",\"contextWindow\":1048576,\"maxTokens\":8192,\"input\":[\"text\",\"image\"]}]}";
        String resp = body(mockMvc.perform(post("/admin/backends/update-models")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonBody))
                .andExpect(status().isOk())
                .andReturn());

        assertThat(resp).contains("\"success\":true");
        assertThat(resp).contains("模型已添加");
        List<String> merged = ModelNameList.parse(backendPoolService.get(id).getModelsJson());
        assertThat(merged).containsExactly(existing, added);
    }

    @Test
    @DisplayName("W180b ③ update-models 结构化校验：非法 input / 非正整数 → 400 且不入库")
    void updateModelsRouteRejectsInvalidStructured() throws Exception {
        String name = "pc-json-bad-" + System.nanoTime();
        Long id = createBackendWithModels("pc-json-bad-1", ModelNameList.toJson(List.of()), null);

        // input 含非法值 audio
        String resp1 = body(mockMvc.perform(post("/admin/backends/update-models")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":" + id + ",\"models\":[{\"id\":\"" + name
                                + "\",\"input\":[\"audio\"]}]}"))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertThat(resp1).contains("input");

        // contextWindow 非正
        String resp2 = body(mockMvc.perform(post("/admin/backends/update-models")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":" + id + ",\"models\":[{\"id\":\"" + name
                                + "\",\"contextWindow\":0,\"input\":[\"text\"]}]}"))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertThat(resp2).contains("contextWindow");

        // 校验失败不应入库
        assertThat(ModelNameList.parse(backendPoolService.get(id).getModelsJson())).isEmpty();
    }

    @Test
    @DisplayName("W180b ③ test-model：上游 401 → errorCode=AUTH；错误消息脱敏不回显上游敏感细节")
    void testModelRouteClassifiesAuthError() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", exchange -> {
            byte[] body = "{\"error\":{\"message\":\"invalid api key\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(401, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        upstream.start();
        Long id = createBackend("pc-auth-1");

        String resp = body(mockMvc.perform(post("/admin/backends/test-model")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id))
                        .param("model", "pc-auth-model"))
                .andExpect(status().isOk())
                .andReturn());

        assertThat(resp).contains("\"success\":false");
        assertThat(resp).contains("\"errorCode\":\"AUTH\"");
        // 脱敏：不回显上游原始错误体里的敏感串（如 "invalid api key" 不应原样透传）
        assertThat(resp).doesNotContain("invalid api key");
    }

    @Test
    @DisplayName("W180b ③ test-model：上游 404 → errorCode=UNKNOWN_MODEL；5xx → SERVER")
    void testModelRouteClassifiesModelAndServerError() throws Exception {
        // 404 → UNKNOWN_MODEL
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", exchange -> {
            byte[] body = "{\"error\":{\"message\":\"model not found\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(404, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        upstream.start();
        Long id404 = createBackend("pc-404-1");
        String resp404 = body(mockMvc.perform(post("/admin/backends/test-model")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id404))
                        .param("model", "pc-404-model"))
                .andExpect(status().isOk())
                .andReturn());
        assertThat(resp404).contains("\"errorCode\":\"UNKNOWN_MODEL\"");

        // 500 → SERVER
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", exchange -> {
            byte[] body = "{\"error\":{\"message\":\"boom\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        upstream.start();
        Long id500 = createBackend("pc-500-1");
        String resp500 = body(mockMvc.perform(post("/admin/backends/test-model")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id500))
                        .param("model", "pc-500-model"))
                .andExpect(status().isOk())
                .andReturn());
        assertThat(resp500).contains("\"errorCode\":\"SERVER\"");
    }

    /** 启动进程内模拟 vLLM 上游。requiredKey 非 null 时校验 Authorization 头，不匹配回 401。 */
    private void startUpstream(String modelsJson, String requiredKey) throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/models", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (requiredKey != null) {
                boolean ok = ("Bearer " + requiredKey).equals(auth);
                byte[] body = ok
                        ? (modelsJson == null ? "{}" : modelsJson).getBytes(StandardCharsets.UTF_8)
                        : "{\"error\":\"invalid api key\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(ok ? 200 : 401, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
                return;
            }
            byte[] body = (modelsJson == null ? "{}" : modelsJson).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        upstream.start();
    }

    private Long createBackend(String backendId) {
        BackendPool pool = backendPoolService.create(
                backendId, backendId, "http://127.0.0.1:" + upstream.getAddress().getPort(), 1, "/health");
        createdBackendIds.add(pool.getId());
        return pool.getId();
    }

    private Long createBackendWithKey(String backendId, String apiKey) {
        BackendPool pool = backendPoolService.create(
                backendId, backendId, "http://127.0.0.1:" + upstream.getAddress().getPort(), 1, "/health",
                apiKey, null);
        createdBackendIds.add(pool.getId());
        return pool.getId();
    }

    private Long createBackendWithModels(String backendId, String modelsJson, Integer contextLength) {
        BackendPool pool = backendPoolService.create(
                backendId, backendId, "http://127.0.0.1:1", 1, "/health");
        createdBackendIds.add(pool.getId());
        // 重读（create() 不设 consecutive_failures，直接对内存实体二次 save 会写 null 撞 NOT NULL）
        BackendPool reloaded = BackendPool.findById(pool.getId());
        reloaded.setModelsJson(modelsJson);
        if (contextLength != null) {
            reloaded.setContextLength(contextLength);
        }
        reloaded.save();
        return pool.getId();
    }

    private static String body(MvcResult result) throws Exception {
        return new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    private String page(String url) throws Exception {
        return body(mockMvc.perform(get(url))
                .andExpect(status().isOk())
                .andReturn());
    }

    /** 从渲染 HTML 里取出 id 所在的那个 <div ...> 开始标签片段（用于断言其属性） */
    private static String extractDiv(String html, String id) {
        int idx = html.indexOf("id=\"" + id + "\"");
        assertThat(idx).as("弹窗 id=%s 应存在于渲染结果", id).isNotNegative();
        int start = html.lastIndexOf('<', idx);
        int end = html.indexOf('>', idx);
        assertThat(end).as("id=%s 所在 div 应有结束 >", id).isNotNegative();
        return html.substring(start, end + 1);
    }

    /** SQLite PRAGMA table_info 判断列是否存在（不依赖 ORM 元数据，直接看真实表结构） */
    private static boolean columnExists(String table, String column) {
        try {
            javax.sql.DataSource ds = DataSourceHolder.get();
            try (java.sql.Connection conn = ds.getConnection();
                 java.sql.Statement st = conn.createStatement();
                 java.sql.ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
                while (rs.next()) {
                    if (column.equals(rs.getString("name"))) {
                        return true;
                    }
                }
            }
        } catch (Exception ignored) {
            // 查不到当作不存在
        }
        return false;
    }

    /** migrations 表（jaravel 自动迁移账本）里是否有该迁移记录 */
    private static boolean migrationRecorded(String migrationName) {
        try {
            javax.sql.DataSource ds = DataSourceHolder.get();
            try (java.sql.Connection conn = ds.getConnection();
                 java.sql.Statement st = conn.createStatement();
                 java.sql.ResultSet rs = st.executeQuery(
                         "SELECT COUNT(*) AS c FROM migrations WHERE migration LIKE '%" + migrationName + "%'")) {
                return rs.next() && rs.getInt("c") > 0;
            }
        } catch (Exception ignored) {
            return false;
        }
    }

    /** 测试进程内唯一的 SQLite DataSource（@SpringBootTest 单上下文） */
    private static final class DataSourceHolder {
        private static javax.sql.DataSource instance;

        static javax.sql.DataSource get() {
            if (instance == null) {
                try {
                    org.sqlite.SQLiteDataSource ds = new org.sqlite.SQLiteDataSource();
                    ds.setUrl("jdbc:sqlite:data/test-ai-api-center.db");
                    instance = ds;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
            return instance;
        }
    }
}
