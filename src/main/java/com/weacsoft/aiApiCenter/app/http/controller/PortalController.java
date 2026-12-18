package com.weacsoft.aiApiCenter.app.http.controller;

import com.weacsoft.aiApiCenter.app.model.AdminUser;
import com.weacsoft.aiApiCenter.app.service.AccessRequestService;
import com.weacsoft.aiApiCenter.app.service.ApiKeyService;
import com.weacsoft.jaravel.vendor.http.controller.request.Request;
import com.weacsoft.jaravel.vendor.http.controller.response.Response;
import com.weacsoft.jaravel.vendor.http.controller.response.ResponseBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;

import java.util.List;

/**
 * 用户门户（需求 2/5 的用户侧）：普通师生经统一身份认证登录后在此
 * <ol>
 *   <li>选择要使用的模型、填写用途，提交访问申请；</li>
 *   <li>查看申请的审批状态；批准后在「我的 Key」看到打码的 API Key 与接入指引。</li>
 * </ol>
 * <p>
 * 门户只服务 role=user 的账号：管理员访问会被引导回管理后台
 * （{@code /admin}），避免管理员在这里看到空数据误以为系统坏了。
 * <p>
 * <b>不向用户暴露任何权重字段</b>（需求 8）：Key 的 weight / level、
 * 用户的 weight 均不出现在本控制器返回的视图数据里。
 * <p>
 * Key 明文只在管理员批准的那一刻出现过一次（回显在后台），门户此后只能看到
 * 打码值与复制入口——数据库保留明文列是为了让用户能复制，这与后台同一套机制。
 */
@Controller
public class PortalController {

    private static final Logger log = LoggerFactory.getLogger(PortalController.class);

    /** 一次性消息提示的会话键 */
    private static final String SESSION_FLASH_MESSAGE = "portal_flash_message";

    private final AccessRequestService accessRequestService;
    private final ApiKeyService apiKeyService;
    private final CurrentAdmin currentAdmin;

    public PortalController(AccessRequestService accessRequestService,
                            ApiKeyService apiKeyService,
                            CurrentAdmin currentAdmin) {
        this.accessRequestService = accessRequestService;
        this.apiKeyService = apiKeyService;
        this.currentAdmin = currentAdmin;
    }

    /** 门户首页：申请入口 + 我的申请 + 我的 Key。 */
    public Response index(Request request) {
        AdminUser me = currentAdmin.ofOrAnonymous(request);
        if (me.isAdmin()) {
            // 管理员不需要门户，直接回后台
            return ResponseBuilder.redirect("/admin");
        }
        String message = takeFlash(request);

        List<com.weacsoft.aiApiCenter.app.model.AccessRequest> myRequests =
                accessRequestService.listByUser(me.getId());
        List<com.weacsoft.aiApiCenter.app.model.ApiKey> myKeys =
                apiKeyService.listByOwner(me.getId());

        return ResponseBuilder.view("portal.index", ResponseBuilder.map(
                "title", "我的申请",
                "user", me,
                "requests", myRequests,
                "requestTotal", myRequests.size(),
                "pendingCount", myRequests.stream()
                        .filter(com.weacsoft.aiApiCenter.app.model.AccessRequest::isPending).count(),
                "approvedCount", myRequests.stream()
                        .filter(r -> com.weacsoft.aiApiCenter.app.model.AccessRequest.STATUS_APPROVED
                                .equals(r.getStatus())).count(),
                "keys", myKeys,
                "keyTotal", myKeys.size(),
                "models", accessRequestService.availableModels(),
                "message", message,
                "active", "portal"
        ));
    }

    /**
     * 提交访问申请（选模型 + 填用途）。
     * <p>
     * 模型不在可选项里也接受（后端池可能刚好没有配置 default_model），
     * 但会去掉首尾空白；用途为空按「未说明」入库，不阻断提交。
     */
    public Response submitRequest(Request request) {
        AdminUser me = currentAdmin.ofOrAnonymous(request);
        String model = trimToNull(request.input("model"));
        String purpose = request.input("purpose");
        if (model == null) {
            putFlash(request, "请选择或填写要使用的模型");
            return redirectHome(request);
        }
        try {
            accessRequestService.submit(me.getId(), model, purpose);
            putFlash(request, "申请已提交，等待管理员审批");
            log.info("[portal] 用户 {} 提交申请: model={}", me.getStaffNo(), model);
        } catch (IllegalStateException e) {
            // 重复提交：同一模型已有待审批单
            putFlash(request, e.getMessage());
        } catch (IllegalArgumentException e) {
            putFlash(request, e.getMessage());
        }
        return redirectHome(request);
    }

    // ==================== 工具方法 ====================

    private Response redirectHome(Request request) {
        return ResponseBuilder.redirect("/portal");
    }

    private static void putFlash(Request request, String message) {
        request.putSession(SESSION_FLASH_MESSAGE, message);
    }

    /** 读取并清除一次性提示 */
    private static String takeFlash(Request request) {
        String message = request.session(SESSION_FLASH_MESSAGE);
        if (message != null && !message.isBlank()) {
            request.removeSessionAttribute(SESSION_FLASH_MESSAGE);
            return message;
        }
        return null;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}