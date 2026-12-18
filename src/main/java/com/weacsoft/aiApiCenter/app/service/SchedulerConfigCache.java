package com.weacsoft.aiApiCenter.app.service;

import com.weacsoft.aiApiCenter.app.model.AdminUser;
import com.weacsoft.aiApiCenter.app.model.ApiKey;
import com.weacsoft.jaravel.vendor.cache.Cache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 调度器配置缓存（文档 §5.2「权重即时生效」、§8.1「配置同步」）。
 * <p>
 * 两个层次：
 * <ol>
 *   <li><b>进程内缓存</b>：{@link #weights()} 把 {@code api_keys} 的权重缓存起来，
 *       调度循环每轮直接读内存，不查库；后台改权重时 {@link #invalidateWeights()} 立刻清掉。</li>
 *   <li><b>跨实例同步</b>：把权重同时写入 <b>jaravel {@code Cache}</b>（{@code key_weight:<hash>}）。
 *       无 Redis 时是单机内存/数据库缓存，有 Redis 时 {@code redis-cache} 自动跨机同步——
 *       业务代码对四种部署模式完全一致（文档 §10.3「唯一需要感知部署模式的地方是配置」）。</li>
 * </ol>
 * <p>
 * 权重缓存只存「可用 Key 的权重」，禁用或权重为 0 的 Key 直接不在 Map 里，
 * 调度器遍历时天然跳过它们，不需要额外判断。
 */
@Service
public class SchedulerConfigCache {

    private static final Logger log = LoggerFactory.getLogger(SchedulerConfigCache.class);

    /** 权重缓存的 Cache key 前缀（对齐文档 §5.2 的 {@code key_weight:}） */
    public static final String WEIGHT_CACHE_PREFIX = "key_weight:";

    /** 会话并发上限缓存的 Cache key 前缀 */
    public static final String CONCURRENCY_CACHE_PREFIX = "key_concurrency:";

    /**
     * 进程内权重表：apiKey 主键 → 权重与会话并发上限（只含可用 Key）。
     * <p>
     * 必须用 volatile 引用整体替换（而非原地 clear+put）：{@link #reload()} 在
     * synchronized 块内构建一张<b>完整的新表</b>后一次性赋值给本字段，读方（调度循环
     * 每轮调用）拿到的永远是某一刻完整的快照。原地 clear→逐条填充不是原子操作，
     * 并发读会看到空表/半量表——权重表被误判为空→403，并发上限表缺条目→默认 1，
     * 都会让调度行为瞬间错乱。
     * <p>
     * 初始值为 {@code null}（=「从未回源」，而非「已确认无可用 Key」）：
     * 若以空 Map 起步，{@link #needsReload()} 会把「空表」也当成需要回源，
     * 无可用 Key 时热路径（每个请求的 isEmpty()/weights()）每轮打库。
     */
    private volatile Map<Long, WeightEntry> localWeights = null;

    /** 本地缓存的加载时间戳，用于 TTL 刷新（多机无 Redis 时靠它感知其他实例的修改） */
    private volatile long loadedAt = 0L;

    /** 本地权重表的 TTL：即使没有其他实例显式失效，也会周期性回源（数据库模式的多机同步） */
    private static final long LOCAL_TTL_MS = 10_000L;

    /**
     * 当前可参与调度的权重表（apiKey 哈希 → 权重）。
     * <p>
     * 调度循环每轮调用一次。命中本地缓存直接返回；过期或为空时回源数据库，
     * 并将权重写入 jaravel Cache（供其他实例与后续读取）。
     *
     * @return 只读视图：Key 的哈希 → 权重
     */
    public Map<String, Integer> weights() {
        if (needsReload()) {
            synchronized (this) {
                if (needsReload()) {
                    reload();
                }
            }
        }
        // 读一次 volatile 引用即拿到完整快照，遍历期间表不会被换掉（换的是引用，不是内容）。
        // 防御：needsReload 通过后快照必非 null；invalidateWeights 并发置 null 时兜底空表。
        Map<Long, WeightEntry> snapshot = localWeights;
        if (snapshot == null) {
            return Map.of();
        }
        Map<String, Integer> result = new LinkedHashMap<>();
        snapshot.forEach((id, entry) -> result.put(entry.keyHash(), entry.weight()));
        return result;
    }

    /**
     * 当前可参与调度的会话并发上限表（apiKey 哈希 → 并发上限）。
     * <p>
     * 与 {@link #weights()} 共用同一份回源；未配置上限的 Key 返回 1（严格串行）。
     *
     * @return 只读视图：Key 的哈希 → 同一会话允许的最大在途请求数
     */
    public Map<String, Integer> concurrency() {
        if (needsReload()) {
            synchronized (this) {
                if (needsReload()) {
                    reload();
                }
            }
        }
        Map<Long, WeightEntry> snapshot = localWeights;
        if (snapshot == null) {
            return Map.of();
        }
        Map<String, Integer> result = new LinkedHashMap<>();
        snapshot.forEach((id, entry) -> result.put(entry.keyHash(), entry.concurrency()));
        return result;
    }

    /** 是否为「可用 Key」的权重表为空（用于快速判断有无可调度对象） */
    public boolean isEmpty() {
        Map<Long, WeightEntry> snapshot = localWeights;
        if (snapshot != null) {
            return snapshot.isEmpty();
        }
        // 从未回源过：走一次回源再判断（weights() 内部已含回源与快照读取）
        return weights().isEmpty();
    }

    /**
     * 权重失效：后台改过 {@code api_keys} 后调用。
     * <p>
     * 只清进程内缓存，<b>不</b>调 {@code Cache.flush()}：默认 store 同时存放
     * JWT 黑名单（{@code jaravel.jwt.blacklist-store} 未配置时回退默认 store，
     * 见 vendor {@code JwtAutoConfiguration}），全量清空会把所有已登出的
     * 令牌黑名单一并抹掉——登出过的令牌重新变为可用，等于绕过登出。
     * 权重键（{@code key_weight:*} / {@code key_concurrency:*}）在本系统只有写入、
     * 没有读取方，清不清都对正确性无影响；跨实例一致性靠 {@code reload()} 的
     * 10 秒 TTL 回源数据库达成，无需显式清理。
     */
    public synchronized void invalidateWeights() {
        loadedAt = 0L;
        localWeights = null;
    }

    /** 是否需要回源：从未回源（null）、被显式失效（loadedAt=0）或超过 TTL */
    private boolean needsReload() {
        Map<Long, WeightEntry> snapshot = localWeights;
        if (snapshot == null) {
            return true;
        }
        return (System.currentTimeMillis() - loadedAt) > LOCAL_TTL_MS;
    }

    /**
     * 回源数据库，刷新本地权重表与会话并发上限表并写入 Cache。
     * <p>
     * 需求 8 双层权重：effective = user.weight + key.weight（各 0-9 钳制）。
     * weight=0 不再等于停用——停用由 {@code enabled} 独占；0 只表示「无额外份额」，
     * 仍参与调度（份额为 0 时公平闸门自然不分配）。
     */
    private void reload() {
        List<ApiKey> keys = ApiKey.schedulable();
        // 先在局部构建完整新表，再一次性发布（见 localWeights 字段注释）。
        Map<Long, WeightEntry> fresh = new LinkedHashMap<>();
        for (ApiKey key : keys) {
            int kw = key.getWeight() == null ? 0 : key.getWeight();
            int uw = 0;
            if (key.getOwnerId() != null) {
                AdminUser owner = AdminUser.findById(key.getOwnerId());
                uw = owner != null ? owner.effectiveWeight() : 0;
            }
            int effective = Math.max(0, Math.min(18, kw + uw));
            fresh.put(key.getId(),
                    new WeightEntry(key.getKeyHash(), effective, key.getConcurrency()));
            putCacheWeight(key.getKeyHash(), effective);
            putCacheConcurrency(key.getKeyHash(), key.getConcurrency());
        }
        localWeights = Map.copyOf(fresh);
        loadedAt = System.currentTimeMillis();
        log.debug("[scheduler] 权重表已刷新: {} 个可用 Key（双层权重 user+key）", fresh.size());
    }

    /** 把单个权重写入 jaravel Cache（失败不影响调度） */
    private void putCacheWeight(String keyHash, int weight) {
        try {
            Cache.put(WEIGHT_CACHE_PREFIX + keyHash, weight);
        } catch (Exception e) {
            log.debug("[scheduler] 写入权重缓存失败（忽略）: {}", e.getMessage());
        }
    }

    /** 把单个会话并发上限写入 jaravel Cache（失败不影响调度） */
    private void putCacheConcurrency(String keyHash, int concurrency) {
        try {
            Cache.put(CONCURRENCY_CACHE_PREFIX + keyHash, concurrency);
        } catch (Exception e) {
            log.debug("[scheduler] 写入会话并发上限缓存失败（忽略）: {}", e.getMessage());
        }
    }

    /** 权重条目：Key 哈希 + 权重 + 会话并发上限 */
    private record WeightEntry(String keyHash, int weight, int concurrency) {
    }
}
