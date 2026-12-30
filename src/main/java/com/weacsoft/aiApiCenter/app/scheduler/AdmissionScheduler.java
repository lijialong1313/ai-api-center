package com.weacsoft.aiApiCenter.app.scheduler;

import com.weacsoft.aiApiCenter.app.model.BackendPool;
import com.weacsoft.aiApiCenter.app.service.BackendPoolService;
import com.weacsoft.aiApiCenter.app.service.SchedulerConfigCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 准入调度器：决定「这一次请求现在能不能进 vLLM，进哪个后端」。
 * <p>
 * 本类只做决策，不负责转发。调用方取得 {@link Decision#admitted()} 后自行转发，
 * 结束时必须调用 {@link #release(String)} 释放会话与槽位（文档 §9.2 第 6 条）。
 * <p>
 * 调度模型为请求驱动：客户端按 {@code 503 + Retry-After} 短轮询，每次重试都重新
 * 走一遍准入判断，服务端不维护常驻调度线程与队列排序。由此：
 * <ul>
 *   <li>不存在「服务端已取出请求但客户端已放弃」的滞留状态；</li>
 *   <li>排队位置由客户端重试行为体现；</li>
 *   <li>决策本身是单次原子操作，四种部署模式行为一致。</li>
 * </ul>
 * 排队不保证严格 FIFO；公平性按 Key 权重分配（见 {@link WeightedFairnessGate}）。
 */
@Component
public class AdmissionScheduler {

    private static final Logger log = LoggerFactory.getLogger(AdmissionScheduler.class);

    /** Retry-After 下限（秒）：太小的值会让客户端高频空转 */
    private static final int MIN_RETRY_AFTER_SECONDS = 1;

    /**
     * Retry-After 上限（秒）。
     * <p>
     * 排队时长按上下文规模估算，长上下文请求的服务时长可能远超一次短请求，
     * 因此上限从固定 120 秒放宽为可配置（默认 600 秒，经 {@code app.retry-after.max-seconds} 覆盖）。
     */
    private final int maxRetryAfterSeconds;

    /** 估算时长换算为秒时的向上取整偏移：估算偏短会让客户端过早重试造成空转 */
    private static final int ROUND_UP_BUFFER_SECONDS = 2;

    /** 终态拒绝原因（Key 已停用）：调用方据此区分 403 与 429/503，不引导客户端重试 */
    public static final String REASON_KEY_DISABLED = "该 API Key 已停用";

    /**
     * 终态拒绝原因（模型无后端承载）：调用方据此映射 404，不引导客户端重试。
     * 后接模型名，便于日志定位是哪个模型没有可用后端。
     */
    public static final String REASON_MODEL_UNAVAILABLE = "没有后端承载模型：";

    private final AdmissionState state;
    private final SchedulerConfigCache configCache;
    private final BackendPoolService backendPoolService;

    /**
     * 模型注册表（W176 上下文换并发，2026-12-29）：同步档位并发配额进
     * {@link AdmissionState}，准入时按命中档位的配额限并发。可为 null（测试旧构造）。
     */
    private final com.weacsoft.aiApiCenter.app.service.ModelService modelService;

    /** 后端模型档位服务（W199 后端档位并发与权限；可为 null：测试旧构造） */
    private final com.weacsoft.aiApiCenter.app.service.BackendModelTierService backendModelTierService;

    /** 后端服务时长模型：排队时长估算与实测自校正（可为 null：测试直接构造旧签名时禁用估算） */
    private final BackendLatencyModel latencyModel;

    /** 按权重分配服务额度的公平闸门（单线程访问，见本类的串行说明） */
    private final WeightedFairnessGate fairness;

    /** 决策临界区锁：保证「检查 → 放行」不被并发交错（文档 §9.2 第 3 条） */
    private final Object decisionLock = new Object();

    /** 最近一次同步后端容量的时间戳 */
    private volatile long capacitiesSyncedAt = 0L;

    /** 容量同步间隔：后台可能改容量，定期回源 */
    private static final long CAPACITY_SYNC_INTERVAL_MS = 5_000L;

    @org.springframework.beans.factory.annotation.Autowired
    public AdmissionScheduler(AdmissionState state,
                              SchedulerConfigCache configCache,
                              BackendPoolService backendPoolService,
                              WeightedFairnessGate fairness,
                              BackendLatencyModel latencyModel,
                              com.weacsoft.aiApiCenter.app.service.ModelService modelService,
                              com.weacsoft.aiApiCenter.app.service.BackendModelTierService backendModelTierService,
                              @org.springframework.beans.factory.annotation.Value(
                                      "${app.retry-after.max-seconds:600}") int maxRetryAfterSeconds) {
        this.state = state;
        this.configCache = configCache;
        this.backendPoolService = backendPoolService;
        this.fairness = fairness;
        this.latencyModel = latencyModel;
        this.modelService = modelService;
        this.backendModelTierService = backendModelTierService;
        this.maxRetryAfterSeconds = Math.max(MIN_RETRY_AFTER_SECONDS, maxRetryAfterSeconds);
    }

    /** 兼容测试的旧构造：无时长模型（估算退回启发式）、无档位配额、上限沿用 120 秒 */
    public AdmissionScheduler(AdmissionState state,
                              SchedulerConfigCache configCache,
                              BackendPoolService backendPoolService,
                              WeightedFairnessGate fairness) {
        this(state, configCache, backendPoolService, fairness, null, null, null, 120);
    }

    /** 兼容旧 7 参注入（无后端档位服务） */
    public AdmissionScheduler(AdmissionState state,
                              SchedulerConfigCache configCache,
                              BackendPoolService backendPoolService,
                              WeightedFairnessGate fairness,
                              BackendLatencyModel latencyModel,
                              com.weacsoft.aiApiCenter.app.service.ModelService modelService,
                              @org.springframework.beans.factory.annotation.Value(
                                      "${app.retry-after.max-seconds:600}") int maxRetryAfterSeconds) {
        this(state, configCache, backendPoolService, fairness, latencyModel, modelService, null, maxRetryAfterSeconds);
    }

    /**
     * 准入决策。
     * <p>
     * 判定顺序（任一不满足即拒绝并给出 Retry-After）：
     * <ol>
     *   <li>Key 必须存在且启用（由调用方做鉴权，这里信任传入的 keyHash）；</li>
     *   <li>该会话的在途请求数不能达到该 Key 的并发上限（默认 1，即严格串行）——不变量 1；</li>
     *   <li>必须存在有空槽的后端 —— 保证单后端不超容量（不变量 2）；</li>
     *   <li>按平滑加权轮询选出本轮的 Key；本轮不是它则要求稍后重试。</li>
     * </ol>
     *
     * @param requestId 本次请求唯一 id（转发结束用于释放）
     * @param sessionId 会话 id（必填，文档 §9.2 第 7 条：未携带应拒绝）
     * @param keyHash   API Key 的 SHA-256（用于取权重）
     * @return 决策结果
     */
    public Decision decide(String requestId, String sessionId, String keyHash) {
        return decide(requestId, sessionId, keyHash, 0);
    }

    /**
     * 准入决策（带 Key 等级）。
     * <p>
     * 只考虑 {@code minLevel <= keyLevel} 的后端。所有有空槽的后端均因等级门槛不可用时，
     * 返回「等级不足」并让客户端重试，不放行到不该给它使用的后端。
     *
     * @param requestId 请求唯一 id
     * @param sessionId 会话 id（空值不再由此方法承载：无会话请求走 {@link #decideAnonymous}）
     * @param keyHash   Key 哈希
     * @param keyLevel  Key 等级（数值越大等级越高）
     * @return 决策结果
     */
    public Decision decide(String requestId, String sessionId, String keyHash, int keyLevel) {
        return decide(requestId, sessionId, keyHash, keyLevel, 0);
    }

    /**
     * 准入决策（带 Key 等级与请求估算规模）。
     *
     * @param requestId 请求唯一 id
     * @param sessionId 会话 id（空值不再由此方法承载：无会话请求走 {@link #decideAnonymous}）
     * @param keyHash   Key 哈希
     * @param keyLevel  Key 等级（数值越大等级越高）
     * @param estTokens 本次请求的估算 token 规模（{@link RequestEstimator}；0 表示未知，
     *                  拒绝时的排队时长退化为启发式估算）
     * @return 决策结果
     */
    public Decision decide(String requestId, String sessionId, String keyHash, int keyLevel, int estTokens) {
        return decide(requestId, sessionId, keyHash, keyLevel, estTokens, null);
    }

    /**
     * 准入决策（带 Key 等级、请求估算规模与目标模型）。
     * <p>
     * {@code model} 非空时按模型路由：只在「能处理该模型」的后端里选
     * （{@link BackendPool#supportsModel}，据 {@code models_json} 清单 / {@code default_model}）。
     * 无后端支持该模型 → 拒绝并提示模型不可用（调用方映射 400/404，不引导重试）。
     * {@code model} 为空时退化为不限模型（原有行为）。
     *
     * @param model 请求体 model 字段（可空=不限模型）
     * @return 决策结果
     */
    public Decision decide(String requestId, String sessionId, String keyHash,
                           int keyLevel, int estTokens, String model) {
        return decide(requestId, sessionId, keyHash, keyLevel, estTokens, model, null);
    }

    /**
     * 准入决策（W199 增加 Key 上下文上限）。
     *
     * @param maxContextLength Key 允许的最大上下文（null / <=0 = 不限）
     */
    public Decision decide(String requestId, String sessionId, String keyHash,
                           int keyLevel, int estTokens, String model, Integer maxContextLength) {
        if (sessionId == null || sessionId.isBlank()) {
            return Decision.reject(0, "缺少 x-session-id");
        }
        if (keyHash == null || keyHash.isBlank()) {
            return Decision.reject(0, "缺少 API Key");
        }

        synchronized (decisionLock) {
            syncCapacitiesIfNeeded();

            // 0) 终态判断：Key 已停用时不再服务，且不返回 Retry-After。
            //    必须排在「会话忙 / 槽位满」这些可重试判断之前，否则已停用的 Key
            //    会收到 503 并按指示持续重试，始终无法成功。
            //    weight=0 不在此列：需求 8 明确 weight=0 只是「无额外份额」，仍参与调度。
            Map<String, Integer> weights = configCache.weights();
            Integer thisWeight = weights.get(keyHash);
            if (thisWeight == null) {
                return Decision.reject(0, REASON_KEY_DISABLED);
            }

            // 0.5) 模型路由：指定了模型就必须有后端能处理它，否则终态拒绝（不重试）。
            if (model != null && !model.isBlank()) {
                boolean anySupport = backendPoolService.schedulable().stream()
                        .anyMatch(b -> b.supportsModel(model));
                if (!anySupport) {
                    return Decision.reject(0, REASON_MODEL_UNAVAILABLE + model);
                }
            }

            // 该 Key 的会话并发上限（未配置视为 1，即严格串行）
            int sessionLimit = configCache.concurrency().getOrDefault(keyHash, 1);

            // 1) 会话在途数已达上限 → 必须等（同会话最多 sessionLimit 个并行，不与其他会话交错）
            if (state.isSessionAtLimit(sessionId, sessionLimit)) {
                return Decision.reject(retryAfterSecondsFor(sessionId, estTokens, model), "同一会话已有在途请求");
            }

            // 2) 后端槽位（与匿名路径共用 pickBackendSlot，带模型过滤）
            SlotPick pick = pickBackendSlot(keyLevel, model, maxContextLength);
            if (pick.full()) {
                if (pick.levelBlocked() > 0) {
                    return Decision.reject(retryAfterSecondsFor(null, estTokens, model),
                            "该 Key 等级不足以使用当前空闲后端");
                }
                return Decision.reject(retryAfterSecondsFor(null, estTokens, model), "所有 GPU 后端已满");
            }

            // 3) 加权公平：配额制。权重视为服务额度，比较窗口内已服务次数与应得份额
            //    （weight / totalWeight）；份额未用完则放行，用完后本轮不服务。
            if (!fairness.allow(keyHash, weights)) {
                return Decision.reject(shortRetryAfter(thisWeight, weights), "本轮由其他 Key 服务");
            }

            // 4) 选后端：优先选在途数最少的（天然负载均衡），容量均为 1 时等价于轮转
            BackendPool chosen = pick.leastInflight(state);
            if (chosen == null) {
                // 极端竞态：检查后、选择前全部槽位被占。回滚公平记账后重试。
                fairness.rollback(keyHash);
                return Decision.reject(retryAfterSecondsFor(null, estTokens, model), "槽位竞争失败，稍后重试");
            }

            // 5) 准入确认：同时占会话名额与槽位（估算规模随请求登记，供实测自校正）。
            //    W176 上下文换并发：带命中档位的并发配额，该「后端+档位」在途数不得超过配额。
            //    占用计数必须用档位键（modelName@contextLength，与 syncTierConcurrency 的登记口径一致），
            //    否则同模型多档位共享一个计数器、各档配额形同虚设。
            TierHit hit = tierHit(chosen, model, keyLevel, maxContextLength);
            if (!state.tryAcquire(requestId, sessionId, sessionLimit, chosen.getBackendId(), estTokens,
                    hit.tierKey(), hit.quota(), hit.backendTierKey(), hit.backendTierQuota())) {
                // 并发下刚检查完就被其他线程抢占。必须回滚上一步 fairness.allow() 的记账，
                // 否则该 Key 消耗了额度却没有获得服务，长期比例低于其权重。
                fairness.rollback(keyHash);
                return Decision.reject(retryAfterSecondsFor(sessionId, estTokens, model), "槽位竞争失败，稍后重试");
            }

            // 6) 登记本次请求的预测服务时长（释放时与实测对照，驱动延迟模型自校正）
            if (estTokens > 0 && latencyModel != null) {
                long predicted = latencyModel.estimateServiceMillis(chosen.getBackendId(), estTokens);
                state.recordPrediction(requestId, predicted);
            }
            return Decision.admit(chosen, requestId);
        }
    }

    /**
     * 匿名（无 {@code x-session-id}）请求的准入判定：不占会话，仅做槽位判定，放行后立即进入转发。
     * <p>
     * 与 {@link #decide} 共享「Key 停用」与「后端槽位」两个前置判定，
     * 但<b>不做会话串行，也不做权重配额</b>——匿名请求没有会话身份可串行，
     * 配额语义（「本轮由哪个 Key 服务」）同样无从谈起。行为上与普通 OpenAI 网关一致：
     * <ul>
     *   <li>有空槽 → 立即放行（槽位在转发期间占用，结束时释放，容量仍受保护）；</li>
     *   <li>槽位已满 / 等级不足 → 终态拒绝（调用方映射为 429，<b>不进排队、不返回 Retry-After</b>）；</li>
     *   <li>Key 已停用 → 终态拒绝（调用方映射为 403）。</li>
     * </ul>
     *
     * @param requestId 请求唯一 id（放行时用于 release）
     * @param keyHash   Key 哈希
     * @param keyLevel  Key 等级
     * @return 决策结果；拒绝时 {@code retryAfter} 恒为 0
     */
    public Decision decideAnonymous(String requestId, String keyHash, int keyLevel) {
        return decideAnonymous(requestId, keyHash, keyLevel, 0);
    }

    /**
     * 匿名请求准入（带估算规模）。语义与 {@link #decideAnonymous} 一致；
     * 匿名路径为终态拒绝，估算规模仅登记供实测自校正使用。
     *
     * @param estTokens 本次请求的估算 token 规模（0 表示未知）
     */
    public Decision decideAnonymous(String requestId, String keyHash, int keyLevel, int estTokens) {
        return decideAnonymous(requestId, keyHash, keyLevel, estTokens, null);
    }

    /**
     * 匿名请求准入（带估算规模与目标模型）。语义与 {@link #decideAnonymous} 一致；
     * 匿名路径为终态拒绝，估算规模仅登记供实测自校正使用。
     *
     * @param estTokens 本次请求的估算 token 规模（0 表示未知）
     * @param model     请求体 model 字段（可空=不限模型；指定时无支持后端即终态拒绝）
     */
    public Decision decideAnonymous(String requestId, String keyHash, int keyLevel,
                                    int estTokens, String model) {
        return decideAnonymous(requestId, keyHash, keyLevel, estTokens, model, null);
    }

    /** 匿名请求准入（W199 增加 Key 上下文上限） */
    public Decision decideAnonymous(String requestId, String keyHash, int keyLevel,
                                    int estTokens, String model, Integer maxContextLength) {
        if (keyHash == null || keyHash.isBlank()) {
            return Decision.reject(0, "缺少 API Key");
        }

        synchronized (decisionLock) {
            syncCapacitiesIfNeeded();

            Map<String, Integer> weights = configCache.weights();
            Integer thisWeight = weights.get(keyHash);
            if (thisWeight == null) {
                return Decision.reject(0, REASON_KEY_DISABLED);
            }

            // 模型路由：指定模型必须有后端能处理，否则终态拒绝（匿名路径不重试）
            if (model != null && !model.isBlank()) {
                boolean anySupport = backendPoolService.schedulable().stream()
                        .anyMatch(b -> b.supportsModel(model));
                if (!anySupport) {
                    return Decision.reject(0, REASON_MODEL_UNAVAILABLE + model);
                }
            }

            SlotPick pick = pickBackendSlot(keyLevel, model, maxContextLength);
            if (pick.full()) {
                if (pick.levelBlocked() > 0) {
                    return Decision.reject(0, "该 Key 等级不足以使用当前空闲后端");
                }
                return Decision.reject(0, "所有 GPU 后端已满");
            }

            BackendPool chosen = pick.leastInflight(state);
            if (chosen == null) {
                return Decision.reject(0, "槽位竞争失败");
            }

            // sessionId 传 null：只占后端槽位，不登记会话（tryAcquire 对 null 会话跳过会话名额）。
            // W176 上下文换并发：带命中档位的并发配额限「后端+档位」在途数。
            // 占用计数键与 syncTierConcurrency 登记口径一致（档位键），见 decide 第 5 步说明。
            TierHit hit = tierHit(chosen, model, keyLevel, maxContextLength);
            if (!state.tryAcquire(requestId, null, 0, chosen.getBackendId(), estTokens,
                    hit.tierKey(), hit.quota(), hit.backendTierKey(), hit.backendTierQuota())) {
                return Decision.reject(0, "槽位竞争失败");
            }
            // 与 decide 第 6 步一致：登记预测服务时长，供释放时与实测对照驱动自校正。
            // 此前匿名路径漏登记，predictedMillis 恒 0，release 时跳过校正因子更新，
            // 匿名流量占大头时延迟模型的 k 长期不校正。
            if (estTokens > 0 && latencyModel != null) {
                long predicted = latencyModel.estimateServiceMillis(chosen.getBackendId(), estTokens);
                state.recordPrediction(requestId, predicted);
            }
            return Decision.admit(chosen, requestId);
        }
    }

    /**
     * 筛选「有空槽且等级允许」的后端集合（带锁内部使用）。
     * <p>
     * {@code model} 非空时叠加模型过滤：只保留 {@link BackendPool#supportsModel} 命中的后端。
     * 模型过滤在等级门槛<b>之前</b>判定——不支持该模型的后端不计入「等级不足」计数，
     * 避免把「没有后端能跑这个模型」误报成「等级不够」。
     *
     * @param model 目标模型（可空=不限）
     * @return 可用后端列表（可能为空）与「因等级门槛被挡」的数量
     */
    private SlotPick pickBackendSlot(int keyLevel, String model) {
        return pickBackendSlot(keyLevel, model, null);
    }

    /** 带 Key 上下文上限的后端筛选（W199：三层等级过滤都生效） */
    private SlotPick pickBackendSlot(int keyLevel, String model, Integer maxContextLength) {
        List<BackendPool> available = new ArrayList<>();
        int levelBlocked = 0;
        for (BackendPool backend : backendPoolService.schedulable()) {
            if (!state.hasFreeSlot(backend.getBackendId())) {
                continue;
            }
            if (model != null && !model.isBlank() && !backend.supportsModel(model)) {
                continue;
            }
            if (!backend.allowsLevel(keyLevel)) {
                levelBlocked++;
                continue;
            }
            // 第二层等级过滤：backend_model_tiers.min_level 与 Key 上下文上限
            if (model != null && !model.isBlank() && backendModelTierService != null) {
                List<com.weacsoft.aiApiCenter.app.model.BackendModelTier> tiers =
                        backendModelTierService.tiersOf(backend.getBackendId());
                boolean hasTierForModel = tiers.stream().anyMatch(t -> model.equalsIgnoreCase(t.getModelName()));
                if (hasTierForModel) {
                    com.weacsoft.aiApiCenter.app.model.BackendModelTier eligible =
                            backendModelTierService.selectTier(backend.getBackendId(), model, keyLevel, maxContextLength);
                    if (eligible == null) {
                        levelBlocked++;
                        continue;
                    }
                }
            }
            available.add(backend);
        }
        return new SlotPick(available, levelBlocked);
    }

    /** 槽位筛选结果：可用后端列表 + 被等级门槛挡住的计数（调用方已持 decisionLock） */
    private record SlotPick(List<BackendPool> available, int levelBlocked) {
        boolean full() {
            return available.isEmpty();
        }

        /** 在途数最少的后端；列表为空返回 null（record 为静态，AdmissionState 由调用方传入） */
        BackendPool leastInflight(AdmissionState state) {
            if (available.isEmpty()) {
                return null;
            }
            BackendPool chosen = available.get(0);
            for (BackendPool backend : available) {
                if (state.inflightOf(backend.getBackendId()) < state.inflightOf(chosen.getBackendId())) {
                    chosen = backend;
                }
            }
            return chosen;
        }
    }

    /**
     * 释放某次请求占用的会话与槽位。
     * <p>
     * 必须在流式响应彻底结束后调用（{@code doFinally}），不能在收到响应头时调用
     * （文档 §9.2 第 6 条）。
     *
     * @param requestId 请求 id
     */
    public void release(String requestId) {
        release(requestId, 0L);
    }

    /**
     * 释放并上报实测服务时长（驱动 {@link BackendLatencyModel} 自校正）。
     * <p>
     * 释放前先从准入登记中取出后端、估算规模与预测时长（释放后登记即被清除），
     * 再释放资源。失败路径（转发错误、上游异常）调用方应传 0，避免污染模型。
     *
     * @param requestId    请求 id
     * @param actualMillis 实测服务时长（毫秒）；0 表示不更新
     */
    public void release(String requestId, long actualMillis) {
        AdmissionState.OccupancyInfo info = latencyModel == null ? null : state.occupancyOf(requestId);
        state.release(requestId);
        if (info != null && info.estTokens() > 0 && actualMillis > 0) {
            latencyModel.recordActual(info.backendId(), info.estTokens(),
                    info.predictedMillis(), actualMillis);
        }
    }

    /**
     * 定期把后台配置的后端容量同步进 {@link AdmissionState}。
     * <p>
     * 容量表为空时跳过节流立即回源：{@code AdmissionState} 可能被 {@code reset()} 清空
     * （测试或运维整体重建后端），若仍按时间戳节流，本轮决策读到的容量全为 0，
     * 会把所有请求判成「后端已满」。
     */
    private void syncCapacitiesIfNeeded() {
        boolean stateEmpty = backendPoolService.schedulable().stream()
                .anyMatch(b -> state.capacityOf(b.getBackendId()) <= 0);
        long now = System.currentTimeMillis();
        if (!stateEmpty && (now - capacitiesSyncedAt < CAPACITY_SYNC_INTERVAL_MS)) {
            return;
        }
        capacitiesSyncedAt = now;
        for (BackendPool backend : backendPoolService.schedulable()) {
            int capacity = backend.getCapacity() == null ? 0 : backend.getCapacity();
            if (Boolean.TRUE.equals(backend.getEnabled())) {
                state.setCapacity(backend.getBackendId(), capacity);
            }
        }
        syncTierConcurrency();
        syncBackendTierConcurrency();
    }

    /**
     * 同步「后端 + 上下文档位」的并发配额（W176 上下文换并发，2026-12-29）。
     * <p>
     * 对每个可调度后端，按其 models_json 清单里的模型，从 ai_models 档位表取出
     * 该后端支持的档位，把「档位并发配额」登记进 {@link AdmissionState}。
     * 同一后端同一模型的多档位（不同 context_length）各登记各的配额：
     * 上下文调小的档位配额高、调大的档位配额低。未配置配额的档位不受限。
     * <p>
     * 配额键用「模型名」：同一后端上同模型不同上下文档位各自独立限流，
     * 避免大上下文档占满并发名额导致小请求全排队。
     */
    private void syncTierConcurrency() {
        if (modelService == null) {
            return;
        }
        try {
            for (BackendPool backend : backendPoolService.schedulable()) {
                if (!Boolean.TRUE.equals(backend.getEnabled())) {
                    continue;
                }
                for (String modelName : com.weacsoft.aiApiCenter.app.service.ModelNameList
                        .parse(backend.getModelsJson())) {
                    if (modelName == null || modelName.isBlank()) {
                        continue;
                    }
                    // 取该模型登记的所有档位（同名不同上下文档位），逐个登记并发配额
                    for (com.weacsoft.aiApiCenter.app.model.AiModel tier
                            : modelService.tiersOf(modelName)) {
                        Integer quota = tier.getTierConcurrency();
                        if (quota != null && quota > 0) {
                            // 档位键带上下文长度，区分同模型的不同上下文档位
                            // W216 P2-2：模型名小写归一，与 tierHit 查询侧及 W199 后端档位键口径一致，
                            // 避免模型名大小写不一致时配额登记与查询对不上（配额静默失效）。
                            String tierKey = modelName.trim().toLowerCase(java.util.Locale.ROOT)
                                    + "@" + tier.getContextLength();
                            state.setTierConcurrency(backend.getBackendId(), tierKey, quota);
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("[scheduler] 同步档位并发配额失败（忽略）: {}", e.getMessage());
        }
    }

    /**
     * 某「后端 + 请求模型 + Key 等级」命中的档位并发配额与档位键（W176 上下文换并发，2026-12-29）。
     * <p>
     * 档位键与 {@link #syncTierConcurrency} 登记口径一致（{@code modelName@contextLength}）：
     * 按 Key 等级用 {@link ModelService#selectTier} 选命中的上下文档位。占用计数必须用同一档位键，
     * 否则同模型多档位共享一个计数器、各档配额形同虚设（且 {@link AdmissionState#tierInflightOf}
     * 按档位键查询恒为 0）。未登记配额或无档位时 quota=0（不受限，回退后端总容量）。
     */
    private TierHit tierHit(BackendPool chosen, String model, int keyLevel) {
        return tierHit(chosen, model, keyLevel, null);
    }

    /**
     * W199 命中档位计算：同时给出 W176 全局档位配额与 backend_model_tiers 后端档位配额。
     * 有效并发由 {@link AdmissionState#tryAcquire} 逐项取小（空值视为不限）。
     */
    private TierHit tierHit(BackendPool chosen, String model, int keyLevel, Integer maxContextLength) {
        if (modelService == null || chosen == null || model == null || model.isBlank()) {
            return backendTierHit(chosen, model, keyLevel, maxContextLength, null, 0);
        }
        try {
            com.weacsoft.aiApiCenter.app.model.AiModel tier =
                    modelService.selectTier(model, keyLevel, maxContextLength);
            if (tier == null) {
                return backendTierHit(chosen, model, keyLevel, maxContextLength, null, 0);
            }
            Integer quota = tier.getTierConcurrency();
            if (quota == null || quota <= 0) {
                return backendTierHit(chosen, model, keyLevel, maxContextLength, null, 0);
            }
            // 配额必须已登记进 state 才生效（与 syncTierConcurrency 的键口径一致），
            // 避免「登记还没发生」时误判档位满。
            // W216 P2-2：模型名小写归一，与 syncTierConcurrency 登记侧口径一致。
            String tierKey = model.trim().toLowerCase(java.util.Locale.ROOT)
                    + "@" + tier.getContextLength();
            if (state.tierConcurrencyOf(chosen.getBackendId(), tierKey) <= 0) {
                return backendTierHit(chosen, model, keyLevel, maxContextLength, null, 0);
            }
            return backendTierHit(chosen, model, keyLevel, maxContextLength, tierKey, quota);
        } catch (Exception e) {
            log.debug("[scheduler] 档位并发配额查询失败（忽略，回退不限）: {}", e.getMessage());
            return backendTierHit(chosen, model, keyLevel, maxContextLength, null, 0);
        }
    }

    private TierHit backendTierHit(BackendPool chosen, String model, int keyLevel,
                                   Integer maxContextLength, String tierKey, int quota) {
        if (backendModelTierService == null || chosen == null || model == null || model.isBlank()) {
            return new TierHit(tierKey, quota, null, 0);
        }
        try {
            com.weacsoft.aiApiCenter.app.model.BackendModelTier bt =
                    backendModelTierService.selectTier(chosen.getBackendId(), model, keyLevel, maxContextLength);
            if (bt == null || bt.getTierConcurrency() == null || bt.getTierConcurrency() <= 0) {
                return new TierHit(tierKey, quota, null, 0);
            }
            String key = AdmissionState.normalizeTierKey(chosen.getBackendId() + "@"
                    + model.trim() + "@" + bt.getContextLength());
            return new TierHit(tierKey, quota, key, bt.getTierConcurrency());
        } catch (Exception e) {
            log.debug("[scheduler] 后端档位并发查询失败（忽略，回退不限）: {}", e.getMessage());
            return new TierHit(tierKey, quota, null, 0);
        }
    }

    /** 把 backend_model_tiers.tier_concurrency 登记进准入状态 */
    private void syncBackendTierConcurrency() {
        if (backendModelTierService == null) {
            return;
        }
        try {
            for (com.weacsoft.aiApiCenter.app.model.BackendModelTier tier : backendModelTierService.all()) {
                if (!tier.isEnabled() || tier.getBackendId() == null || tier.getModelName() == null) {
                    continue;
                }
                String key = AdmissionState.normalizeTierKey(tier.getBackendId() + "@"
                        + tier.getModelName() + "@" + tier.getContextLength());
                state.setBackendTierConcurrency(key,
                        tier.getTierConcurrency() == null ? 0 : tier.getTierConcurrency());
            }
        } catch (Exception e) {
            log.debug("[scheduler] 同步后端档位并发失败（忽略）: {}", e.getMessage());
        }
    }

    /** 档位命中结果：档位键（{@code modelName@contextLength}，null=不受档位限）与该档位并发配额（0=不限） */
    private record TierHit(String tierKey, int quota, String backendTierKey, int backendTierQuota) {
    }

    /**
     * 排队时长估算（文档 §4.5 的改进实现）：按上下文规模估算本次请求预计需要等待的秒数。
     * <p>
     * 估算逻辑：对每个候选后端，取该后端全部在途请求的预测服务时长之和
     * （容量为 1 时即排队总时长；容量大于 1 时近似为单槽最长占用），
     * 再叠加本次请求自身的预测服务时长，取候选中的最小值，向上取整为秒。
     * 无时长模型（{@code latencyModel == null}）或无估算规模时，退回按在途总数的启发式。
     * 结果夹在 {@code [MIN_RETRY_AFTER_SECONDS, maxRetryAfterSeconds]} 之间。
     *
     * @param sessionId 被阻塞的会话（会话忙时用于定位其后端；可为 null）
     * @param estTokens 本次请求的估算 token 规模（0 表示未知）
     * @return 建议重试秒数
     */
    private int retryAfterSecondsFor(String sessionId, int estTokens) {
        return retryAfterSecondsFor(sessionId, estTokens, null);
    }

    /**
     * 排队时长估算（带模型过滤）：指定模型时只在「能跑该模型」的后端里估等待。
     *
     * @param model 目标模型（可空=不限）
     */
    private int retryAfterSecondsFor(String sessionId, int estTokens, String model) {
        long waitMillis = estimateQueueWaitMillis(sessionId, estTokens, model);
        if (waitMillis <= 0) {
            // 无模型或无估算规模：退回旧启发式（按在途总数）
            int inflight = state.totalInflight();
            return Math.max(MIN_RETRY_AFTER_SECONDS, Math.min(maxRetryAfterSeconds,
                    inflight <= 0 ? 2 : 2 + inflight));
        }
        int seconds = (int) Math.ceil(waitMillis / 1000.0) + ROUND_UP_BUFFER_SECONDS;
        return Math.max(MIN_RETRY_AFTER_SECONDS, Math.min(maxRetryAfterSeconds, seconds));
    }

    /**
     * 候选后端集合内估算排队等待毫秒数：取各候选后端的最小值。
     *
     * @return 等待毫秒数；无时长模型或无候选返回 0（调用方退回启发式）
     */
    private long estimateQueueWaitMillis(String sessionId, int estTokens) {
        return estimateQueueWaitMillis(sessionId, estTokens, null);
    }

    /**
     * 候选后端集合内估算排队等待毫秒数：取各候选后端的最小值。
     * <p>
     * {@code model} 非空时候选集只含能跑该模型的后端（与 {@link #pickBackendSlot} 同口径），
     * 避免把「跑不动该模型的后端」的等待算进本模型的排队估算。
     *
     * @param model 目标模型（可空=不限）
     * @return 等待毫秒数；无时长模型或无候选返回 0（调用方退回启发式）
     */
    private long estimateQueueWaitMillis(String sessionId, int estTokens, String model) {
        if (latencyModel == null || estTokens <= 0) {
            return 0L;
        }
        List<BackendPool> candidates;
        if (sessionId != null && !sessionId.isBlank()) {
            // 会话忙：等待的是本会话正在处理的后端
            String backendId = state.backendOfSession(sessionId);
            if (backendId == null) {
                return 0L;
            }
            candidates = backendPoolService.schedulable().stream()
                    .filter(b -> backendId.equals(b.getBackendId()))
                    .toList();
            if (candidates.isEmpty()) {
                return 0L;
            }
        } else {
            // 后端已满 / 等级不足 / 槽位竞争：能跑该模型的可调度后端都是候选
            candidates = backendPoolService.schedulable().stream()
                    .filter(b -> model == null || model.isBlank() || b.supportsModel(model))
                    .toList();
            if (candidates.isEmpty()) {
                return 0L;
            }
        }

        long best = Long.MAX_VALUE;
        for (BackendPool backend : candidates) {
            String backendId = backend.getBackendId();
            int capacity = Math.max(1, state.capacityOf(backendId));
            // 在途请求的预测服务时长之和（容量 >1 时近似单槽最长：总和/容量 与单条最大值取合理近似，
            // 这里采用总和/容量向上取整，避免高估）
            long inflightSum = 0L;
            for (Integer tokens : state.estimatedTokensInflight(backendId)) {
                inflightSum += tokens > 0
                        ? latencyModel.estimateServiceMillis(backendId, tokens)
                        : BackendLatencyModel.DEFAULT_SERVICE_MILLIS;
            }
            long queued = Math.max(inflightSum / capacity, inflightSum > 0 ? 1 : 0);
            long own = latencyModel.estimateServiceMillis(backendId, estTokens);
            long wait = queued + own;
            best = Math.min(best, wait);
        }
        return best == Long.MAX_VALUE ? 0L : best;
    }

    /**
     * 本轮由其他 Key 服务时给一个更短的重试间隔。
     * <p>
     * 权重越高，被选中的频率越高，等待应越短：
     * {@code retryAfter = base * totalWeight / weight}，夹在
     * [{@link #MIN_RETRY_AFTER_SECONDS}, {@link #maxRetryAfterSeconds}] 之间。
     *
     * @param weight 本 Key 权重
     * @param all    全部 Key 权重
     * @return 建议重试秒数
     */
    private int shortRetryAfter(int weight, Map<String, Integer> all) {
        int total = all.values().stream().mapToInt(Integer::intValue).sum();
        if (weight <= 0 || total <= 0) {
            return MIN_RETRY_AFTER_SECONDS;
        }
        int seconds = (int) Math.ceil(2.0 * total / weight);
        return Math.max(MIN_RETRY_AFTER_SECONDS, Math.min(maxRetryAfterSeconds, seconds));
    }

    /** 当前在途总数（诊断用） */
    public int inflightCount() {
        return state.totalInflight();
    }

    /** 当前忙碌会话数（诊断用） */
    public int busySessionCount() {
        return state.busySessions().size();
    }

    /**
     * 准入决策结果。
     *
     * @param admitted     是否放行
     * @param backend      放行时选中的后端（未放行为 null）
     * @param requestId    请求 id（放行时必须原样用于 release）
     * @param retryAfter   拒绝时建议的重试秒数；0 表示「不要重试」（如 Key 已停用）
     * @param reason       拒绝原因（诊断 / 日志用，不回传给客户端细节）
     */
    public record Decision(boolean admitted, BackendPool backend, String requestId,
                           int retryAfter, String reason) {

        static Decision admit(BackendPool backend, String requestId) {
            return new Decision(true, backend, requestId, 0, "admitted");
        }

        static Decision reject(int retryAfter, String reason) {
            return new Decision(false, null, null, retryAfter, reason);
        }

        /** 是否应该让客户端重试（retryAfter &gt; 0） */
        public Optional<Integer> retryAfterSeconds() {
            return retryAfter > 0 ? Optional.of(retryAfter) : Optional.empty();
        }
    }
}
