package com.weacsoft.aiApiCenter.app.scheduler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 后端服务时长模型：按上下文规模分桶维护实测时长，并携带预测校正因子。
 * <p>
 * 两个职责：
 * <ol>
 *   <li><b>排队时长估算</b>（{@link #estimateServiceMillis}）：给定估算 token 数，
 *       返回该请求在该后端的预计服务时长。分桶取该桶实测时长的指数滑动平均
 *       （EMA），无样本时回退到该后端全局均值，再回退到默认值。
 *       上下文小的时候实测快、大的时候实测慢，会自然沉淀为不同桶的不同均值；</li>
 *   <li><b>预测自校正</b>（{@link #recordActual}）：每次请求完成时用实测时长更新对应桶，
 *       并维护校正因子 {@code k = EMA(实测/预测)}（夹在 [0.5, 2]）。
 *       k 作用于下一次排队时长估算：系统性低估 → k 上升 → 等待给得更长；
 *       系统性高估 → k 下降。无需人工调参。</li>
 * </ol>
 * 状态保存在进程内存中，与 {@link AdmissionState} 的适用范围一致（单实例部署）。
 */
@Component
public class BackendLatencyModel {

    private static final Logger log = LoggerFactory.getLogger(BackendLatencyModel.class);

    /** 无任何实测样本时的默认单请求服务时长（毫秒）：约等于一次短对话 */
    static final long DEFAULT_SERVICE_MILLIS = 5_000L;

    /** EMA 平滑系数：新样本占比 1/4，兼顾近期变化与历史稳定 */
    private static final double EMA_ALPHA = 0.25;

    /** 校正因子夹逼区间：防止极端样本把估算带偏 */
    private static final double MIN_CORRECTION = 0.5;
    private static final double MAX_CORRECTION = 2.0;

    /** 分桶边界（估算 token 数）：<2k / 2k–8k / 8k–32k / 32k–128k / ≥128k */
    private static final int[] BUCKET_BOUNDS = {2_000, 8_000, 32_000, 128_000};

    /** backendId → 分桶模型（桶索引 → 样本统计） */
    private final Map<String, Map<Integer, Bucket>> buckets = new ConcurrentHashMap<>();

    /** backendId → 全局校正因子 */
    private final Map<String, Double> corrections = new ConcurrentHashMap<>();

    /** backendId → 样本计数（全局均值用） */
    private final Map<String, java.util.concurrent.atomic.LongAdder> sampleCounts = new ConcurrentHashMap<>();
    private final Map<String, Double> globalMeans = new ConcurrentHashMap<>();

    /**
     * 估算一次请求在某后端的服务时长（毫秒，已乘校正因子）。
     *
     * @param backendId    后端标识
     * @param estTokens    {@link RequestEstimator} 的估算结果
     * @return 预计服务时长；无样本时返回 {@link #DEFAULT_SERVICE_MILLIS} × 校正因子
     */
    public long estimateServiceMillis(String backendId, int estTokens) {
        long base = baseEstimate(backendId, estTokens);
        double k = correctionOf(backendId);
        return Math.max(100L, (long) (base * k));
    }

    /** 未乘校正因子的基础估算：桶 EMA → 全局均值 → 默认值 */
    private long baseEstimate(String backendId, int estTokens) {
        int bucket = bucketOf(estTokens);
        Map<Integer, Bucket> model = buckets.get(backendId);
        if (model != null) {
            Bucket b = model.get(bucket);
            if (b != null && b.count.get() > 0) {
                return Math.max(100L, b.emaMillis);
            }
        }
        Double global = globalMeans.get(backendId);
        if (global != null) {
            return Math.max(100L, global.longValue());
        }
        return DEFAULT_SERVICE_MILLIS;
    }

    /**
     * 记录一次实测服务时长，更新对应桶的 EMA、全局均值与校正因子。
     *
     * @param backendId     后端标识
     * @param estTokens     准入时的估算 token 数
     * @param predictedMs   准入时给出的预测服务时长（毫秒）
     * @param actualMillis  实测服务时长（毫秒）
     */
    public void recordActual(String backendId, int estTokens, long predictedMs, long actualMillis) {
        if (backendId == null || actualMillis <= 0) {
            return;
        }
        int bucket = bucketOf(estTokens);
        Map<Integer, Bucket> model =
                buckets.computeIfAbsent(backendId, k -> new ConcurrentHashMap<>());
        Bucket b = model.computeIfAbsent(bucket, k -> new Bucket());

        synchronized (b) {
            b.count.incrementAndGet();
            b.emaMillis = b.count.get() == 1
                    ? actualMillis
                    : (long) Math.round(EMA_ALPHA * actualMillis + (1 - EMA_ALPHA) * b.emaMillis);
        }

        // 全局均值（所有桶合并的 EMA）
        java.util.concurrent.atomic.LongAdder total =
                sampleCounts.computeIfAbsent(backendId, k -> new java.util.concurrent.atomic.LongAdder());
        total.increment();
        globalMeans.compute(backendId, (k, current) -> current == null
                ? (double) actualMillis
                : EMA_ALPHA * actualMillis + (1 - EMA_ALPHA) * current);

        // 校正因子：实测 / 预测。预测缺失或非法时跳过（避免除零与脏数据）
        if (predictedMs > 0) {
            double ratio = (double) actualMillis / (double) predictedMs;
            corrections.compute(backendId, (k, current) -> {
                double base = current == null ? 1.0 : current;
                double next = EMA_ALPHA * ratio + (1 - EMA_ALPHA) * base;
                return Math.max(MIN_CORRECTION, Math.min(MAX_CORRECTION, next));
            });
        }
        if (log.isDebugEnabled()) {
            log.debug("[latency] backend={} bucket={} estTokens={} estMillis={}ms 预测={}ms",
                    backendId, bucket, estTokens, actualMillis, predictedMs);
        }
    }

    /** 当前校正因子（诊断与测试用） */
    public double correctionOf(String backendId) {
        Double k = corrections.get(backendId);
        return k == null ? 1.0 : k;
    }

    /** 某桶的实测均值（毫秒，诊断与测试用）；无样本返回 null */
    public Long bucketMeanMillis(String backendId, int estTokens) {
        Map<Integer, Bucket> model = buckets.get(backendId);
        if (model == null) {
            return null;
        }
        Bucket b = model.get(bucketOf(estTokens));
        return (b == null || b.count.get() == 0) ? null : b.emaMillis;
    }

    /** 估算 token 数所属桶索引 */
    static int bucketOf(int estTokens) {
        if (estTokens < BUCKET_BOUNDS[0]) return 0;
        if (estTokens < BUCKET_BOUNDS[1]) return 1;
        if (estTokens < BUCKET_BOUNDS[2]) return 2;
        if (estTokens < BUCKET_BOUNDS[3]) return 3;
        return 4;
    }

    /** 清空（测试用） */
    public void reset() {
        buckets.clear();
        corrections.clear();
        sampleCounts.clear();
        globalMeans.clear();
    }

    /** 单个桶的样本统计 */
    private static final class Bucket {
        final AtomicInteger count = new AtomicInteger();
        volatile long emaMillis;
    }
}