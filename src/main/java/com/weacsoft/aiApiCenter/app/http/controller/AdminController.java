package com.weacsoft.aiApiCenter.app.http.controller;

import com.weacsoft.aiApiCenter.app.model.AdminUser;
import com.weacsoft.aiApiCenter.app.model.AiModel;
import com.weacsoft.aiApiCenter.app.model.ApiKey;
import com.weacsoft.aiApiCenter.app.model.BackendPool;
import com.weacsoft.aiApiCenter.app.model.BackendModelTier;
import com.weacsoft.aiApiCenter.app.service.AiModelService;
import com.weacsoft.aiApiCenter.app.service.ApiKeyService;
import com.weacsoft.aiApiCenter.app.service.BackendModelTierService;
import com.weacsoft.aiApiCenter.app.service.BackendPoolService;
import com.weacsoft.aiApiCenter.app.service.AdminUserService;
import com.weacsoft.aiApiCenter.app.service.AccessRequestService;
import com.weacsoft.aiApiCenter.app.service.ModelVisibilityService;
import com.weacsoft.aiApiCenter.app.service.UserAdminService;
import com.weacsoft.aiApiCenter.app.service.ModelService;
import com.weacsoft.aiApiCenter.app.service.ModelValidation;
import com.weacsoft.aiApiCenter.app.service.StatsService;
import com.weacsoft.aiApiCenter.app.service.SettingService;
import com.weacsoft.aiApiCenter.app.service.HealthCheckScheduler;
import com.weacsoft.aiApiCenter.app.service.UsageLogService;
import com.weacsoft.aiApiCenter.app.model.RequestLog;
import com.weacsoft.aiApiCenter.app.model.AccessRequest;
import com.weacsoft.aiApiCenter.app.model.Setting;
import com.weacsoft.aiApiCenter.app.service.SchedulerConfigCache;
import com.weacsoft.jaravel.vendor.http.controller.request.Request;
import com.weacsoft.jaravel.vendor.http.controller.response.Response;
import com.weacsoft.jaravel.vendor.http.controller.response.ResponseBuilder;

import java.util.Map;
import org.springframework.stereotype.Controller;

import java.util.List;

/**
 * 管理后台页面与接口（文档 §5）：
 * <ul>
 *   <li>{@code /admin} 首页（概览）</li>
 *   <li>API Key 管理：列表 / 新建 / 改名 / 改权重 / 改等级 / 启停 / 重新生成 / 删除</li>
 *   <li>GPU 后端管理：列表 / 新建 / 编辑 / 启停 / 删除 / 健康检查</li>
 *   <li>管理员管理：列表 / 新建 / 编辑 / 切换角色 / 启停 / 删除</li>
 * </ul>
 * 认证与授权由 {@code AdminAuthenticate} + {@code RequireAdmin} 两道中间件保证（见 {@code RouteConfig}）。
 */
@Controller
public class AdminController {

    private final ApiKeyService apiKeyService;
    private final BackendPoolService backendPoolService;
    private final SchedulerConfigCache configCache;
    private final CurrentAdmin currentAdmin;
    private final AdminUserService adminUserService;
    private final AccessRequestService accessRequestService;
    private final UserAdminService userAdminService;
    private final ModelService modelService;
    private final StatsService statsService;
    private final SettingService settingService;
    private final HealthCheckScheduler healthCheckScheduler;
    private final UsageLogService usageLogService;
    private final BackendModelTierService backendModelTierService;
    private final ModelVisibilityService modelVisibilityService;
    private final AiModelService aiModelService;

    public AdminController(ApiKeyService apiKeyService,
                           BackendPoolService backendPoolService,
                           SchedulerConfigCache configCache,
                           CurrentAdmin currentAdmin,
                           AdminUserService adminUserService,
                           AccessRequestService accessRequestService,
                           UserAdminService userAdminService,
                           ModelService modelService,
                           StatsService statsService,
                           SettingService settingService,
                           HealthCheckScheduler healthCheckScheduler,
                           UsageLogService usageLogService,
                           BackendModelTierService backendModelTierService,
                           ModelVisibilityService modelVisibilityService,
                           AiModelService aiModelService) {
        this.apiKeyService = apiKeyService;
        this.backendPoolService = backendPoolService;
        this.configCache = configCache;
        this.currentAdmin = currentAdmin;
        this.adminUserService = adminUserService;
        this.accessRequestService = accessRequestService;
        this.userAdminService = userAdminService;
        this.modelService = modelService;
        this.statsService = statsService;
        this.settingService = settingService;
        this.healthCheckScheduler = healthCheckScheduler;
        this.usageLogService = usageLogService;
        this.backendModelTierService = backendModelTierService;
        this.modelVisibilityService = modelVisibilityService;
        this.aiModelService = aiModelService;
    }

    // ==================== 首页 ====================

    /** 后台首页：概览统计。 */
    public Response index(Request request) {
        AdminUser user = currentAdmin.ofOrAnonymous(request);
        List<ApiKey> keys = apiKeyService.list();
        List<BackendPool> backends = backendPoolService.list();

        long enabledKeys = keys.stream().filter(ApiKey::isUsable).count();
        long enabledBackends = backends.stream().filter(BackendPool::isUsable).count();
        int totalCapacity = backends.stream()
                .filter(BackendPool::isUsable)
                .mapToInt(b -> b.getCapacity() == null ? 0 : b.getCapacity())
                .sum();

        return ResponseBuilder.view("admin.dashboard", ResponseBuilder.map(
                "title", "控制台",
                "user", user,
                "keyCount", keys.size(),
                "enabledKeyCount", enabledKeys,
                "backendCount", backends.size(),
                "enabledBackendCount", enabledBackends,
                "totalCapacity", totalCapacity,
                "adminCount", adminUserService.countAdmins(),
                "active", "dashboard"
        ));
    }

    // ==================== API Key 管理 ====================

    /** 一次性明文提示的会话键（创建/重新生成后写入，列表页读取即清除）。 */
    private static final String SESSION_FLASH_NEW_KEY = "flash_new_key";
    /** 一次性消息提示的会话键。 */
    private static final String SESSION_FLASH_MESSAGE = "flash_message";

    /** Key 列表页。创建/重新生成成功后明文经会话一次性带回（不进 URL，避免泄露到历史/日志/Referer）。 */
    public Response apiKeys(Request request) {
        String newKey = request.session(SESSION_FLASH_NEW_KEY);
        if (newKey != null && !newKey.isBlank()) {
            request.removeSessionAttribute(SESSION_FLASH_NEW_KEY);
        }
        String message = request.session(SESSION_FLASH_MESSAGE);
        if (message != null && !message.isBlank()) {
            request.removeSessionAttribute(SESSION_FLASH_MESSAGE);
        }
        List<ApiKey> keys = apiKeyService.list();
        java.util.Map<Long, String> keyCtxLabels = new java.util.HashMap<>();
        for (ApiKey k : keys) {
            String label = formatContextLength(k.getMaxContextLength());
            if (label != null) {
                keyCtxLabels.put(k.getId(), label);
            }
        }
        return ResponseBuilder.view("admin.api-keys", ResponseBuilder.map(
                "title", "API Key 管理",
                "user", currentAdmin.ofOrAnonymous(request),
                "keys", keys,
                // 集合长度在控制器算好传进去：Blade 里没有 size() 函数
                "keyTotal", keys.size(),
                "keyCtxLabels", keyCtxLabels,
                "newKey", newKey,
                "message", message,
                "active", "api-keys"
        ));
    }

    /**
     * 新建 Key（表单提交）。
     * <p>
     * 明文只在这里出现一次：重定向到列表页时经<b>会话</b>一次性带回（不进 URL，
     * 避免泄露到浏览器历史/访问日志/Referer），页面提示「仅显示一次」。
     * weight/level/concurrency 缺省走 service 端钳制（weight&lt;=0→1、level&lt;0→0、
     * concurrency&lt;1→1）；非法值按 400 拒绝，不静默回退。
     */
    public Response createApiKey(Request request) {
        String label = request.input("label");
        Integer weight = parseIntOrNull(request.input("weight"));
        if (request.input("weight") != null && weight == null) {
            return ResponseBuilder.error(400, "weight 必须是整数");
        }
        Integer level = parseIntOrNull(request.input("level"));
        if (request.input("level") != null && level == null) {
            return ResponseBuilder.error(400, "level 必须是整数");
        }
        Integer concurrency = parseIntOrNull(request.input("concurrency"));
        if (request.input("concurrency") != null && concurrency == null) {
            return ResponseBuilder.error(400, "concurrency 必须是整数");
        }
        // 配额与限速三阈值（功能二）：缺省 0=不限，非法值按 400 拒绝（与其余数值字段一致）
        Integer quotaTokens = parseIntOrNull(request.input("quotaTokens"));
        if (request.input("quotaTokens") != null && quotaTokens == null) {
            return ResponseBuilder.error(400, "quotaTokens 必须是整数");
        }
        Integer rpmLimit = parseIntOrNull(request.input("rpmLimit"));
        if (request.input("rpmLimit") != null && rpmLimit == null) {
            return ResponseBuilder.error(400, "rpmLimit 必须是整数");
        }
        Integer tpmLimit = parseIntOrNull(request.input("tpmLimit"));
        if (request.input("tpmLimit") != null && tpmLimit == null) {
            return ResponseBuilder.error(400, "tpmLimit 必须是整数");
        }
        Integer maxContextLength = parseIntOrNull(request.input("maxContextLength"));
        if (request.input("maxContextLength") != null && maxContextLength == null) {
            return ResponseBuilder.error(400, "maxContextLength 必须是整数");
        }
        if (maxContextLength != null && maxContextLength < 0) {
            return ResponseBuilder.error(400, "maxContextLength 不能小于 0");
        }
        ApiKeyService.CreatedKey created = apiKeyService.create(label,
                weight == null ? 1 : weight,
                level == null ? 0 : level,
                concurrency == null ? 1 : concurrency,
                null,
                quotaTokens == null ? 0 : quotaTokens,
                rpmLimit == null ? 0 : rpmLimit,
                tpmLimit == null ? 0 : tpmLimit,
                maxContextLength);
        // 明文经会话一次性传递，绝不进 URL（浏览器历史/访问日志/Referer 都会留下明文）
        request.putSession(SESSION_FLASH_NEW_KEY, created.plaintext());
        return ResponseBuilder.redirect("/admin/api-keys");
    }

    /**
     * 修改权重 / 名称 / 启用状态 / 会话并发上限（表单提交后回列表页）。
     * <p>
     * 数值字段非法（如 weight=abc）按 400 拒绝而不是静默回退默认值：
     * 提交值 ≠ 生效值且无提示会让管理员误以为设置成功。
     */
    public Response updateApiKey(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        Integer weight = parseIntOrNull(request.input("weight"));
        if (request.input("weight") != null && weight == null) {
            return ResponseBuilder.error(400, "weight 必须是整数");
        }
        String label = request.input("label");
        Boolean enabled = parseBool(request.input("enabled"));
        Integer level = parseIntOrNull(request.input("level"));
        if (request.input("level") != null && level == null) {
            return ResponseBuilder.error(400, "level 必须是整数");
        }
        Integer concurrency = parseIntOrNull(request.input("concurrency"));
        if (request.input("concurrency") != null && concurrency == null) {
            return ResponseBuilder.error(400, "concurrency 必须是整数");
        }
        // 配额与限速三阈值（功能二）：null=不改，非法值按 400 拒绝
        Integer quotaTokens = parseIntOrNull(request.input("quotaTokens"));
        if (request.input("quotaTokens") != null && quotaTokens == null) {
            return ResponseBuilder.error(400, "quotaTokens 必须是整数");
        }
        Integer rpmLimit = parseIntOrNull(request.input("rpmLimit"));
        if (request.input("rpmLimit") != null && rpmLimit == null) {
            return ResponseBuilder.error(400, "rpmLimit 必须是整数");
        }
        Integer tpmLimit = parseIntOrNull(request.input("tpmLimit"));
        if (request.input("tpmLimit") != null && tpmLimit == null) {
            return ResponseBuilder.error(400, "tpmLimit 必须是整数");
        }
        // W199：null=不改，0=清空上限（不限）；负数按 400 拒绝
        Integer maxContextLength = parseIntOrNull(request.input("maxContextLength"));
        if (request.input("maxContextLength") != null && maxContextLength == null) {
            return ResponseBuilder.error(400, "maxContextLength 必须是整数");
        }
        if (maxContextLength != null && maxContextLength < 0) {
            return ResponseBuilder.error(400, "maxContextLength 不能小于 0");
        }
        ApiKey updated = apiKeyService.update(id, label, weight, enabled, level, concurrency,
                quotaTokens, rpmLimit, tpmLimit, maxContextLength);
        return ResponseBuilder.redirect("/admin/api-keys");
    }

    /**
     * 重新生成 Key 明文（保留名称、权重、启用状态与 id）。
     * <p>
     * 用于 Key 泄露或丢失：原地换值，客户端只需更新一个字符串，
     * 不用重建记录、不用重填名称。
     */
    public Response regenerateApiKey(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        String plaintext = apiKeyService.regenerate(id);
        if (plaintext == null) {
            request.putSession(SESSION_FLASH_MESSAGE, "Key 不存在");
            return ResponseBuilder.redirect("/admin/api-keys");
        }
        request.putSession(SESSION_FLASH_NEW_KEY, plaintext);
        return ResponseBuilder.redirect("/admin/api-keys");
    }

    /** 启用 / 禁用（表单 switch 提交）。 */
    public Response toggleApiKey(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        ApiKey key = apiKeyService.get(id);
        if (key == null) {
            return ResponseBuilder.error(404, "Key 不存在");
        }
        apiKeyService.setEnabled(id, !Boolean.TRUE.equals(key.getEnabled()));
        return ResponseBuilder.redirect("/admin/api-keys");
    }

    /** 删除 Key。删除结果如实回显（service 在 id 不存在时返回 false）。 */
    public Response deleteApiKey(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        boolean ok = apiKeyService.delete(id);
        String msg = ok ? "已删除" : "Key 不存在或删除失败";
        return ResponseBuilder.redirect("/admin/api-keys?message=" + urlEncode(msg));
    }

    // ==================== GPU 后端管理 ====================

    /** 后端列表页。 */
    public Response backends(Request request) {
        List<BackendPool> backends = backendPoolService.list();
        // 卡片式页面要渲染「每个后端清单里的模型 + 该模型在注册表里的配置」，
        // 但 jblade 的 @php 静态调用（Class::method）只能走 fn("Class::method") 运行时查找，
        // 模板里直接写全限定静态方法会编译成未注册函数名导致 500。改为控制器预先算好
        // 两张表传给模板：modelNames（后端名→清单）、modelConfig（模型名→AiModel，可空）。
        java.util.Map<String, java.util.List<String>> modelNames = new java.util.LinkedHashMap<>();
        java.util.Map<String, AiModel> modelConfig = new java.util.HashMap<>();
        // W180：模型行「上下文」标签的人类可读格式化（照参考站「1M」+ 用户单位规矩：token 以 M/K 为单位）。
        // Blade 里做整数除法/取模不可靠，统一在控制器算好传模板。
        java.util.Map<String, String> modelCtxLabels = new java.util.HashMap<>();
        // W199：每个后端独立的「模型档位与并发」清单（backend_model_tiers）
        java.util.Map<Long, java.util.List<BackendModelTier>> backendTiers = new java.util.LinkedHashMap<>();
        java.util.Map<Long, String> backendTierCtxLabels = new java.util.HashMap<>();
        for (BackendPool b : backends) {
            java.util.List<String> names = com.weacsoft.aiApiCenter.app.service.ModelNameList
                    .parse(b.getModelsJson());
            modelNames.put(String.valueOf(b.getId()), names);
            for (String n : names) {
                AiModel m = AiModel.findByModelNameIgnoreCase(n);
                if (m != null) {
                    modelConfig.put(n, m);
                    String ctxLabel = formatContextLength(m.getContextLength());
                    if (ctxLabel != null) {
                        modelCtxLabels.put(n, ctxLabel);
                    }
                }
            }
            java.util.List<BackendModelTier> tiers = backendModelTierService.tiersOf(b.getBackendId());
            backendTiers.put(b.getId(), tiers);
            for (BackendModelTier t : tiers) {
                String label = formatContextLength(t.getContextLength());
                if (label != null) {
                    backendTierCtxLabels.put(t.getId(), label);
                }
            }
        }
        return ResponseBuilder.view("admin.backends", ResponseBuilder.map(
                "title", "GPU 后端管理",
                "user", currentAdmin.ofOrAnonymous(request),
                "backends", backends,
                // 集合长度在控制器算好传进去：Blade 里没有 size() 函数
                "backendTotal", backends.size(),
                "modelNames", modelNames,
                "modelConfig", modelConfig,
                "modelCtxLabels", modelCtxLabels,
                "backendTiers", backendTiers,
                "backendTierCtxLabels", backendTierCtxLabels,
                "message", request.query("message"),
                "active", "backends"
        ));
    }

    /** W199：保存后端「模型档位与并发」条目（按 backendId+modelName+contextLength upsert）。 */
    public Response saveBackendModelTier(Request request) {
        String backendId = trimToNull(request.input("backendId"));
        if (backendId == null) {
            Long id = parseLong(request.input("id"));
            BackendPool pool = id == null ? null : backendPoolService.get(id);
            backendId = pool == null ? null : pool.getBackendId();
        }
        if (backendId == null) {
            return ResponseBuilder.error(400, "缺少 backendId");
        }
        String modelName = trimToNull(request.input("modelName"));
        if (modelName == null) {
            return ResponseBuilder.error(400, "模型名必填");
        }
        Integer contextLength = parseIntOrNull(request.input("contextLength"));
        if (contextLength == null || contextLength <= 0) {
            return ResponseBuilder.error(400, "contextLength 必须是正整数");
        }
        Integer tierConcurrency = parseIntOrNull(request.input("tierConcurrency"));
        if (request.input("tierConcurrency") != null && tierConcurrency == null) {
            return ResponseBuilder.error(400, "tierConcurrency 必须是整数");
        }
        if (tierConcurrency != null && tierConcurrency <= 0) {
            return ResponseBuilder.error(400, "tierConcurrency 必须大于 0 或留空");
        }
        Integer minLevel = parseIntOrNull(request.input("minLevel"));
        if (request.input("minLevel") != null && minLevel == null) {
            return ResponseBuilder.error(400, "minLevel 必须是整数");
        }
        if (minLevel != null && minLevel < 0) {
            return ResponseBuilder.error(400, "minLevel 不能小于 0");
        }
        Boolean enabled = parseBool(request.input("enabled"));
        try {
            backendModelTierService.saveTier(backendId,
                    modelName.toLowerCase(java.util.Locale.ROOT),
                    contextLength, tierConcurrency,
                    minLevel == null ? 0 : minLevel,
                    enabled == null ? Boolean.TRUE : enabled);
        } catch (IllegalArgumentException e) {
            return ResponseBuilder.error(400, e.getMessage());
        }
        return ResponseBuilder.redirect("/admin/backends?message=" + urlEncode("档位已保存"));
    }

    /** W199：删除后端「模型档位与并发」条目。 */
    public Response deleteBackendModelTier(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        backendModelTierService.deleteTier(id);
        return ResponseBuilder.redirect("/admin/backends?message=" + urlEncode("档位已删除"));
    }

    /**
     * 上下文长度的人类可读格式化（W180 服务商卡片模型行「1M」标签，照参考站 DS Bot）。
     * <p>
     * 1048576 → {@code 1M}；131072 → {@code 128K}；不能整除 K/M 的原样返回数字串；
     * null 返回 null（模板据此不渲染标签）。
     */
    static String formatContextLength(Integer contextLength) {
        if (contextLength == null || contextLength <= 0) {
            return null;
        }
        int cl = contextLength;
        if (cl >= 1048576 && cl % 1048576 == 0) {
            return (cl / 1048576) + "M";
        }
        if (cl >= 1024 && cl % 1024 == 0) {
            return (cl / 1024) + "K";
        }
        return String.valueOf(cl);
    }

    /**
     * 新建后端。数值字段非法按 400 拒绝（与 updateApiKey 一致，不静默回退）。
     * <p>
     * W200 D2：baseUrl 缺失按 400 拒绝——缺地址的后端无法健康探测，此前直接入库会在
     * 后续探测/调度时抛 500，改为创建入口即拦截。
     */
    public Response createBackend(Request request) {
        String baseUrl = request.input("baseUrl");
        if (baseUrl == null || baseUrl.isBlank()) {
            return ResponseBuilder.error(400, "缺少 baseUrl（后端地址）");
        }
        Integer capacity = parseIntOrNull(request.input("capacity"));
        if (request.input("capacity") != null && capacity == null) {
            return ResponseBuilder.error(400, "capacity 必须是整数");
        }
        Integer minLevel = parseIntOrNull(request.input("minLevel"));
        if (request.input("minLevel") != null && minLevel == null) {
            return ResponseBuilder.error(400, "minLevel 必须是整数");
        }
        Integer concurrency = parseIntOrNull(request.input("concurrency"));
        if (request.input("concurrency") != null && concurrency == null) {
            return ResponseBuilder.error(400, "concurrency 必须是整数");
        }
        backendPoolService.create(
                request.input("backendId"),
                request.input("name"),
                request.input("baseUrl"),
                concurrency != null ? concurrency : capacity,
                request.input("healthPath"),
                request.input("apiKey"),
                request.input("defaultModel"),
                minLevel,
                request.input("protocol")
        );
        return ResponseBuilder.redirect("/admin/backends?message=" + urlEncode("后端已创建"));
    }

    /** 编辑后端（地址 / 容量 / 健康路径 / 上游 Key / 主模型 / 等级门槛）。 */
    public Response updateBackend(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        Integer capacity = parseIntOrNull(request.input("capacity"));
        if (request.input("capacity") != null && capacity == null) {
            return ResponseBuilder.error(400, "capacity 必须是整数");
        }
        Integer minLevel = parseIntOrNull(request.input("minLevel"));
        if (request.input("minLevel") != null && minLevel == null) {
            return ResponseBuilder.error(400, "minLevel 必须是整数");
        }
        Integer concurrency = parseIntOrNull(request.input("concurrency"));
        if (request.input("concurrency") != null && concurrency == null) {
            return ResponseBuilder.error(400, "concurrency 必须是整数");
        }
        // 上游 API Key 语义（用户 2026-12-24 口径：留空字段一律视为「不修改」，
        // 绝不能清空已存值）：apiKey 已不在 nullEmpty 中间件例外里，表单留空提交
        // 会被全局转成 null＝不改，只有显式填新值才覆盖。清空 Key 必须走卡片上
        // 的「删除 API key」按钮——该按钮提交隐藏字段 clearApiKey=1，控制器据此
        // 显式传空串 ""（service 把空串当「清空」），而不是把留空当清空。
        String apiKey = request.input("clearApiKey") != null
                ? ""
                : request.input("apiKey");
        // 手工编辑模型清单：编辑对话框的 models 字段（JSON 数组或逗号分隔名串）在此保存。
        // 留空 = 不改（null）；显式 [] = 清空清单；与「获取模型列表」的追加语义互不覆盖。
        List<String> models = null;
        String rawModels = request.input("models");
        if (rawModels != null && !rawModels.isBlank()) {
            String trimmed = rawModels.trim();
            if (trimmed.startsWith("[")) {
                try {
                    com.fasterxml.jackson.databind.JsonNode arr =
                            new com.fasterxml.jackson.databind.ObjectMapper().readTree(trimmed);
                    if (arr == null || !arr.isArray()) {
                        return ResponseBuilder.error(400, "models 必须是 JSON 数组或逗号分隔的模型名");
                    }
                    models = new java.util.ArrayList<>();
                    for (com.fasterxml.jackson.databind.JsonNode item : arr) {
                        if (item != null && item.isTextual() && !item.asText().isBlank()) {
                            models.add(item.asText().trim());
                        }
                    }
                } catch (Exception e) {
                    return ResponseBuilder.error(400, "models JSON 解析失败：" + e.getMessage());
                }
            } else {
                models = com.weacsoft.aiApiCenter.app.service.ModelNameList.parseDelimited(trimmed);
            }
        }
        backendPoolService.update(
                id,
                request.input("name"),
                request.input("baseUrl"),
                concurrency != null ? concurrency : capacity,
                parseBool(request.input("enabled")),
                request.input("healthPath"),
                apiKey,
                request.input("defaultModel"),
                minLevel,
                models,
                request.input("protocol")
        );
        return ResponseBuilder.redirect("/admin/backends?message=" + urlEncode("后端已更新"));
    }

    /** 启用 / 禁用后端。 */
    public Response toggleBackend(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        BackendPool pool = backendPoolService.get(id);
        if (pool == null) {
            return ResponseBuilder.error(404, "后端不存在");
        }
        backendPoolService.update(id, null, null, null,
                !Boolean.TRUE.equals(pool.getEnabled()), null, null, null, null, null, null);
        return ResponseBuilder.redirect("/admin/backends?message=" + urlEncode("状态已切换"));
    }

    /** 删除后端。删除结果如实回显（service 在 id 不存在时返回 false）。 */
    public Response deleteBackend(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        boolean ok = backendPoolService.delete(id);
        String msg = ok ? "后端已删除" : "后端不存在或删除失败";
        return ResponseBuilder.redirect("/admin/backends?message=" + urlEncode(msg));
    }

    /** 手动触发健康检查。 */
    public Response healthCheckBackend(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        BackendPoolService.HealthResult result = backendPoolService.healthCheck(id);
        if (result == null) {
            return ResponseBuilder.error(404, "后端不存在");
        }
        String message = (result.healthy() ? "健康：" : "不健康：") + result.detail();
        return ResponseBuilder.redirect("/admin/backends?message=" + urlEncode(message));
    }

    /**
     * 模型自动发现（Bug3 修复）：GET 后端 {@code baseUrl + /v1/models}（带上游 Key 鉴权），
     * 把上游实际承载的模型清单与上下文长度回填到 {@code models_json} / {@code context_length}。
     * <p>
     * 与 {@link #healthCheckBackend(Request)} 的顺带发现不同，本接口是显式触发、结果如实返回：
     * 成功返回 {@code {success:true, models:[...], contextLength:...}}，失败（401/无端点/非法 JSON）
     * 返回 HTTP 200 + {@code {success:false, message:...}}，不抛 500。
     */
    public Response discoverBackendModels(Request request) {
        // 页面 action 是路径参数式（/admin/backends/discover-models/<id>），
        // 优先取路径参数；基址式（/admin/backends/discover-models + 表单 id，测试/脚本用）兜底。
        Long id = parseLong(request.routeParam("id"));
        if (id == null) {
            id = parseLong(request.input("id"));
        }
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        BackendPool pool = backendPoolService.get(id);
        if (pool == null) {
            return ResponseBuilder.error(404, "后端不存在");
        }
        BackendPoolService.DiscoveryResult r = backendPoolService.discoverForAdmin(pool);
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("success", r.ok());
        if (r.ok()) {
            out.put("models", r.names());
            out.put("contextLength", r.contextLength());
            out.put("message", "发现 " + r.names().size() + " 个模型，已回填");
        } else {
            out.put("message", r.detail());
        }
        return ResponseBuilder.json(out);
    }

    /**
     * 「获取模型列表」弹窗（服务商卡片式，2026-12-23）：探测上游 {@code /v1/models}
     * 并<b>只读返回候选清单</b>（不回填）。弹窗内标注「已在列表」、搜索、全选后
     * 点「更新列表」才把勾选项并入该服务商的模型清单（{@link #updateBackendModels}）。
     */
    public Response fetchBackendModels(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        BackendPool pool = backendPoolService.get(id);
        if (pool == null) {
            return ResponseBuilder.error(404, "后端不存在");
        }
        BackendPoolService.DiscoveryResult r = backendPoolService.fetchModelsForPreview(pool);
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("success", r.ok());
        if (r.ok()) {
            out.put("models", r.names());
            out.put("contextLength", r.contextLength());
        } else {
            out.put("message", r.detail());
        }
        return ResponseBuilder.json(out);
    }

    /**
     * 「更新列表」：把弹窗勾选的模型并入该服务商的模型清单（保留既有、追加去重）。
     * <p>
     * 提交格式（W180b 两态）：
     * <ul>
     *   <li>结构化（新增 JSON body）：{@code {"id": <主键>, "models": [{id, contextWindow, maxTokens, input}]}}
     *       —— 逐条经 {@link ModelValidation#validate} 校验（id 必填/去重、整数&gt;0、input 只留 text/image），
     *       校验通过的条目按结构化落库；</li>
     *   <li>旧逗号串：{@code id} + {@code models}（逗号 / 空格 / 换行分隔的模型名串）—— 仅并入清单，不带字段。</li>
     * </ul>
     */
    public Response updateBackendModels(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        // 结构化 JSON body 优先（W180b）：Content-Type application/json 时把整个 body 解析为
        // {id, models:[{id, contextWindow, maxTokens, input}]}；解析不出数组则退回旧逗号串。
        String ct = request.contentType();
        String rawBody = null;
        if (ct != null && ct.toLowerCase().contains("application/json")) {
            byte[] bytes = request.rawBody();
            if (bytes != null && bytes.length > 0) {
                rawBody = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        java.util.List<Map<String, Object>> structured = null;
        if (rawBody != null) {
            try {
                com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                com.fasterxml.jackson.databind.JsonNode root = mapper.readTree(rawBody);
                structured = parseModelsArrayNode(root);
                // body 内 id 优先于表单 id（JSON 提交时表单可能只有 id 一个字段）
                if (root.hasNonNull("id")) {
                    Long bodyId = root.get("id").asLong();
                    if (bodyId > 0) {
                        id = bodyId;
                    }
                }
            } catch (Exception ignored) {
                structured = null;
            }
        }
        if (structured != null && !structured.isEmpty()) {
            java.util.List<String> errors = ModelValidation.validate(structured);
            if (!errors.isEmpty()) {
                return ResponseBuilder.error(400, String.join("；", errors));
            }
            java.util.List<Map<String, Object>> normalized = ModelValidation.normalize(structured);
            java.util.List<String> additions = new java.util.ArrayList<>();
            for (Map<String, Object> m : normalized) {
                additions.add(String.valueOf(m.get("id")));
            }
            BackendPool updated = backendPoolService.updateBackendModels(id, additions);
            if (updated == null) {
                return ResponseBuilder.error(404, "后端不存在");
            }
            java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("success", true);
            out.put("models", com.weacsoft.aiApiCenter.app.service.ModelNameList.parse(updated.getModelsJson()));
            out.put("message", "模型已添加");
            return ResponseBuilder.json(out);
        }
        java.util.List<String> additions = com.weacsoft.aiApiCenter.app.service.ModelNameList
                .parseDelimited(request.input("models"));
        BackendPool updated = backendPoolService.updateBackendModels(id, additions);
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        if (updated == null) {
            out.put("success", false);
            out.put("message", "后端不存在");
            return ResponseBuilder.json(out);
        }
        out.put("success", true);
        out.put("models", com.weacsoft.aiApiCenter.app.service.ModelNameList.parse(updated.getModelsJson()));
        out.put("message", "模型清单已更新");
        return ResponseBuilder.json(out);
    }

    /**
     * 把「模型添加」JSON body 里的 {@code models} 数组解析成逐条 Map（id/contextWindow/maxTokens/input）。
     * <p>
     * 数组缺失或为空返回空列表；元素不是对象则跳过。字段缺失留 null，交由
     * {@link ModelValidation#validate} 统一报错。
     */
    private static java.util.List<Map<String, Object>> parseModelsArrayNode(com.fasterxml.jackson.databind.JsonNode root) {
        java.util.List<Map<String, Object>> out = new java.util.ArrayList<>();
        if (root == null || !root.hasNonNull("models")) {
            return out;
        }
        com.fasterxml.jackson.databind.JsonNode arr = root.get("models");
        if (!arr.isArray()) {
            return out;
        }
        for (com.fasterxml.jackson.databind.JsonNode item : arr) {
            if (!item.isObject()) {
                continue;
            }
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            if (item.hasNonNull("id")) {
                m.put("id", item.get("id").asText());
            }
            if (item.hasNonNull("contextWindow")) {
                m.put("contextWindow", item.get("contextWindow").asInt());
            }
            if (item.hasNonNull("maxTokens")) {
                m.put("maxTokens", item.get("maxTokens").asInt());
            }
            if (item.hasNonNull("input")) {
                com.fasterxml.jackson.databind.JsonNode in = item.get("input");
                if (in.isArray()) {
                    java.util.List<String> inputs = new java.util.ArrayList<>();
                    for (com.fasterxml.jackson.databind.JsonNode one : in) {
                        inputs.add(one.asText());
                    }
                    m.put("input", inputs);
                } else {
                    m.put("input", in.asText());
                }
            }
            out.add(m);
        }
        return out;
    }

    /**
     * 「移除模型」：从该服务商的模型清单移除一个模型（卡片移除按钮）。
     * <p>
     * 只改该服务商清单；已注册模型记录不受影响。提交格式：{@code id} + {@code model}。
     */
    public Response removeBackendModel(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        BackendPool updated = backendPoolService.removeBackendModel(id, request.input("model"));
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        if (updated == null) {
            out.put("success", false);
            out.put("message", "后端不存在");
            return ResponseBuilder.json(out);
        }
        out.put("success", true);
        out.put("models", com.weacsoft.aiApiCenter.app.service.ModelNameList.parse(updated.getModelsJson()));
        out.put("message", "模型已移除");
        return ResponseBuilder.json(out);
    }

    /**
     * W178 逐条结构化「＋ 添加模型 / 编辑模型」：一次提交同时完成两件事——
     * ① 把模型名并入该服务商的模型清单；② 该模型未注册则按提交的结构化字段注册
     * （未定价、启用），已注册则只更新结构化字段（定价/币种/启停保持不动）。
     * <p>
     * 提交格式：{@code id}（后端主键）+ {@code model}（模型 ID，必填）+
     * {@code displayName / contextLength / maxOutputTokens / inputTypes / reasoningLevel /
     * minLevel / tierConcurrency}（均可空；null=不改，与 ModelService.update 语义一致）。
     */
    public Response backendModelEntry(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        String model = request.input("model");
        if (model == null || model.isBlank()) {
            return ResponseBuilder.error(400, "模型名必填");
        }
        model = model.trim();
        Integer contextLength = parseIntOrNull(request.input("contextLength"));
        if (request.input("contextLength") != null && contextLength == null) {
            return ResponseBuilder.error(400, "contextLength 必须是整数");
        }
        Integer maxOutputTokens = parseIntOrNull(request.input("maxOutputTokens"));
        if (request.input("maxOutputTokens") != null && maxOutputTokens == null) {
            return ResponseBuilder.error(400, "maxOutputTokens 必须是整数");
        }
        Integer minLevel = parseIntOrNull(request.input("minLevel"));
        if (request.input("minLevel") != null && minLevel == null) {
            return ResponseBuilder.error(400, "minLevel 必须是整数");
        }
        Integer tierConcurrency = parseIntOrNull(request.input("tierConcurrency"));
        if (request.input("tierConcurrency") != null && tierConcurrency == null) {
            return ResponseBuilder.error(400, "tierConcurrency 必须是整数");
        }
        BackendPool updated = backendPoolService.updateBackendModels(id, java.util.List.of(model));
        if (updated == null) {
            return ResponseBuilder.error(404, "后端不存在");
        }
        com.weacsoft.aiApiCenter.app.model.AiModel existing =
                com.weacsoft.aiApiCenter.app.model.AiModel.findByModelName(model);
        try {
            if (existing == null) {
                modelService.create(
                        model,
                        request.input("displayName"),
                        null, null,
                        "CNY",
                        true,
                        contextLength,
                        maxOutputTokens,
                        request.input("inputTypes"),
                        request.input("reasoningLevel"),
                        minLevel,
                        tierConcurrency
                );
            } else {
                modelService.update(
                        existing.getId(),
                        request.input("displayName"),
                        null, null,
                        null,
                        contextLength,
                        null,
                        maxOutputTokens,
                        request.input("inputTypes"),
                        request.input("reasoningLevel"),
                        minLevel,
                        tierConcurrency
                );
            }
        } catch (IllegalArgumentException e) {
            return ResponseBuilder.error(400, e.getMessage());
        }
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("success", true);
        out.put("model", model);
        out.put("modelId", existing != null ? existing.getId() : null);
        out.put("registered", existing == null);
        out.put("models", com.weacsoft.aiApiCenter.app.service.ModelNameList.parse(updated.getModelsJson()));
        out.put("message", existing == null ? "模型已注册并加入清单" : "模型配置已更新并加入清单");
        return ResponseBuilder.json(out);
    }

    /**
     * 「测试模型」：向该服务商发一次最小 chat 补全（max_tokens=1）验证模型可用，
     * 结果如实返回（不写库）。提交格式：{@code id} + {@code model}。
     */
    public Response testBackendModel(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        BackendPool pool = backendPoolService.get(id);
        if (pool == null) {
            return ResponseBuilder.error(404, "后端不存在");
        }
        // 卡片「⚡ 测试」按钮不传 model（空 model 必返「模型名必填」）。空时回退：
        // 主模型 defaultModel → 清单第一个模型，再交给 testModel。
        String model = request.input("model");
        if (model == null || model.isBlank()) {
            model = resolveTestModel(pool);
        }
        BackendPoolService.ModelTestResult r = backendPoolService.testModel(pool, model);
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("success", r.ok());
        out.put("message", r.detail());
        out.put("status", r.status());
        out.put("errorCode", r.errorCode());
        return ResponseBuilder.json(out);
    }

    /**
     * 冒烟测试：向所选模型发一句真实短提示并校验返回内容非空（用户 2026-12-24 需求）。
     * 与 /health 探活、只判 HTTP 2xx 的模型测试并列，互不替代。提交格式：{@code id} + {@code model}。
     * <p>
     * 模型名空时回退主模型 / 清单第一个（与 {@link #testBackendModel} 一致）。
     * 具体实现 {@code backendPoolService.smokeTest} 由超星集成工程师并行提供，
     * 签名保证 {@code public BackendPoolService.ModelTestResult smokeTest(BackendPool pool, String modelName)}，
     * 复用现有 {@code ModelTestResult(boolean ok, String detail, int status)}。
     */
    public Response smokeTestBackend(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        BackendPool pool = backendPoolService.get(id);
        if (pool == null) {
            return ResponseBuilder.error(404, "后端不存在");
        }
        String model = request.input("model");
        if (model == null || model.isBlank()) {
            model = resolveTestModel(pool);
        }
        BackendPoolService.ModelTestResult r = backendPoolService.smokeTest(pool, model);
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("success", r.ok());
        out.put("message", r.detail());
        out.put("status", r.status());
        return ResponseBuilder.json(out);
    }

    /** 测试/冒烟未指定模型时的回退：主模型 defaultModel → 模型清单第一个 → null。 */
    private static String resolveTestModel(BackendPool pool) {
        String dm = pool.getDefaultModel();
        if (dm != null && !dm.isBlank()) {
            return dm.trim();
        }
        java.util.List<String> names = com.weacsoft.aiApiCenter.app.service.ModelNameList
                .parse(pool.getModelsJson());
        for (String n : names) {
            if (n != null && !n.isBlank()) {
                return n.trim();
            }
        }
        return null;
    }

    // ==================== 模型管理（定价 / 计费 / 用量） ====================

    /** 模型列表页：注册表 + 每模型 7 天用量/费用聚合。 */
    public Response models(Request request) {
        List<com.weacsoft.aiApiCenter.app.model.AiModel> models = modelService.list();
        java.util.Map<String, StatsService.ModelUsage> usage = statsService.byModel();
        // W199：上下文展示带单位（token 以 M/K 为单位）+ 同名模型档位清单 + 后端聚合候选（只读，不自动写库）
        java.util.Map<String, String> modelCtxLabels = new java.util.HashMap<>();
        java.util.Map<String, List<com.weacsoft.aiApiCenter.app.model.AiModel>> modelTiersByName = new java.util.LinkedHashMap<>();
        java.util.Set<String> namesSeen = new java.util.LinkedHashSet<>();
        for (com.weacsoft.aiApiCenter.app.model.AiModel m : models) {
            String name = m.getModelName();
            String label = formatContextLength(m.getContextLength());
            if (label != null) {
                modelCtxLabels.put(String.valueOf(m.getId()), label);
            }
            if (namesSeen.add(name)) {
                modelTiersByName.put(name, aiModelService.tiersByNameIgnoreCase(name));
            }
        }
        List<java.util.Map<String, Object>> aggregateCandidates = normalizeCandidates(
                aiModelService.aggregateFromBackends());
        return ResponseBuilder.view("admin.models", ResponseBuilder.map(
                "title", "模型管理",
                "user", currentAdmin.ofOrAnonymous(request),
                "models", models,
                "modelTotal", models.size(),
                "usage", usage,
                "totalCost", statsService.totalCost(),
                "modelCtxLabels", modelCtxLabels,
                "modelTiersByName", modelTiersByName,
                "aggregateCandidates", aggregateCandidates,
                "message", request.query("message"),
                "active", "models"
        ));
    }

    /** 把 aggregateFromBackends() 的候选对象规整为模板可直接读取的 Map 列表（兼容 Record / POJO / Map）。 */
    private static List<java.util.Map<String, Object>> normalizeCandidates(Object raw) {
        List<java.util.Map<String, Object>> out = new java.util.ArrayList<>();
        if (!(raw instanceof Iterable<?> it)) {
            return out;
        }
        for (Object item : it) {
            if (item == null) {
                continue;
            }
            java.util.Map<String, Object> row = new java.util.LinkedHashMap<>();
            if (item instanceof java.util.Map<?, ?> map) {
                map.forEach((k, v) -> row.put(String.valueOf(k), v));
            } else {
                for (String field : java.util.List.of("modelName", "name", "model", "contextLength",
                        "context", "tierConcurrency", "minLevel", "backendId", "backendIds", "backends")) {
                    Object v = readBeanProperty(item, field);
                    if (v != null) {
                        row.put(field, v);
                    }
                }
            }
            out.add(row);
        }
        return out;
    }

    private static Object readBeanProperty(Object bean, String field) {
        try {
            java.lang.reflect.Method m = bean.getClass().getMethod("get" + Character.toUpperCase(field.charAt(0)) + field.substring(1));
            return m.invoke(bean);
        } catch (Exception ignored) {
            try {
                java.lang.reflect.Method m = bean.getClass().getMethod(field);
                return m.invoke(bean);
            } catch (Exception ignored2) {
                return null;
            }
        }
    }

    /** W199：确认入库聚合后端模型候选（同 model+contextLength 已存在则跳过，幂等）。 */
    public Response confirmAggregateCandidates(Request request) {
        Integer count = parseIntOrNull(request.input("candidateCount"));
        int n = count == null ? 0 : Math.min(count, 200);
        int created = 0;
        for (int i = 0; i < n; i++) {
            if (request.input("cand_" + i + "_selected") == null) {
                continue;
            }
            String name = trimToNull(request.input("cand_" + i + "_model"));
            Integer ctx = parseIntOrNull(request.input("cand_" + i + "_ctx"));
            Integer minLevel = parseIntOrNull(request.input("cand_" + i + "_minlevel"));
            Integer tierConcurrency = parseIntOrNull(request.input("cand_" + i + "_tiercon"));
            if (name == null || ctx == null || ctx <= 0) {
                continue;
            }
            boolean exists = false;
            for (com.weacsoft.aiApiCenter.app.model.AiModel existing : aiModelService.tiersByNameIgnoreCase(name)) {
                Integer ec = existing.getContextLength();
                if (ec != null && ec.intValue() == ctx.intValue()) {
                    exists = true;
                    break;
                }
            }
            if (exists) {
                continue;
            }
            try {
                modelService.create(name, null, null, null, null, true,
                        ctx, null, null, null, minLevel, tierConcurrency);
                created++;
            } catch (IllegalArgumentException ignored) {
                // 并发写入或同组合已存在，幂等跳过
            }
        }
        return ResponseBuilder.redirect("/admin/models?message=" + urlEncode("已入库 " + created + " 个候选档位"));
    }

    /** W199：复制同名模型档位（调 AiModelService.duplicateTier，可在弹窗里改上下文/最低等级/档位并发）。 */
    public Response duplicateModelTier(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        Integer contextLength = parseIntOrNull(request.input("contextLength"));
        Integer minLevel = parseIntOrNull(request.input("minLevel"));
        Integer tierConcurrency = parseIntOrNull(request.input("tierConcurrency"));
        if (request.input("contextLength") != null && (contextLength == null || contextLength <= 0)) {
            return ResponseBuilder.error(400, "contextLength 必须是正整数");
        }
        try {
            com.weacsoft.aiApiCenter.app.model.AiModel copy = aiModelService.duplicateTier(id, contextLength, minLevel);
            if (copy == null) {
                return ResponseBuilder.error(404, "源档位不存在");
            }
            if (tierConcurrency != null) {
                copy.setTierConcurrency(tierConcurrency > 0 ? tierConcurrency : null);
                copy.save();
            }
        } catch (IllegalArgumentException e) {
            return ResponseBuilder.error(400, e.getMessage());
        }
        return ResponseBuilder.redirect("/admin/models?message=" + urlEncode("已复制档位"));
    }

    /**
     * W199：应用示例档位（qwen4-35b-a3b 256K/512K/1M + A100/20582 与 RTX3090双卡/20514 并发示例，幂等不覆盖手工值）。
     * <p>
     * W216 P3-8 注意：此示例的模型名（qwen4-35b-a3b）、上下文档位与后端标识（20582/20514）
     * 均针对<b>当前这套部署拓扑</b>写死；换环境（后端标识不同、模型名不同）时不要直接套用，
     * 需按实际拓扑改这里或在后台手工登记档位。
     */
    public Response applyExampleModelTiers(Request request) {
        int created = 0;
        // W199 模型启用基线：qwen3.8-27b / qwen3.8-27b-fast 需 enabled=1，权限由 min_level 控制
        for (String baseline : java.util.List.of("qwen3.8-27b", "qwen3.8-27b-fast")) {
            for (com.weacsoft.aiApiCenter.app.model.AiModel m : aiModelService.tiersByNameIgnoreCase(baseline)) {
                if (!m.isEnabled()) {
                    modelService.setEnabled(m.getId(), true);
                }
            }
        }
        String modelName = "qwen4-35b-a3b";
        int[][] tiers = {{262144, 0}, {524288, 2}, {1048576, 5}};
        java.util.List<com.weacsoft.aiApiCenter.app.model.AiModel> existing = aiModelService.tiersByNameIgnoreCase(modelName);
        for (int[] t : tiers) {
            int ctx = t[0];
            int level = t[1];
            boolean exists = false;
            for (com.weacsoft.aiApiCenter.app.model.AiModel m : existing) {
                Integer ec = m.getContextLength();
                if (ec != null && ec.intValue() == ctx) {
                    exists = true;
                    break;
                }
            }
            if (exists) {
                continue;
            }
            try {
                modelService.create(modelName, null, null, null, null, true,
                        ctx, null, null, null, level, null);
                created++;
            } catch (IllegalArgumentException ignored) {
                // 幂等
            }
        }
        // 后端模型档位示例：A100 20582（1M→2 / 512K→4 / 256K→8），RTX3090双卡 20514（1M→1 / 512K→2 / 256K→8）
        int[][] a100 = {{1048576, 2}, {524288, 4}, {262144, 8}};
        int[][] r3090 = {{1048576, 1}, {524288, 2}, {262144, 8}};
        BackendPool a = findBackendByHint("20582");
        BackendPool r = findBackendByHint("20514");
        created += applyExampleBackendTiers(a, modelName, a100);
        created += applyExampleBackendTiers(r, modelName, r3090);
        return ResponseBuilder.redirect("/admin/models?message=" + urlEncode("已补齐 " + created + " 档（不覆盖已有值）"));
    }

    private int applyExampleBackendTiers(BackendPool pool, String modelName, int[][] tierSpecs) {
        if (pool == null || pool.getBackendId() == null) {
            return 0;
        }
        java.util.List<BackendModelTier> existing = backendModelTierService.tiersOf(pool.getBackendId());
        int added = 0;
        for (int[] spec : tierSpecs) {
            int ctx = spec[0];
            int concurrency = spec[1];
            boolean exists = false;
            for (BackendModelTier t : existing) {
                if (modelName.equalsIgnoreCase(t.getModelName())
                        && t.getContextLength() != null && t.getContextLength().intValue() == ctx) {
                    exists = true;
                    break;
                }
            }
            if (exists) {
                continue;
            }
            backendModelTierService.saveTier(pool.getBackendId(), modelName, ctx, concurrency, 0, true);
            added++;
        }
        return added;
    }

    private BackendPool findBackendByHint(String hint) {
        for (BackendPool b : backendPoolService.list()) {
            String id = b.getBackendId() == null ? "" : b.getBackendId().toLowerCase(java.util.Locale.ROOT);
            String name = b.getName() == null ? "" : b.getName().toLowerCase(java.util.Locale.ROOT);
            String url = b.getBaseUrl() == null ? "" : b.getBaseUrl().toLowerCase(java.util.Locale.ROOT);
            if (id.contains(hint) || name.contains(hint) || url.contains(hint)) {
                return b;
            }
            if ("20582".equals(hint) && (name.contains("a100") || id.contains("a100") || url.contains("20582"))) {
                return b;
            }
            if ("20514".equals(hint) && (name.contains("3090") || id.contains("3090") || url.contains("20514"))) {
                return b;
            }
        }
        return null;
    }

    /** 新建模型（模型名唯一；价格可空=未定价）。 */
    public Response createModel(Request request) {
        String modelName = request.input("modelName");
        if (modelName == null || modelName.isBlank()) {
            return ResponseBuilder.error(400, "模型名必填");
        }
        Double promptPrice = parseDoubleOrNull(request.input("promptPricePerM"));
        Double completionPrice = parseDoubleOrNull(request.input("completionPricePerM"));
        if (request.input("promptPricePerM") != null && promptPrice == null) {
            return ResponseBuilder.error(400, "promptPricePerM 必须是数字");
        }
        if (request.input("completionPricePerM") != null && completionPrice == null) {
            return ResponseBuilder.error(400, "completionPricePerM 必须是数字");
        }
        Integer ctxLen = parseIntOrNull(request.input("contextLength"));
        if (request.input("contextLength") != null && ctxLen == null) {
            return ResponseBuilder.error(400, "contextLength 必须是整数");
        }
        Integer maxOut;
        Integer minLevel;
        Integer tierConcurrency;
        try {
            maxOut = parseIntOrNull(request.input("maxOutputTokens"));
            if (request.input("maxOutputTokens") != null && maxOut == null) {
                return ResponseBuilder.error(400, "maxOutputTokens 必须是整数");
            }
            minLevel = parseIntOrNull(request.input("minLevel"));
            if (request.input("minLevel") != null && minLevel == null) {
                return ResponseBuilder.error(400, "minLevel 必须是整数");
            }
            tierConcurrency = parseIntOrNull(request.input("tierConcurrency"));
            if (request.input("tierConcurrency") != null && tierConcurrency == null) {
                return ResponseBuilder.error(400, "tierConcurrency 必须是整数");
            }
            modelService.create(modelName, request.input("displayName"),
                    promptPrice, completionPrice, request.input("currency"),
                    parseBool(request.input("enabled")),
                    ctxLen, maxOut, request.input("inputTypes"), request.input("reasoningLevel"),
                    minLevel, tierConcurrency);
        } catch (IllegalArgumentException e) {
            return ResponseBuilder.error(400, e.getMessage());
        }
        return ResponseBuilder.redirect("/admin/models?message=" + urlEncode("模型已创建"));
    }

    /** 编辑模型（展示名 / 单价 / 币种 / 上下文长度 / 启停）。 */
    public Response updateModel(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        Double promptPrice = parseDoubleOrNull(request.input("promptPricePerM"));
        Double completionPrice = parseDoubleOrNull(request.input("completionPricePerM"));
        if (request.input("promptPricePerM") != null && promptPrice == null) {
            return ResponseBuilder.error(400, "promptPricePerM 必须是数字");
        }
        if (request.input("completionPricePerM") != null && completionPrice == null) {
            return ResponseBuilder.error(400, "completionPricePerM 必须是数字");
        }
        Integer ctxLen = parseIntOrNull(request.input("contextLength"));
        if (request.input("contextLength") != null && ctxLen == null) {
            return ResponseBuilder.error(400, "contextLength 必须是整数");
        }
        Integer maxOut = parseIntOrNull(request.input("maxOutputTokens"));
        if (request.input("maxOutputTokens") != null && maxOut == null) {
            return ResponseBuilder.error(400, "maxOutputTokens 必须是整数");
        }
        Integer minLevel = parseIntOrNull(request.input("minLevel"));
        if (request.input("minLevel") != null && minLevel == null) {
            return ResponseBuilder.error(400, "minLevel 必须是整数");
        }
        Integer tierConcurrency = parseIntOrNull(request.input("tierConcurrency"));
        if (request.input("tierConcurrency") != null && tierConcurrency == null) {
            return ResponseBuilder.error(400, "tierConcurrency 必须是整数");
        }
        try {
            com.weacsoft.aiApiCenter.app.model.AiModel updated = modelService.update(id, request.input("displayName"),
                    promptPrice, completionPrice, request.input("currency"),
                    ctxLen, parseBool(request.input("enabled")),
                    maxOut, request.input("inputTypes"), request.input("reasoningLevel"),
                    minLevel, tierConcurrency);
            if (updated == null) {
                return ResponseBuilder.error(404, "模型不存在");
            }
        } catch (IllegalArgumentException e) {
            return ResponseBuilder.error(400, e.getMessage());
        }
        return ResponseBuilder.redirect("/admin/models?message=" + urlEncode("模型已更新"));
    }

    /** 启用 / 禁用模型。 */
    public Response toggleModel(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        com.weacsoft.aiApiCenter.app.model.AiModel m = modelService.get(id);
        if (m == null) {
            return ResponseBuilder.error(404, "模型不存在");
        }
        modelService.setEnabled(id, !m.isEnabled());
        return ResponseBuilder.redirect("/admin/models?message=" + urlEncode("状态已切换"));
    }

    /** 删除模型（物理删除）。 */
    public Response deleteModel(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        boolean ok = modelService.delete(id);
        String msg = ok ? "模型已删除" : "模型不存在或删除失败";
        return ResponseBuilder.redirect("/admin/models?message=" + urlEncode(msg));
    }

    /**
     * 一键自动创建全部探测到的模型（2026-12-23）：汇总所有 GPU 后端已登记 / 探测到的
     * 模型批量注册（默认未定价、启用），幂等跳过已有 model_name，用户随后只需改定价。
     */
    public Response autoCreateModels(Request request) {
        ModelService.AutoCreateResult r = modelService.autoCreateDiscovered();
        String msg = "自动创建完成：新增 " + r.createdCount() + " 个，跳过已存在 "
                + r.skippedCount() + " 个" + (r.createdCount() > 0
                ? "（" + String.join("、", r.created()) + "），请逐条补定价" : "");
        return ResponseBuilder.redirect("/admin/models?message=" + urlEncode(msg));
    }

    /**
     * 服务商卡片「模型展开配置」保存（显示名 / 上下文 / 最大输出 / 输入类型 / 推理档位）。
     * <p>
     * 定价字段不在这里（统一在模型管理页改）；模型名只读。
     */
    public Response updateModelCardConfig(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        Integer contextLength = parseIntOrNull(request.input("contextLength"));
        if (request.input("contextLength") != null && contextLength == null) {
            return ResponseBuilder.error(400, "contextLength 必须是整数");
        }
        Integer maxOutput = parseIntOrNull(request.input("maxOutputTokens"));
        if (request.input("maxOutputTokens") != null && maxOutput == null) {
            return ResponseBuilder.error(400, "maxOutputTokens 必须是整数");
        }
        Integer minLevel = parseIntOrNull(request.input("minLevel"));
        if (request.input("minLevel") != null && minLevel == null) {
            return ResponseBuilder.error(400, "minLevel 必须是整数");
        }
        Integer tierConcurrency = parseIntOrNull(request.input("tierConcurrency"));
        if (request.input("tierConcurrency") != null && tierConcurrency == null) {
            return ResponseBuilder.error(400, "tierConcurrency 必须是整数");
        }
        try {
            AiModel updated = modelService.updateCardConfig(id, request.input("displayName"),
                    contextLength, maxOutput, request.input("inputTypes"), request.input("reasoningLevel"),
                    request.input("modelName"), minLevel, tierConcurrency);
            if (updated == null) {
                return ResponseBuilder.error(404, "模型不存在");
            }
        } catch (IllegalArgumentException e) {
            return ResponseBuilder.error(400, e.getMessage());
        }
        // 卡片配置在「GPU 后端管理」页维护，保存后回到该页（而非模型管理页）
        return ResponseBuilder.redirect("/admin/backends?message=" + urlEncode("模型配置已更新"));
    }
    // ==================== 管理员管理 ====================

    /**
     * 管理员列表页。
     * <p>
     * 展示所有账号（含未登录过的「预先授权」记录），并标出当前登录者是谁，
     * 避免误操作把自己停用。
     */
    public Response adminUsers(Request request) {
        AdminUser me = currentAdmin.ofOrAnonymous(request);
        List<AdminUser> users = adminUserService.list();
        return ResponseBuilder.view("admin.users", ResponseBuilder.map(
                "title", "管理员管理",
                "user", me,
                "users", users,
                "userTotal", users.size(),
                "adminTotal", adminUserService.countAdmins(),
                "message", request.query("message"),
                "active", "users"
        ));
    }

    /**
     * 新建管理员账号。
     * <p>
     * 学工号是唯一键：已存在时不会覆盖，而是回列表页提示。
     */
    public Response createAdminUser(Request request) {
        String staffNo = request.input("staffNo");
        String name = request.input("name");
        String role = request.input("role");
        AdminUser created = adminUserService.create(staffNo, name, role);
        if (created == null) {
            return ResponseBuilder.redirect("/admin/users?message="
                    + urlEncode("创建失败：学工号为空或已存在（" + staffNo + "）"));
        }
        return ResponseBuilder.redirect("/admin/users?message="
                + urlEncode("已创建：" + created.getStaffNo()));
    }

    /**
     * 修改角色 / 启用状态。
     * <p>
     * 走最后管理员守卫：若本次变更会移除最后一个可用管理员（降权或停用），
     * 拒绝写入并回列表页提示——否则认证开启后无人能进后台，只能改库恢复。
     */
    public Response updateAdminUser(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        Boolean enabled = parseBool(request.input("enabled"));
        String role = request.input("role");
        AdminUser updated = adminUserService.updateGuarded(id, request.input("name"), role, enabled);
        String msg = updated == null
                ? "更新被拒绝：账号不存在，或不能停用/降权最后一个可用管理员"
                : "已更新";
        return ResponseBuilder.redirect("/admin/users?message=" + urlEncode(msg));
    }

    /** 在 admin / user 之间切换（带最后管理员守卫）。 */
    public Response toggleAdminUserRole(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        AdminUser user = adminUserService.get(id);
        if (user == null) {
            return ResponseBuilder.error(404, "账号不存在");
        }
        String next = AdminUserService.ROLE_ADMIN.equalsIgnoreCase(user.getRole())
                ? AdminUserService.ROLE_USER : AdminUserService.ROLE_ADMIN;
        AdminUser updated = adminUserService.updateGuarded(id, null, next, null);
        String msg = updated == null
                ? "切换被拒绝：不能降权最后一个可用管理员"
                : ("角色已切换为 " + updated.getRole());
        return ResponseBuilder.redirect("/admin/users?message=" + urlEncode(msg));
    }

    /** 启用 / 停用账号（停用最后一个可用管理员会被拒绝）。 */
    public Response toggleAdminUserEnabled(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        AdminUser user = adminUserService.get(id);
        if (user == null) {
            return ResponseBuilder.error(404, "账号不存在");
        }
        boolean next = !Boolean.TRUE.equals(user.getEnabled());
        AdminUser updated = adminUserService.updateGuarded(id, null, null, next);
        String msg = updated == null
                ? "操作被拒绝：不能停用最后一个可用管理员"
                : "状态已切换";
        return ResponseBuilder.redirect("/admin/users?message=" + urlEncode(msg));
    }

    /**
     * 删除账号。最后一个可用管理员不允许删除：否则认证开启后将无法进入管理后台。
     */
    public Response deleteAdminUser(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        boolean ok = adminUserService.delete(id);
        String msg = ok ? "已删除" : "删除被拒绝：不能删除最后一个可用管理员";
        return ResponseBuilder.redirect("/admin/users?message=" + urlEncode(msg));
    }
    // ==================== 无权限页 ====================

    /** 已登录但非管理员时的提示页（不暴露任何业务数据）。 */
    public Response forbidden(Request request) {
        return ResponseBuilder.view("admin.forbidden", ResponseBuilder.map(
                "title", "无访问权限",
                "user", currentAdmin.ofOrAnonymous(request)
        ));
    }

    // ==================== 访问申请审批（需求 2/5） ====================

    /** 申请列表页（管理员审批）。批准成功后新 Key 明文经会话一次性带回（不进 URL，避免泄露到浏览器历史/访问日志/Referer）。 */
    public Response requests(Request request) {
        String message = request.session(SESSION_FLASH_MESSAGE);
        if (message != null && !message.isBlank()) {
            request.removeSessionAttribute(SESSION_FLASH_MESSAGE);
        }
        List<AccessRequest> pending = accessRequestService.listPending();
        List<AccessRequest> all = accessRequestService.listAll();
        return ResponseBuilder.view("admin.requests", ResponseBuilder.map(
                "title", "访问申请",
                "user", currentAdmin.ofOrAnonymous(request),
                "pending", pending,
                "all", all,
                "models", accessRequestService.availableModels(),
                "message", message != null ? message : request.query("message"),
                "active", "requests"
        ));
    }

    /** 批准申请：生成 API Key 挂 owner。新 Key 明文只经会话一次性带回，不进 URL。 */
    public Response approveRequest(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        AdminUser me = currentAdmin.of(request);
        Long reviewerId = me != null ? me.getId() : null;
        String note = request.input("reviewNote");
        String plaintext = accessRequestService.approve(id, reviewerId, note);
        if (plaintext == null) {
            request.putSession(SESSION_FLASH_MESSAGE, "申请不存在或已处理");
            return ResponseBuilder.redirect("/admin/requests");
        }
        request.putSession(SESSION_FLASH_MESSAGE, "已批准，新 Key（仅显示一次，请立即复制）：" + plaintext);
        return ResponseBuilder.redirect("/admin/requests");
    }

    /** 驳回申请。 */
    public Response rejectRequest(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        AdminUser me = currentAdmin.of(request);
        Long reviewerId = me != null ? me.getId() : null;
        String note = request.input("reviewNote");
        boolean ok = accessRequestService.reject(id, reviewerId, note);
        String msg = ok ? "已驳回" : "申请不存在或已处理";
        return ResponseBuilder.redirect("/admin/requests?message=" + urlEncode(msg));
    }

    // ==================== 用户与权重（需求 5/8） ====================

    /** 用户列表 + 各用户名下 Key + 有效权重。 */
    public Response users(Request request) {
        List<UserAdminService.UserBrief> briefs = userAdminService.listUserBriefs();
        return ResponseBuilder.view("admin.users-manage", ResponseBuilder.map(
                "title", "用户与权重",
                "user", currentAdmin.ofOrAnonymous(request),
                "users", briefs,
                "userTotal", briefs.size(),
                "message", request.query("message"),
                "active", "users-manage"
        ));
    }

    /** 调整用户权重（0-9）。非法 weight 按 400 拒绝，不静默钳制；id 不存在如实提示。 */
    public Response updateUserWeight(Request request) {
        Long id = parseLong(request.input("id"));
        if (id == null) {
            return ResponseBuilder.error(400, "缺少 id");
        }
        String weightRaw = request.input("weight");
        if (weightRaw == null || weightRaw.isBlank()) {
            return ResponseBuilder.error(400, "缺少 weight");
        }
        Integer weight = parseIntOrNull(weightRaw);
        if (weight == null) {
            return ResponseBuilder.error(400, "权重必须为整数");
        }
        weight = UserAdminService.clampWeight(weight);
        AdminUser updated = userAdminService.updateUserWeight(id, weight);
        String msg = updated != null ? "权重已更新" : "用户不存在";
        return ResponseBuilder.redirect("/admin/users-manage?message=" + urlEncode(msg));
    }

    // ==================== 用量统计（需求 6/7） ====================

    /** 统计页：7 天窗口聚合。 */
    public Response stats(Request request) {
        StatsService.Stats s = statsService.stats();
        return ResponseBuilder.view("admin.stats", ResponseBuilder.map(
                "title", "用量统计",
                "user", currentAdmin.ofOrAnonymous(request),
                "stats", s,
                "windowDays", com.weacsoft.aiApiCenter.app.service.RequestLogService.STATS_WINDOW_DAYS,
                "retentionDays", com.weacsoft.aiApiCenter.app.service.RequestLogService.RETENTION_DAYS,
                "message", request.query("message"),
                "active", "stats"
        ));
    }

    /** 手动清理过期日志（14 天前）。 */
    public Response purgeStats(Request request) {
        int deleted = statsService.purgeNow();
        return ResponseBuilder.redirect("/admin/stats?message="
                + urlEncode("已清理 " + deleted + " 条超过 " + com.weacsoft.aiApiCenter.app.service.RequestLogService.RETENTION_DAYS + " 天的日志"));
    }

    // ==================== 系统设置（需求 3/4） ====================

    /** 设置页。 */
    public Response settings(Request request) {
        List<Setting> all = settingService.list();
        return ResponseBuilder.view("admin.settings", ResponseBuilder.map(
                "title", "系统设置",
                "user", currentAdmin.ofOrAnonymous(request),
                "settings", all,
                "failThreshold", settingService.gpuFailThreshold(),
                "healthInterval", settingService.gpuHealthIntervalSeconds(),
                "message", request.query("message"),
                "active", "settings"
        ));
    }

    /** 写入设置（upsert）。仅允许已知设置键（Setting.KEY_*），拒绝任意键写入。 */
    public Response saveSetting(Request request) {
        String key = request.input("key");
        String value = request.input("value");
        if (key == null || key.isBlank()) {
            return ResponseBuilder.error(400, "缺少 key");
        }
        if (!isKnownSettingKey(key.trim())) {
            return ResponseBuilder.error(400, "未知设置键: " + key);
        }
        settingService.put(key, value == null ? "" : value, null, null);
        return ResponseBuilder.redirect("/admin/settings?message=" + urlEncode("设置已保存"));
    }

    /** 设置键白名单：与 SettingService / Setting 暴露的已知键一致 */
    private static boolean isKnownSettingKey(String key) {
        return com.weacsoft.aiApiCenter.app.model.Setting.KEY_GPU_FAIL_THRESHOLD.equals(key)
                || com.weacsoft.aiApiCenter.app.model.Setting.KEY_GPU_HEALTH_INTERVAL.equals(key);
    }

    /** 手动触发一次健康巡检。 */
    public Response runHealthCheck(Request request) {
        healthCheckScheduler.probeAll();
        return ResponseBuilder.redirect("/admin/settings?message=" + urlEncode("已触发一次健康巡检"));
    }

    // ==================== 调用流水与使用记录（W181） ====================

    /**
     * 调用流水页：按 API Key 维度聚合 + 全站逐条明细。
     * <p>
     * 筛选参数：{@code outcome}（状态）、{@code model}（模型）、{@code key}（Key 主键，
     * 传了则只看该 Key 的明细）、{@code page}（页码，1 起）。顶部统计卡与参考站
     * 「调用流水」对应：调用总数 / 成功 / 失败 / 超时 / 总 token / 输入 / 输出 token。
     * <p>
     * W238：统计卡与按 Key 聚合同明细表/导出同口径响应筛选；模型下拉哨兵
     * 「(未指定模型)」能真正命中模型为空的流水（见 {@link UsageLogService#modelMatches}）。
     */
    public Response usage(Request request) {
        String outcome = trimToNull(request.query("outcome"));
        String model = trimToNull(request.query("model"));
        String keyParam = trimToNull(request.query("key"));
        int page = parseIntOrDefault(request.query("page"), 1);

        UsageLogService.Totals totals = usageLogService.totals(outcome, model);
        Map<Long, UsageLogService.KeyUsage> byKey = usageLogService.byApiKey(outcome, model);
        // 模型下拉选项：流水里出现过的模型（去重，空值归为哨兵「(未指定模型)」，
        // W238 修复：哨兵由 UsageLogService.MODEL_UNSPECIFIED 定义，筛选侧能真正命中）
        List<String> modelOptions = usageLogService.modelOptions();

        // URL 安全的预编码查询值（outcome/model/key 均为 ASCII 枚举或数字，
        // 但导出/分页链接直接拼接，统一编码防意外字符破坏 href）
        String outcomeQ = urlEncode(outcome == null ? "" : outcome);
        String modelQ = urlEncode(model == null ? "" : model);
        String keyQ = urlEncode(keyParam == null ? "" : keyParam);

        UsageLogService.PageResult detail;
        UsageLogService.KeyUsage selectedKey = null;
        if (keyParam != null) {
            Long keyId = parseLong(keyParam);
            detail = keyId == null
                    ? new UsageLogService.PageResult(List.of(), 0, 1, 1)
                    : usageLogService.detail(keyId, outcome, model, page);
            selectedKey = keyId == null ? null : byKey.get(keyId);
        } else {
            detail = usageLogService.all(outcome, model, page);
        }

        return ResponseBuilder.view("admin.usage", ResponseBuilder.map(
                "title", "调用流水",
                "user", currentAdmin.ofOrAnonymous(request),
                "totals", totals,
                "byKey", byKey,
                "detail", detail,
                "selectedKey", selectedKey,
                "modelOptions", modelOptions,
                "outcome", outcome,
                "model", model,
                "keyParam", keyParam,
                "outcomeQ", outcomeQ,
                "modelQ", modelQ,
                "keyQ", keyQ,
                "retentionDays", com.weacsoft.aiApiCenter.app.service.RequestLogService.RETENTION_DAYS,
                "message", request.query("message"),
                "active", "usage"
        ));
    }

    /**
     * 导出当前筛选条件下的全部流水为 CSV（参考站「导出记录」）。
     * <p>
     * 带 BOM 的 UTF-8（Excel 直接打开不乱码）；列：时间 / Key / 模型 / 状态 /
     * HTTP 状态 / 输入 token / 输出 token / 费用 / 耗时 ms / 来源 IP。
     * 上限 {@link UsageLogService#MAX_LOAD} 条（防极端数据量拖垮响应）。
     */
    public Response usageExport(Request request) {
        String outcome = trimToNull(request.query("outcome"));
        String model = trimToNull(request.query("model"));
        List<RequestLog> rows = usageLogService.exportAll(outcome, model);
        Map<Long, UsageLogService.KeyUsage> byKey = usageLogService.byApiKey(outcome, model);

        StringBuilder csv = new StringBuilder("\uFEFF");   // BOM：Excel 识别 UTF-8
        csv.append("时间,Key,模型,状态,HTTP状态,输入token,输出token,费用,耗时ms,来源IP\n");
        for (RequestLog r : rows) {
            UsageLogService.KeyUsage u = r.getApiKeyId() == null ? null : byKey.get(r.getApiKeyId());
            csv.append(csvField(r.getCreatedAt()))
                    .append(',')
                    .append(csvField(u == null ? "" : u.label))
                    .append(',')
                    .append(csvField(r.getModel()))
                    .append(',')
                    .append(csvField(r.getOutcome()))
                    .append(',')
                    .append(r.getHttpStatus() == null ? "" : r.getHttpStatus())
                    .append(',')
                    .append(r.getPromptTokens())
                    .append(',')
                    .append(r.getCompletionTokens())
                    .append(',')
                    .append(r.getCost() == null ? "" : String.format("%.6f", r.getCost()))
                    .append(',')
                    .append(r.getExecMillis() == null ? "" : r.getExecMillis())
                    .append(',')
                    .append(csvField(r.getClientIp()))
                    .append('\n');
        }
        String filename = "usage-" + java.time.LocalDate.now() + ".csv";
        return ResponseBuilder.raw()
                .status(200)
                .contentType("text/csv;charset=utf-8")
                .header("Content-Disposition", "attachment; filename=\"" + filename + "\"")
                .body(csv.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** CSV 字段转义：含逗号/引号/换行时用引号包裹，内部引号翻倍 */
    private static String csvField(String value) {
        if (value == null) {
            return "";
        }
        if (value.contains(",") || value.contains("\"") || value.contains("\n")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static int parseIntOrDefault(String value, int fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    // ==================== 工具方法 ====================

    private static Long parseLong(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer parseIntOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 解析表单布尔值。
     * <p>
     * HTML checkbox 未勾选时<b>不会提交字段</b>，所以 {@code null} 表示「未勾选」→ false；
     * 但「想改但没传」和「明确想设为 false」无法区分，因此更新接口对 enabled
     * 只在显式传入值时生效（见 {@code ApiKeyService.update} 的 null 语义）。
     */
    private static Boolean parseBool(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim().toLowerCase();
        return "1".equals(v) || "true".equals(v) || "on".equals(v) || "yes".equals(v);
    }

    private static Double parseDoubleOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Double.parseDouble(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String urlEncode(String value) {
        return java.net.URLEncoder.encode(value == null ? "" : value,
                java.nio.charset.StandardCharsets.UTF_8);
    }
}
