package com.weacsoft.aiApiCenter.app.http.controller;

import com.weacsoft.aiApiCenter.app.model.AdminUser;
import com.weacsoft.aiApiCenter.app.service.SsoService;
import com.weacsoft.aiApiCenter.app.service.UserProvisionService;
import com.weacsoft.aiApiCenter.config.SsoProperties;
import com.weacsoft.jaravel.vendor.auth.facade.Auth;
import com.weacsoft.jaravel.vendor.http.controller.request.Request;
import com.weacsoft.jaravel.vendor.http.controller.response.Response;
import com.weacsoft.jaravel.vendor.http.controller.response.ResponseBuilder;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;

/**
 * 管理员登录：走统一身份认证（OAuth2 授权码），本系统不接触用户口令。
 * <p>
 * 流程：
 * <ol>
 *   <li>{@code GET /admin/login} → 未登录时 302 到认证系统授权页；</li>
 *   <li>用户在认证系统完成登录（验证码等由认证方处理）；</li>
 *   <li>{@code GET /admin/sso/callback?code=...} → 服务端换 token、取用户信息；</li>
 *   <li>按学工号开通/更新本地 {@link AdminUser}，{@code Auth.login(user)} 签发 JWT；</li>
 *   <li>把 JWT 写入 Cookie（浏览器访问后台用）后 302 到管理首页。</li>
 * </ol>
 * <p>
 * 管理员判定：{@code allRole} 命中 {@code app.sso.admin-roles} 才授予 {@code admin}。
 * 非管理员可以登录，访问后台时由 {@code RequireAdmin} 中间件返回 403 页面。
 */
@Controller
public class LoginController {

    private static final Logger log = LoggerFactory.getLogger(LoginController.class);

    /** JWT 在浏览器侧的 Cookie 名 */
    public static final String TOKEN_COOKIE = "ac_admin_token";

    private final SsoService ssoService;
    private final SsoProperties ssoProperties;
    private final UserProvisionService provisionService;
    private final CurrentAdmin currentAdmin;

    public LoginController(SsoService ssoService, SsoProperties ssoProperties,
                           UserProvisionService provisionService,
                           CurrentAdmin currentAdmin) {
        this.ssoService = ssoService;
        this.ssoProperties = ssoProperties;
        this.provisionService = provisionService;
        this.currentAdmin = currentAdmin;
    }

    /**
     * 登录入口：已登录则直接进后台，否则跳到统一身份认证。
     */
    public Response login(Request request) {
        if (Auth.check()) {
            return ResponseBuilder.redirect("/admin");
        }
        if (!ssoProperties.isConfigured()) {
            // 未配置 client_id/secret 时不能跳认证，渲染提示页
            return ResponseBuilder.view("admin.login", ResponseBuilder.map(
                    "title", "管理员登录",
                    "configured", false,
                    "error", "统一身份认证尚未配置（app.sso.client-id / client-secret），无法登录。"
            ));
        }

        String redirectUri = resolveRedirectUri(request);
        // 两端（授权 / 换令牌）必须用同一个 redirect_uri，先存进会话
        request.putSession(SsoService.SESSION_REDIRECT_URI, redirectUri);

        String authorizeUrl = ssoService.buildAuthorizeUrl(redirectUri);
        log.info("[sso] 跳转统一身份认证: redirectUri={}", redirectUri);
        return ResponseBuilder.redirect(authorizeUrl);
    }

    /**
     * 认证系统回调：{@code code} 换身份 → 开通账号 → 登录 → 回后台。
     */
    public Response callback(Request request) {
        String code = request.query("code");
        if (code == null || code.isBlank()) {
            return failPage("统一身份认证未返回授权码");
        }
        String redirectUri = request.session(SsoService.SESSION_REDIRECT_URI);
        if (redirectUri == null || redirectUri.isBlank()) {
            // 会话中的 redirect_uri 丢失（会话过期/被清/换实例）：此时重新推导的值
            // 可能与授权时不一致，IdP 校验 redirect_uri 不匹配会导致换 token 恒失败
            // 且用户无从自查。宁可显式失败让用户重新发起登录，也不静默重推导。
            // 例外：显式配置了 redirect_uri 时，配置值恒定、与授权时必然一致，可安全回退。
            String configured = ssoProperties.getRedirectUri();
            if (configured == null || configured.isBlank()) {
                return failPage("登录会话已过期或丢失，请重新发起登录");
            }
            redirectUri = configured;
        }

        try {
            SsoService.SsoUser ssoUser = ssoService.exchangeCode(code, redirectUri);
            AdminUser user = provisionService.provision(ssoUser);

            if (!user.isActive()) {
                return failPage("账号已被停用，请联系管理员");
            }

            // 登录：签发 JWT（守卫 admin 使用 jwt 驱动）
            Auth.login(user, "admin");
            String token = Auth.token("admin");

            String target;
            if (user.isAdmin() || provisionService.matchesAdminRole(ssoUser)) {
                target = "/admin";
            } else {
                // 普通用户：门户申请页（原先跳 /admin/forbidden 是死胡同，
                // 用户看不到任何自助入口）
                target = "/portal";
            }

            log.info("[sso] 登录成功: staffNo={}, name={}, 管理员={}",
                    user.getStaffNo(), user.getName(), user.isAdmin());

            Response response = ResponseBuilder.redirect(target);
            if (token != null && !token.isBlank()) {
                response.addCookie(buildTokenCookie(token, request));
            }
            return response;
        } catch (SsoService.SsoException e) {
            log.warn("[sso] 回调失败: {}", e.getMessage());
            return failPage(e.getMessage());
        } catch (Exception e) {
            // 未知异常细节只进日志，不回显浏览器（避免泄露内部实现）
            log.error("[sso] 回调异常", e);
            return failPage("登录失败，请稍后重试或联系管理员");
        }
    }

    /**
     * 登出：把当前 token 加入黑名单（{@code jaravel.jwt.blacklist-enabled=true}），清除 Cookie。
     */
    public Response logout(Request request) {
        try {
            Auth.logout("admin");
        } catch (Exception e) {
            log.debug("[sso] 登出时清理令牌失败（忽略）: {}", e.getMessage());
        }
        Response response = ResponseBuilder.redirect("/admin/login");
        response.addCookie(clearTokenCookie(request));
        return response;
    }

    /**
     * 当前登录者信息（JSON）。供后台页面或运维排查使用。
     */
    public Response me(Request request) {
        AdminUser user = currentAdmin.of(request);
        if (user == null) {
            return ResponseBuilder.error(401, "未登录");
        }
        return ResponseBuilder.json(ResponseBuilder.map(
                "id", user.getId(),
                "staffNo", user.getStaffNo(),
                "name", user.getName(),
                "college", user.getCollege(),
                "roles", user.roleList(),
                "admin", user.isAdmin()
        ));
    }

    /**
     * 解析本次登录要用的 {@code redirect_uri}。
     * <p>
     * 优先级：显式配置 → 按当前请求推导（支持部署在虚拟目录 / 反向代理后）。
     * 推导值时保留 scheme/host/port，只替换路径为回调地址。
     * <p>
     * 反向代理（TLS 终结）场景：nginx 以 http 转发到本服务时，
     * {@code request.getScheme()} 会得到 http、{@code Host} 头也可能是内网地址，
     * 推导出 http-on-443 的错误回调（部署包 secrets.bat 显式配置 SSO_REDIRECT_URI
     * 正是为了规避这一点）。这里在推导路径上优先采信 {@code X-Forwarded-Proto} /
     * {@code X-Forwarded-Host}——它们由反代写入、标识公网侧真实 scheme 与 host。
     * 未配置显式回调且反代未传转发头时，仍退回 servlet 推导值。
     */
    private String resolveRedirectUri(Request request) {
        String configured = ssoProperties.getRedirectUri();
        if (configured != null && !configured.isBlank()) {
            return configured;
        }
        HttpServletRequest servletRequest = request.getRequest();
        if (servletRequest == null) {
            return "/admin/sso/callback";
        }
        // 反代转发头优先（X-Forwarded-Proto 可能是逗号分隔链，取最左侧=客户端侧原始值）
        String scheme = firstForwardedToken(servletRequest.getHeader("X-Forwarded-Proto"),
                servletRequest.getScheme());
        String host = firstForwardedToken(servletRequest.getHeader("X-Forwarded-Host"),
                servletRequest.getHeader("Host"));
        if (host == null || host.isBlank()) {
            host = servletRequest.getServerName()
                    + (servletRequest.getServerPort() > 0 ? ":" + servletRequest.getServerPort() : "");
        }
        String contextPath = servletRequest.getContextPath() == null ? "" : servletRequest.getContextPath();
        return scheme + "://" + host + contextPath + "/admin/sso/callback";
    }

    /** 取 X-Forwarded-* 链最左侧 token（客户端侧原始值）；空则回退 fallback */
    private static String firstForwardedToken(String forwarded, String fallback) {
        if (forwarded == null || forwarded.isBlank()) {
            return fallback;
        }
        String first = forwarded.split(",")[0].trim();
        return first.isEmpty() ? fallback : first;
    }

    /** 登录失败页面：渲染登录页并回显原因 */
    private Response failPage(String message) {
        return ResponseBuilder.view("admin.login", ResponseBuilder.map(
                "title", "管理员登录",
                "configured", ssoProperties.isConfigured(),
                "error", message == null ? "登录失败，请重试" : message
        ));
    }

    /**
     * 构造 JWT Cookie（HttpOnly + SameSite=Lax，避免被脚本读取）。
     * <p>
     * 请求经 HTTPS 到达时附加 {@code Secure}（生产为 nginx TLS 终结 + X-Forwarded-Proto，
     * 或直连 TLS），防止令牌经明文 HTTP 泄漏；纯本地 http 开发环境不加，否则浏览器拒收 Cookie。
     */
    private jakarta.servlet.http.Cookie buildTokenCookie(String token, Request request) {
        jakarta.servlet.http.Cookie cookie = new jakarta.servlet.http.Cookie(TOKEN_COOKIE, token);
        cookie.setPath("/");
        cookie.setHttpOnly(true);
        cookie.setMaxAge((int) (24 * 3600));
        cookie.setAttribute("SameSite", "Lax");
        if (isSecureRequest(request)) {
            cookie.setSecure(true);
        }
        return cookie;
    }

    /** 清除 JWT Cookie（属性须与签发时一致，Secure 判定同上） */
    private jakarta.servlet.http.Cookie clearTokenCookie(Request request) {
        jakarta.servlet.http.Cookie cookie = new jakarta.servlet.http.Cookie(TOKEN_COOKIE, "");
        cookie.setPath("/");
        cookie.setHttpOnly(true);
        cookie.setMaxAge(0);
        if (isSecureRequest(request)) {
            cookie.setSecure(true);
        }
        return cookie;
    }

    /**
     * 当前请求是否安全（HTTPS）：直连 TLS，或反代传入 {@code X-Forwarded-Proto: https}。
     * 转发链取最左侧 token（客户端侧原始值），与 {@link #resolveRedirectUri} 口径一致。
     */
    private static boolean isSecureRequest(Request request) {
        HttpServletRequest servletRequest = request.getRequest();
        if (servletRequest == null) {
            return false;
        }
        String proto = firstForwardedToken(servletRequest.getHeader("X-Forwarded-Proto"), null);
        return "https".equalsIgnoreCase(proto) || servletRequest.isSecure();
    }
}
