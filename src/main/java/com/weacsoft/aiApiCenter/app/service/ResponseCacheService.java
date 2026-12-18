package com.weacsoft.aiApiCenter.app.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 精确响应缓存服务（功能三）。
 * <p>
 * 目标：非流式 + {@code temperature=0} 的 {@code POST /v1/chat/completions} 请求，
 * 进程内 LRU 缓存响应。命中的请求直接回放缓存，<b>不经过准入队列</b>——
 * temperature=0 的输出可复现，缓存语义安全；命中路径同时为系统减负
 * （不占准入槽位、不转发上游）。
 * <p>
 * <b>缓存键</b>：SHA-256(model + messages + temperature + top_p + max_tokens +
 * top_p 等影响输出的参数)。键只含「影响输出」的字段；客户端附加的无关字段
 * （user、seed 之外的自定义字段等）不进键，避免缓存碎片化。
 * seed 字段影响采样随机性，temperature=0 时 seed 无意义，不进键。
 * <p>
 * <b>只缓存</b>：① 路径为 {@code POST /v1/chat/completions}；② 非流式
 * （body 无 {@code stream:true} 且 Accept 不含 {@code text/event-stream}）；
 * ③ {@code temperature == 0} 或缺失（后端默认 0）。任一不满足即 miss，
 * 走正常链路且不写缓存。
 * <p>
 * <b>实现</b>：{@link LinkedHashMap} accessOrder LRU + {@code removeEldestEntry}，
 * 容量与 TTL 由 application.yml 的 {@code app.cache.response.*} 配置
 * （默认 500 条 / 3600 秒）。TTL 惰性过期：读取时比对写入时间戳，
 * 过期条目视为 miss 并在下次 put 时被 LRU 淘汰，不做后台清理线程
 * （单实例低频访问，惰性足够）。
 * <p>
 * <b>并发</b>：LinkedHashMap 非线程安全，读写与淘汰统一持 {@link ReentrantLock}。
 * 缓存是纯加速层，锁竞争只发生在命中判定与写入，持锁时间微秒级。
 */
@Service
public class ResponseCacheService {

    private static final Logger log = LoggerFactory.getLogger(ResponseCacheService.class);

    /** 缓存条目：响应体字节 + 写入时间戳（TTL 判定用） */
    private record Entry(byte[] body, long writtenAtMillis) {
    }

    /** 键计算专用 JSON 解析器（ObjectMapper 线程安全，全局共享，避免每请求新建） */
    private static final com.fasterxml.jackson.databind.ObjectMapper KEY_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /** LRU Map：accessOrder=true，get 即「触摸」，put 触发 removeEldestEntry 淘汰 */
    private final LinkedHashMap<String, Entry> cache;

    /** 全部读写的互斥锁（LinkedHashMap 非线程安全） */
    private final ReentrantLock lock = new ReentrantLock();

    /** 缓存容量上限（条），超出淘汰最久未使用 */
    private final int maxEntries;

    /** 条目 TTL（秒），过期视为 miss */
    private final long ttlSeconds;

    /** 开关：false 时 get/put 均为空操作（管理后台或配置可关） */
    private volatile boolean enabled;

    /** 命中计数（运维观测用，单调递增） */
    private final java.util.concurrent.atomic.AtomicLong hits = new java.util.concurrent.atomic.AtomicLong();

    /** 未命中计数 */
    private final java.util.concurrent.atomic.AtomicLong misses = new java.util.concurrent.atomic.AtomicLong();

    /**
     * @param enabled    开关（application.yml {@code app.cache.response.enabled}，默认 true）
     * @param maxEntries 容量上限（{@code app.cache.response.max-entries}，默认 500）
     * @param ttlSeconds TTL 秒（{@code app.cache.response.ttl-seconds}，默认 3600）
     */
    public ResponseCacheService(
            @Value("${app.cache.response.enabled:true}") boolean enabled,
            @Value("${app.cache.response.max-entries:500}") int maxEntries,
            @Value("${app.cache.response.ttl-seconds:3600}") long ttlSeconds) {
        this.enabled = enabled;
        this.maxEntries = Math.max(1, maxEntries);
        this.ttlSeconds = Math.max(1, ttlSeconds);
        // accessOrder=true：迭代/淘汰按「最久未使用」排序，get 会把条目移到末尾
        this.cache = new LinkedHashMap<>(16, 0.75f, true);
        log.info("[response-cache] 初始化：enabled={}, maxEntries={}, ttlSeconds={}",
                enabled, this.maxEntries, this.ttlSeconds);
    }

    /**
     * 查询缓存。
     *
     * @param key 缓存键（{@link #computeKey} 产出）
     * @return 缓存的响应体字节；miss（不存在 / 过期 / 开关关闭）返回 null
     */
    public byte[] get(String key) {
        if (!enabled || key == null) {
            return null;
        }
        lock.lock();
        try {
            Entry entry = cache.get(key);   // accessOrder：get 即触摸
            if (entry == null) {
                misses.incrementAndGet();
                return null;
            }
            long ageMillis = System.currentTimeMillis() - entry.writtenAtMillis();
            if (ageMillis > ttlSeconds * 1000L) {
                // 惰性过期：删除条目（下次 put 时 LRU 也会淘汰它，这里主动清掉防内存占用）
                cache.remove(key);
                misses.incrementAndGet();
                return null;
            }
            hits.incrementAndGet();
            log.debug("[response-cache] HIT key={} age={}ms", key, ageMillis);
            return entry.body();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 写入缓存。仅在响应成功（HTTP 2xx）且满足缓存条件时由调用方触发。
     *
     * @param key  缓存键
     * @param body 响应体字节（原样缓存，回放时 Content-Type 沿用上游的 application/json）
     */
    public void put(String key, byte[] body) {
        if (!enabled || key == null || body == null || body.length == 0) {
            return;
        }
        lock.lock();
        try {
            cache.put(key, new Entry(body, System.currentTimeMillis()));
            // removeEldestEntry 由 LinkedHashMap 在 put 后自动回调，
            // 容量超限时淘汰最久未使用条目（accessOrder 语义）
            if (cache.size() > maxEntries) {
                // LinkedHashMap.removeEldestEntry 需覆写才生效；此处用显式淘汰替代：
                // 迭代器首元素即最久未使用（accessOrder 下迭代顺序 = LRU 顺序）
                var it = cache.entrySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
            log.debug("[response-cache] PUT key={} size={} bytes={}", key, cache.size(), body.length);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 计算缓存键：SHA-256(model + messages + temperature + top_p + max_tokens + …)。
     * <p>
     * 只取「影响输出」的字段拼入摘要；其余字段（stream、stream_options、user、
     * seed 等）不进键。temperature 缺失按 0 处理（与缓存条件一致：缺失即后端默认 0）。
     * 解析失败返回 null（调用方视为 miss，不缓存）。
     *
     * @param bodyJson 请求体 JSON 字符串
     * @return 64 位十六进制摘要；解析失败返回 null
     */
    public String computeKey(String bodyJson) {
        if (bodyJson == null || bodyJson.isBlank()) {
            return null;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode root = KEY_MAPPER.readTree(bodyJson);
            StringBuilder canonical = new StringBuilder();
            appendField(canonical, root, "model");
            appendField(canonical, root, "messages");
            // temperature：缺失按 0（与「缺失且后端默认 0」的缓存条件一致）
            appendNumberField(canonical, root, "temperature", 0.0);
            appendNumberField(canonical, root, "top_p", 1.0);
            appendNumberField(canonical, root, "max_tokens", -1);
            appendNumberField(canonical, root, "max_completion_tokens", -1);
            appendField(canonical, root, "stop");
            appendField(canonical, root, "presence_penalty");
            appendField(canonical, root, "frequency_penalty");
            appendField(canonical, root, "response_format");
            appendField(canonical, root, "tools");
            appendField(canonical, root, "tool_choice");

            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            log.debug("[response-cache] 键计算失败（视为 miss）: {}", e.getMessage());
            return null;
        }
    }

    /** 把 JSON 字段原样（JSON 文本）拼入摘要，缺失跳过 */
    private void appendField(StringBuilder sb, com.fasterxml.jackson.databind.JsonNode root, String field) {
        com.fasterxml.jackson.databind.JsonNode node = root.get(field);
        if (node != null && !node.isNull()) {
            sb.append(field).append('=').append(node.toString()).append('\n');
        }
    }

    /**
     * 把数值字段拼入摘要；缺失或非法时用给定默认值。
     * 数值统一按 double 归一（0 与 0.0 等价），避免「0」与「0.0」产生两个键。
     */
    private void appendNumberField(StringBuilder sb, com.fasterxml.jackson.databind.JsonNode root,
                                   String field, double defaultValue) {
        double value = defaultValue;
        com.fasterxml.jackson.databind.JsonNode node = root.get(field);
        if (node != null && node.isNumber()) {
            value = node.asDouble();
        }
        sb.append(field).append('=').append(value).append('\n');
    }

    /** 开关（配置或管理后台可切换） */
    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
        log.info("[response-cache] 开关切换为 {}", enabled);
    }

    /** 命中计数（观测用） */
    public long hitCount() {
        return hits.get();
    }

    /** 未命中计数（观测用） */
    public long missCount() {
        return misses.get();
    }

    /** 当前条目数（观测用） */
    public int size() {
        lock.lock();
        try {
            return cache.size();
        } finally {
            lock.unlock();
        }
    }

    /** 清空缓存（管理后台或测试用） */
    public void clear() {
        lock.lock();
        try {
            cache.clear();
        } finally {
            lock.unlock();
        }
        log.info("[response-cache] 已清空");
    }
}