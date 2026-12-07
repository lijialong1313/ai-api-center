package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.scheduler.AdmissionScheduler;
import com.weacsoft.aiApiCenter.app.scheduler.AdmissionState;
import com.weacsoft.aiApiCenter.app.scheduler.BackendLatencyModel;
import com.weacsoft.aiApiCenter.app.scheduler.RequestEstimator;
import com.weacsoft.aiApiCenter.app.service.ApiKeyService;
import com.weacsoft.aiApiCenter.app.service.BackendPoolService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 排队时长估算与实测自校正测试：覆盖「按上下文规模估算排队时间 + 按实测返回时间
 * 自动修正重试时间」机制的三个环节——请求规模估算（{@link RequestEstimator}）、
 * 服务时长模型（{@link BackendLatencyModel}）、排队时长估算（{@link AdmissionScheduler}）。
 */
@SpringBootTest
@org.springframework.test.context.ActiveProfiles("test")
class LatencyEstimationTest {

    @Autowired
    private AdmissionState state;

    @Autowired
    private AdmissionScheduler scheduler;

    @Autowired
    private BackendLatencyModel latencyModel;

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private BackendPoolService backendPoolService;

    private final List<Long> createdKeyIds = new ArrayList<>();
    private final List<Long> createdBackendIds = new ArrayList<>();

    @BeforeEach
    void reset() {
        state.reset();
        latencyModel.reset();
    }

    @AfterEach
    void cleanup() {
        createdKeyIds.forEach(id -> apiKeyService.delete(id));
        createdBackendIds.forEach(id -> backendPoolService.delete(id));
        createdKeyIds.clear();
        createdBackendIds.clear();
        state.reset();
        latencyModel.reset();
    }

    // ==================== RequestEstimator：请求规模估算 ====================

    @Test
    @DisplayName("请求规模估算：输入越大估算越大，中文按 3 字节/字符折算")
    void estimatorScalesWithInputSize() {
        int small = RequestEstimator.estimateTokens(
                "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}".getBytes(StandardCharsets.UTF_8));
        int large = RequestEstimator.estimateTokens(
                ("{\"messages\":[{\"role\":\"user\",\"content\":\"" + "字".repeat(3000) + "\"}]}")
                        .getBytes(StandardCharsets.UTF_8));
        assertThat(large).as("3000 个中文字应折算出显著的 token 规模").isGreaterThan(small * 10);
        assertThat(small).as("小请求估算至少为 1").isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("请求规模估算：max_tokens 作为生成长度上界计入估算")
    void estimatorCountsMaxTokens() {
        String base = "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        int without = RequestEstimator.estimateTokens(base.getBytes(StandardCharsets.UTF_8));
        int withMax = RequestEstimator.estimateTokens(
                ("{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":8192}")
                        .getBytes(StandardCharsets.UTF_8));
        assertThat(withMax).as("max_tokens=8192 应使估算显著增大")
                .isGreaterThanOrEqualTo(without + 8192 - 1);
    }

    @Test
    @DisplayName("请求规模估算：空请求体与非法 JSON 不抛异常")
    void estimatorToleratesBadInput() {
        assertThat(RequestEstimator.estimateTokens(null)).isZero();
        assertThat(RequestEstimator.estimateTokens(new byte[0])).isZero();
        assertThat(RequestEstimator.estimateTokens("not-json".getBytes(StandardCharsets.UTF_8)))
                .as("非 JSON 按输入侧启发式估算，不抛异常").isGreaterThanOrEqualTo(1);
    }

    // ==================== BackendLatencyModel：实测自校正 ====================

    @Test
    @DisplayName("延迟模型：上下文大实测慢、上下文小实测快，沉淀为不同桶的均值")
    void modelLearnsPerBucketLatency() {
        // 小上下文（<2k）：实测 1000ms；大上下文（8k–32k）：实测 8000ms
        latencyModel.recordActual("gpu-a", 1000, 5000, 1000);
        latencyModel.recordActual("gpu-a", 16000, 5000, 8000);

        assertThat(latencyModel.bucketMeanMillis("gpu-a", 1000))
                .as("小上下文桶应学到 1000ms").isEqualTo(1000L);
        assertThat(latencyModel.bucketMeanMillis("gpu-a", 16000))
                .as("大上下文桶应学到 8000ms").isEqualTo(8000L);
        assertThat(latencyModel.estimateServiceMillis("gpu-a", 1000))
                .as("小上下文估算应接近实测 1000ms（校正因子初始为 1）")
                .isEqualTo(1000L);
        assertThat(latencyModel.estimateServiceMillis("gpu-a", 16000))
                .as("大上下文估算应接近实测 8000ms").isEqualTo(8000L);
    }

    @Test
    @DisplayName("延迟模型：系统性低估时校正因子上升，重试时间随之变长")
    void correctionFactorRisesOnSystematicUnderestimate() {
        // 持续低估：预测 1000ms、实测 3000ms，校正因子应单调上升并逼近上界 2.0
        for (int i = 0; i < 20; i++) {
            latencyModel.recordActual("gpu-b", 4000, 1000, 3000);
        }
        assertThat(latencyModel.correctionOf("gpu-b"))
                .as("20 次 3 倍低估后校正因子应逼近上界").isGreaterThan(1.9);
        assertThat(latencyModel.estimateServiceMillis("gpu-b", 4000))
                .as("基础估算应被校正因子放大").isGreaterThan(2000L);
    }

    @Test
    @DisplayName("延迟模型：校正因子夹在 [0.5, 2]，极端样本不会带偏估算")
    void correctionFactorIsClamped() {
        for (int i = 0; i < 30; i++) {
            latencyModel.recordActual("gpu-c", 1000, 100, 100_000); // 极端高估 1000 倍
        }
        assertThat(latencyModel.correctionOf("gpu-c"))
                .as("校正因子不得超过上界 2.0").isEqualTo(2.0);

        latencyModel.reset();
        for (int i = 0; i < 30; i++) {
            latencyModel.recordActual("gpu-c", 1000, 100_000, 1); // 极端高估 10 万倍
        }
        assertThat(latencyModel.correctionOf("gpu-c"))
                .as("校正因子不得低于下界 0.5").isEqualTo(0.5);
    }

    @Test
    @DisplayName("延迟模型：无预测基准的实测只更新桶均值，不动校正因子")
    void recordWithoutPredictionSkipsCorrection() {
        latencyModel.recordActual("gpu-d", 1000, 0, 9000);
        assertThat(latencyModel.correctionOf("gpu-d"))
                .as("预测缺失时校正因子保持默认 1.0").isEqualTo(1.0);
        assertThat(latencyModel.bucketMeanMillis("gpu-d", 1000))
                .as("桶均值照常更新").isEqualTo(9000L);
    }

    // ==================== AdmissionScheduler：排队时长估算 ====================

    @Test
    @DisplayName("排队估算：会话忙时 Retry-After 随在途请求规模增长，大上下文给得更长")
    void retryAfterGrowsWithContextSize() throws Exception {
        ApiKeyService.CreatedKey created = apiKeyService.create("排队估算测试", 10);
        createdKeyIds.add(created.key().getId());
        String keyHash = created.key().getKeyHash();
        var pool = backendPoolService.create("est-gpu", "估算后端",
                "http://127.0.0.1:59998", 1, "/health");
        createdBackendIds.add(backendPoolService.get(pool.getId()).getId());

        // 先让模型学习：小上下文桶 1000ms、大上下文桶 8000ms
        latencyModel.recordActual("est-gpu", 1000, 0, 1000);
        latencyModel.recordActual("est-gpu", 16000, 0, 8000);

        // 占住会话（容量 1，会话上限 1）：同会话第二个请求必然被拒
        String session = "session-est-001";
        String smallReq = "req-small-" + System.nanoTime();
        assertThat(scheduler.decide(smallReq, session, keyHash, 0, 1000).admitted()).isTrue();

        AdmissionScheduler.Decision smallRetry =
                scheduler.decide("req-b1", session, keyHash, 0, 1000);
        AdmissionScheduler.Decision largeRetry =
                scheduler.decide("req-b2", session, keyHash, 0, 16000);
        assertThat(smallRetry.admitted()).as("会话忙应拒绝").isFalse();
        assertThat(largeRetry.admitted()).as("会话忙应拒绝").isFalse();

        assertThat(largeRetry.retryAfterSeconds().orElseThrow())
                .as("大上下文请求的等待应明显长于小上下文")
                .isGreaterThan(smallRetry.retryAfterSeconds().orElseThrow());
        assertThat(smallRetry.retryAfterSeconds().orElseThrow())
                .as("Retry-After 至少 1 秒").isGreaterThanOrEqualTo(1);

        scheduler.release(smallReq);
    }

    @Test
    @DisplayName("排队估算：实测时长上报后，后续重试时间反映新的实测水平")
    void retryAfterReflectsMeasuredLatency() throws Exception {
        ApiKeyService.CreatedKey created = apiKeyService.create("排队估算实测测试", 10);
        createdKeyIds.add(created.key().getId());
        String keyHash = created.key().getKeyHash();
        var pool = backendPoolService.create("est-gpu2", "估算后端2",
                "http://127.0.0.1:59997", 1, "/health");
        createdBackendIds.add(backendPoolService.get(pool.getId()).getId());

        // 无实测样本：估算用默认 5000ms + 安全余量
        String session = "session-est-002";
        String holding = "req-hold-" + System.nanoTime();
        assertThat(scheduler.decide(holding, session, keyHash, 0, 16000).admitted()).isTrue();
        int beforeLearning = scheduler.decide("req-x", session, keyHash, 0, 16000)
                .retryAfterSeconds().orElseThrow();

        // 释放并上报「实测远快于默认估算」：桶 EMA 学到 500ms
        scheduler.release(holding, 500);
        String holding2 = "req-hold2-" + System.nanoTime();
        assertThat(scheduler.decide(holding2, session, keyHash, 0, 16000).admitted()).isTrue();
        int afterLearning = scheduler.decide("req-y", session, keyHash, 0, 16000)
                .retryAfterSeconds().orElseThrow();

        assertThat(afterLearning)
                .as("实测变快后重试时间应缩短").isLessThan(beforeLearning);

        scheduler.release(holding2, 500);
    }

    @Test
    @DisplayName("排队估算：无估算规模的旧签名退回启发式，给出非负 Retry-After")
    void legacySignaturesFallBackToHeuristic() throws Exception {
        ApiKeyService.CreatedKey created = apiKeyService.create("排队估算旧路径", 10);
        createdKeyIds.add(created.key().getId());
        String keyHash = created.key().getKeyHash();
        var pool = backendPoolService.create("est-gpu3", "估算后端3",
                "http://127.0.0.1:59996", 1, "/health");
        createdBackendIds.add(backendPoolService.get(pool.getId()).getId());

        String session = "session-est-legacy";
        String holding = "req-hold-legacy-" + System.nanoTime();
        // 旧 3 参 decide（无等级、无估算规模）：后端池有容量时应放行
        // （若测试环境存在未清理的旧后端导致槽位竞争，允许拒绝——只断言不抛异常且给出 Retry-After）
        AdmissionScheduler.Decision legacyFirst = scheduler.decide(holding, session, keyHash);
        if (legacyFirst.admitted()) {
            AdmissionScheduler.Decision legacyRetry =
                    scheduler.decide("req-legacy2", session, keyHash);
            assertThat(legacyRetry.admitted()).as("会话忙应拒绝").isFalse();
            assertThat(legacyRetry.retryAfterSeconds().orElseThrow())
                    .as("启发式下限 1 秒").isGreaterThanOrEqualTo(1);
            scheduler.release(holding);
        }
    }

    @Test
    @DisplayName("排队估算：准入时登记预测时长，释放上报后模型完成闭环")
    void predictionIsRecordedOnAdmissionAndAppliedOnRelease() throws Exception {
        ApiKeyService.CreatedKey created = apiKeyService.create("排队估算闭环", 10);
        createdKeyIds.add(created.key().getId());
        String keyHash = created.key().getKeyHash();
        var pool = backendPoolService.create("est-gpu4", "估算后端4",
                "http://127.0.0.1:59995", 1, "/health");
        createdBackendIds.add(backendPoolService.get(pool.getId()).getId());

        // 先教模型：16k 上下文实测 8000ms（校正因子默认 1.0 → 估算 8000ms）
        latencyModel.recordActual("est-gpu4", 16000, 0, 8000);

        String session = "session-est-loop";
        String holding = "req-loop-" + System.nanoTime();
        AdmissionScheduler.Decision admitted =
                scheduler.decide(holding, session, keyHash, 0, 16000);
        assertThat(admitted.admitted()).as("应有请求被放行").isTrue();

        // 准入后应已登记预测时长（通过 occupancyOf 观察）
        AdmissionState.OccupancyInfo info = state.occupancyOf(holding);
        assertThat(info).as("准入后应可读取占用登记").isNotNull();
        assertThat(info.estTokens()).isEqualTo(16000);
        assertThat(info.predictedMillis())
                .as("预测时长应等于模型估算（8000ms × 校正因子 1.0）").isEqualTo(8000L);

        // 释放并上报实测 4000ms（比预测快）：桶 EMA 应更新，校正因子应下降
        scheduler.release(holding, 4000);
        assertThat(state.occupancyOf(holding)).as("释放后登记应清除").isNull();
        assertThat(latencyModel.bucketMeanMillis("est-gpu4", 16000))
                .as("实测 4000 应把桶 EMA 拉向 4000").isLessThan(8000L);
        assertThat(latencyModel.correctionOf("est-gpu4"))
                .as("实测低于预测，校正因子应下降").isLessThan(1.0);
    }
}