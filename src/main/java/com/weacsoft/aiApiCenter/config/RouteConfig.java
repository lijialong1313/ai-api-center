package com.weacsoft.aiApiCenter.config;

import com.weacsoft.aiApiCenter.app.http.controller.AdminController;
import com.weacsoft.aiApiCenter.app.http.controller.LoginController;
import com.weacsoft.aiApiCenter.app.http.controller.OpenAiGatewayController;
import com.weacsoft.aiApiCenter.app.http.controller.PortalController;
import com.weacsoft.aiApiCenter.app.http.middleware.AdminAuthenticate;
import com.weacsoft.aiApiCenter.app.http.middleware.RequireAdmin;
import com.weacsoft.aiApiCenter.app.http.middleware.RequirePortal;
import com.weacsoft.jaravel.vendor.route.Route;
import com.weacsoft.jaravel.vendor.route.RouteCache;
import com.weacsoft.jaravel.vendor.route.Router;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * 路由注册（对齐 Laravel {@code routes/web.php}）。
 * <p>
 * 管理后台与 DSH 流量分离（文档 §9.2 第 9 条）：
 * <ul>
 *   <li>DSH 走 {@code /v1/**}（OpenAI 兼容端点）；</li>
 *   <li>管理后台走 {@code /admin/**}，挂 {@link AdminAuthenticate} + {@link RequireAdmin} 两道中间件。</li>
 * </ul>
 * 登录相关路由（{@code /admin/login}、{@code /admin/sso/callback}）不挂认证中间件。
 */
@Configuration
public class RouteConfig {

    private final LoginController loginController;
    private final AdminController adminController;
    private final OpenAiGatewayController openAiGatewayController;
    private final PortalController portalController;
    private final AdminAccessProperties adminAccess;

    public RouteConfig(LoginController loginController,
                       AdminController adminController,
                       OpenAiGatewayController openAiGatewayController,
                       PortalController portalController,
                       AdminAccessProperties adminAccess) {
        this.loginController = loginController;
        this.adminController = adminController;
        this.openAiGatewayController = openAiGatewayController;
        this.portalController = portalController;
        this.adminAccess = adminAccess;
    }

    @Bean
    public Router router() {
        // jaravel 的 RouteCache 是 JVM 级静态缓存（键为 RouteDefinition 实例），跨
        // Spring 上下文存活。测试里多个上下文先后构建各自的 Router，若不在每次构建前
        // 清空，路由的中间件链（AdminAuthenticate/RequirePortal 等）会被上一个上下文的
        // 缓存条目串用，导致 /portal 绕过认证直达控制器。生产只有单上下文，clear 为空操作。
        RouteCache.clear();
        Router router = new Router();

        // 全局中间件：裁剪空白 + 空串转 null（对齐 Laravel Kernel $middleware）
        router.middleware("trim");
        router.middleware("nullEmpty");

        // ---------- 健康探针（供运维 / 负载均衡用） ----------
        router.get("/healthz", request -> com.weacsoft.jaravel.vendor.http.controller.response.ResponseBuilder
                .json(Map.of("status", "ok")));

        // ---------- DSH 流量：OpenAI 兼容端点（文档 §9.2 第 9 条要求与后台分离） ----------
        // 走 jaravel 自己的路由与 Response 契约：流式（SSE）与 JSON 错误共用同一个
        // Response 类型，因此成功与失败可以共存于同一个处理方法。
        //
        // 注意：逐个列出端点而不是 "/**"。jaravel 的 URI 规范化会在路由末尾补斜杠，
        // "/v1/**" 会变成 "/v1/**/"，而 Spring 的 PathPattern 要求 "**" 必须在末尾，
        // 启动时会报 Invalid mapping pattern。
        router.group(Map.of(Route.Group.PREFIX, "v1"), v1 -> {
            v1.post("/chat/completions", openAiGatewayController::proxy);   // DSH 主用
            v1.post("/completions", openAiGatewayController::proxy);
            v1.post("/embeddings", openAiGatewayController::proxy);
            v1.get("/models", openAiGatewayController::proxy);
        });
        // ---------- 管理后台：登录（免认证） ----------
        router.group(Map.of(Route.Group.PREFIX, "admin"), admin -> {
            // 登录页 / 发起统一身份认证
            admin.get("/login", loginController::login);
            // 统一身份认证回调（认证系统带 code 跳回这里）
            admin.get("/sso/callback", loginController::callback);
            // 登出
            admin.get("/logout", loginController::logout);

            // ---------- 无权限提示页：已登录但非管理员 ----------
            // 必须独立于下面的 protectedAdmin 组：该组挂 RequireAdmin，
            // 若把 /admin/forbidden 留在组内，非管理员访问会被重定向回自身造成死循环。
            // 未登录（无 token）时 currentAdmin.ofOrAnonymous 渲染匿名视图，同样安全。
            admin.get("/forbidden", adminController::forbidden);

            // ---------- 管理后台：需要登录 + 管理员权限 ----------
            //
            // app.admin.auth-enabled=false 时跳过认证，改用虚拟管理员，供本机联调使用。
            // 关闭后任何能访问该端口的人都能改 Key 与后端地址，不得对外暴露。
            admin.group(Map.of(), protectedAdmin -> {
                if (adminAccess.isAuthEnabled()) {
                    protectedAdmin.middleware(new AdminAuthenticate());
                    protectedAdmin.middleware(new RequireAdmin());
                } else {
                    protectedAdmin.middleware(new LocalDevAdminShim(adminAccess));
                }

                // 概览
                protectedAdmin.get("", adminController::index);
                protectedAdmin.get("/", adminController::index);

                // 当前登录者（JSON）
                protectedAdmin.get("/me", loginController::me);

                // API Key 管理
                protectedAdmin.get("/api-keys", adminController::apiKeys);
                protectedAdmin.post("/api-keys", adminController::createApiKey);
                protectedAdmin.post("/api-keys/update", adminController::updateApiKey);
                protectedAdmin.post("/api-keys/regenerate", adminController::regenerateApiKey);
                protectedAdmin.post("/api-keys/toggle", adminController::toggleApiKey);
                protectedAdmin.post("/api-keys/delete", adminController::deleteApiKey);

                // 管理员管理
                protectedAdmin.get("/users", adminController::adminUsers);
                protectedAdmin.post("/users", adminController::createAdminUser);
                protectedAdmin.post("/users/update", adminController::updateAdminUser);
                protectedAdmin.post("/users/toggle-role", adminController::toggleAdminUserRole);
                protectedAdmin.post("/users/toggle-enabled", adminController::toggleAdminUserEnabled);
                protectedAdmin.post("/users/delete", adminController::deleteAdminUser);

                // GPU 后端管理
                protectedAdmin.get("/backends", adminController::backends);
                protectedAdmin.post("/backends", adminController::createBackend);
                protectedAdmin.post("/backends/update", adminController::updateBackend);
                protectedAdmin.post("/backends/toggle", adminController::toggleBackend);
                protectedAdmin.post("/backends/delete", adminController::deleteBackend);
                protectedAdmin.post("/backends/health-check", adminController::healthCheckBackend);
                // 模型自动发现：页面 action 用路径参数式（/admin/backends/discover-models/<id>，
                // 见 backends.blade.java），测试与表单也兼容基址式（/admin/backends/discover-models + 表单 id）。
                protectedAdmin.post("/backends/discover-models", adminController::discoverBackendModels);
                protectedAdmin.post("/backends/discover-models/{id}", adminController::discoverBackendModels);
                // 服务商卡片式（2026-12-23）：获取模型列表弹窗（只读候选）/ 更新清单 / 测试模型
                protectedAdmin.post("/backends/fetch-models", adminController::fetchBackendModels);
                protectedAdmin.post("/backends/update-models", adminController::updateBackendModels);
                protectedAdmin.post("/backends/remove-model", adminController::removeBackendModel);
                // 逐条结构化「＋ 添加模型 / 编辑模型」（W178）：并入清单 + 注册/更新模型记录
                protectedAdmin.post("/backends/backend-model-entry", adminController::backendModelEntry);
                protectedAdmin.post("/backends/test-model", adminController::testBackendModel);
                // 冒烟测试（用户 2026-12-24 需求）：向所选模型发真实短提示并校验返回内容非空，
                // 与 /health 探活、只判 HTTP 2xx 的模型测试并列，互不替代。
                protectedAdmin.post("/backends/smoke-test", adminController::smokeTestBackend);
                // W199：后端「模型档位与并发」（backend_model_tiers），与后端连接面板分离
                protectedAdmin.post("/backends/tiers/save", adminController::saveBackendModelTier);
                protectedAdmin.post("/backends/tiers/delete", adminController::deleteBackendModelTier);

                // 模型管理（定价 / 计费 / 用量）
                protectedAdmin.get("/models", adminController::models);
                protectedAdmin.post("/models", adminController::createModel);
                protectedAdmin.post("/models/update", adminController::updateModel);
                protectedAdmin.post("/models/toggle", adminController::toggleModel);
                protectedAdmin.post("/models/delete", adminController::deleteModel);
                // 一键自动创建全部探测到的模型（幂等）
                protectedAdmin.post("/models/auto-create", adminController::autoCreateModels);
                // 服务商卡片「模型展开配置」保存（显示名/上下文/最大输出/输入/推理）
                protectedAdmin.post("/models/card-config", adminController::updateModelCardConfig);
                // W199：后端模型聚合候选确认入库 / 复制同名档位 / 示例档位幂等应用
                protectedAdmin.post("/models/aggregate-confirm", adminController::confirmAggregateCandidates);
                protectedAdmin.post("/models/tiers/duplicate", adminController::duplicateModelTier);
                protectedAdmin.post("/models/apply-example-tiers", adminController::applyExampleModelTiers);

                // 访问申请审批（需求 2/5）
                protectedAdmin.get("/requests", adminController::requests);
                protectedAdmin.post("/requests/approve", adminController::approveRequest);
                protectedAdmin.post("/requests/reject", adminController::rejectRequest);

                // 用户与权重（需求 5/8）
                protectedAdmin.get("/users-manage", adminController::users);
                protectedAdmin.post("/users-manage/weight", adminController::updateUserWeight);

                // 用量统计（需求 6/7）
                protectedAdmin.get("/stats", adminController::stats);
                protectedAdmin.post("/stats/purge", adminController::purgeStats);

                // 调用流水与使用记录（W181）：按 API Key 维度聚合 + 逐条明细 + CSV 导出
                protectedAdmin.get("/usage", adminController::usage);
                protectedAdmin.get("/usage/export", adminController::usageExport);

                // 系统设置（需求 3/4）
                protectedAdmin.get("/settings", adminController::settings);
                protectedAdmin.post("/settings/save", adminController::saveSetting);
                protectedAdmin.post("/settings/health-check", adminController::runHealthCheck);
            });
        });

        // ---------- 用户门户：普通师生自助申请（需求 2/5） ----------
        // 与 /admin 分离：/admin 是管理员后台，/portal 是普通用户入口。
        // 登录统一走 /admin/login（SSO 同一套），登录后按角色分流：
        //   管理员 → /admin；普通用户 → /portal；停用账号 → /admin/forbidden。
        // 免认证模式下同样挂 LocalDevAdminShim，注入的虚拟管理员 id=-1
        // 在门户里查不到申请与 Key，页面自然为空（不影响联调）。
        //
        // 中间件挂载采用与 admin 组一致的「嵌套 group」结构：外层只做 PREFIX，
        // 内层 group 挂认证中间件再注册路由。单层 group 直接挂中间件时，
        // 路由的中间件继承在 jaravel 的 RouteCache 跨上下文复用下不可靠
        // （全量测试中 portal 路由曾绕过认证直达 controller），嵌套结构经
        // admin 组验证稳定生效。
        router.group(Map.of(Route.Group.PREFIX, "portal"), portalGroup -> {
            portalGroup.group(Map.of(), portal -> {
                if (adminAccess.isAuthEnabled()) {
                    portal.middleware(new AdminAuthenticate());
                    portal.middleware(new RequirePortal());
                } else {
                    portal.middleware(new LocalDevAdminShim(adminAccess));
                }
                portal.get("", portalController::index);
                portal.get("/", portalController::index);
                portal.post("/request", portalController::submitRequest);
            });
        });

        return router;
    }
}
