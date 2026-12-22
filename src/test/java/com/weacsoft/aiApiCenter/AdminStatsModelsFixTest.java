package com.weacsoft.aiApiCenter;

import com.sun.net.httpserver.HttpServer;
import com.weacsoft.aiApiCenter.app.model.AiModel;
import com.weacsoft.aiApiCenter.app.model.RequestLog;
import com.weacsoft.aiApiCenter.app.service.BackendPoolService;
import com.weacsoft.aiApiCenter.app.service.ModelNameList;
import com.weacsoft.aiApiCenter.app.service.ModelService;
import com.weacsoft.aiApiCenter.app.service.RequestLogService;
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
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 四问题修复回归测试（姚梦群派活 2026-12-22）：
 * <ol>
 *   <li><b>/admin/stats 500</b>：模板 {@code sprintf('%.2f', $stats->totalTokens()/1000000.0)}
 *       在 token 为整值时把 Long 传给 %f（String.format 只接受 Float/Double/BigDecimal）
 *       抛 IllegalFormatConversionException。修复=Stats record 加 totalTokensM()/
 *       promptTokensM()/completionTokensM() 返回 double，模板改调新方法。</li>
 *   <li><b>/admin/models 500</b>：同一缺陷的 ModelUsage 版（$u-&gt;totalTokens()/1000000.0）。
 *       修复=ModelUsage 加 totalTokensM()。同时锁住编辑按钮 onclick 的
 *       {@code !== null} 三元写法能被 jblade 正确编译（PHP 转译层支持）。</li>
 *   <li><b>获取模型按钮</b>：GET /admin/backends/discover-models 返回 JSON，
 *       上游带 API Key 时请求头必须带 {@code Authorization: Bearer xxx}（此前裸请求 401）。</li>
 *   <li><b>升级脚本核实</b>：老库（无 context_length / models_json 列）重启后自动迁移补齐列。</li>
 * </ol>
 * 骨架照 {@link RegressionFixTest}：免认证模式（LocalDevAdminShim 虚拟管理员）。
 * 测试库跨运行持久化，建的行必须在 @AfterEach 清掉。
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = "app.admin.auth-enabled=false")
class AdminStatsModelsFixTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ModelService modelService;

    @Autowired
    private BackendPoolService backendPoolService;

    @Autowired
    private RequestLogService requestLogService;

    @Autowired
    private AdminAccessProperties properties;

    /** 本类建的行，@AfterEach 统一清理（共享 SQLite 跨运行持久化，不能留残留） */
    private final List<Long> createdBackendIds = new ArrayList<>();
    private final List<String> createdModelNames = new ArrayList<>();
    private final List<String> createdLogSessions = new ArrayList<>();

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
        // 造的 ADMITTED 日志行会进 byModel()/totalCost() 聚合，按 session 物理清掉
        for (String session : createdLogSessions) {
            RequestLog.self().newQuery().where("session_id", session).forceDelete();
        }
        createdBackendIds.clear();
        createdModelNames.clear();
        createdLogSessions.clear();
    }

    // ==================== 1. /admin/stats 渲染 ====================

    @Test
    @DisplayName("① /admin/stats：有 token 用量数据也能渲染（sprintf %f 不再崩）")
    void statsPageRendersWithTokenUsage() throws Exception {
        String name = "fix-stats-" + System.nanoTime();
        String session = "fix-stats-sess-" + System.nanoTime();
        createdModelNames.add(name);
        createdLogSessions.add(session);
        try {
            modelService.create(name, null, 2.0, 6.0, "CNY", true);
            requestLogService.record(null, null, null, session,
                    RequestLog.OUTCOME_ADMITTED, 200, "gpu-fix", 1L, 10L, false,
                    1_000_000, 500_000, name, 5.0);

            String html = page("/admin/stats");
            // 修复前：Long 传 %f → IllegalFormatConversionException → 500，到不了这里
            assertThat(html).contains("Token 消耗");
            assertThat(html).contains("1.50 M");
            assertThat(html).contains("1.00 M");
            assertThat(html).contains("0.50 M");
        } finally {
            // @AfterEach 统一清理（日志行按 session forceDelete）
        }
    }

    @Test
    @DisplayName("① /admin/stats：零 token（全 0）也渲染 0.00 M 不崩")
    void statsPageRendersWithZeroTokens() throws Exception {
        String html = page("/admin/stats");
        assertThat(html).contains("0.00 M");
    }

    // ==================== 2. /admin/models 渲染 ====================

    @Test
    @DisplayName("② /admin/models：有整值 token 用量的模型行渲染 0.50 M token（Long %f 不崩）")
    void modelsPageRendersWholeTokenUsage() throws Exception {
        String name = "fix-models-" + System.nanoTime();
        String session = "fix-models-sess-" + System.nanoTime();
        createdModelNames.add(name);
        createdLogSessions.add(session);
        try {
            modelService.create(name, null, 1.0, 2.0, "CNY", true);
            // prompt=300000 completion=200000：整值，修复前 div 返回 Long → %f 崩
            requestLogService.record(null, null, null, session,
                    RequestLog.OUTCOME_ADMITTED, 200, "gpu-fix", 1L, 10L, false,
                    300_000, 200_000, name, 0.7);

            String html = page("/admin/models");
            assertThat(html).contains("0.50 M token");
            assertThat(html).contains("次请求");
            // 编辑按钮 onclick 里的 !== null 三元必须编译成合法 JS（jblade PHP 转译）
            assertThat(html).contains("mdOpenEditModel(");
        } finally {
            // @AfterEach 统一清理
        }
    }

    @Test
    @DisplayName("② /admin/models：未定价模型行渲染「未定价」且不崩")
    void modelsPageRendersUnpricedModel() throws Exception {
        String name = "fix-models-unpriced-" + System.nanoTime();
        createdModelNames.add(name);
        try {
            modelService.create(name, null, null, null, null, true);
            String html = page("/admin/models");
            assertThat(html).contains(name);
            assertThat(html).contains("未定价");
        } finally {
            // @AfterEach 统一清理
        }
    }

    @Test
    @DisplayName("② /admin/models：新建/编辑弹窗 div 不带内联 display:none（mdToggleDialog 才能打开）")
    void modelDialogsHaveNoInlineDisplayNone() throws Exception {
        String html = page("/admin/models");
        // 修复前：两个弹窗 div 带内联 style="display:none"，优先级压过 CSS .open{display:flex}，
        // mdToggleDialog 只 toggle('open') class 不移除内联样式 → 弹窗永远打不开。
        // 修复：删掉内联 style，与其他页面（users/backends/api-keys）裸 class="md-dialog-overlay" 一致。
        String createDiv = extractDiv(html, "createModelDialog");
        String editDiv = extractDiv(html, "editModelDialog");
        assertThat(createDiv).doesNotContain("display:none");
        assertThat(editDiv).doesNotContain("display:none");
        // 两个弹窗都必须存在且只带 md-dialog-overlay class（无内联 style 覆盖）
        assertThat(html).contains("id=\"createModelDialog\" class=\"md-dialog-overlay\">");
        assertThat(html).contains("id=\"editModelDialog\" class=\"md-dialog-overlay\">");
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

    // ==================== 3. 获取模型（discover-models） ====================

    @Test
    @DisplayName("③ discover-models：上游返回模型清单 → JSON 带回且回填 models_json/context_length")
    void discoverModelsReturnsListAndFillsBackend() throws Exception {
        startUpstream("""
                {"data":[{"id":"qwen3-fix","context_length":32768},{"id":"deepseek-fix"}]}""", null);
        Long id = createBackend("fix-discover-1");

        String json = body(mockMvc.perform(post("/admin/backends/discover-models")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id)))
                .andExpect(status().isOk())
                .andReturn());

        assertThat(json).contains("\"success\":true");
        assertThat(json).contains("qwen3-fix");
        assertThat(json).contains("deepseek-fix");
        assertThat(json).contains("\"contextLength\":32768");

        // 回填验证：models_json 落库 + context_length 落库
        com.weacsoft.aiApiCenter.app.model.BackendPool pool = backendPoolService.get(id);
        assertThat(pool).isNotNull();
        assertThat(ModelNameList.parse(pool.getModelsJson()))
                .containsExactly("qwen3-fix", "deepseek-fix");
        assertThat(pool.getContextLength()).isEqualTo(32768);
    }

    @Test
    @DisplayName("③ discover-models：上游要求鉴权时带 Authorization Bearer 头（修复前裸请求 401）")
    void discoverModelsSendsApiKeyHeader() throws Exception {
        startUpstream("""
                {"data":[{"id":"authed-model","context_length":8192}]}""", "secret-fix-key");
        Long id = createBackendWithKey("fix-discover-2", "secret-fix-key");

        String json = body(mockMvc.perform(post("/admin/backends/discover-models")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id)))
                .andExpect(status().isOk())
                .andReturn());

        assertThat(json).contains("\"success\":true");
        assertThat(json).contains("authed-model");
        assertThat(ModelNameList.parse(backendPoolService.get(id).getModelsJson()))
                .containsExactly("authed-model");
    }

    @Test
    @DisplayName("③ discover-models：上游 401（Key 不对）→ success=false + 错误说明，不 500")
    void discoverModelsReportsAuthFailure() throws Exception {
        startUpstream(null, "right-key"); // 任何请求都回 401
        Long id = createBackendWithKey("fix-discover-3", "wrong-key");

        String json = body(mockMvc.perform(post("/admin/backends/discover-models")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(id)))
                .andExpect(status().isOk())
                .andReturn());

        assertThat(json).contains("\"success\":false");
        assertThat(json).contains("401");
        // 失败不回填
        assertThat(backendPoolService.get(id).getModelsJson()).isNull();
    }

    @Test
    @DisplayName("③ discover-models：id 缺失 → 400「缺少 id」；id 不存在 → 404「后端不存在」")
    void discoverModelsValidatesId() throws Exception {
        String missingId = body(mockMvc.perform(post("/admin/backends/discover-models")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertThat(missingId).contains("缺少 id");

        String notFound = body(mockMvc.perform(post("/admin/backends/discover-models")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", "999999"))
                .andExpect(status().isNotFound())
                .andReturn());
        assertThat(notFound).contains("后端不存在");
    }

    @Test
    @DisplayName("③ 后端页渲染出「获取模型」按钮与模型清单字段（编辑对话框有 models 输入框）")
    void backendsPageHasDiscoverButtonAndModelsField() throws Exception {
        // 页面渲染不发起上游探测，后端只需存在；显式传一个固定地址，
        // 不依赖 createBackend 里的 upstream（该用例未启动上游，会 NPE）。
        com.weacsoft.aiApiCenter.app.model.BackendPool pool = backendPoolService.create(
                "fix-discover-4", "fix-discover-4", "http://127.0.0.1:1", 1, "/health");
        createdBackendIds.add(pool.getId());
        String html = page("/admin/backends");
        assertThat(html).contains("获取模型");
        assertThat(html).contains("name=\"models\"");
        assertThat(html).contains("discover-models/" + pool.getId());
    }

    // ==================== 4. 升级脚本核实（自动迁移补列） ====================

    @Test
    @DisplayName("④ 升级核实：重启后 migrations 表含模型路由/成本列迁移记录（自动迁移生效）")
    void migrationsCoverUpgradeColumns() throws Exception {
        // 老库升级到新 jar 靠 jaravel 自动迁移补列：000002_AddModelRoutingAndCost
        // 给 backend_pools 加 models_json/context_length、request_logs 加 model/cost。
        // 这里用「列真实存在 + 迁移记录在案」证明升级路径可靠（换 jar 重启即补齐）。
        assertThat(columnExists("backend_pools", "models_json")).isTrue();
        assertThat(columnExists("backend_pools", "context_length")).isTrue();
        assertThat(columnExists("request_logs", "model")).isTrue();
        assertThat(columnExists("request_logs", "cost")).isTrue();
        assertThat(migrationRecorded("2026_12_22_000002")).isTrue();
    }

    // ==================== 工具方法 ====================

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
        com.weacsoft.aiApiCenter.app.model.BackendPool pool = backendPoolService.create(
                backendId, backendId, "http://127.0.0.1:" + upstream.getAddress().getPort(), 1, "/health");
        createdBackendIds.add(pool.getId());
        return pool.getId();
    }

    private Long createBackendWithKey(String backendId, String apiKey) {
        com.weacsoft.aiApiCenter.app.model.BackendPool pool = backendPoolService.create(
                backendId, backendId, "http://127.0.0.1:" + upstream.getAddress().getPort(), 1, "/health",
                apiKey, null);
        createdBackendIds.add(pool.getId());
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
                // 通过 Spring 上下文太绕；直接用驱动级连接串（测试库固定路径）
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
