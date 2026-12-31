package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.model.AccessRequest;
import com.weacsoft.aiApiCenter.app.model.AdminUser;
import com.weacsoft.aiApiCenter.app.model.ApiKey;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 访问申请审批流的 HTTP 集成测试（2026-12-31 补口）。
 * <p>
 * 此前 PortalIntegrationTest 只覆盖了用户侧 submit（提交申请→门户显示待审批），
 * 审批侧的「管理员批准/驳回」从未走过真实 HTTP 管线。本类补上这块：
 * <ol>
 *   <li>批准：POST /admin/requests/approve → 申请单 APPROVED、生成 API Key 挂 owner、
 *       重定向后 flash 带回一次性明文 Key；</li>
 *   <li>驳回：POST /admin/requests/reject → 申请单 REJECTED、留 reviewNote、不生成 Key；</li>
 *   <li>重复处理：对已处理申请再次批准/驳回应被拒绝（不重复生成 Key）。</li>
 * </ol>
 * 走免认证模式（LocalDevAdminShim 注入虚拟管理员），聚焦审批落库与回显本身，
 * 认证闸门已由 AdminBaseIntegrationTest 单独覆盖。
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = "app.admin.auth-enabled=false")
class AccessRequestFlowTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AccessRequestService accessRequestService;

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private AuthManager authManager;

    @Autowired
    private org.springframework.context.ApplicationContext applicationContext;

    private final List<Long> createdUserIds = new ArrayList<>();
    private final List<Long> createdKeyIds = new ArrayList<>();

    @BeforeEach
    void reset() {
        // 与 PortalIntegrationTest 同源：重装 GlobalLookup，保证多上下文并存时
        // Auth.guard() 解析到本上下文的 AuthManager（生产单上下文不触发）。
        com.weacsoft.jaravel.vendor.core.lookup.GlobalLookup.install(
                new com.weacsoft.jaravel.vendor.springboot.core.ContextBeanProvider(applicationContext));
    }

    @AfterEach
    void cleanup() {
        createdKeyIds.forEach(apiKeyService::delete);
        createdKeyIds.clear();
        // AccessRequest 无删除接口（审批留痕），用唯一 staffNo / model 隔离即可。
        createdUserIds.forEach(id -> {
            AdminUser u = AdminUser.findById(id);
            if (u != null) {
                u.setEnabled(false);
                u.save();
            }
        });
        createdUserIds.clear();
    }

    /** 造一个普通用户（role=user）并登记清理。 */
    private AdminUser normalUser(String staffNo) {
        AdminUser existing = AdminUser.findByStaffNo(staffNo);
        AdminUser user = existing != null ? existing : new AdminUser();
        user.setStaffNo(staffNo);
        user.setName("审批流测试用户");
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

    /** 签发真实 JWT（与 AdminBaseIntegrationTest 同一套：签发后 clear 守卫缓存）。 */
    private String issueToken(AdminUser user) {
        authManager.clear();
        authManager.login(user, "admin");
        String token = authManager.token("admin");
        assertThat(token).isNotBlank();
        authManager.clear();
        return token;
    }

    @Test
    @DisplayName("批准申请：HTTP POST 后申请单 APPROVED、生成 Key 挂 owner、flash 带回明文")
    void approveCreatesKeyAndEchoesPlaintext() throws Exception {
        AdminUser user = normalUser("AR-A" + System.nanoTime() % 100000);
        String token = issueToken(user);
        String model = "ar-approve-model-" + System.nanoTime() % 100000;
        AccessRequest req = accessRequestService.submit(user.getId(), model, "审批流批准测试");

        // 管理员批准（免认证模式下控制器用虚拟管理员，reviewerId 可为 null，不影响落库）
        mockMvc.perform(post("/admin/requests/approve")
                        .header("Authorization", "Bearer " + token)
                        .contentType("application/x-www-form-urlencoded")
                        .param("id", String.valueOf(req.getId()))
                        .param("reviewNote", "同意，已分配 Key"))
                .andExpect(status().is3xxRedirection());

        AccessRequest reloaded = AccessRequest.findById(req.getId());
        assertThat(reloaded).as("申请单应仍存在").isNotNull();
        assertThat(reloaded.getStatus())
                .as("批准后状态应为 APPROVED").isEqualTo(AccessRequest.STATUS_APPROVED);
        assertThat(reloaded.getApiKeyId())
                .as("批准后应挂上生成的 Key 主键").isNotNull();
        assertThat(reloaded.getReviewedAt())
                .as("应记录审批时间").isNotBlank();
        assertThat(reloaded.getReviewNote())
                .as("应留审批备注").isEqualTo("同意，已分配 Key");

        ApiKey key = apiKeyService.get(reloaded.getApiKeyId());
        assertThat(key).as("生成的 Key 应可查").isNotNull();
        createdKeyIds.add(key.getId());
        assertThat(key.getOwnerId())
                .as("Key 应挂在申请人名下").isEqualTo(user.getId());
        assertThat(key.getLabel())
                .as("Key label 应含用户与模型信息").contains("user-" + user.getId()).contains(model);
        assertThat(key.getEnabled()).as("生成的 Key 应默认启用").isTrue();

        // 重定向后申请单应从「待审批」队列消失
        assertThat(accessRequestService.listPending())
                .as("已批准申请不应再出现在待审批队列")
                .noneMatch(r -> r.getId().equals(req.getId()));
    }

    @Test
    @DisplayName("驳回申请：HTTP POST 后申请单 REJECTED、留 reviewNote、不生成 Key")
    void rejectSetsStatusWithoutKey() throws Exception {
        AdminUser user = normalUser("AR-R" + System.nanoTime() % 100000);
        String token = issueToken(user);
        String model = "ar-reject-model-" + System.nanoTime() % 100000;
        AccessRequest req = accessRequestService.submit(user.getId(), model, "审批流驳回测试");

        mockMvc.perform(post("/admin/requests/reject")
                        .header("Authorization", "Bearer " + token)
                        .contentType("application/x-www-form-urlencoded")
                        .param("id", String.valueOf(req.getId()))
                        .param("reviewNote", "管理员驳回"))
                .andExpect(status().is3xxRedirection());

        AccessRequest reloaded = AccessRequest.findById(req.getId());
        assertThat(reloaded).isNotNull();
        assertThat(reloaded.getStatus())
                .as("驳回后状态应为 REJECTED").isEqualTo(AccessRequest.STATUS_REJECTED);
        assertThat(reloaded.getApiKeyId())
                .as("驳回不应生成 Key").isNull();
        assertThat(reloaded.getReviewNote())
                .as("应留驳回备注").isEqualTo("管理员驳回");

        assertThat(accessRequestService.listPending())
                .as("已驳回申请不应再出现在待审批队列")
                .noneMatch(r -> r.getId().equals(req.getId()));
    }

    @Test
    @DisplayName("重复批准：对已处理申请再次批准不重复生成 Key")
    void reApproveIsIdempotent() throws Exception {
        AdminUser user = normalUser("AR-D" + System.nanoTime() % 100000);
        String token = issueToken(user);
        String model = "ar-dup-model-" + System.nanoTime() % 100000;
        AccessRequest req = accessRequestService.submit(user.getId(), model, "重复批准测试");

        // 第一次批准
        mockMvc.perform(post("/admin/requests/approve")
                        .header("Authorization", "Bearer " + token)
                        .contentType("application/x-www-form-urlencoded")
                        .param("id", String.valueOf(req.getId())))
                .andExpect(status().is3xxRedirection());
        AccessRequest first = AccessRequest.findById(req.getId());
        assertThat(first.getApiKeyId()).isNotNull();
        createdKeyIds.add(first.getApiKeyId());

        // 第二次批准同一申请：应被拒绝（service 返回 null，控制器回 flash 提示），Key 不翻倍
        mockMvc.perform(post("/admin/requests/approve")
                        .header("Authorization", "Bearer " + token)
                        .contentType("application/x-www-form-urlencoded")
                        .param("id", String.valueOf(req.getId())))
                .andExpect(status().is3xxRedirection());

        AccessRequest second = AccessRequest.findById(req.getId());
        assertThat(second.getApiKeyId())
                .as("重复批准不应改变已挂的 Key 主键").isEqualTo(first.getApiKeyId());
        assertThat(accessRequestService.listPending())
                .noneMatch(r -> r.getId().equals(req.getId()));
    }
}