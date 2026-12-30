package com.weacsoft.aiApiCenter.app.scheduler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 准入状态：会话 in-flight 标记 + 后端槽位占用。
 * <p>
 * 对应设计文档 §4.1 的「会话 in-flight 判定」与「后端槽位判定」。
 * <p>
 * <b>单实例内是权威状态</b>；多实例部署时，本类只保证「本实例看到的」不超限，
 * 跨实例的强一致依赖 fork 点（{@link AdmissionScheduler}）拿到分布式锁之后再判定
 * ——锁由 {@code LockProvider} 提供（Redis 模式为 {@code RedisLockProviderImpl}）。
 * 无 Redis 的多机模式用 database 队列的 {@code pop} 原子性做互斥。
 * <p>
 * <b>两个不变量</b>（文档 §9.1）：
 * <ol>
 *   <li>同一 {@code sessionId} 任意时刻的在途请求数不超过该 Key 配置的会话并发上限
 *       （默认 1，即严格串行）；</li>
 *   <li>每个后端在途请求数不超过其 {@code capacity}。</li>
 * </ol>
 * 本类用 CAS 式的原子方法同时维护这两条，调用方只需 {@link #tryAcquire} /
 * {@link #release}，不必自己配锁。
 */
@Component
public class AdmissionState {

    private static final Logger log = LoggerFactory.getLogger(AdmissionState.class);

    /** sessionId → 当前在途请求数（同一会话最多 {@code sessionLimit} 个并行） */
    private final Map<String, Integer> inflightSessions = new ConcurrentHashMap<>();

    /** backendId → 当前在途数 */
    private final Map<String, Integer> backendInflight = new ConcurrentHashMap<>();

    /** backendId → 容量（由后台配置同步进来，容量变更时调用 {@link #setCapacity}） */
    private final Map<String, Integer> backendCapacity = new ConcurrentHashMap<>();

    /**
     * 「后端 + 模型档位」→ 档位并发配额（W176 上下文换并发，2026-12-29）。
     * <p>
     * 同一张卡上，上下文窗口调小的档位 KV cache 占用小、可塞更多并发；上下文调大的档位
     * 配额低。网关按 Key 等级选中档位后，把「该档位允许的并发上限」登记进来，准入时
     * 后端总容量与档位配额取小。键为 {@code backendId + "\u0000" + modelKey}。
     * 未登记的档位不受限（回退后端自身容量）。
     */
    private final Map<String, Integer> tierConcurrency = new ConcurrentHashMap<>();

    /** requestId → 占用的档位并发键（释放时扣减对应档位计数；无档位占用为 null） */
    private final Map<String, String> occupancyTier = new ConcurrentHashMap<>();

    /** 档位并发键 → 当前在途数 */
    private final Map<String, Integer> tierInflight = new ConcurrentHashMap<>();

    /**
     * 后端模型档位并发配额（W199，2026-12-30）：{@code backendId@modelName@contextLength}
     * （全小写归一）→ 并发上限。来源于 backend_model_tiers.tier_concurrency。
     */
    private final Map<String, Integer> backendTierConcurrency = new ConcurrentHashMap<>();

    /** 后端模型档位键 → 当前在途数 */
    private final Map<String, Integer> backendTierInflight = new ConcurrentHashMap<>();

    /** requestId → 占用的后端模型档位键（释放时扣减） */
    private final Map<String, String> occupancyBackendTier = new ConcurrentHashMap<>();

    /** requestId → 占用信息（幂等释放用：同一请求只能释放一次） */
    private final Map<String, Occupancy> occupancies = new ConcurrentHashMap<>();

    /** requestId → 该请求的估算 token 规模（排队时长估算与延迟模型更新用） */
    private final Map<String, Integer> estimatedTokens = new ConcurrentHashMap<>();

    /** requestId → 准入时给出的预测服务时长（毫秒，实测自校正的对照基准） */
    private final Map<String, Long> predictedMillis = new ConcurrentHashMap<>();

    /**
     * 尝试为一次请求同时取得「会话名额」与「后端槽位」。
     * <p>
     * 两者要么都成功，要么都失败（失败会回滚已取得的那一半），保证不会出现
     * 「占了会话但没占槽位」这种泄漏。
     *
     * @param requestId    请求唯一 id（释放时必须用同一个值）
     * @param sessionId    会话 id
     * @param sessionLimit 该 Key 的会话并发上限（同一会话最多几个在途请求；
     *                     {@code <= 0} 表示不登记会话，仅占后端槽位）
     * @param backendId    目标后端
     * @return 成功返回 true；会话名额用尽或后端槽位已满返回 false
     */
    public boolean tryAcquire(String requestId, String sessionId, int sessionLimit, String backendId) {
        return tryAcquire(requestId, sessionId, sessionLimit, backendId, 0);
    }

    /**
     * 尝试为一次请求同时取得「会话名额」与「后端槽位」（带估算规模）。
     * <p>
     * 预测服务时长由 {@link BackendLatencyModel} 在准入前计算并经
     * {@link #recordPrediction} 登记，不在本方法内计算（本类不依赖延迟模型）。
     *
     * @param estTokens 该请求的估算 token 规模（排队时长估算用；0 表示未知）
     */
    public boolean tryAcquire(String requestId, String sessionId, int sessionLimit,
                              String backendId, int estTokens) {
        return tryAcquire(requestId, sessionId, sessionLimit, backendId, estTokens, null, 0);
    }

    /**
     * 尝试为一次请求同时取得「会话名额」「后端槽位」与「档位并发名额」（W176 2026-12-29）。
     * <p>
     * 档位并发是「上下文换并发」的落地点：同一张卡上，上下文窗口调小的档位 KV cache 占用小、
     * 可塞更多并发。{@code tierConcurrency > 0} 时，该「后端 + 档位」组合的在途数不得超过
     * 此配额（与后端总容量取小）；{@code <= 0} 或 {@code modelKey} 为空时不限档位（原有行为）。
     *
     * @param modelKey        档位键（后端内区分不同上下文档位；空=不限档位）
     * @param tierConcurrency 该档位允许的并发上限（{@code <= 0}=不限）
     */
    public boolean tryAcquire(String requestId, String sessionId, int sessionLimit,
                              String backendId, int estTokens, String modelKey, int tierConcurrency) {
        return tryAcquire(requestId, sessionId, sessionLimit, backendId, estTokens,
                modelKey, tierConcurrency, null, 0);
    }

    /**
     * 三档并发准入（W199）：会话名额 + 后端模型档位并发 + W176 全局档位并发 + 后端总容量。
     * <p>
     * 所有档位检查均在后端槽位 acquire <b>之前</b>进行；任一档位满时只回滚已取得的
     * 会话名额与先取得的档位名额，<b>绝不减 backendInflight</b>（W176 根因二修复）。
     *
     * @param backendTierKey      后端档位键 {@code backendId@modelName@contextLength}（小写归一）
     * @param backendTierQuota    该后端档位允许并发（&lt;=0=不限）
     */
    public boolean tryAcquire(String requestId, String sessionId, int sessionLimit,
                              String backendId, int estTokens, String modelKey, int tierConcurrency,
                              String backendTierKey, int backendTierQuota) {
        if (requestId == null || backendId == null) {
            return false;
        }
        // 幂等：同一请求重复 acquire 直接视为成功（重试路径可能重复调用）
        if (occupancies.containsKey(requestId)) {
            return true;
        }

        // 会话名额是否真的由本次请求取得，供第 2 步失败时条件回滚。
        // 未占会话名额（sessionId 空或 sessionLimit<=0）时若无条件 rollbackSession，
        // 会误扣其他在途请求的会话计数，导致实际并发超 sessionLimit。
        final boolean[] sessionAcquired = {false};

        // 1) 会话名额：compute 是原子的「读-判-写」，同一会话最多 sessionLimit 个在途
        if (sessionId != null && !sessionId.isBlank() && sessionLimit > 0) {
            inflightSessions.compute(sessionId, (key, current) -> {
                int used = current == null ? 0 : current;
                if (used < sessionLimit) {
                    sessionAcquired[0] = true;
                    return used + 1;
                }
                return used;
            });
            if (!sessionAcquired[0]) {
                return false;
            }
        }

        // 2) 后端槽位：用 compute 做原子的「读-判-写」，避免 check-then-act 竞态
        int capacity = capacityOf(backendId);
        if (capacity <= 0) {
            // 后端容量为 0 或未配置：不参与调度，回滚会话名额
            if (sessionAcquired[0]) {
                rollbackSession(sessionId);
            }
            return false;
        }
        // 2.5) 档位并发名额（W176）：登记了配额的「后端+档位」组合，在途数不得超过该配额。
        //      未登记配额的档位不受限（tierKey=null），保持原有行为。
        final String tierKey = (modelKey == null || modelKey.isBlank() || tierConcurrency <= 0)
                ? null : backendId + "\u0000" + normalizeTierKey(modelKey);
        if (tierKey != null) {
            final boolean[] tierAcquired = {false};
            tierInflight.compute(tierKey, (key, current) -> {
                int used = current == null ? 0 : current;
                if (used < tierConcurrency) {
                    tierAcquired[0] = true;
                    return used + 1;
                }
                return used;
            });
            if (!tierAcquired[0]) {
                // 档位配额已满：只回滚已取得的会话名额。
                // 后端槽位此时<b>尚未取得</b>（档位检查排在后端槽位 acquire 之前），
                // 若在这里 computeIfPresent 减 backendInflight，会误扣其他在途请求的计数
                // （把 3 个真实占用者扣到 0），导致 inflightOf 虚低、后端容量形同虚设。
                if (sessionAcquired[0]) {
                    rollbackSession(sessionId);
                }
                return false;
            }
        }
        // 2.6) 后端模型档位并发名额（W199）：backendId@modelName@contextLength 独立计数。
        final String bTierKey = (backendTierKey == null || backendTierKey.isBlank() || backendTierQuota <= 0)
                ? null : normalizeTierKey(backendTierKey);
        if (bTierKey != null) {
            final boolean[] bTierAcquired = {false};
            backendTierInflight.compute(bTierKey, (key, current) -> {
                int used = current == null ? 0 : current;
                if (used < backendTierQuota) {
                    bTierAcquired[0] = true;
                    return used + 1;
                }
                return used;
            });
            if (!bTierAcquired[0]) {
                // 同 W176 根因二修复：只回滚已取得的全局档位与会话名额，不碰 backendInflight
                if (tierKey != null) {
                    tierInflight.computeIfPresent(tierKey, (key, current) -> {
                        int next = current - 1;
                        return next <= 0 ? 0 : next;
                    });
                }
                if (sessionAcquired[0]) {
                    rollbackSession(sessionId);
                }
                return false;
            }
        }
        final boolean[] acquired = {false};
        backendInflight.compute(backendId, (key, current) -> {
            int used = current == null ? 0 : current;
            if (used < capacity) {
                acquired[0] = true;
                return used + 1;
            }
            return used;
        });
        if (!acquired[0]) {
            if (tierKey != null) {
                // 后端槽位满：回滚已取得的档位名额
                tierInflight.computeIfPresent(tierKey, (key, current) -> {
                    int next = current - 1;
                    return next <= 0 ? 0 : next;
                });
            }
            if (bTierKey != null) {
                backendTierInflight.computeIfPresent(bTierKey, (key, current) -> {
                    int next = current - 1;
                    return next <= 0 ? 0 : next;
                });
            }
            if (sessionAcquired[0]) {
                rollbackSession(sessionId);
            }
            return false;
        }

        occupancies.put(requestId, new Occupancy(sessionId, backendId));
        if (tierKey != null) {
            occupancyTier.put(requestId, tierKey);
        }
        if (bTierKey != null) {
            occupancyBackendTier.put(requestId, bTierKey);
        }
        if (estTokens > 0) {
            estimatedTokens.put(requestId, estTokens);
        }
        return true;
    }

    /**
     * 登记某请求的预测服务时长（准入后、转发前调用；仅对已登记估算规模的请求生效）。
     *
     * @param requestId   请求 id
     * @param predictedMs 预测服务时长（毫秒）
     */
    public void recordPrediction(String requestId, long predictedMs) {
        if (requestId != null && predictedMs > 0 && estimatedTokens.containsKey(requestId)) {
            predictedMillis.put(requestId, predictedMs);
        }
    }

    /**
     * 释放一次请求占用的会话名额与槽位。幂等：重复调用不会把计数减成负数。
     *
     * @param requestId 请求 id
     */
    public void release(String requestId) {
        if (requestId == null) {
            return;
        }
        Occupancy occupancy = occupancies.remove(requestId);
        if (occupancy == null) {
            return;
        }
        estimatedTokens.remove(requestId);
        predictedMillis.remove(requestId);
        String tierKey = occupancyTier.remove(requestId);
        if (tierKey != null) {
            tierInflight.computeIfPresent(tierKey, (key, current) -> {
                int next = current - 1;
                return next <= 0 ? 0 : next;
            });
        }
        String bTierKey = occupancyBackendTier.remove(requestId);
        if (bTierKey != null) {
            backendTierInflight.computeIfPresent(bTierKey, (key, current) -> {
                int next = current - 1;
                return next <= 0 ? 0 : next;
            });
        }
        releaseSession(occupancy.sessionId());
        backendInflight.computeIfPresent(occupancy.backendId(), (key, current) -> {
            int next = current - 1;
            return next <= 0 ? 0 : next;
        });
    }

    /** 释放一个会话名额（正常释放用；计数归零时移除条目） */
    private void releaseSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        inflightSessions.computeIfPresent(sessionId, (key, current) -> {
            int next = current - 1;
            return next <= 0 ? null : next;
        });
    }

    /** 回滚已登记但槽位未取得（或容量为 0）的会话名额 */
    private void rollbackSession(String sessionId) {
        releaseSession(sessionId);
    }

    /**
     * 设置后端容量。容量变化时（文档 §5.3）同步槽位视图。
     *
     * @param backendId 后端标识
     * @param capacity  新容量
     */
    public void setCapacity(String backendId, int capacity) {
        if (backendId == null) {
            return;
        }
        backendCapacity.put(backendId, Math.max(0, capacity));
        log.debug("[admission] 后端容量更新: {}={}", backendId, capacity);
    }

    /** 移除后端（后台删除该后端时调用，避免容量表残留） */
    public void removeBackend(String backendId) {
        backendCapacity.remove(backendId);
        backendInflight.remove(backendId);
        // W216 P2-3：删除后端时同步清掉该后端名下的档位并发配额与在途计数，
        // 否则残留的档位名额会占住配额，导致同名后端重建后档位并发形同虚设。
        // tierConcurrency / tierInflight 键为 backendId + "\u0000" + modelKey（后端侧不归一）；
        // backendTierConcurrency / backendTierInflight 键为全小写归一的 backendId@model@ctx。
        String w176Prefix = backendId + "\u0000";
        tierConcurrency.keySet().removeIf(k -> k.startsWith(w176Prefix));
        tierInflight.keySet().removeIf(k -> k.startsWith(w176Prefix));
        String w199Prefix = normalizeTierKey(backendId) + "@";
        backendTierConcurrency.keySet().removeIf(k -> k.startsWith(w199Prefix));
        backendTierInflight.keySet().removeIf(k -> k.startsWith(w199Prefix));
    }

    /** 后端容量（未配置视为 0，即不参与调度） */
    public int capacityOf(String backendId) {
        Integer capacity = backendCapacity.get(backendId);
        return capacity == null ? 0 : capacity;
    }

    /**
     * 登记「后端 + 档位」的并发配额（W176 上下文换并发，2026-12-29）。
     * <p>
     * 配额 {@code <= 0} 视为取消登记（该档位不受限）。由调度侧在同步容量时
     * 按 ai_models 档位表登记：小上下文档配额高、大上下文档配额低。
     *
     * @param backendId     后端标识
     * @param modelKey      档位键（区分同后端的不同上下文档位）
     * @param concurrency   该档位允许的并发上限（{@code <= 0}=取消登记）
     */
    public void setTierConcurrency(String backendId, String modelKey, int concurrency) {
        if (backendId == null || modelKey == null || modelKey.isBlank()) {
            return;
        }
        // W216 P2-2：modelKey 小写归一，与 syncTierConcurrency / tierHit 的登记口径一致
        String tierKey = backendId + "\u0000" + normalizeTierKey(modelKey);
        if (concurrency <= 0) {
            tierConcurrency.remove(tierKey);
        } else {
            tierConcurrency.put(tierKey, concurrency);
        }
    }

    /** 登记后端模型档位并发（W199）；键全小写归一 */
    public void setBackendTierConcurrency(String backendTierKey, int concurrency) {
        if (backendTierKey == null || backendTierKey.isBlank()) {
            return;
        }
        String key = normalizeTierKey(backendTierKey);
        if (concurrency <= 0) {
            backendTierConcurrency.remove(key);
        } else {
            backendTierConcurrency.put(key, concurrency);
        }
    }

    /** 后端模型档位配额（未登记返回 0） */
    public int backendTierConcurrencyOf(String backendTierKey) {
        if (backendTierKey == null || backendTierKey.isBlank()) {
            return 0;
        }
        Integer c = backendTierConcurrency.get(normalizeTierKey(backendTierKey));
        return c == null ? 0 : c;
    }

    /** 后端模型档位当前在途（未登记返回 0） */
    public int backendTierInflightOf(String backendTierKey) {
        if (backendTierKey == null || backendTierKey.isBlank()) {
            return 0;
        }
        Integer used = backendTierInflight.get(normalizeTierKey(backendTierKey));
        return used == null ? 0 : used;
    }

    /** 后端档位键归一：全小写并去空白 */
    public static String normalizeTierKey(String key) {
        return key == null ? "" : key.trim().toLowerCase(java.util.Locale.ROOT);
    }

    /** 某「后端 + 档位」的并发配额（未登记返回 0=不受限） */
    public int tierConcurrencyOf(String backendId, String modelKey) {
        if (backendId == null || modelKey == null || modelKey.isBlank()) {
            return 0;
        }
        // W216 P2-2：与 setTierConcurrency 登记口径一致，小写归一后查询
        Integer c = tierConcurrency.get(backendId + "\u0000" + normalizeTierKey(modelKey));
        return c == null ? 0 : c;
    }

    /** 某「后端 + 档位」当前在途数（未登记返回 0） */
    public int tierInflightOf(String backendId, String modelKey) {
        if (backendId == null || modelKey == null || modelKey.isBlank()) {
            return 0;
        }
        // W216 P2-2：与 setTierConcurrency 登记口径一致，小写归一后查询
        Integer used = tierInflight.get(backendId + "\u0000" + normalizeTierKey(modelKey));
        return used == null ? 0 : used;
    }

    /**
     * 某「后端 + 档位」是否还有空槽（W176）：后端总容量未满 且 该档位并发配额未满
     * （档位未登记配额时只判后端总容量）。
     */
    public boolean hasTierFreeSlot(String backendId, String modelKey) {
        if (!hasFreeSlot(backendId)) {
            return false;
        }
        if (modelKey == null || modelKey.isBlank()) {
            return true;
        }
        int quota = tierConcurrencyOf(backendId, modelKey);
        if (quota <= 0) {
            return true;
        }
        return tierInflightOf(backendId, modelKey) < quota;
    }

    /** 该请求的估算 token 规模（未知返回 0） */
    public int estimatedTokensOf(String requestId) {
        Integer est = estimatedTokens.get(requestId);
        return est == null ? 0 : est;
    }

    /** 某请求的准入登记信息（释放前读取，供延迟模型自校正；未登记返回 null） */
    public record OccupancyInfo(String backendId, int estTokens, long predictedMillis) {
    }

    /**
     * 某请求的准入登记信息（释放前读取，供延迟模型自校正；未登记返回 null）。
     */
    public OccupancyInfo occupancyOf(String requestId) {
        Occupancy occupancy = occupancies.get(requestId);
        if (occupancy == null) {
            return null;
        }
        Integer est = estimatedTokens.get(requestId);
        Long predicted = predictedMillis.get(requestId);
        return new OccupancyInfo(occupancy.backendId(),
                est == null ? 0 : est,
                predicted == null ? 0L : predicted);
    }

    /** 某会话在途请求所在的后端（无在途返回 null） */
    public String backendOfSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        for (Occupancy occupancy : occupancies.values()) {
            if (sessionId.equals(occupancy.sessionId())) {
                return occupancy.backendId();
            }
        }
        return null;
    }

    /**
     * 某后端当前在途请求的估算 token 规模列表（排队时长估算用；未登记规模的记 0）。
     */
    public java.util.List<Integer> estimatedTokensInflight(String backendId) {
        java.util.List<Integer> result = new java.util.ArrayList<>();
        for (Map.Entry<String, Occupancy> entry : occupancies.entrySet()) {
            if (backendId != null && backendId.equals(entry.getValue().backendId())) {
                Integer est = estimatedTokens.get(entry.getKey());
                result.add(est == null ? 0 : est);
            }
        }
        return result;
    }

    /** 后端当前在途数 */
    public int inflightOf(String backendId) {
        Integer used = backendInflight.get(backendId);
        return used == null ? 0 : used;
    }

    /** 该后端是否还有空槽（capacity - inflight &gt; 0） */
    public boolean hasFreeSlot(String backendId) {
        return inflightOf(backendId) < capacityOf(backendId);
    }

    /** 会话当前在途请求数 */
    public int sessionInflight(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        Integer used = inflightSessions.get(sessionId);
        return used == null ? 0 : used;
    }

    /** 会话在途数是否已达到该 Key 的并发上限 */
    public boolean isSessionAtLimit(String sessionId, int sessionLimit) {
        return sessionLimit > 0 && sessionInflight(sessionId) >= sessionLimit;
    }

    /** 会话是否已被占用（至少一个在途请求） */
    public boolean isSessionBusy(String sessionId) {
        return sessionInflight(sessionId) > 0;
    }

    /** 当前所有在途会话（诊断用） */
    public Set<String> busySessions() {
        return Set.copyOf(inflightSessions.keySet());
    }

    /** 总在途数 */
    public int totalInflight() {
        return backendInflight.values().stream().mapToInt(Integer::intValue).sum();
    }

    /** 清空（测试用） */
    public void reset() {
        inflightSessions.clear();
        backendInflight.clear();
        backendCapacity.clear();
        tierConcurrency.clear();
        tierInflight.clear();
        occupancyTier.clear();
        backendTierConcurrency.clear();
        backendTierInflight.clear();
        occupancyBackendTier.clear();
        occupancies.clear();
        estimatedTokens.clear();
        predictedMillis.clear();
    }

    /** 一次请求的占用信息 */
    private record Occupancy(String sessionId, String backendId) {
    }
}
