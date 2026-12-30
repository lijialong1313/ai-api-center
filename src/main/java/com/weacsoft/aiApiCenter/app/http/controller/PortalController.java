package com.weacsoft.aiApiCenter.app.http.controller;

import com.weacsoft.aiApiCenter.app.model.AdminUser;
import com.weacsoft.aiApiCenter.app.model.ApiKey;
import com.weacsoft.aiApiCenter.app.service.AccessRequestService;
import com.weacsoft.aiApiCenter.app.service.ApiKeyService;
import com.weacsoft.aiApiCenter.app.service.ModelVisibilityService;
import com.weacsoft.jaravel.vendor.http.controller.request.Request;
import com.weacsoft.jaravel.vendor.http.controller.response.Response;
import com.weacsoft.jaravel.vendor.http.controller.response.ResponseBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;

import java.util.List;
import java.util.Map;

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
    private final ModelVisibilityService modelVisibilityService;

    public PortalController(AccessRequestService accessRequestService,
                            ApiKeyService apiKeyService,
                            CurrentAdmin currentAdmin,
                            ModelVisibilityService modelVisibilityService) {
        this.accessRequestService = accessRequestService;
        this.apiKeyService = apiKeyService;
        this.currentAdmin = currentAdmin;
        this.modelVisibilityService = modelVisibilityService;
    }

    /** 门户首页：申请入口 + 我的申请 + 我的 Key。 */
    public Response index(Request request) {
        AdminUser me = currentAdmin.ofOrAnonymous(request);
        // W199：免认证模式（app.admin.auth-enabled=false）由 LocalDevAdminShim 注入虚拟管理员
        // （id=-1，role=admin）用于页面展示，它不是真实管理员账号，不应把 /portal 重定向走，
        // 否则免认证下 /portal 永远 302 到 /admin、门户页无法渲染。真实管理员（id 为正）才重定向。
        boolean realAdmin = me.isAdmin() && me.getId() != null && me.getId() > 0;
        if (realAdmin) {
            // 管理员不需要门户，直接回后台
            return ResponseBuilder.redirect("/admin");
        }
        String message = takeFlash(request);

        List<com.weacsoft.aiApiCenter.app.model.AccessRequest> myRequests =
                accessRequestService.listByUser(me.getId());
        List<com.weacsoft.aiApiCenter.app.model.ApiKey> myKeys =
                apiKeyService.listByOwner(me.getId());

        // W199：用户端只展示「可用模型」和「上下文」，口径与 /v1/models 完全一致
        // （ModelVisibilityService.visibleModelsFor(key)）。无 Key 时可见列表为空，
        // 不输出任何后端地址/后端名/并发数/档位明细/min_level。
        ApiKey bestKey = pickVisibleKey(myKeys);
        List<Map<String, Object>> visibleRows = new java.util.ArrayList<>();
        List<String> modelOptions = new java.util.ArrayList<>();
        if (bestKey != null) {
            for (Map<String, Object> row : modelVisibilityService.visibleModelsFor(bestKey)) {
                Object id = row.get("id");
                if (id == null) {
                    continue;
                }
                String model = String.valueOf(id);
                Object ctx = row.get("context_length");
                Integer ctxLen = ctx instanceof Number n ? n.intValue() : parseIntOrNull(ctx == null ? null : String.valueOf(ctx));
                Map<String, Object> safe = new java.util.LinkedHashMap<>();
                safe.put("model", model);
                safe.put("context", formatContext(ctxLen));
                visibleRows.add(safe);
                modelOptions.add(model);
            }
        }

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
                "visibleModels", visibleRows,
                "visibleModelTotal", visibleRows.size(),
                "models", modelOptions,
                "message", message,
                "active", "portal",
                // W199：门户页不渲染管理侧栏/页脚（含「后端」等管理词），用户端只看到内容区
                "portalLayout", true
        ));
    }

    /**
     * 有多个 Key 时取等级最高者展示其可见模型，与 highest level 的 /v1/models 口径一致。
     * W216 P3-9：只在 enabled 的 Key 里选；全部停用时返回 null（门户可见模型为空），
     * 不再兜底返回停用 Key，避免停用 Key 的模型清单泄漏到门户。
     */
    private static ApiKey pickVisibleKey(List<ApiKey> keys) {
        ApiKey best = null;
        for (ApiKey k : keys) {
            if (!Boolean.TRUE.equals(k.getEnabled())) {
                continue;
            }
            if (best == null || k.getLevel() > best.getLevel()) {
                best = k;
            }
        }
        return best;
    }

    /** 上下文长度展示：token 以 M / K 为单位（硬规矩），null/0 显示「不限」。 */
    private static String formatContext(Integer contextLength) {
        if (contextLength == null || contextLength <= 0) {
            return "不限";
        }
        int cl = contextLength;
        if (cl >= 1048576 && cl % 1048576 == 0) {
            return (cl / 1048576) + "M token";
        }
        if (cl >= 1024 && cl % 1024 == 0) {
            return (cl / 1024) + "K token";
        }
        return cl + " token";
    }

    private static Integer parseIntOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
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
