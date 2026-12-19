package com.weacsoft.aiApiCenter.app.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 每 Key 配额与限速服务（功能二）。
 * <p>
 * 三类限制，全部在准入之后、转发之前检查，不占准入槽位：
 * <ul>
 *   <li><b>RPM</b>（每分钟请求数）：60 秒滑动窗口计数，超限 429。</li>
 *   <li><b>TPM</b>（每分钟 token 数）：60 秒滑动窗口累计 token，超限 429。</li>
 *   <li><b>日配额</b>（quota_tokens）：当日 prompt + completion 累计，超限 429。</li>
 * </ul>
 * 三阈值均为 0 表示不限，直接放行（热路径快速返回）。
 * <p>
 * <b>设计意图——进程内计数</b>：限速是每请求必经的高频热路径，若每请求写一次
 * 数据库，SQLite 单连接写竞争会被放大到不可接受。计数只存内存
 * （{@link ConcurrentHashMap}），代价是进程重启后窗口计数归零——滑动窗口本身
 * 只有 60 秒，重启损失可忽略；日配额是「软上限」语义（防滥用而非精确计费），
 * 重启后当天重新累计可接受。
 * <p>
 * <b>设计意图——句柄式计数（避免重复计数）</b>：{@link #check} 通过时向滑动窗口
 * 预追加一条 {@link WindowEntry}（token=0 占位）并把句柄放进结果；
 * {@link #recordUsage} 拿到句柄后把真实 token 回填到该条目。
 * 这样每个请求在窗口里恰好一条记录——预占保证「在途请求」也被计数
 * （上游响应可能耗时数十秒，若不预占，并发请求会绕过 RPM 上限），
 * 回填保证 TPM 用真实 token 而非估算值。
 * <p>
 * <b>已知竞态（v1 语义，可接受）</b>：check 与 recordUsage 之间无事务保证，
 * 极端并发下 TPM 可能短暂超限（真实 token 回填前窗口累计偏低）；
 * 日配额同理。限速目标是防滥用而非精确计费，短暂偏差可接受。
 * <p>
 * <b>滑动窗口</b>：{@link ArrayDeque} 按时间戳有序存条目，检查时从队头
 * 移除 60 秒前的过期条目。相比固定窗口，滑动窗口避免「窗口边界双峰」
 * （第 59 秒与第 61 秒各打满配额）。
 */
@Service
public class RateLimitService {

    private static final Logger log = LoggerFactory.getLogger(RateLimitService.class);

    /** 滑动窗口时长：60 秒（纳秒换算见常量使用处） */
    private static final long WINDOW_MILLIS = 60_000L;

    /**
     * 滑动窗口内一条请求记录。
     * <p>
     * {@code timestampNanos} 在 check 预占时写入；{@code tokens} 初始 0，
     * 响应成功后由 {@link RateLimitService#recordUsage} 回填真实 token 数。
     */
    static class WindowEntry {
        final long timestampNanos;
        volatile long tokens;
        /**
         * 是否已被窗口清理（evict）移除。
         * <p>
         * 长请求（LLM 生成常超 60 秒）完成时，其预占条目可能已被后续请求的
         * {@link #evictExpiredLocked} 移除——此时条目 tokens 仍为 0，只扣了 0。
         * 若 {@link #recordUsage} 回填时不区分条目是否已出窗，真实 token 会加进
         * windowTokens 却永远等不到对应的扣除，窗口累计单调膨胀，TPM 最终恒 429。
         * 回填前检查本标志：已出窗的条目不再累加窗口 token（该请求归属旧窗口）。
         */
        volatile boolean evicted;

        WindowEntry(long timestampNanos) {
            this.timestampNanos = timestampNanos;
        }
    }

    /** 每 Key 的 RPM/TPM 滑动窗口状态 */
    private static class WindowState {
        /** 请求条目队列（按时间有序，队头最老） */
        final Deque<WindowEntry> entries = new ArrayDeque<>();
        /** 窗口内 token 累计（条目 token 之和，持窗口锁维护） */
        long windowTokens = 0;
    }

    /** 每 Key 的日配额状态 */
    private static class DailyQuotaState {
        /** 累计日期（跨日重置判定用） */
        volatile LocalDate date = LocalDate.now();
        /** 当日 token 累计 */
        final AtomicLong tokens = new AtomicLong(0);
    }

    /** keyId → 滑动窗口状态 */
    private final ConcurrentHashMap<Long, WindowState> windows = new ConcurrentHashMap<>();
    /** keyId → 日配额状态 */
    private final ConcurrentHashMap<Long, DailyQuotaState> dailyQuotas = new ConcurrentHashMap<>();

    /**
     * 限速检查结果。
     *
     * @param allowed           是否放行
     * @param reason            拒绝原因（allowed=true 时为 null）
     * @param retryAfterSeconds 建议重试等待秒数（allowed=true 时为 0）
     * @param limitType         触发的限制类型（"rpm" / "tpm" / "quota"，allowed=true 时为 null）
     * @param entry             check 通过时预占的窗口条目句柄（recordUsage 回填用）；
     *                          不限场景（三阈值全 0）或拒绝时为 null
     */
    public record RateLimitResult(
            boolean allowed,
            String reason,
            int retryAfterSeconds,
            String limitType,
            WindowEntry entry) {

        /** 放行结果（携带窗口条目句柄） */
        public static RateLimitResult allowed(WindowEntry entry) {
            return new RateLimitResult(true, null, 0, null, entry);
        }

        /** 拒绝结果 */
        public static RateLimitResult rejected(String reason, int retryAfterSeconds, String limitType) {
            return new RateLimitResult(false, reason, retryAfterSeconds, limitType, null);
        }

        /** 是否触发了限速（用于控制器埋点与响应头） */
        public boolean isRateLimited() {
            return !allowed && limitType != null;
        }
    }

    /**
     * 准入后、转发前的限速检查（功能二）。
     * <p>
     * 检查顺序：RPM → TPM → 日配额。任一超限即拒绝（拒绝语义相同：429 + Retry-After，
     * 客户端无需区分具体触发哪条，但响应体与日志保留 limitType 便于运维定位）。
     * <p>
     * <b>计数语义</b>：本方法通过时预占一个 RPM 名额（追加 token=0 的窗口条目，
     * 保证在途请求被计数）；TPM 与日配额的真实累计在 {@link #recordUsage} 完成。
     * TPM 的事前检查用「窗口已累计 token」判定——真实 token 未知时用已累计值
     * 做保守检查，超限即拒（宁严勿松：限速超发比误拒代价高）。
     *
     * @param keyId       Key 主键
     * @param rpmLimit    每分钟请求数上限，0=不限
     * @param tpmLimit    每分钟 token 数上限，0=不限
     * @param quotaTokens 日 token 配额，0=不限
     * @return 检查结果；allowed=true 时携带窗口条目句柄（recordUsage 必须回填）
     */
    public RateLimitResult check(Long keyId, int rpmLimit, int tpmLimit, int quotaTokens) {
        // 三阈值全 0：不限，直接放行（热路径快速返回，不产生任何状态）
        if (rpmLimit <= 0 && tpmLimit <= 0 && quotaTokens <= 0) {
            return RateLimitResult.allowed(null);
        }

        long now = System.nanoTime();
        WindowState window = windows.computeIfAbsent(keyId, k -> new WindowState());

        // 日配额检查：当日累计 token（跨日自动重置）
        // 用独立 daily 锁 + AtomicLong，与窗口锁无关；放在窗口预占之前判定，
        // 避免配额已耗尽却白占一个 RPM 名额。
        if (quotaTokens > 0) {
            DailyQuotaState daily = dailyQuotas.computeIfAbsent(keyId, k -> new DailyQuotaState());
            LocalDate today = LocalDate.now();
            if (!daily.date.equals(today)) {
                synchronized (daily) {
                    if (!daily.date.equals(today)) {   // 双重检查，避免并发重复重置
                        daily.date = today;
                        daily.tokens.set(0);
                    }
                }
            }
            long currentTokens = daily.tokens.get();
            if (currentTokens >= quotaTokens) {
                log.debug("[rate-limit] keyId={} 日配额超限：{}/{}", keyId, currentTokens, quotaTokens);
                // 重试等待不暴露精确的次日 0 点秒数，统一给 1 小时（客户端自行退避）
                return RateLimitResult.rejected("日 token 配额已用尽", 3600, "quota");
            }
        }

        // RPM 检查 + TPM 检查 + 预占合并进同一个 synchronized(window) 块：
        // 拆成独立块时，并发请求可能都通过 size/token 检查后才各自 addLast，
        // 窗口条目数超上限、RPM 硬限制被超发。合并后「检查+预占」原子完成，
        // evictExpiredLocked 也只调一次。
        WindowEntry entry = null;
        synchronized (window) {
            evictExpiredLocked(window, now);
            // RPM 检查：窗口内条目数（含在途请求）
            if (rpmLimit > 0 && window.entries.size() >= rpmLimit) {
                log.debug("[rate-limit] keyId={} RPM 超限：{}/{}（60s 窗口）",
                        keyId, window.entries.size(), rpmLimit);
                return RateLimitResult.rejected("每分钟请求数超限（RPM）", 60, "rpm");
            }
            // TPM 检查：窗口内已累计 token（真实值在 recordUsage 回填）
            if (tpmLimit > 0 && window.windowTokens >= tpmLimit) {
                log.debug("[rate-limit] keyId={} TPM 超限：{}/{}（60s 窗口）",
                        keyId, window.windowTokens, tpmLimit);
                return RateLimitResult.rejected("每分钟 token 数超限（TPM）", 60, "tpm");
            }
            // 全部通过：预占一个 RPM 名额（token=0 占位，recordUsage 回填真实值）
            if (rpmLimit > 0 || tpmLimit > 0) {
                entry = new WindowEntry(now);
                window.entries.addLast(entry);
            }
        }
        return RateLimitResult.allowed(entry);
    }

    /**
     * 响应成功后回填真实 token 用量（功能一 × 功能二联动）。
     * <p>
     * 两件事：① 把 {@link #check} 预占条目的 token 从 0 回填为真实值，
     * 并累加窗口 token 累计；② 日配额累计加真实值（quotaTokens > 0 时）。
     * <p>
     * <b>只在响应成功路径调用</b>：上游 5xx / 解析失败等路径 token 数不可信，
     * 不回填（条目保留 token=0，RPM 名额已占不释放——请求确实发生过）。
     *
     * @param result      {@link #check} 的放行结果（携带条目句柄；null 或句柄为 null 时跳过窗口回填）
     * @param keyId       Key 主键（日配额累计用）
     * @param totalTokens 本次请求真实 token 数（prompt + completion，功能一解析值）
     * @param quotaTokens 该 Key 的日配额（>0 才累计日配额）
     */
    public void recordUsage(RateLimitResult result, Long keyId, int totalTokens, int quotaTokens) {
        // ① 窗口回填：真实 token 写入预占条目并累加窗口累计。
        // 条目已被 evict 出窗时不再累加窗口 token：长请求（>60s）完成时条目已随旧窗口
        // 被移除（移除时 tokens 仍为 0），此时回填会令 windowTokens 只加不扣、单调膨胀，
        // TPM 最终恒 429。RPM 计数不受影响——条目数已减少，本就不该再计入新窗口。
        if (result != null && result.entry() != null) {
            WindowState window = windows.get(keyId);
            if (window != null && totalTokens > 0) {
                synchronized (window) {
                    if (!result.entry().evicted) {
                        result.entry().tokens = totalTokens;
                        window.windowTokens += totalTokens;
                    }
                }
            }
        }
        // ② 日配额累计：仅在有配额且有 token 时累计
        if (quotaTokens > 0 && totalTokens > 0 && keyId != null) {
            DailyQuotaState daily = dailyQuotas.computeIfAbsent(keyId, k -> new DailyQuotaState());
            LocalDate today = LocalDate.now();
            if (!daily.date.equals(today)) {
                synchronized (daily) {
                    if (!daily.date.equals(today)) {
                        daily.date = today;
                        daily.tokens.set(0);
                    }
                }
            }
            daily.tokens.addAndGet(totalTokens);
        }
    }

    /**
     * 测试辅助：重置全部计数状态（测试间隔离用）。
     * <p>
     * 生产代码不调用。测试用例共享 Spring 上下文，限速计数器是单例字段，
     * 不重置会导致上一用例的计数影响下一用例。
     */
    public void resetForTest() {
        windows.clear();
        dailyQuotas.clear();
    }

    /**
     * 测试辅助：注入日配额累计值（模拟历史用量）。
     * <p>
     * 生产代码不调用。用于「日配额已用尽」场景：先注入接近配额的累计值，
     * 再发请求验证 429。
     */
    public void injectDailyTokensForTest(Long keyId, long tokens) {
        DailyQuotaState daily = dailyQuotas.computeIfAbsent(keyId, k -> new DailyQuotaState());
        daily.date = LocalDate.now();
        daily.tokens.set(tokens);
    }

    /**
     * 测试辅助：注入滑动窗口内已累计 token（模拟 TPM 窗口已打满）。
     * <p>
     * 生产代码不调用。用于 TPM 超限场景：注入 ≥ tpmLimit 的窗口累计后
     * 发请求验证 429，避免测试真发大量请求。
     */
    public void injectWindowTokensForTest(Long keyId, long tokens) {
        WindowState window = windows.computeIfAbsent(keyId, k -> new WindowState());
        synchronized (window) {
            window.windowTokens = tokens;
            // 同时补一条未过期条目，保证 evict 时扣除逻辑一致（条目 token 计入累计）
            WindowEntry entry = new WindowEntry(System.nanoTime());
            entry.tokens = tokens;
            window.entries.addLast(entry);
        }
    }

    /** 清理窗口内过期条目（调用方须持窗口锁） */
    private void evictExpiredLocked(WindowState window, long now) {
        long cutoff = now - WINDOW_MILLIS * 1_000_000L;   // 60 秒 → 纳秒
        Iterator<WindowEntry> it = window.entries.iterator();
        while (it.hasNext()) {
            WindowEntry e = it.next();
            if (e.timestampNanos < cutoff) {
                it.remove();
                window.windowTokens -= e.tokens;
                e.evicted = true;   // 标记已出窗：recordUsage 回填时据此跳过窗口累加
            } else {
                break;   // 队列按时间有序，遇到未过期条目即停
            }
        }
        if (window.windowTokens < 0) {
            window.windowTokens = 0;   // 防御性：扣除过度时归零
        }
    }
}
