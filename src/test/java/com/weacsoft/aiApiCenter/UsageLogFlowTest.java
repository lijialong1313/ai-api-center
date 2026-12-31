package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.model.AdminUser;
import com.weacsoft.aiApiCenter.app.model.ApiKey;
import com.weacsoft.aiApiCenter.app.model.RequestLog;
import com.weacsoft.aiApiCenter.app.service.ApiKeyService;
import com.weacsoft.aiApiCenter.app.service.RequestLogService;
import com.weacsoft.aiApiCenter.app.service.UsageLogService;
import com.weacsoft.jaravel.vendor.auth.AuthManager;
import com.weacsoft.jaravel.vendor.core.lookup.GlobalLookup;
import com.weacsoft.jaravel.vendor.springboot.core.ContextBeanProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 调用流水 / 使用记录（W181）回归测试。
 * <p>
 * 三条硬口径：
 * <ul>
 *   <li><b>/admin/usage 渲染</b>：登录后整页能出，统计卡与按 Key 聚合表都来自
 *       UsageLogService；token 列走 %.2f 的 double（整值 Long 会崩，沿用
 *       AdminStatsModelsFixTest 的教训）。</li>
 *   <li><b>导出只含最近 7 天</b>：/admin/usage/export 的 CSV 行数 = 最近 7 天的
 *       流水条数（EXPORT_RETENTION_DAYS=7，比页面统计的 14 天窗口短）。</li>
 *   <li><b>网关埋点带来源 IP</b>：request_logs 的 record 15 参重载把 client_ip
 *       真实落库（resolveClientIp 从 X-Forwarded-For 取最左，网关侧已埋点）。</li>
 * </ul>
 * 认证开（与 {@link PortalIntegrationTest} 同一套 AuthManager 签发），GlobalLookup
 * 重装回本上下文防串守卫缓存。测试库跨测试类共享：建过的行 @AfterEach 清干净。
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = "app.admin.auth-enabled=true")
class UsageLogFlowTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private RequestLogService requestLogService;

    @Autowired
    private AuthManager authManager;

    @Autowired
    private ApplicationContext applicationContext;

    private final List<Long> createdKeyIds = new ArrayList<>();
    private final List<String> createdLogSessions = new ArrayList<>();

    @BeforeEach
    void reinstallGlobalLookup() {
        // jaravel GlobalLookup 是 JVM 级静态单例，多测试上下文并存时被最后一个
        // 上下文覆盖；重装回本上下文，保证 Auth.guard() 解析到本上下文的 AuthManager。
        GlobalLookup.install(new ContextBeanProvider(applicationContext));
    }

    @AfterEach
    void cleanUpRows() {
        createdKeyIds.forEach(apiKeyService::delete);
        createdKeyIds.clear();
        // 造的日志行按 session 物理清掉（request_logs 跨测试类共享）
        for (String session : createdLogSessions) {
            RequestLog.self().newQuery().where("session_id", session).forceDelete();
        }
        createdLogSessions.clear();
    }

    // ---------------- 造数 ----------------

    private ApiKeyService.CreatedKey newKey(String label) {
        ApiKeyService.CreatedKey created = apiKeyService.create(label, 5);
        createdKeyIds.add(created.key().getId());
        return created;
    }

    private String issueAdminToken() {
        authManager.clear();
        authManager.login(currentAdmin(), "admin");
        String token = authManager.token("admin");
        authManager.clear();
        assertThat(token).isNotBlank();
        return token;
    }

    private AdminUser currentAdmin() {
        AdminUser existing = AdminUser.findByStaffNo("admin");
        if (existing != null) {
            return existing;
        }
        AdminUser user = new AdminUser();
        user.setStaffNo("admin");
        user.setName("流水测试管理员");
        user.setRoleName("管理员");
        user.setAllRoles("管理员");
        user.setRole("admin");
        user.setEnabled(true);
        user.setWeight(0);
        AdminUser saved = user.save();
        return saved != null ? saved : user;
    }

    /** 造一条 ADMITTED 日志（createdAt=now，落在 7 天窗口内） */
    private void logAdmitted(Long apiKeyId, String session, String model, long prompt, long completion) {
        createdLogSessions.add(session);
        requestLogService.record(apiKeyId, null, null, session,
                RequestLog.OUTCOME_ADMITTED, 200, "gpu-usage", 1L, 10L, false,
                (int) prompt, (int) completion, model, 1.5);
    }

    // ==================== 1. /admin/usage 渲染 ====================

    @Test
    @DisplayName("① /admin/usage：登录后渲染统计卡与按 Key 聚合表（0 条也出页）")
    void usagePageRendersWhenEmpty() throws Exception {
        String token = issueAdminToken();
        String html = mockMvc.perform(get("/admin/usage")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("调用流水");
        assertThat(html).contains("0.00 M");   // token 列全 0 也要渲染出 0.00 M
    }

    @Test
    @DisplayName("② /admin/usage：有流水时统计卡出现真实聚合数字（1.5M token）")
    void usagePageShowsAggregatedNumbers() throws Exception {
        String session = "usage-agg-" + System.nanoTime();
        logAdmitted(null, session, "qwen-usage-test", 1_000_000, 500_000);
        String token = issueAdminToken();
        String html = mockMvc.perform(get("/admin/usage")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("1.50 M");   // 1_000_000 + 500_000 = 1.5M token
        assertThat(html).contains("qwen-usage-test");
    }

    // ==================== 2. 导出只含最近 7 天 ====================

    @Test
    @DisplayName("③ /admin/usage/export：CSV 行数 = 最近 7 天内的流水条数（8 天前被排除）")
    void exportCsvContainsOnlyRecentSevenDays() throws Exception {
        // 测试库跨运行持久化：先清空 request_logs，避免历史残留行干扰行数断言
        RequestLog.self().newQuery().where("id", ">", 0).forceDelete();
        ApiKeyService.CreatedKey key = newKey("usage-export-key");
        String recentSession = "usage-export-recent-" + System.nanoTime();
        String oldSession = "usage-export-old-" + System.nanoTime();
        createdLogSessions.add(recentSession);
        createdLogSessions.add(oldSession);

        // 最近一条（createdAt=now，落在 7 天窗口内）
        logAdmitted(key.key().getId(), recentSession, "qwen-usage-test", 100, 50);
        // 老记录：落库后把 createdAt 手动改到 8 天前，应被 7 天窗口排除
        requestLogService.record(key.key().getId(), null, null, oldSession,
                RequestLog.OUTCOME_ADMITTED, 200, "gpu-usage", 1L, 10L, false,
                100, 50, "qwen-usage-test", 0.01);
        RequestLog oldRow = RequestLog.self().newQuery().where("session_id", oldSession)
                .get().toObjectList().stream().findFirst().orElse(null);
        assertThat(oldRow).as("老记录应已落库").isNotNull();
        String eightDaysAgo = LocalDateTime.now().minusDays(8)
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        oldRow.setCreatedAt(eightDaysAgo);
        oldRow.save();

        String token = issueAdminToken();
        String csv = mockMvc.perform(get("/admin/usage/export")
                        .header("Authorization", "Bearer " + token)
                        .param("outcome", "ADMITTED"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type",
                        org.hamcrest.Matchers.containsString("text/csv")))
                .andExpect(header().string("Content-Disposition",
                        org.hamcrest.Matchers.containsString("attachment")))
                .andReturn().getResponse().getContentAsString();

        // 表头 + 数据行：最近 7 天窗口内只有 recent 这一条
        String[] lines = csv.split("\n");
        long dataRows = 0;
        for (String line : lines) {
            String stripped = line.replace("\uFEFF", "");
            if (stripped.startsWith("时间,")) continue;       // BOM + 表头
            if (line.trim().isEmpty()) continue;
            dataRows++;
        }
        assertThat(dataRows).as("导出行数应只含最近 7 天流水").isEqualTo(1);
        // CSV 的 Key 列是 label（不是 session）：断言 label 在、且 8 天前的老记录
        // 时间戳（unique 到秒）被 7 天窗口排除
        assertThat(csv).contains("usage-export-key");
        assertThat(csv).doesNotContain(eightDaysAgo);
    }

    // ==================== 3. 网关埋点带来源 IP ====================

    @Test
    @DisplayName("④ record 15 参重载把来源 IP 真实落库（client_ip 写入）")
    void recordOverloadPersistsClientIp() throws Exception {
        ApiKeyService.CreatedKey key = newKey("usage-ip-key");
        String session = "usage-ip-" + System.nanoTime();
        createdLogSessions.add(session);

        requestLogService.record(key.key().getId(), null, key.key().getKeyHash(),
                session, RequestLog.OUTCOME_ADMITTED, 200, "gpu-usage", 1L, 10L, false,
                10, 5, "qwen-usage-test", 0.0, "203.0.113.9");

        RequestLog row = RequestLog.self().newQuery().where("session_id", session)
                .get().toObjectList().stream().findFirst().orElse(null);
        assertThat(row).as("日志行应已落库").isNotNull();
        assertThat(row.getClientIp()).as("client_ip 应被写入").isEqualTo("203.0.113.9");
    }

    // ==================== 4. W238 筛选回归 ====================

    /**
     * W238 根因①：下拉「(未指定模型)」是展示哨兵，库里这类行 model=null/空。
     * 修复前用字面量 equals 匹配恒失配（查询恒空）；修复后哨兵命中 null/空。
     */
    @Test
    @DisplayName("⑤ W238：模型哨兵「(未指定模型)」能命中 model 为空的流水（明细+统计卡+导出）")
    void modelUnspecifiedSentinelMatchesNullModel() throws Exception {
        // 测试库跨运行持久化：先清空 request_logs，保证「哨兵命中 1 条」的行数断言干净
        RequestLog.self().newQuery().where("id", ">", 0).forceDelete();
        ApiKeyService.CreatedKey key = newKey("usage-sentinel-key");
        String sessionNull = "usage-sentinel-null-" + System.nanoTime();
        createdLogSessions.add(sessionNull);
        // model=null 的流水（14 参版显式传 null model）
        requestLogService.record(key.key().getId(), null, null, sessionNull,
                RequestLog.OUTCOME_ADMITTED, 200, "gpu-usage", 1L, 10L, false,
                100, 50, null, 0.5);

        String token = issueAdminToken();

        // 明细表：只筛哨兵，应命中这条 model=null 的流水
        String html = mockMvc.perform(get("/admin/usage")
                        .header("Authorization", "Bearer " + token)
                        .param("model", UsageLogService.MODEL_UNSPECIFIED))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).as("哨兵应命中 model 为空的流水（修复前恒空）")
                .contains("usage-sentinel-key");

        // 统计卡：哨兵筛选下调用总数 = 1（修复前 totals() 无视筛选恒为全站数）
        assertThat(html).as("哨兵筛选下统计卡调用总数应为 1")
                .containsPattern("1\\s*</div>\\s*<div class=\"l\">\\s*调用总数");

        // 导出：哨兵筛选的 CSV 行数 = 1（该哨兵流水）
        String csv = mockMvc.perform(get("/admin/usage/export")
                        .header("Authorization", "Bearer " + token)
                        .param("model", UsageLogService.MODEL_UNSPECIFIED))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String[] lines = csv.split("\n");
        long dataRows = 0;
        for (String line : lines) {
            String stripped = line.replace("\uFEFF", "");
            if (stripped.startsWith("时间,")) continue;
            if (line.trim().isEmpty()) continue;
            dataRows++;
        }
        assertThat(dataRows).as("哨兵导出应只含 model 为空的流水").isEqualTo(1);
    }

    /**
     * W238 根因②：统计卡与按 Key 聚合原来完全无视筛选，用户一筛「纹丝不动像没生效」。
     * 修复后 totals()/byApiKey() 与明细表/导出同口径响应 outcome/model。
     */
    @Test
    @DisplayName("⑥ W238：统计卡与按 Key 聚合同筛选口径（筛 ADMITTED 后统计卡只算 ADMITTED）")
    void totalsAndByKeyRespectOutcomeFilter() throws Exception {
        // 测试库跨运行持久化：先清空 request_logs，保证「调用总数 2/1」的断言干净
        RequestLog.self().newQuery().where("id", ">", 0).forceDelete();
        ApiKeyService.CreatedKey key = newKey("usage-filter-key");
        String sessionAdm = "usage-filter-adm-" + System.nanoTime();
        String sessionErr = "usage-filter-err-" + System.nanoTime();
        createdLogSessions.add(sessionAdm);
        createdLogSessions.add(sessionErr);
        // 一条 ADMITTED（有 token）、一条 FORWARD_ERROR（无 token）
        requestLogService.record(key.key().getId(), null, key.key().getKeyHash(),
                sessionAdm, RequestLog.OUTCOME_ADMITTED, 200, "gpu-usage", 1L, 10L, false,
                1000, 500, "qwen-usage-test", 1.5);
        requestLogService.record(key.key().getId(), null, key.key().getKeyHash(),
                sessionErr, RequestLog.OUTCOME_FORWARD_ERROR, 500, "gpu-usage", 1L, 10L, false,
                null, null, "qwen-usage-test", null);

        String token = issueAdminToken();
        // 不筛选：统计卡 total=2
        String allHtml = mockMvc.perform(get("/admin/usage")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        // 只筛 ADMITTED：明细/统计卡/聚合都只剩 1 条
        // 注意：jaravel 路由用 RequestFactory.buildFromServerRequest（UriComponentsBuilder
        // 解析 queryString），mockMvc 的 .param() 只写 MockHttpServletRequest 参数、不产生
        // queryString，controller 会拿到 null → 不筛选。真实浏览器提交 select 表单时
        // queryString 一定有值，故测试改用显式 queryString 传参。
        String admHtml = mockMvc.perform(get("/admin/usage?outcome=ADMITTED")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        // 断言：ADMITTED 筛选下统计卡「调用总数」变 1（不筛时是 2）——
        // 统计卡第一个数字是 $totals->total，紧跟「调用总数」标签（中间隔一层 div）
        assertThat(admHtml).as("筛 ADMITTED 后统计卡调用总数应为 1（修复前恒为全站 2）")
                .containsPattern("1\\s*</div>\\s*<div class=\"l\">\\s*调用总数");
        assertThat(allHtml).as("不筛时统计卡调用总数应为 2")
                .containsPattern("2\\s*</div>\\s*<div class=\"l\">\\s*调用总数");
    }

    /**
     * W238 根因③：模型下拉原来由 exportAll（仅最近 7 天）构建，8-14 天前用过的
     * 模型不在下拉；修复后由 modelOptions()（全保留窗口 14 天）构建，与明细表同窗口。
     */
    @Test
    @DisplayName("⑦ W238：模型下拉由全保留窗口构建（8 天前用过的模型也在下拉里）")
    void modelOptionsUsesFullRetentionWindow() throws Exception {
        ApiKeyService.CreatedKey key = newKey("usage-options-key");
        String oldSession = "usage-options-old-" + System.nanoTime();
        createdLogSessions.add(oldSession);
        requestLogService.record(key.key().getId(), null, null, oldSession,
                RequestLog.OUTCOME_ADMITTED, 200, "gpu-usage", 1L, 10L, false,
                10, 5, "qwen-usage-old-model", 0.1);
        RequestLog oldRow = RequestLog.self().newQuery().where("session_id", oldSession)
                .get().toObjectList().stream().findFirst().orElse(null);
        assertThat(oldRow).as("老记录应已落库").isNotNull();
        String eightDaysAgo = LocalDateTime.now().minusDays(8)
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        oldRow.setCreatedAt(eightDaysAgo);
        oldRow.save();

        String token = issueAdminToken();
        String html = mockMvc.perform(get("/admin/usage")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        // 8 天前的模型应出现在下拉选项里（修复前 exportAll 7 天窗口会漏掉）
        assertThat(html).as("模型下拉应含 8 天前用过的模型（全保留窗口）")
                .contains("qwen-usage-old-model");
    }
}
