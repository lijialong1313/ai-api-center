package com.weacsoft.aiApiCenter.app.http.middleware;

import com.weacsoft.aiApiCenter.app.model.AdminUser;
import com.weacsoft.jaravel.vendor.auth.facade.Auth;
import com.weacsoft.jaravel.vendor.http.controller.request.Request;
import com.weacsoft.jaravel.vendor.http.controller.response.Response;
import com.weacsoft.jaravel.vendor.http.controller.response.ResponseBuilder;
import com.weacsoft.jaravel.vendor.http.middleware.Middleware;

/**
 * 用户门户授权中间件：在 {@link AdminAuthenticate} 之后挂载。
 * <p>
 * 与 {@link RequireAdmin} 相反——门户只放行 role=user 的普通账号：
 * <ul>
 *   <li>未登录 → 302 到 {@code /admin/login}（登录入口统一，普通用户也走同一套 SSO）；</li>
 *   <li>账号停用 → 403（与后台口径一致）；</li>
 *   <li>已登录且是管理员 → 302 到 {@code /admin}（管理员不需要门户，
 *       PortalController 里也有同样的兜底跳转，这里提前拦是为了不白渲染一次页面）。</li>
 * </ul>
 * 免认证模式下本中间件不参与（由 {@code LocalDevAdminShim} 注入虚拟管理员，
 * 其 id=-1 在门户里查不到任何申请与 Key，页面自然为空）。
 */
public class RequirePortal implements Middleware {

    @Override
    public Response handle(Request request, NextFunction next, String... params) {
        AdminUser user = Auth.guard("admin").user();
        if (user == null) {
            return ResponseBuilder.redirect("/admin/login");
        }
        if (!user.isActive()) {
            return ResponseBuilder.forbidden("账号已停用，请联系管理员");
        }
        if (user.isAdmin()) {
            return ResponseBuilder.redirect("/admin");
        }
        return next.apply(request);
    }
}