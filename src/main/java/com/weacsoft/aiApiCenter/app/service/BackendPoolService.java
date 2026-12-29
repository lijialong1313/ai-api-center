package com.weacsoft.aiApiCenter.app.service;

import com.weacsoft.aiApiCenter.app.model.BackendPool;
import com.weacsoft.jaravel.vendor.database.TimestampFill;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * GPU 后端管理（文档 §5.3）。
 * <p>
 * 后端就是 vLLM 的 OpenAI 兼容端点，{@link BackendPool#getCapacity()} 决定同一时刻
 * 允许的 in-flight 请求数（文档 §1.1：大多数后端容量为 1，个别可能更高）。
 * <p>
 * 健康检查向 {@code baseUrl + health_path}（默认 {@code /health}）发 GET；
 * 404 时回退探测 {@code /v1/models}——部分 vLLM 部署只开放后者。
 * 结果写回 {@code last_health_status / last_checked_at}，供后台列表与调度器使用。
 */
@Service
public class BackendPoolService {

    private static final Logger log = LoggerFactory.getLogger(BackendPoolService.class);

    /** 健康探测超时：短，避免拖住后台请求 */
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(5);

    private final SchedulerConfigCache configCache;

    /**
     * 准入状态（删除后端时同步清掉槽位/容量表，避免幽灵容量）。
     * <p>
     * 用 {@code @Lazy} + 构造器注入打破循环依赖：AdmissionScheduler 已依赖本服务，
     * 本服务再直接依赖 AdmissionState 会成环。Lazy 代理延迟到首次调用（运行期，
     * 不在 Bean 创建期）才解析目标，环即被打破。
     */
    private final com.weacsoft.aiApiCenter.app.scheduler.AdmissionState admissionState;

    public BackendPoolService(SchedulerConfigCache configCache) {
        this(configCache, null);
    }

    @Autowired
    public BackendPoolService(SchedulerConfigCache configCache,
                              @Lazy com.weacsoft.aiApiCenter.app.scheduler.AdmissionState admissionState) {
        this.configCache = configCache;
        this.admissionState = admissionState;
    }

    /**
     * 新建后端。
     *
     * @param backendId 唯一标识（空则自动生成）
     * @param name      可读名称
     * @param baseUrl   vLLM 端点
     * @param capacity  并发容量（&lt;1 纠正为 1）
     * @param healthPath 健康路径（空则 /health）
     * @return 已持久化的实体
     */
    public BackendPool create(String backendId, String name, String baseUrl,
                              Integer capacity, String healthPath) {
        return create(backendId, name, baseUrl, capacity, healthPath, null, null, 0);
    }

    /**
     * 新建后端（含上游鉴权）。
     *
     * @param backendId    唯一标识
     * @param name         可读名称
     * @param baseUrl      vLLM 端点
     * @param capacity     并发容量
     * @param healthPath   健康路径
     * @param apiKey       上游 API Key（空表示不鉴权）
     * @param defaultModel 主模型名
     * @return 已持久化的实体
     */
    public BackendPool create(String backendId, String name, String baseUrl,
                              Integer capacity, String healthPath,
                              String apiKey, String defaultModel) {
        return create(backendId, name, baseUrl, capacity, healthPath, apiKey, defaultModel, 0);
    }

    /**
     * 新建后端（含分级门槛）。
     *
     * @param minLevel 要求的最低 Key 等级，0 表示不限制
     * @return 已持久化的实体
     */
    public BackendPool create(String backendId, String name, String baseUrl,
                              Integer capacity, String healthPath,
                              String apiKey, String defaultModel, Integer minLevel) {
        return create(backendId, name, baseUrl, capacity, healthPath, apiKey, defaultModel, minLevel, null);
    }

    /**
     * 新建后端（含协议字段，服务商卡片式 2026-12-23）。
     *
     * @param protocol 协议 / 连接方式（空回退 OpenAI Chat Completions）
     * @return 已持久化的实体
     */
    public BackendPool create(String backendId, String name, String baseUrl,
                              Integer capacity, String healthPath,
                              String apiKey, String defaultModel, Integer minLevel, String protocol) {
        String resolvedId = (backendId == null || backendId.isBlank())
                ? "gpu-" + UUID.randomUUID().toString().substring(0, 8)
                : backendId.trim();
        // backend_id 有唯一约束，且 BaseModel 软删除（.delete() 只写 deleted_at，行仍在表里）。
        // 因此「按固定 backendId 重建」时旧行仍占用唯一索引：直接 insert 会撞
        // SQLITE_CONSTRAINT_UNIQUE。正确处理是复用旧行——存在未删除的同名记录就幂等返回，
        // 存在已软删除的同名记录就把它恢复（restore）并刷新字段，而不是新插一行。
        BackendPool existing = BackendPool.findByBackendId(resolvedId);
        if (existing != null) {
            log.info("[backend] backendId 已存在，幂等返回现有记录: backendId={}, id={}",
                    resolvedId, existing.getId());
            return existing;
        }
        gaarason.database.contract.eloquent.Record<BackendPool, Long> trashedRecord =
                BackendPool.self().onlyTrashed()
                        .where("backend_id", resolvedId)
                        .first();
        if (trashedRecord != null) {
            BackendPool revived = trashedRecord.toObject();
            reviveBackend(revived, name, baseUrl, capacity, healthPath,
                    apiKey, defaultModel, minLevel);
            log.info("[backend] 复用软删除的同名后端记录: backendId={}, id={}",
                    resolvedId, revived.getId());
            return revived;
        }
        BackendPool pool = new BackendPool();
        pool.setBackendId(resolvedId);
        pool.setName(name);
        pool.setBaseUrl(normalizeBaseUrl(baseUrl));
        pool.setCapacity(capacity == null || capacity < 1 ? 1 : capacity);
        pool.setEnabled(true);
        pool.setHealthPath((healthPath == null || healthPath.isBlank()) ? "/health" : healthPath.trim());
        pool.setApiKey(apiKey == null || apiKey.isBlank() ? null : apiKey.trim());
        pool.setDefaultModel(defaultModel == null || defaultModel.isBlank() ? null : defaultModel.trim());
        pool.setMinLevel(minLevel == null ? 0 : Math.max(0, minLevel));
        pool.setProtocol(protocol == null || protocol.isBlank() ? null : protocol.trim());
        pool.setLastHealthStatus(BackendPool.HEALTH_UNKNOWN);
        pool.setCreatedAt(TimestampFill.nowString());
        pool.setUpdatedAt(TimestampFill.nowString());
        BackendPool saved = pool.save();
        configCache.invalidateWeights();
        log.info("[backend] 新建后端: backendId={}, baseUrl={}, capacity={}",
                pool.getBackendId(), pool.getBaseUrl(), pool.getCapacity());
        return saved;
    }

    /**
     * 恢复一条被软删除的后端记录并按新参数刷新字段（复用唯一 backend_id 的旧行）。
     * <p>
     * 软删除的行仍占用 {@code backend_id} 唯一索引，重建同名后端时必须复用旧行而
     * 非新插。这里先 {@code restore()} 清除 deleted_at，再写入新配置并保存。
     */
    private BackendPool reviveBackend(BackendPool revived, String name, String baseUrl,
                                      Integer capacity, String healthPath,
                                      String apiKey, String defaultModel, Integer minLevel) {
        BackendPool.self().withTrashed()
                .where("id", revived.getId())
                .restore();
        revived.setName(name);
        revived.setBaseUrl(normalizeBaseUrl(baseUrl));
        revived.setCapacity(capacity == null || capacity < 1 ? 1 : capacity);
        revived.setEnabled(true);
        revived.setHealthPath((healthPath == null || healthPath.isBlank()) ? "/health" : healthPath.trim());
        revived.setApiKey(apiKey == null || apiKey.isBlank() ? null : apiKey.trim());
        revived.setDefaultModel(defaultModel == null || defaultModel.isBlank() ? null : defaultModel.trim());
        revived.setMinLevel(minLevel == null ? 0 : Math.max(0, minLevel));
        revived.setProtocol(null);
        revived.setLastHealthStatus(BackendPool.HEALTH_UNKNOWN);
        revived.setUpdatedAt(TimestampFill.nowString());
        BackendPool saved = revived.save();
        configCache.invalidateWeights();
        return saved;
    }

    /**
     * 「获取模型列表」弹窗专用：探测上游 {@code /v1/models} 并<b>原样返回候选清单</b>，
     * 不回填、不吞错（回填由用户勾选确认后走 {@link #updateBackendModels} 完成）。
     * <p>
     * 与 {@link #discoverForAdmin(BackendPool)} 的区别：后者成功即直接覆盖
     * {@code models_json}（一键回填语义）；本方法只读，供弹窗展示候选 + 标注「已在列表」。
     */
    public DiscoveryResult fetchModelsForPreview(BackendPool pool) {
        try {
            return fetchModels(pool);
        } catch (Exception e) {
            return DiscoveryResult.failure("模型发现异常：" + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
        }
    }

    /**
     * 把用户勾选的模型并入该后端的模型清单（保留既有条目，追加新条目，去重保序）。
     * <p>
     * 弹窗「更新列表」语义：已存在的模型不动，新勾选的追加。
     *
     * @param id        后端主键
     * @param additions 新勾选的模型名（分隔串或列表）
     * @return 更新后的实体；id 不存在返回 null
     */
    public BackendPool updateBackendModels(Long id, List<String> additions) {
        BackendPool pool = BackendPool.findById(id);
        if (pool == null) {
            return null;
        }
        List<String> merged = new java.util.ArrayList<>(ModelNameList.parse(pool.getModelsJson()));
        if (additions != null) {
            for (String a : additions) {
                if (a == null || a.isBlank()) {
                    continue;
                }
                String t = a.trim();
                boolean exists = merged.stream().anyMatch(m -> m != null && m.equalsIgnoreCase(t));
                if (!exists) {
                    merged.add(t);
                }
            }
        }
        pool.setModelsJson(ModelNameList.toJson(merged));
        pool.setUpdatedAt(TimestampFill.nowString());
        BackendPool saved = pool.save();
        configCache.invalidateWeights();
        log.info("[backend] 模型清单更新: id={}, models={}", id, merged);
        return saved;
    }

    /**
     * 从该服务商的模型清单移除一个模型（卡片「移除」按钮，2026-12-23）。
     * <p>
     * 只改该服务商的 models_json 清单；已注册的 {@link com.weacsoft.aiApiCenter.app.model.AiModel}
     * 记录（定价/开关）不受影响——移除只是不再从这台 vLLM 调用它。
     *
     * @param id        后端主键
     * @param modelName 要移除的模型名（大小写不敏感）
     * @return 更新后的实体；id 不存在返回 null；模型不在清单也返回实体（幂等）
     */
    public BackendPool removeBackendModel(Long id, String modelName) {
        BackendPool pool = BackendPool.findById(id);
        if (pool == null) {
            return null;
        }
        if (modelName == null || modelName.isBlank()) {
            return pool;
        }
        String target = modelName.trim();
        List<String> kept = new java.util.ArrayList<>();
        for (String m : ModelNameList.parse(pool.getModelsJson())) {
            if (m != null && m.equalsIgnoreCase(target)) {
                continue;
            }
            kept.add(m);
        }
        pool.setModelsJson(ModelNameList.toJson(kept));
        pool.setUpdatedAt(TimestampFill.nowString());
        BackendPool saved = pool.save();
        configCache.invalidateWeights();
        log.info("[backend] 模型移除: id={}, model={}, 剩余={}", id, target, kept);
        return saved;
    }

    /**
     * 「测试模型」：向该后端发一次最小 chat 补全（{@code max_tokens=1}）验证模型可用。
     * <p>
     * 带上游 Key 鉴权；10 秒超时。结果如实返回（不写库），供卡片页就地提示。
     *
     * @param pool      目标后端
     * @param modelName 模型名（请求体 model 字段）
     * @return 测试结果；模型名为空返回失败
     */
    public ModelTestResult testModel(BackendPool pool, String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return new ModelTestResult(false, "模型名必填", 0);
        }
        String base = normalizeBaseUrl(pool.getBaseUrl());
        if (base == null || base.isBlank()) {
            return new ModelTestResult(false, "base_url 为空", 0);
        }
        long start = System.currentTimeMillis();
        RestClient client = RestClient.builder()
                .baseUrl(base)
                .requestFactory(testRequestFactory())
                .build();
        // 用 Jackson 序列化请求体（ObjectNode），避免手拼 JSON 时模型名含引号/反斜杠/
        // 控制字符破坏结构（旧实现只 replace("\"","\\\"")，漏反斜杠与控制字符）。
        String payload;
        try {
            com.fasterxml.jackson.databind.node.ObjectNode node =
                    new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
            node.put("model", modelName.trim());
            node.putArray("messages").addObject()
                    .put("role", "user").put("content", "ping");
            node.put("max_tokens", 1);
            node.put("stream", false);
            payload = node.toString();
        } catch (Exception e) {
            return new ModelTestResult(false, "请求体构造失败：" + e.getMessage(), 0);
        }
        try {
            org.springframework.http.ResponseEntity<String> resp = client.post().uri("/v1/chat/completions")
                    .headers(h -> {
                        h.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
                        if (pool.hasApiKey()) {
                            h.set(pool.resolvedAuthHeader(), "Bearer " + pool.getApiKey());
                        }
                    })
                    .body(payload)
                    .retrieve()
                    .toEntity(String.class);
            long ms = System.currentTimeMillis() - start;
            int status = resp.getStatusCode().value();
            if (status >= 200 && status < 300) {
                return new ModelTestResult(true, "模型可用（HTTP " + status + "，" + ms + " ms）", status);
            }
            return new ModelTestResult(false, "上游返回 " + status, status, classifyStatus(status, null));
        } catch (org.springframework.web.client.HttpStatusCodeException e) {
            int code = e.getStatusCode() != null ? e.getStatusCode().value() : 0;
            String detail = e.getResponseBodyAsByteArray().length > 0
                    ? new String(e.getResponseBodyAsByteArray(), java.nio.charset.StandardCharsets.UTF_8)
                    : e.getResponseBodyAsString();
            // W180b 脱敏：错误体只用于归类错误码，不回显上游原文（可能含敏感串），
            // 避免把上游 key/内部细节透传到后台提示。
            String errorCode = classifyStatus(code, detail);
            String safe = errorCode != null ? errorCode : "HTTP " + code;
            return new ModelTestResult(false, "上游返回 " + code + "（" + safe + "）", code, errorCode);
        } catch (org.springframework.web.client.ResourceAccessException e) {
            // 连接/读取超时（connect refused 也归这里）：错误码 TIMEOUT，连接细节脱敏
            return new ModelTestResult(false, "连接超时或上游不可达", 0, "TIMEOUT");
        } catch (org.springframework.web.client.RestClientException e) {
            return new ModelTestResult(false, "请求异常：" + e.getClass().getSimpleName()
                    + ": " + e.getMessage(), 0, "HTTP_ERROR");
        }
    }

    /**
     * 把上游 HTTP 状态码 + 错误体归类为错误码（W180b，照参考站 cleanField 口径）：
     * 401/403→AUTH、404/400 含模型不存在→UNKNOWN_MODEL、429→RATE_LIMIT、
     * 400 其余→INVALID_REQUEST、5xx→SERVER、其余→HTTP_ERROR。
     */
    private static String classifyStatus(int status, String detail) {
        if (status == 401 || status == 403) {
            return "AUTH";
        }
        if (status == 429) {
            return "RATE_LIMIT";
        }
        if (status >= 500) {
            return "SERVER";
        }
        if (status == 404) {
            return "UNKNOWN_MODEL";
        }
        if (status == 400) {
            if (detail != null && (detail.contains("model_not_found")
                    || detail.contains("does not exist")
                    || detail.contains("does not support")
                    || detail.contains("unknown model"))) {
                return "UNKNOWN_MODEL";
            }
            return "INVALID_REQUEST";
        }
        return "HTTP_ERROR";
    }

    /** 测试模型的请求工厂：10 秒超时（chat 补全比健康探测稍慢） */
    private org.springframework.http.client.ClientHttpRequestFactory testRequestFactory() {
        org.springframework.http.client.SimpleClientHttpRequestFactory factory =
                new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(10000);
        return factory;
    }

    /**
     * 「冒烟测试」：向所选模型发一次真实短提示并校验返回内容非空（2026-12-24 用户口径）。
     * <p>
     * 与 {@link #testModel(BackendPool, String)}（仅判 HTTP 2xx）和
     * {@link #probe(BackendPool)}（/health 探活）并列，构成三级连通性验证：
     * 只返回 200 但响应体为空、choices 为空或 {@code choices[0].message.content}
     * 为空/空白都不算通过，避免「200 空内容」假阳性。
     * <p>
     * 请求体用 Jackson {@code ObjectNode} 序列化（模型名含特殊字符也安全），
     * 带上游 Key 鉴权，默认 20 秒读超时；结果如实返回、不写库，供卡片页就地提示。
     *
     * @param pool      目标后端
     * @param modelName 模型名（请求体 model 字段）
     * @return 冒烟结果；成功 detail 含真实回复摘要与耗时，失败给出明确原因
     */
    public ModelTestResult smokeTest(BackendPool pool, String modelName) {
        return smokeTest(pool, modelName, 20_000);
    }

    /**
     * 冒烟测试实现，允许显式指定读超时（便于回归测试用短超时验证超时分支）。
     *
     * @param readTimeoutMillis 读超时毫秒数（&lt;1 时按 20000 处理）
     */
    public ModelTestResult smokeTest(BackendPool pool, String modelName, int readTimeoutMillis) {
        if (modelName == null || modelName.isBlank()) {
            return new ModelTestResult(false, "模型名必填", 0);
        }
        String base = normalizeBaseUrl(pool.getBaseUrl());
        if (base == null || base.isBlank()) {
            return new ModelTestResult(false, "base_url 为空", 0);
        }
        long start = System.currentTimeMillis();
        String payload;
        try {
            com.fasterxml.jackson.databind.node.ObjectNode node =
                    new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
            node.put("model", modelName.trim());
            node.putArray("messages").addObject()
                    .put("role", "user").put("content", "请只回复 OK");
            // qwen4 等推理模型会把输出预算先耗在 reasoning_tokens 上：16 token 时
            // content 为空、造成 HTTP 200 假阴性；给足 256 以容纳思考+「OK」回复。
            node.put("max_tokens", 256);
            node.put("stream", false);
            payload = node.toString();
        } catch (Exception e) {
            return new ModelTestResult(false, "请求体构造失败：" + e.getMessage(), 0);
        }
        // 锁定 HTTP/1.1（与网关 OpenAiGatewayController 同源修复）：
        // JDK HttpClient 默认 HTTP_2，对明文 http 会先发 Upgrade: h2c + HTTP2-Settings，
        // vLLM 前置的 uvicorn/starlette 不响应 h2c 升级且在该形态下读不到请求体，
        // 返回 400 {"loc":"body","msg":"Field required","input":"None"}。
        java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                .version(java.net.http.HttpClient.Version.HTTP_1_1)
                .connectTimeout(java.time.Duration.ofSeconds(5))
                .build();
        java.net.http.HttpRequest.Builder req = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(base + "/v1/chat/completions"))
                .timeout(java.time.Duration.ofMillis(readTimeoutMillis > 0 ? readTimeoutMillis : 20_000))
                .header("Content-Type", "application/json")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(payload,
                        java.nio.charset.StandardCharsets.UTF_8));
        if (pool.hasApiKey()) {
            req.header(pool.resolvedAuthHeader(), "Bearer " + pool.getApiKey());
        }
        try {
            java.net.http.HttpResponse<String> resp = client.send(req.build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8));
            long ms = System.currentTimeMillis() - start;
            int status = resp.statusCode();
            String body = resp.body();
            if (status < 200 || status >= 300) {
                String err = body == null ? "" : body.trim();
                if (err.length() > 200) {
                    err = err.substring(0, 200) + "…";
                }
                return new ModelTestResult(false, "上游返回 " + status
                        + (err.isEmpty() ? "" : "：" + err), status);
            }
            if (body == null || body.isBlank()) {
                return new ModelTestResult(false,
                        "上游返回 HTTP " + status + " 但响应体为空（" + ms + " ms）", status);
            }
            com.fasterxml.jackson.databind.JsonNode root;
            try {
                root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
            } catch (Exception e) {
                return new ModelTestResult(false,
                        "上游返回非合法 JSON：" + e.getMessage() + "（" + ms + " ms）", status);
            }
            com.fasterxml.jackson.databind.JsonNode choices = root == null ? null : root.get("choices");
            com.fasterxml.jackson.databind.JsonNode content = null;
            if (choices != null && choices.isArray() && !choices.isEmpty()) {
                com.fasterxml.jackson.databind.JsonNode message = choices.get(0).get("message");
                if (message != null) {
                    content = message.get("content");
                }
            }
            String reply = (content == null || content.isNull() || !content.isTextual())
                    ? null : content.asText();
            if (reply == null || reply.isBlank()) {
                return new ModelTestResult(false,
                        "上游返回 HTTP " + status + " 但 choices[0].message.content 为空（"
                                + ms + " ms）", status);
            }
            String summary = reply.trim().replaceAll("\\s+", " ");
            if (summary.length() > 120) {
                summary = summary.substring(0, 120) + "…";
            }
            return new ModelTestResult(true,
                    "冒烟通过（HTTP " + status + "，" + ms + " ms，回复：" + summary + "）", status);
        } catch (java.io.IOException e) {
            return new ModelTestResult(false, "请求异常或超时：" + e.getClass().getSimpleName()
                    + ": " + e.getMessage(), 0);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ModelTestResult(false, "请求被中断", 0);
        }
    }

    public List<BackendPool> list() {
        return BackendPool.all();
    }

    public BackendPool get(Long id) {
        return BackendPool.findById(id);
    }

    /** 参与调度的后端（enabled 且 capacity&gt;0） */
    public List<BackendPool> schedulable() {
        return BackendPool.schedulable();
    }

    /**
     * 修改后端。只更新传入的非空字段。
     * <p>
     * 容量对应槽位计数（文档 §5.3），改动后统一 invalidate 配置缓存，
     * 槽位在下一轮调度时按新容量重建。
     */
    public BackendPool update(Long id, String name, String baseUrl, Integer capacity,
                              Boolean enabled, String healthPath) {
        return update(id, name, baseUrl, capacity, enabled, healthPath, null, null);
    }

    /**
     * 修改后端（含上游鉴权）。
     * <p>
     * {@code apiKey} 传 {@code null} 表示不修改；传空字符串表示清空。
     * 界面上「留空保持不变」的交互依赖这两种语义的区分。
     *
     * @param id           主键
     * @param name         名称
     * @param baseUrl      地址
     * @param capacity     容量
     * @param enabled      启用状态
     * @param healthPath   健康路径
     * @param apiKey       上游 Key：null=不改，空串=清空
     * @param defaultModel 主模型
     * @return 更新后的实体
     */
    public BackendPool update(Long id, String name, String baseUrl, Integer capacity,
                              Boolean enabled, String healthPath,
                              String apiKey, String defaultModel) {
        return update(id, name, baseUrl, capacity, enabled, healthPath, apiKey, defaultModel, null);
    }

    /**
     * 修改后端（含分级门槛）。
     *
     * @param minLevel 最低 Key 等级，null=不改
     * @return 更新后的实体
     */
    public BackendPool update(Long id, String name, String baseUrl, Integer capacity,
                              Boolean enabled, String healthPath,
                              String apiKey, String defaultModel, Integer minLevel) {
        return update(id, name, baseUrl, capacity, enabled, healthPath, apiKey, defaultModel, minLevel, null);
    }

    /**
     * 修改后端（含多模型清单）。
     * <p>
     * {@code models} 传 {@code null} 表示不修改；传空列表表示清空清单（退回按主模型/不限模型路由）。
     * 清单以 JSON 数组存进 {@code models_json}，按模型路由据此筛选后端（Bug8）。
     *
     * @param models 该后端承载的模型清单，null=不改
     * @return 更新后的实体
     */
    public BackendPool update(Long id, String name, String baseUrl, Integer capacity,
                              Boolean enabled, String healthPath,
                              String apiKey, String defaultModel, Integer minLevel,
                              List<String> models) {
        return update(id, name, baseUrl, capacity, enabled, healthPath, apiKey, defaultModel, minLevel, models, null);
    }

    /**
     * 修改后端（含协议字段，服务商卡片式 2026-12-23）。
     *
     * @param protocol 协议 / 连接方式，null=不改，空串=清空（回退默认 OpenAI Chat Completions）
     * @return 更新后的实体
     */
    public BackendPool update(Long id, String name, String baseUrl, Integer capacity,
                              Boolean enabled, String healthPath,
                              String apiKey, String defaultModel, Integer minLevel,
                              List<String> models, String protocol) {
        BackendPool pool = BackendPool.findById(id);
        if (pool == null) {
            return null;
        }
        if (name != null) {
            pool.setName(name);
        }
        if (baseUrl != null && !baseUrl.isBlank()) {
            pool.setBaseUrl(normalizeBaseUrl(baseUrl));
        }
        if (capacity != null) {
            pool.setCapacity(capacity < 1 ? 1 : capacity);
        }
        if (enabled != null) {
            pool.setEnabled(enabled);
        }
        if (healthPath != null && !healthPath.isBlank()) {
            pool.setHealthPath(healthPath.trim());
        }
        // null = 不改；空串 = 清空。两者语义不同，界面「留空即保持不变」靠这个区分
        if (apiKey != null) {
            pool.setApiKey(apiKey.isBlank() ? null : apiKey.trim());
        }
        if (defaultModel != null) {
            pool.setDefaultModel(defaultModel.isBlank() ? null : defaultModel.trim());
        }
        if (minLevel != null) {
            pool.setMinLevel(Math.max(0, minLevel));
        }
        if (models != null) {
            pool.setModelsJson(ModelNameList.toJson(models));
        }
        if (protocol != null) {
            pool.setProtocol(protocol.isBlank() ? null : protocol.trim());
        }
        pool.setUpdatedAt(TimestampFill.nowString());
        BackendPool saved = pool.save();
        configCache.invalidateWeights();
        log.info("[backend] 更新后端: id={}, capacity={}, enabled={}", id, pool.getCapacity(), pool.getEnabled());
        return saved;
    }

    public boolean delete(Long id) {
        BackendPool pool = BackendPool.findById(id);
        if (pool == null) {
            return false;
        }
        BackendPool.self().newQuery().where("id", id).delete();
        configCache.invalidateWeights();
        // 同步清理准入状态：否则 backendInflight/backendCapacity 残留幽灵条目，
        // 重建同名 backendId 时会带着旧在途数与新容量误判「后端已满」。
        if (admissionState != null) {
            admissionState.removeBackend(pool.getBackendId());
        }
        log.info("[backend] 删除后端: id={}", id);
        return true;
    }

    /**
     * 主动健康检查（文档 §5.3 的 {@code POST /admin/backends/{id}/health-check}）。
     * <p>
     * 探测成功后顺带做模型自动发现，但<b>只合并不覆盖</b>手工维护的模型项与 capacity
     * 权重（见 {@link #discoverModels(BackendPool)}）；解析失败不影响健康判定。
     *
     * @param id 后端主键
     * @return 检查结果；后端不存在返回 null
     */
    public HealthResult healthCheck(Long id) {
        BackendPool pool = BackendPool.findById(id);
        if (pool == null) {
            return null;
        }
        HealthResult result = probe(pool);
        pool.setLastHealthStatus(result.healthy()
                ? BackendPool.HEALTH_HEALTHY : BackendPool.HEALTH_UNHEALTHY);
        pool.setLastCheckedAt(TimestampFill.nowString());
        pool.setUpdatedAt(TimestampFill.nowString());
        if (result.healthy()) {
            discoverModels(pool);
        }
        pool.save();
        log.info("[backend] 健康检查: backendId={}, status={}, detail={}",
                pool.getBackendId(), pool.getLastHealthStatus(), result.detail());
        return result;
    }

    /**
     * 模型自动发现（健康检查顺带）：GET {@code baseUrl + /v1/models}，把上游模型
     * <b>合并</b>进既有清单（保留手工编辑条目与顺序，大小写不敏感去重），绝不覆盖
     * 用户手填的 models_json 与 capacity 权重（W160 用户反馈）。
     * <p>
     * 任何异常都吞掉（发现失败只是少了自动回填，不影响健康状态与既有路由）。
     */
    private void discoverModels(BackendPool pool) {
        try {
            DiscoveryResult r = fetchModels(pool);
            if (!r.ok()) {
                log.debug("[backend] 模型自动发现未成功（忽略）: backendId={} detail={}",
                        pool.getBackendId(), r.detail());
                return;
            }
            java.util.List<String> merged = new java.util.ArrayList<>(
                    ModelNameList.parse(pool.getModelsJson()));
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (String n : merged) {
                seen.add(n.toLowerCase(java.util.Locale.ROOT));
            }
            for (String n : r.names()) {
                if (n != null && seen.add(n.toLowerCase(java.util.Locale.ROOT))) {
                    merged.add(n);
                }
            }
            applyDiscovery(pool, merged, r.contextLength());
        } catch (Exception e) {
            log.debug("[backend] 模型自动发现失败（忽略）: backendId={} err={}",
                    pool.getBackendId(), e.getMessage());
        }
    }

    /**
     * 管理端「获取模型」：GET {@code baseUrl + /v1/models}（带上游 Key 鉴权），解析
     * OpenAI 兼容的 {@code {"data":[{"id":...,"context_length":...}]}}，回填
     * {@code models_json} / {@code context_length}。
     * <p>
     * 与 {@link #discoverModels(BackendPool)}（健康检查顺带、吞异常）不同，本方法把结果
     * 如实返回给调用方，让管理后台能看到成功/失败与具体原因（401 鉴权失败、上游无该端点等）。
     *
     * @param pool 目标后端
     * @return 发现结果；成功 {@code ok=true} 带模型清单与上下文长度，失败 {@code ok=false} 带原因
     */
    public DiscoveryResult discoverForAdmin(BackendPool pool) {
        try {
            DiscoveryResult r = fetchModels(pool);
            if (r.ok()) {
                applyDiscovery(pool, r.names(), r.contextLength());
            }
            return r;
        } catch (Exception e) {
            return DiscoveryResult.failure("模型发现异常：" + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
        }
    }

    /** 拉取上游 /v1/models 并解析（不回填、不吞错）：带 Key 鉴权，区分成功/失败。 */
    private DiscoveryResult fetchModels(BackendPool pool) {
        String base = normalizeBaseUrl(pool.getBaseUrl());
        if (base == null || base.isBlank()) {
            return DiscoveryResult.failure("base_url 为空");
        }
        RestClient client = RestClient.builder()
                .baseUrl(base)
                .requestFactory(requestFactory())
                .build();
        org.springframework.http.ResponseEntity<String> resp;
        try {
            resp = client.get().uri("/v1/models")
                    .headers(h -> {
                        if (pool.hasApiKey()) {
                            h.set(pool.resolvedAuthHeader(), "Bearer " + pool.getApiKey());
                        }
                    })
                    .retrieve()
                    .toEntity(String.class);
        } catch (org.springframework.web.client.HttpStatusCodeException e) {
            int code = e.getStatusCode() != null ? e.getStatusCode().value() : 0;
            return DiscoveryResult.failure(code, "上游返回 " + code
                    + "（Key 可能不正确或无访问权限）");
        } catch (org.springframework.web.client.RestClientException e) {
            return DiscoveryResult.failure("上游请求异常：" + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
        }
        int httpStatus = resp.getStatusCode().value();
        if (httpStatus >= 400) {
            return DiscoveryResult.failure(httpStatus,
                    "上游返回 " + httpStatus + "（Key 可能不正确或无访问权限）");
        }
        String body = resp.getBody();
        if (body == null || body.isBlank()) {
            return DiscoveryResult.failure("上游返回空响应");
        }
        com.fasterxml.jackson.databind.JsonNode root;
        try {
            root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
        } catch (Exception e) {
            return DiscoveryResult.failure("上游响应不是合法 JSON：" + e.getMessage());
        }
        com.fasterxml.jackson.databind.JsonNode data = root.get("data");
        if (data == null || !data.isArray() || data.isEmpty()) {
            return DiscoveryResult.failure("上游未返回模型清单（data 为空）");
        }
        java.util.List<String> names = new java.util.ArrayList<>();
        Integer ctx = null;
        for (com.fasterxml.jackson.databind.JsonNode item : data) {
            com.fasterxml.jackson.databind.JsonNode id = item.get("id");
            if (id != null && !id.asText().isBlank()) {
                names.add(id.asText().trim());
            }
            if (ctx == null) {
                com.fasterxml.jackson.databind.JsonNode cl = item.get("context_length");
                if (cl == null) {
                    cl = item.get("max_model_len");
                }
                if (cl != null && cl.isNumber()) {
                    ctx = cl.asInt();
                }
            }
        }
        if (names.isEmpty()) {
            return DiscoveryResult.failure("上游模型清单无有效 id");
        }
        return DiscoveryResult.success(names, ctx);
    }

    /**
     * 把发现结果回填到实体（models_json / context_length）。
     * <p>
     * 模型清单按「保留既有 + 追加新发现」合并，绝不覆盖用户手工编辑的模型项；
     * 健康检查顺带发现、显式「获取模型」都遵循这一语义（W160）。
     */
    private void applyDiscovery(BackendPool pool, List<String> names, Integer ctx) {
        if (names == null || names.isEmpty()) {
            return;
        }
        List<String> merged = new java.util.ArrayList<>(ModelNameList.parse(pool.getModelsJson()));
        for (String name : names) {
            if (name == null || name.isBlank()) {
                continue;
            }
            String t = name.trim();
            if (merged.stream().noneMatch(m -> m != null && m.equalsIgnoreCase(t))) {
                merged.add(t);
            }
        }
        pool.setModelsJson(ModelNameList.toJson(merged));
        if (ctx != null && ctx > 0) {
            pool.setContextLength(ctx);
        }
        pool.save();
        log.info("[backend] 模型自动发现(合并): backendId={}, models={}, contextLength={}",
                pool.getBackendId(), merged, ctx);
    }

    /**
     * 探测一个后端：先打 {@code health_path}，404 或异常时回退 {@code /v1/models}。
     * <p>
     * 任一探测返回 2xx 即视为健康。vLLM 在加载模型期间可能对健康接口返回 503，
     * 该情形如实标记为不健康，由调度器跳过该后端。
     */
    public HealthResult probe(BackendPool pool) {
        String base = normalizeBaseUrl(pool.getBaseUrl());
        if (base == null || base.isBlank()) {
            return new HealthResult(false, "base_url 为空", 0);
        }
        RestClient client = RestClient.builder()
                .baseUrl(base)
                .requestFactory(requestFactory())
                .build();

        HealthResult primary = get(client, pool.resolvedHealthPath());
        if (primary.healthy()) {
            return primary;
        }
        if (primary.status() == 404) {
            HealthResult fallback = get(client, "/v1/models");
            if (fallback.healthy()) {
                return fallback;
            }
            return new HealthResult(false,
                    "健康路径返回 404，回退 /v1/models 仍失败：" + fallback.detail(), fallback.status());
        }
        return primary;
    }

    /** 发一次 GET 并归类结果 */
    private HealthResult get(RestClient client, String path) {
        try {
            var response = client.get().uri(path).retrieve().toBodilessEntity();
            int status = response.getStatusCode().value();
            boolean ok = status >= 200 && status < 300;
            return new HealthResult(ok, path + " → HTTP " + status, status);
        } catch (org.springframework.web.client.HttpStatusCodeException e) {
            int status = e.getStatusCode().value();
            return new HealthResult(false, path + " → HTTP " + status, status);
        } catch (Exception e) {
            return new HealthResult(false, path + " → " + e.getClass().getSimpleName()
                    + ": " + e.getMessage(), 0);
        }
    }

    /** 带超时的请求工厂（避免后端不可达时后台请求被拖住） */
    private org.springframework.http.client.ClientHttpRequestFactory requestFactory() {
        org.springframework.http.client.SimpleClientHttpRequestFactory factory =
                new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) PROBE_TIMEOUT.toMillis());
        factory.setReadTimeout((int) PROBE_TIMEOUT.toMillis());
        return factory;
    }

    /**
     * 归一化 baseUrl：去末尾斜杠（避免拼出 {@code //health}），再去掉结尾的 {@code /v1}
     * （本服务所有探测路径已自带 {@code /v1/} 前缀，若用户把 vLLM 完整地址
     * {@code http://host:port/v1} 填进来，不归一会拼成 {@code /v1/v1/models} 404）。
     * 仅去掉<b>末尾一段</b> {@code /v1}，不碰路径中间的 {@code /v1}。
     */
    private static String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null) {
            return null;
        }
        String trimmed = baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        // 去掉结尾的 /v1（只一段；/api/v1/v1 这种极端情形保留第一段 /v1 由调用方自行核对）
        if (trimmed.endsWith("/v1")) {
            trimmed = trimmed.substring(0, trimmed.length() - "/v1".length());
            // 去掉 /v1 后若又留下尾斜杠（理论上不会，因先去过斜杠），再清一次
            while (trimmed.endsWith("/")) {
                trimmed = trimmed.substring(0, trimmed.length() - 1);
            }
        }
        return trimmed;
    }

    /**
     * 健康检查结果。
     *
     * @param healthy 是否健康
     * @param detail  探测细节（路径 + 状态码 / 异常）
     * @param status  HTTP 状态码，0 表示未拿到响应
     */
    public record HealthResult(boolean healthy, String detail, int status) {
    }

    /**
     * 模型发现结果（管理端「获取模型」用）。
     *
     * @param ok          是否发现成功
     * @param names       模型名清单（成功时非空）
     * @param contextLength 上下文长度（可空；取首个带数值模型）
     * @param detail      失败原因（失败时非空）
     * @param httpStatus  上游 HTTP 状态码（拿不到响应为 0）
     */
    public record DiscoveryResult(boolean ok, List<String> names, Integer contextLength,
                                  String detail, int httpStatus) {
        public static DiscoveryResult success(List<String> names, Integer contextLength) {
            return new DiscoveryResult(true, names, contextLength, null, 200);
        }

        public static DiscoveryResult failure(String detail) {
            return new DiscoveryResult(false, List.of(), null, detail, 0);
        }

        public static DiscoveryResult failure(int httpStatus, String detail) {
            return new DiscoveryResult(false, List.of(), null, detail, httpStatus);
        }
    }

    /**
     * 模型测试结果（「测试模型」按钮用）。
     *
     * @param ok        是否可用
     * @param detail    结果说明（含耗时或错误原因）
     * @param status    上游 HTTP 状态码（拿不到响应为 0）
     * @param errorCode 归类错误码（W180b：AUTH/UNKNOWN_MODEL/TIMEOUT/RATE_LIMIT/
     *                  INVALID_REQUEST/SERVER/HTTP_ERROR；成功或无法归类为 null）
     */
    public record ModelTestResult(boolean ok, String detail, int status, String errorCode) {
        public ModelTestResult(boolean ok, String detail, int status) {
            this(ok, detail, status, null);
        }
    }
}
