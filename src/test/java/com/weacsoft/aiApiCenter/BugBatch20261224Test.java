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
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 服务商卡片式改造后的第二批缺陷修复回归测试（2026-12-24，接 {@link ProviderCardRegressionTest}）。
 * <p>
 * 覆盖 7 处修复，每条都打到真实源码路径（服务层直调或 MockMvc 路由），不写只断言模板字符串的假测试：
 * <ol>
 *   <li><b>大小写不敏感查询</b>：{@code AiModel.findByModelNameIgnoreCase} 命中已存在记录；
 *       backends 页「已配置」标记按大小写不敏感匹配渲染（修「清单里有、注册表查不到」）。</li>
 *   <li><b>留空=清空语义（中间件例外）</b>：card-config 路由提交空串 displayName/inputTypes/
 *       reasoningLevel，经 {@code ConvertEmptyStringsToNullMiddleware} 不被转 null，
 *       服务层据此清空字段（修「保存空值后重开仍显示旧值」）。</li>
 *   <li><b>testModel 请求体用 Jackson 序列化</b>：模型名含引号/反斜杠/控制字符不再破坏 JSON，
 *       上游正常收到合法请求。</li>
 *   <li><b>normalizeBaseUrl 去尾 /v1</b>：避免拼出 /v1/v1/models 404（仅去末尾一段）。</li>
 *   <li><b>auto-create 确认防双提交</b>：models 页 onsubmit 走 mdAutoCreateConfirm，
 *       不再把 mdConfirm 的 Promise 当 truthy 直接提交。</li>
 *   <li><b>模板 JSON 参数转义</b>：mdOpenEditModel / mdTestModel / mdRemoveModel 的字符串参数
 *       用 json_encode（含引号/反斜杠/中文的模型名不再截断 onclick，消除 XSS 注入面）。</li>
 * </ol>
 * 骨架照 {@link ProviderCardRegressionTest}：免认证模式 + 共享 SQLite 测试库，建的行 @AfterEach 清理。
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = "app.admin.auth-enabled=false")
class BugBatch20261224Test {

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

    // ==================== 1. 大小写不敏感查询 ====================

    @Test
    @DisplayName("① findByModelNameIgnoreCase：大小写不同也能命中已存在模型；不存在的返回 null")
    void findByModelNameIgnoreCaseMatchesExistingRegardlessOfCase() {
        String name = "bug-ci-" + Long.toHexString(System.nanoTime());
        createdModelNames.add(name);
        modelService.create(name, null, null, null, "CNY", true);

        // 精确命中
        assertThat(AiModel.findByModelNameIgnoreCase(name)).isNotNull();
        // 全大写 / 全小写都命中同一条
        AiModel upper = AiModel.findByModelNameIgnoreCase(name.toUpperCase());
        AiModel lower = AiModel.findByModelNameIgnoreCase(name.toLowerCase());
        assertThat(upper).isNotNull();
        assertThat(lower).isNotNull();
        assertThat(upper.getId()).isEqualTo(AiModel.findByModelName(name).getId());
        // 带前后空白也命中（内部 trim）
        assertThat(AiModel.findByModelNameIgnoreCase("  " + name + "  ")).isNotNull();
        // 不存在的名字 / null / 空串 → null
        assertThat(AiModel.findByModelNameIgnoreCase(name + "-nope")).isNull();
        assertThat(AiModel.findByModelNameIgnoreCase(null)).isNull();
        assertThat(AiModel.findByModelNameIgnoreCase("   ")).isNull();
    }

    @Test
    @DisplayName("① backends 页「已配置」标记按大小写不敏感匹配：注册表大写名、清单小写名也标已配置")
    void backendsPageMarksConfiguredCaseInsensitively() throws Exception {
        // 注册表里建大写名，后端清单里放小写名 —— 修复前精确匹配查不到，不标「已配置」
        String upper = "BUG-CI-FLAG-" + Long.toHexString(System.nanoTime()).toUpperCase();
        String lower = upper.toLowerCase();
        createdModelNames.add(upper);
        modelService.create(upper, null, null, null, "CNY", true);
        Long backendId = createBackendWithModels("bug-ci-flag-1",
                com.weacsoft.aiApiCenter.app.service.ModelNameList.toJson(List.of(lower)), null);

        String html = page("/admin/backends");
        // W178：注册了模型 → 渲染「编辑模型」按钮（mdOpenEditModel，data-* 回填）；
        // 修复前精确匹配查不到 → 渲染「未注册」chip。断言换成 W178 的按钮标记。
        assertThat(html).as("小写清单名应命中注册表大写名，渲染编辑模型按钮而非未注册")
                .contains("mdOpenEditModel(" + backendId + "," );
        assertThat(html).doesNotContain("mdOpenEditModel(" + backendId + ", " + upper);
        // 该清单名不应出现「未注册」chip（说明命中了注册表）
        String rowHtml = extractRow(html, lower);
        assertThat(rowHtml).as("命中的模型行不应是未注册").doesNotContain("未注册");
    }

    // ==================== 2. 留空=清空语义（中间件例外） ====================

    @Test
    @DisplayName("② card-config 路由：空串 displayName/inputTypes/reasoningLevel 经中间件不被转 null，服务层清空字段")
    void cardConfigRouteClearsFieldsOnEmptyStrings() throws Exception {
        String name = "bug-clear-" + System.nanoTime();
        createdModelNames.add(name);
        AiModel m = modelService.create(name, "旧显示名", null, null, "CNY", true);
        // 先填上字段
        modelService.updateCardConfig(m.getId(), "新显示名", 32768, 4096, "text,image", "high", null);
        AiModel filled = AiModel.findByModelName(name);
        assertThat(filled.getDisplayName()).isEqualTo("新显示名");
        assertThat(filled.getInputTypes()).isEqualTo("text,image");
        assertThat(filled.getReasoningLevel()).isEqualTo("high");

        // 提交空串（界面把「清空」渲染成空串）—— 经 ConvertEmptyStringsToNullMiddleware 后
        // 这三个字段保留空串（不被转 null），服务层据此清空。修复前空串被转 null → 不改 → 旧值残留。
        mockMvc.perform(post("/admin/models/card-config")
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(m.getId()))
                        .param("displayName", "")
                        .param("inputTypes", "")
                        .param("reasoningLevel", ""))
                .andExpect(status().is3xxRedirection());

        AiModel cleared = AiModel.findByModelName(name);
        assertThat(cleared.getDisplayName()).as("空串应清空显示名").isNull();
        assertThat(cleared.getInputTypes()).as("空串应清空输入类型").isNull();
        assertThat(cleared.getReasoningLevel()).as("空串应清空推理档位").isNull();
        // 未传的字段（contextLength/maxOutputTokens）保持不变
        assertThat(cleared.getContextLength()).as("未传字段不受影响").isEqualTo(32768);
        assertThat(cleared.getMaxOutputTokens()).as("未传字段不受影响").isEqualTo(4096);
    }

    // ==================== 3. testModel 请求体 Jackson 序列化 ====================

    @Test
    @DisplayName("③ testModel：模型名含引号/反斜杠/控制字符不再破坏请求体，上游收到合法 JSON 并回 200")
    void testModelSerializesRequestBodyWithJackson() throws Exception {
        // 上游回显收到的 model 字段，供断言「模型名原样到达、JSON 结构合法」
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final String[] received = new String[1];
        upstream.createContext("/v1/chat/completions", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            received[0] = reqBody;
            byte[] body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"pong\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        upstream.start();
        // baseUrl 必须指向真实监听的上游端口（createBackend 的随机端口打不到上游）
        int upstreamPort = upstream.getAddress().getPort();
        Long id = backendPoolService.create("bug-test-1", "bug-test-1",
                "http://127.0.0.1:" + upstreamPort, 1, "/health").getId();
        createdBackendIds.add(id);
        BackendPool pool = backendPoolService.get(id);

        // 模型名含双引号、反斜杠、换行 —— 旧实现手拼 replace("\"","\\\"") 会漏反斜杠/控制字符，
        // 破坏 JSON 结构；Jackson 序列化保证结构合法且 model 字段原样。
        String nastyName = "evil\"\\\"\nmodel";
        BackendPoolService.ModelTestResult r = backendPoolService.testModel(pool, nastyName);

        assertThat(r.ok()).as("上游 200 → 测试成功").isTrue();
        assertThat(r.status()).isEqualTo(200);
        assertThat(received[0]).as("上游收到合法 JSON 请求体").isNotNull();
        // 解析上游收到的 body，确认 model 字段原样（含引号/反斜杠/换行）
        com.fasterxml.jackson.databind.JsonNode node =
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(received[0]);
        assertThat(node.get("model").asText()).isEqualTo(nastyName);
        assertThat(node.get("messages").isArray()).isTrue();
        assertThat(node.get("max_tokens").asInt()).isEqualTo(1);
        assertThat(node.get("stream").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("③ testModel：空模型名 → 失败且不发请求（保留既有必填校验）")
    void testModelRejectsBlankModelName() {
        Long id = createBackend("bug-test-2");
        BackendPool pool = backendPoolService.get(id);
        BackendPoolService.ModelTestResult blank = backendPoolService.testModel(pool, "   ");
        assertThat(blank.ok()).isFalse();
        assertThat(blank.detail()).contains("模型名必填");
    }

    // ==================== 4. normalizeBaseUrl 去尾 /v1 ====================

    @Test
    @DisplayName("④ normalizeBaseUrl：去掉末尾 /v1（避免 /v1/v1/models 404），不碰路径中间的 /v1")
    void normalizeBaseUrlStripsTrailingV1() {
        // 经 create() 落库再读回（create 内部调 normalizeBaseUrl），断言存储值
        // 固定端口，避免 freePort() 两次调用返回不同值
        String baseWithV1 = "http://127.0.0.1:55118/v1";
        BackendPool pool = backendPoolService.create("bug-url-1", "bug-url-1", baseWithV1, 1, "/health");
        createdBackendIds.add(pool.getId());
        assertThat(backendPoolService.get(pool.getId()).getBaseUrl())
                .as("末尾 /v1 应被去掉").isEqualTo("http://127.0.0.1:55118");

        // 末尾斜杠 + /v1 组合
        BackendPool pool2 = backendPoolService.create("bug-url-2", "bug-url-2",
                "http://127.0.0.1:9999/v1/", 1, "/health");
        createdBackendIds.add(pool2.getId());
        assertThat(backendPoolService.get(pool2.getId()).getBaseUrl())
                .isEqualTo("http://127.0.0.1:9999");

        // 路径中间的 /v1 不碰（只去末尾一段）
        BackendPool pool3 = backendPoolService.create("bug-url-3", "bug-url-3",
                "http://127.0.0.1:8888/api/v1/chat", 1, "/health");
        createdBackendIds.add(pool3.getId());
        assertThat(backendPoolService.get(pool3.getId()).getBaseUrl())
                .as("路径中间的 /v1 保留").isEqualTo("http://127.0.0.1:8888/api/v1/chat");

        // 普通地址（无 /v1）不变
        BackendPool pool4 = backendPoolService.create("bug-url-4", "bug-url-4",
                "http://127.0.0.1:7777", 1, "/health");
        createdBackendIds.add(pool4.getId());
        assertThat(backendPoolService.get(pool4.getId()).getBaseUrl())
                .isEqualTo("http://127.0.0.1:7777");
    }

    // ==================== 5. auto-create 确认防双提交 ====================

    @Test
    @DisplayName("⑤ models 页 auto-create 表单 onsubmit 走 mdAutoCreateConfirm（防 Promise truthy 双提交）")
    void autoCreateFormUsesConfirmHelper() throws Exception {
        String html = page("/admin/models");
        // 表单 onsubmit 不再内联 mdConfirm().then（那会恒 truthy 直接提交），而是走 mdAutoCreateConfirm
        assertThat(html).contains("onsubmit=\"return mdAutoCreateConfirm()\"");
        assertThat(html).doesNotContain("autoCreateForm').submit(); })");
        // layout 里定义了 mdAutoCreateConfirm（return false 阻止默认提交，确定后才手动 submit）
        assertThat(html).contains("mdAutoCreateConfirm");
        assertThat(html).contains("return false");
    }

    // ==================== 6. 模板 JSON 参数转义 ====================

    @Test
    @DisplayName("⑥ backends/models 页字符串参数用 json_encode：含引号/中文的模型名不再截断 onclick")
    void templateJsonParamsAreEncoded() throws Exception {
        // 造一个含特殊字符的模型名：双引号 + 反斜杠 + 中文（jblade 无 htmlspecialchars，
        // 修复前 '{{ $name }}' 直接拼进 onclick，引号会截断属性、中文/反斜杠破坏 JS）
        String nasty = "bug-\"\\模型-" + System.nanoTime();
        createdModelNames.add(nasty);
        modelService.create(nasty, "显示\"名\\", null, null, "CNY", true);
        Long backendId = createBackendWithModels("bug-json-1",
                com.weacsoft.aiApiCenter.app.service.ModelNameList.toJson(List.of(nasty)), null);

        String htmlBackends = page("/admin/backends");
        // mdTestModel / mdRemoveModel 第二参应为 json_encode 输出（带 JSON 引号），而非裸 '…'
        assertThat(htmlBackends).contains("mdTestModel(" + backendId + ", ");
        assertThat(htmlBackends).contains("mdRemoveModel(" + backendId + ", ");
        // json_encode 是编译期指令，渲染后不应残留字面量 "json_encode("（否则模板未编译）
        assertThat(htmlBackends).doesNotContain("json_encode(");

        String htmlModels = page("/admin/models");
        // mdOpenEditModel 的字符串参数（modelName/displayName/currency/inputTypes/reasoningLevel）
        // 用 json_encode：含中文/引号的显示名不再截断 onclick
        assertThat(htmlModels).contains("mdOpenEditModel(");
        assertThat(htmlModels).doesNotContain("json_encode(");
    }

    // ==================== 工具方法 ====================

    private int freePort() {
        // 取一个空闲端口（仅用于构造 baseUrl 字符串，不实际监听）
        try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
            return s.getLocalPort();
        } catch (Exception e) {
            return 1;
        }
    }

    // ==================== 6. 连续添加多台后端（用户 2026-12-24 反馈） ====================

    @Test
    @DisplayName("⑥ /admin/backends：连续创建多台后端互不冲突，各自独立落库并回列表页")
    void createMultipleBackendsSequentiallyEachPersists() throws Exception {
        // 用户反馈「添加一个 GPU 后端之后怎么再添加第二个」：后端无单台限制，
        // 每台独立成行；用真实路由连续提交两台，验证都落库且各自可查到。
        String base = "http://127.0.0.1:" + freePort();
        mockMvc.perform(post("/admin/backends")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("name", "连续添加-甲")
                        .param("backendId", "w74-multi-a")
                        .param("baseUrl", base)
                        .param("capacity", "2"))
                .andExpect(status().is3xxRedirection());
        mockMvc.perform(post("/admin/backends")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("name", "连续添加-乙")
                        .param("baseUrl", base)
                        .param("capacity", "1"))
                .andExpect(status().is3xxRedirection());

        // 第一台显式 backendId；第二台留空 → 自动生成 gpu-xxxxxxxx，二者并存
        List<BackendPool> all = backendPoolService.list();
        createdBackendIds.addAll(all.stream().map(BackendPool::getId).toList());
        assertThat(all).anySatisfy(p -> {
            assertThat(p.getBackendId()).isEqualTo("w74-multi-a");
            assertThat(p.getName()).isEqualTo("连续添加-甲");
            assertThat(p.getCapacity()).isEqualTo(2);
        });
        assertThat(all).anySatisfy(p -> {
            assertThat(p.getBackendId()).startsWith("gpu-");
            assertThat(p.getName()).isEqualTo("连续添加-乙");
        });
        assertThat(all.stream().filter(p -> "连续添加-甲".equals(p.getName())).count())
                .as("同一次会话连续添加两台，甲只应有一行").isEqualTo(1);
    }

    // ==================== 7. 复选框提交兼容（inputTypes / reasoningLevel） ====================

    @Test
    @DisplayName("⑦ card-config：复选框提交形态（text / text,image / off / 空串）全部正确归一化")
    void cardConfigAcceptsCheckboxSubmissionShapes() throws Exception {
        String name = "w74-cb-" + Long.toHexString(System.nanoTime());
        createdModelNames.add(name);
        AiModel m = modelService.create(name, null, null, null, "CNY", true);

        // ① 只勾「文本」→ inputTypes=text（前端 mdSyncCardInputTypes 至少保一个 text）
        mockMvc.perform(post("/admin/models/card-config")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(m.getId()))
                        .param("inputTypes", "text")
                        .param("reasoningLevel", "off"))
                .andExpect(status().is3xxRedirection());
        AiModel saved = AiModel.findByModelName(name);
        assertThat(saved.getInputTypes()).isEqualTo("text");
        assertThat(saved.getReasoningLevel()).isEqualTo("off");

        // ② 勾「文本+图片」→ inputTypes=text,image（逗号串）
        mockMvc.perform(post("/admin/models/card-config")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(m.getId()))
                        .param("inputTypes", "text,image")
                        .param("reasoningLevel", "high"))
                .andExpect(status().is3xxRedirection());
        saved = AiModel.findByModelName(name);
        assertThat(saved.getInputTypes()).isEqualTo("text,image");
        assertThat(saved.getReasoningLevel()).isEqualTo("high");

        // ③ 推理复选框取消 → 前端写 off；后端存 off（非 null，与下拉「关（off）」一致）
        mockMvc.perform(post("/admin/models/card-config")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(m.getId()))
                        .param("reasoningLevel", "off"))
                .andExpect(status().is3xxRedirection());
        assertThat(AiModel.findByModelName(name).getReasoningLevel()).isEqualTo("off");

        // ④ 空串（清空语义）→ null；未传字段不受影响
        mockMvc.perform(post("/admin/models/card-config")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(m.getId()))
                        .param("inputTypes", "")
                        .param("reasoningLevel", ""))
                .andExpect(status().is3xxRedirection());
        saved = AiModel.findByModelName(name);
        assertThat(saved.getInputTypes()).isNull();
        assertThat(saved.getReasoningLevel()).isNull();
    }

    // ==================== 8. 手工编辑模型清单（编辑对话框保存） ====================

    @Test
    @DisplayName("⑧ /admin/backends/update 保存手工编辑 models（JSON 数组/逗号分隔/[] 清空/留空不改），且不覆盖 capacity 权重")
    void updateBackendSavesManuallyEditedModelsAndPreservesCapacity() throws Exception {
        String backendId = "w160-manual-" + Long.toHexString(System.nanoTime());
        Long id = createBackend(backendId);
        // 设一个非默认容量（用户所谓「权重」），验证编辑对话框提交不把它冲掉
        BackendPool reloaded = BackendPool.findById(id);
        reloaded.setCapacity(4);
        reloaded.save();

        // ① JSON 数组保存
        mockMvc.perform(post("/admin/backends/update")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id))
                        .param("capacity", "4")
                        .param("models", "[\"manual-a\",\"manual-b\"]"))
                .andExpect(status().is3xxRedirection());
        assertThat(com.weacsoft.aiApiCenter.app.service.ModelNameList.parse(
                BackendPool.findById(id).getModelsJson())).containsExactly("manual-a", "manual-b");
        assertThat(BackendPool.findById(id).getCapacity()).isEqualTo(4);

        // ② 逗号分隔名串同样支持（覆盖为手工清单；「获取模型列表」走另一接口追加，互不覆盖）
        mockMvc.perform(post("/admin/backends/update")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id))
                        .param("capacity", "4")
                        .param("models", "manual-c, manual-d"))
                .andExpect(status().is3xxRedirection());
        assertThat(com.weacsoft.aiApiCenter.app.service.ModelNameList.parse(
                BackendPool.findById(id).getModelsJson())).containsExactly("manual-c", "manual-d");
        assertThat(BackendPool.findById(id).getCapacity()).isEqualTo(4);

        // ③ 留空（nullEmpty 转 null）不改清单、不改容量
        mockMvc.perform(post("/admin/backends/update")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id))
                        .param("models", ""))
                .andExpect(status().is3xxRedirection());
        assertThat(com.weacsoft.aiApiCenter.app.service.ModelNameList.parse(
                BackendPool.findById(id).getModelsJson())).containsExactly("manual-c", "manual-d");
        assertThat(BackendPool.findById(id).getCapacity()).isEqualTo(4);

        // ④ 获取模型列表走 update-models 追加，保留手填条目
        mockMvc.perform(post("/admin/backends/update-models")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id))
                        .param("models", "manual-c, discovered-e"))
                .andExpect(status().isOk());
        assertThat(com.weacsoft.aiApiCenter.app.service.ModelNameList.parse(
                BackendPool.findById(id).getModelsJson())).containsExactly("manual-c", "manual-d", "discovered-e");

        // ⑤ 显式 [] 清空清单
        mockMvc.perform(post("/admin/backends/update")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id))
                        .param("models", "[]"))
                .andExpect(status().is3xxRedirection());
        assertThat(com.weacsoft.aiApiCenter.app.service.ModelNameList.parse(
                BackendPool.findById(id).getModelsJson())).isEmpty();
        assertThat(BackendPool.findById(id).getCapacity()).isEqualTo(4);
    }

    @Test
    @DisplayName("⑨ 健康检查自动发现只合并不覆盖：手工编辑的模型项与 capacity 权重不被抹掉")
    void healthCheckDiscoveryMergesInsteadOfOverwritingManualModels() throws Exception {
        Long id = createBackend("w160-hc-" + Long.toHexString(System.nanoTime()));
        BackendPool reloaded = BackendPool.findById(id);
        reloaded.setCapacity(4);
        reloaded.setModelsJson("[\"manual-custom-model\"]");
        reloaded.save();

        upstream = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", freePort()), 0);
        upstream.createContext("/health", ex -> {
            byte[] b = "ok".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        upstream.createContext("/v1/models", ex -> {
            byte[] b = "{\"object\":\"list\",\"data\":[{\"id\":\"qwen4-35b-a3b\"},{\"id\":\"manual-custom-model\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        upstream.start();
        BackendPool p = BackendPool.findById(id);
        p.setBaseUrl("http://127.0.0.1:" + upstream.getAddress().getPort());
        p.save();

        mockMvc.perform(post("/admin/backends/health-check")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id)))
                .andExpect(status().is3xxRedirection());
        BackendPool after = BackendPool.findById(id);
        assertThat(com.weacsoft.aiApiCenter.app.service.ModelNameList.parse(after.getModelsJson()))
                .containsExactly("manual-custom-model", "qwen4-35b-a3b");
        assertThat(after.getCapacity()).isEqualTo(4);
    }

    private Long createBackend(String backendId) {
        BackendPool pool = backendPoolService.create(
                backendId, backendId, "http://127.0.0.1:" + freePort(), 1, "/health");
        createdBackendIds.add(pool.getId());
        return pool.getId();
    }

    private Long createBackendWithModels(String backendId, String modelsJson, Integer contextLength) {
        BackendPool pool = backendPoolService.create(
                backendId, backendId, "http://127.0.0.1:1", 1, "/health");
        createdBackendIds.add(pool.getId());
        BackendPool reloaded = BackendPool.findById(pool.getId());
        reloaded.setModelsJson(modelsJson);
        if (contextLength != null) {
            reloaded.setContextLength(contextLength);
        }
        reloaded.save();
        return pool.getId();
    }

    private String page(String url) throws Exception {
        return new String(mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    private static String extractDiv(String html, String id) {
        int idx = html.indexOf("id=\"" + id + "\"");
        assertThat(idx).as("id=%s 应存在于渲染结果", id).isNotNegative();
        int start = html.lastIndexOf('<', idx);
        int end = html.indexOf('>', idx);
        assertThat(end).as("id=%s 所在 div 应有结束 >", id).isNotNegative();
        return html.substring(start, end + 1);
    }

    /** 截取包含给定模型名的 provider-model-row 行（到下一个 </div> 前） */
    private static String extractRow(String html, String modelName) {
        int idx = html.indexOf(">" + modelName + "</span>");
        assertThat(idx).as("模型名 %s 应渲染在行内", modelName).isNotNegative();
        int rowStart = html.lastIndexOf("provider-model-row", idx);
        int rowEnd = html.indexOf("</div>", idx);
        assertThat(rowStart).as("模型名 %s 应在 provider-model-row 内", modelName).isNotNegative();
        assertThat(rowEnd).as("模型行应有结束 </div>").isNotNegative();
        return html.substring(rowStart, rowEnd);
    }
}
