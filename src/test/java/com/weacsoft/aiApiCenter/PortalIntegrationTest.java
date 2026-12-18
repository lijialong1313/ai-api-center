package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.model.AccessRequest;
import com.weacsoft.aiApiCenter.app.model.AdminUser;
import com.weacsoft.aiApiCenter.app.service.AccessRequestService;
import com.weacsoft.aiApiCenter.app.service.ApiKeyService;
import com.weacsoft.jaravel.vendor.auth.AuthManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 用户门户（/portal）的集成测试：认证闸门、角色分流、模板真实渲染。
 * <p>
 * 用 MockMvc 走真实 Spring MVC + jaravel 路由管线，因此同时验证「路由注册」
 * 「RequirePortal 中间件」「portal.index 模板编译与渲染」三件事。
 * <p>
 * 模板是运行时编译的（jblade），只有真正发起请求才能暴露模板语法错误——
 * 这正是本测试存在的意义：把门户页面纳入回归，防止「状态码 200 但页面是登录页」
 * 这类静默缺陷混过冒烟。
 */
@SpringBootTest
@org.springframework.test.context.ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = "app.admin.auth-enabled=true")
class PortalIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuthManager authManager;

    @Autowired
    private AccessRequestService accessRequestService;

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private com.weacsoft.aiApiCenter.config.AdminAccessProperties properties;

    @Autowired
    private org.springframework.context.ApplicationContext applicationContext;

    private final List<Long> createdUserIds = new ArrayList<>();
    private final List<Long> createdRequestIds = new ArrayList<>();
    private final List<Long> createdKeyIds = new ArrayList<>();

    @BeforeEach
    void reset() {
        // jaravel 的 GlobalLookup 是 JVM 级静态单例：每个 Spring 上下文启动时都会
        // install 自己的 ContextBeanProvider，多测试上下文并存时静态 provider 被
        // 最后一个上下文覆盖。本类的中间件经 Auth 静态门面 → GlobalLookup 解析
        // AuthManager，若解析到的是别的上下文，其 ThreadLocal 守卫缓存会串用上一个
        // 请求的登录用户，导致 /portal 绕过认证直达控制器。这里把 GlobalLookup 重装
        // 回本上下文，保证 Auth.guard() 与 AuthLifecycleFilter 清理的是同一个
        // AuthManager（生产单上下文不会触发此问题）。
        com.weacsoft.jaravel.vendor.core.lookup.GlobalLookup.install(
                new com.weacsoft.jaravel.vendor.springboot.core.ContextBeanProvider(applicationContext));
    }

    @AfterEach
    void cleanup() {
        createdKeyIds.forEach(apiKeyService::delete);
        createdKeyIds.clear();
        // AccessRequest 无删除接口（审批留痕），测试用唯一 staffNo 隔离即可。
        createdRequestIds.clear();
        createdUserIds.forEach(id -> {
            AdminUser u = AdminUser.findById(id);
            if (u != null) {
                u.setEnabled(false);
                u.save();
            }
        });
        createdUserIds.clear();
    }

    /** 造一个普通用户（role=user）并登记清理 */
    private AdminUser normalUser(String staffNo) {
        AdminUser existing = AdminUser.findByStaffNo(staffNo);
        AdminUser user = existing != null ? existing : new AdminUser();
        user.setStaffNo(staffNo);
        user.setName("门户测试用户");
        user.setRoleName("学生");
        user.setAllRoles("学生");
        user.setRole("user");
        user.setEnabled(true);
        if (user.getWeight() == null) {
            user.setWeight(0);   // weight 列 NOT NULL，新建必须给值
        }
        AdminUser saved = user.save();
        Long id = saved != null ? saved.getId() : user.getId();
        if (!createdUserIds.contains(id)) {
            createdUserIds.add(id);
        }
        return saved != null ? saved : user;
    }

    /** 签发真实 JWT（与 AdminBaseIntegrationTest 同一套：签发后 clear 守卫缓存） */
    private String issueToken(AdminUser user) {
        authManager.clear();
        authManager.login(user, "admin");
        String token = authManager.token("admin");
        assertThat(token).isNotBlank();
        authManager.clear();
        return token;
    }

    @Test
    @DisplayName("未登录访问 /portal 重定向到登录页")
    void unauthenticatedPortalRedirectsToLogin() throws Exception {
        mockMvc.perform(get("/portal"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", "/admin/login"));
    }

    @Test
    @DisplayName("普通用户登录后可渲染门户：申请表单 + 我的申请 + 我的 Key 三卡齐全")
    void normalUserSeesPortal() throws Exception {
        AdminUser user = normalUser("P" + System.nanoTime() % 100000);
        String token = issueToken(user);

        String html = mockMvc.perform(get("/portal")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // 模板真实渲染的标志（任缺一即模板编译/数据通路有问题）
        assertThat(html).contains("申请使用模型");
        assertThat(html).contains("我的 API Key");
        assertThat(html).contains("还没有提交过申请");   // 新用户空态
        // 不应是登录页，也不应被弹回管理后台
        assertThat(html).doesNotContain("管理员登录");
    }

    @Test
    @DisplayName("管理员访问 /portal 被重定向回管理后台（门户不服务管理员）")
    void adminRedirectedToAdmin() throws Exception {
        // 复用 AdminBaseIntegrationTest 的同一管理员账号（T0001）：测试库持久化，
        // 该类 @BeforeEach 保证存在；新造账号会撞守卫缓存/快照问题，不复现真实路径。
        AdminUser admin = AdminUser.findByStaffNo("T0001");
        assertThat(admin).as("管理员账号 T0001 应已由 AdminBaseIntegrationTest 预置").isNotNull();

        String token = issueToken(admin);
        mockMvc.perform(get("/portal")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", "/admin"));
    }

    @Test
    @DisplayName("停用账号访问 /portal 被拒（403 提示页）")
    void disabledUserIsForbidden() throws Exception {
        AdminUser user = normalUser("PD" + System.nanoTime() % 100000);
        user.setEnabled(false);
        user.save();
        String token = issueToken(user);

        mockMvc.perform(get("/portal")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("提交申请后门户显示申请记录，状态为待审批")
    void submitRequestShowsInPortal() throws Exception {
        AdminUser user = normalUser("PS" + System.nanoTime() % 100000);
        String token = issueToken(user);

        // 直接走 service 造一条申请（等价于表单提交成功路径）
        AccessRequest req = accessRequestService.submit(user.getId(), "deepseek-chat", "备课答疑");
        createdRequestIds.add(req.getId());

        String html = mockMvc.perform(get("/portal")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("deepseek-chat");
        assertThat(html).contains("备课答疑");
        assertThat(html).contains("待审批");
        // 状态 chip 必须用大写常量比较命中，不能落到 else 分支之外
        assertThat(html).doesNotContain("已驳回");
    }

    @Test
    @DisplayName("空模型提交被拦回门户并提示（表单 required 的服务端兜底）")
    void emptyModelSubmissionRedirectsWithFlash() throws Exception {
        AdminUser user = normalUser("PE" + System.nanoTime() % 100000);
        String token = issueToken(user);

        // flash 经 session 传递：MockMvc 默认每次请求新建 session，
        // 必须用同一个 MockHttpSession 贯穿「提交→重定向→读取」两个请求，
        // 否则 PUT 写入的 flash 在 GET 时已丢失（真实浏览器靠 cookie 无此问题）。
        MockHttpSession session = new MockHttpSession();

        mockMvc.perform(post("/portal/request")
                        .session(session)
                        .header("Authorization", "Bearer " + token)
                        .contentType("application/x-www-form-urlencoded")
                        .param("model", "")
                        .param("purpose", "没选模型"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", "/portal"));

        // 重定向后门户页应带出一次性提示
        String html = mockMvc.perform(get("/portal")
                        .session(session)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("请选择或填写要使用的模型");
    }
}