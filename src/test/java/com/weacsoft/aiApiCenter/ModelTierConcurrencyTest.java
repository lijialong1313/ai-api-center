package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.model.AiModel;
import com.weacsoft.aiApiCenter.app.scheduler.AdmissionScheduler;
import com.weacsoft.aiApiCenter.app.scheduler.AdmissionState;
import com.weacsoft.aiApiCenter.app.service.ApiKeyService;
import com.weacsoft.aiApiCenter.app.service.BackendPoolService;
import com.weacsoft.aiApiCenter.app.service.ModelService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 「上下文换并发」档位并发配额测试（W176，2026-12-29）。
 * <p>
 * 覆盖：同一底层模型的不同上下文档位各自绑定独立并发配额（{@code ai_models.tier_concurrency}）；
 * 准入调度按 Key 等级命中的档位分配并发名额——小上下文档（低级别）配额高、
 * 大上下文档（高级别）配额低；未配额度的档位回退后端自身容量（W175 行为零影响）；
 * 档位配额与后端总容量取小，释放后档位名额归还。
 * <p>
 * 测试口径说明：{@code decide} 内部有两道与档位无关的闸门——同 {@code sessionId} 的会话串行，
 * 以及 {@link com.weacsoft.aiApiCenter.app.scheduler.WeightedFairnessGate} 的按权重份额
 * （同一 Key 连发时只有第一个能满足「已服务 &lt; 理想份额」）。为把断言收敛到档位配额本身，
 * 这里每个请求都用<b>独立 session</b> 且从<b>预先建好的同权重 Key 池</b>里轮流取，
 * 使 fairness 份额恒满足、会话锁不介入，拒绝只可能来自档位并发配额。
 * （Key 池必须在用例开始时一次建好：decide 期间新建 Key 会改变权重表分母，
 *  循环里现建现用会让新 Key 的「已服务 &lt; 理想份额」长期不成立而被 fairness 压制。）
 */
@SpringBootTest
@org.springframework.test.context.ActiveProfiles("test")
class ModelTierConcurrencyTest {

    @Autowired
    private AdmissionState state;

    @Autowired
    private AdmissionScheduler scheduler;

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private BackendPoolService backendPoolService;

    @Autowired
    private ModelService modelService;

    @Autowired
    private com.weacsoft.aiApiCenter.app.scheduler.WeightedFairnessGate fairnessGate;

    @Autowired
    private com.weacsoft.aiApiCenter.app.service.SchedulerConfigCache configCache;

    private final List<Long> createdKeyIds = new ArrayList<>();
    private final List<Long> createdBackendIds = new ArrayList<>();
    private final List<Long> createdModelIds = new ArrayList<>();

    @BeforeEach
    void reset() {
        com.weacsoft.aiApiCenter.app.model.ApiKey.self().newQuery().delete();
        state.reset();
        fairnessGate.reset();
    }

    @AfterEach
    void cleanup() {
        createdKeyIds.forEach(id -> apiKeyService.delete(id));
        createdBackendIds.forEach(id -> backendPoolService.delete(id));
        createdModelIds.forEach(id -> {
            try {
                modelService.delete(id);
            } catch (Exception ignored) {
            }
        });
        createdKeyIds.clear();
        createdBackendIds.clear();
        createdModelIds.clear();
        state.reset();
        fairnessGate.reset();
    }

    private String newBackend(String backendId, int capacity) {
        var pool = backendPoolService.create(backendId, "测试-" + backendId,
                "http://127.0.0.1:59999", capacity, "/health");
        var actual = backendPoolService.get(pool.getId());
        createdBackendIds.add(actual.getId());
        return actual.getBackendId();
    }

    /** 建一个「模型档位」：同名不同上下文档位，各自带并发配额 */
    private AiModel newTier(String modelName, int contextLength, int minLevel, Integer tierConcurrency) {
        AiModel m = modelService.create(modelName, modelName + "-档" + minLevel,
                null, null, null, true, contextLength, null, "text", "off", minLevel, tierConcurrency);
        createdModelIds.add(m.getId());
        return m;
    }

    /** 把模型名并入目标后端的模型清单（supportsModel 过滤需要） */
    private void attachModel(String backendId, String modelName) {
        var backend = backendPoolService.schedulable().stream()
                .filter(b -> b.getBackendId().equals(backendId))
                .findFirst()
                .orElse(null);
        if (backend != null) {
            backendPoolService.updateBackendModels(backend.getId(), List.of(modelName));
        }
    }

    /**
     * 预建 {@code count} 个同权重（10）、同等级 {@code level}、会话并发 6 的 Key，
     * 返回其 keyHash 列表。用例开始时一次建好，循环里只轮流取用，避免 decide 期间改动权重表分母。
     * <p>
     * 会话并发显式给 6（而非默认 1）：测试库跨运行持久化，残留的「同 keyHash + 同会话」
     * 在途请求会把后续请求挡在会话名额上（{@code @BeforeEach} 只清 api_keys 不清会话表），
     * 导致 admitted=0。给足并发名额让会话锁不介入，拒绝只可能来自档位配额。
     */
    private List<String> keyPool(String backendId, String modelName, int level, int count) {
        attachModel(backendId, modelName);
        List<String> hashes = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            var created = apiKeyService.create("tierc-pool-" + System.nanoTime() + "-" + i, 10, level, 6);
            createdKeyIds.add(created.key().getId());
            hashes.add(created.key().getKeyHash());
        }
        return hashes;
    }

    // ==================== 档位配额登记与查询 ====================

    @Test
    @DisplayName("同一模型的多档位各自登记独立并发配额；未配档位的档位配额为 0（不受限）")
    void eachTierRegistersItsOwnConcurrencyQuota() {
        String name = "tierc-" + System.nanoTime() + "-model";
        // 档A：小上下文（131072）→ 高并发配额 8；档B：大上下文（524288）→ 低并发配额 2
        AiModel small = newTier(name, 131072, 0, 8);
        AiModel big = newTier(name, 524288, 2, 2);

        assertThat(small.getTierConcurrency()).isEqualTo(8);
        assertThat(big.getTierConcurrency()).isEqualTo(2);

        // 调度侧登记口径：modelKey = modelName@contextLength
        String backendId = newBackend("tierc-gpu", 16);
        state.setTierConcurrency(backendId, name + "@" + 131072, 8);
        state.setTierConcurrency(backendId, name + "@" + 524288, 2);

        assertThat(state.tierConcurrencyOf(backendId, name + "@" + 131072)).isEqualTo(8);
        assertThat(state.tierConcurrencyOf(backendId, name + "@" + 524288)).isEqualTo(2);
        // 未登记的档位 → 0（不受限，回退后端容量）
        assertThat(state.tierConcurrencyOf(backendId, name + "@" + 262144)).isZero();

        // tiersOf 应返回同名下的全部档位（按登记顺序）
        List<AiModel> tiers = modelService.tiersOf(name);
        assertThat(tiers).hasSize(2);
        assertThat(tiers).extracting(AiModel::getContextLength)
                .containsExactly(131072, 524288);
        // 大小写不敏感
        assertThat(modelService.tiersOf(name.toUpperCase())).hasSize(2);
    }

    @Test
    @DisplayName("档位配额 <=0 视为取消登记（该档位不受限）")
    void nonPositiveQuotaUnregisters() {
        String backendId = newBackend("tierc-unreg-gpu", 8);
        state.setTierConcurrency(backendId, "m@131072", 4);
        assertThat(state.tierConcurrencyOf(backendId, "m@131072")).isEqualTo(4);

        state.setTierConcurrency(backendId, "m@131072", 0);
        assertThat(state.tierConcurrencyOf(backendId, "m@131072")).isZero();
    }

    // ==================== 准入名额按档位分配 ====================

    @Test
    @DisplayName("小上下文档位：并发名额按该档位配额放行，配额外的请求被拒")
    void smallContextTierGetsHigherConcurrency() {
        String name = "tierc-low-" + System.nanoTime() + "-model";
        newTier(name, 131072, 0, 3);   // 档A：小上下文，配额 3

        String backendId = newBackend("tierc-low-gpu", 16);  // 后端容量足够大，拒绝只可能来自档位配额
        // 手工登记配额（模拟 syncTierConcurrency 的口径），键为 modelName@contextLength
        state.setTierConcurrency(backendId, name + "@" + 131072, 3);
        // 预建 6 个同权重 Key（每个请求换一个，隔离 fairness 份额）
        List<String> pool = keyPool(backendId, name, 0, 6);

        int admitted = 0;
        for (int i = 0; i < 6; i++) {
            // 每个请求独立 session + 独立同权重 Key，隔离会话锁与 fairness 份额
            String keyHash = pool.get(i);
            AdmissionScheduler.Decision d =
                    scheduler.decide("tl-" + i, "sess-tl-" + i, keyHash, 0, 0, name);
            if (d.admitted()) {
                admitted++;
            }
            assertThat(d.admitted()).as("i=%d 的放行/拒绝与档位配额 3 一致", i)
                    .isEqualTo(i < 3);
        }
        assertThat(admitted).as("档位配额 3 应放行 3 个，其余被档位名额挡住").isEqualTo(3);
        assertThat(state.tierInflightOf(backendId, name + "@" + 131072)).isEqualTo(3);
        assertThat(state.inflightOf(backendId)).as("后端总在途也应等于 3").isEqualTo(3);
    }

    @Test
    @DisplayName("大上下文档位：并发名额更低，配额外的请求被拒")
    void bigContextTierGetsLowerConcurrency() {
        String name = "tierc-high-" + System.nanoTime() + "-model";
        newTier(name, 131072, 0, 6);    // 档A：小上下文，配额高 6
        newTier(name, 524288, 2, 2);    // 档B：大上下文，配额低 2

        String backendId = newBackend("tierc-high-gpu", 16);
        state.setTierConcurrency(backendId, name + "@" + 131072, 6);
        state.setTierConcurrency(backendId, name + "@" + 524288, 2);
        List<String> pool = keyPool(backendId, name, 2, 6);

        // 等级 2 → selectTier 命中大上下文档（配额 2）
        int admitted = 0;
        for (int i = 0; i < 6; i++) {
            String keyHash = pool.get(i);
            AdmissionScheduler.Decision d =
                    scheduler.decide("th-" + i, "sess-th-" + i, keyHash, 2, 0, name);
            if (d.admitted()) {
                admitted++;
            }
        }
        assertThat(admitted).as("高级别命中的大上下文档配额 2，只放行 2 个").isEqualTo(2);
        assertThat(state.tierInflightOf(backendId, name + "@" + 524288)).isEqualTo(2);
        assertThat(state.tierInflightOf(backendId, name + "@" + 131072))
                .as("低档配额不应被高级别请求占用").isZero();
    }

    @Test
    @DisplayName("级别决定命中的档位：level 0 用小上下文档配额，level 2 用大上下文档配额")
    void levelDecidesWhichTierQuotaApplies() {
        String name = "tierc-lvl-" + System.nanoTime() + "-model";
        newTier(name, 131072, 0, 4);   // level 0 命中
        newTier(name, 524288, 2, 1);   // level 2 命中

        String backendId = newBackend("tierc-lvl-gpu", 16);
        state.setTierConcurrency(backendId, name + "@" + 131072, 4);
        state.setTierConcurrency(backendId, name + "@" + 524288, 1);
        List<String> lowPool = keyPool(backendId, name, 0, 6);
        List<String> highPool = keyPool(backendId, name, 2, 2);

        // level=0 → selectTier 选档 131072（配额 4）
        int admittedLow = 0;
        for (int i = 0; i < 6; i++) {
            String keyHash = lowPool.get(i);
            AdmissionScheduler.Decision d =
                    scheduler.decide("tlvl-" + i, "sess-tlvl0-" + i, keyHash, 0, 0, name);
            if (d.admitted()) {
                admittedLow++;
            }
        }
        assertThat(admittedLow).as("level 0 命中小上下文档，配额 4").isEqualTo(4);
        assertThat(state.tierInflightOf(backendId, name + "@" + 131072)).isEqualTo(4);
        assertThat(state.tierInflightOf(backendId, name + "@" + 524288))
                .as("低级别不应占用高档配额").isZero();

        // level=2 → selectTier 选档 524288（配额 1），且与低档名额互不影响
        String hiKey = highPool.get(0);
        AdmissionScheduler.Decision hi = scheduler.decide("tlvl-hi", "sess-tlvl2", hiKey, 2, 0, name);
        assertThat(hi.admitted()).as("level 2 命中大上下文档，配额 1，应放行").isTrue();
        assertThat(state.tierInflightOf(backendId, name + "@" + 524288)).isEqualTo(1);
        assertThat(state.tierInflightOf(backendId, name + "@" + 131072))
                .as("高档请求不应占用低档已占满的名额").isEqualTo(4);
    }

    // ==================== 回退与释放 ====================

    @Test
    @DisplayName("未配档位配额的档位回退后端总容量（W175 行为零影响）")
    void unconfiguredTierFallsBackToBackendCapacity() {
        String name = "tierc-fb-" + System.nanoTime() + "-model";
        newTier(name, 131072, 0, null);   // 未配配额

        String backendId = newBackend("tierc-fb-gpu", 2);
        List<String> pool = keyPool(backendId, name, 0, 5);
        configCache.invalidateWeights();

        int admitted = 0;
        for (int i = 0; i < 5; i++) {
            AdmissionScheduler.Decision d =
                    scheduler.decide("tf-" + i, "sess-tf-" + i, pool.get(i), 0, 0, name);
            if (d.admitted()) {
                admitted++;
            }
        }
        assertThat(admitted).as("未配档位配额 → 只受后端容量 2 限制").isEqualTo(2);
        assertThat(state.inflightOf(backendId)).isEqualTo(2);
        // 未登记配额时 hasTierFreeSlot 只判后端总容量
        assertThat(state.hasTierFreeSlot(backendId, name + "@" + 131072)).isFalse();
    }

    @Test
    @DisplayName("释放后档位名额归还（不会泄漏导致该档位永久拒绝）")
    void releaseFreesTierSlot() {
        String name = "tierc-rel-" + System.nanoTime() + "-model";
        newTier(name, 131072, 0, 1);   // 配额 1

        String backendId = newBackend("tierc-rel-gpu", 8);
        state.setTierConcurrency(backendId, name + "@" + 131072, 1);
        List<String> pool = keyPool(backendId, name, 0, 3);
        configCache.invalidateWeights();

        AdmissionScheduler.Decision first = scheduler.decide("tr-1", "sess-tr-1", pool.get(0), 0, 0, name);
        assertThat(first.admitted()).isTrue();
        assertThat(state.tierInflightOf(backendId, name + "@" + 131072)).isEqualTo(1);

        // 配额满：第二个请求被拒
        AdmissionScheduler.Decision second = scheduler.decide("tr-2", "sess-tr-2", pool.get(1), 0, 0, name);
        assertThat(second.admitted()).as("配额 1 占满后应被拒").isFalse();

        // 释放后档位名额归还，第二个请求可再放行
        scheduler.release("tr-1");
        assertThat(state.tierInflightOf(backendId, name + "@" + 131072)).isZero();
        assertThat(state.hasTierFreeSlot(backendId, name + "@" + 131072)).isTrue();

        AdmissionScheduler.Decision third = scheduler.decide("tr-3", "sess-tr-3", pool.get(2), 0, 0, name);
        assertThat(third.admitted()).as("释放后应能再次放行").isTrue();
        scheduler.release("tr-3");
    }

    @Test
    @DisplayName("reset 清空档位表（跨测试不残留）")
    void resetClearsTierState() {
        String backendId = newBackend("tierc-rst-gpu", 4);
        state.setTierConcurrency(backendId, "m@131072", 3);
        assertThat(state.tierConcurrencyOf(backendId, "m@131072")).isEqualTo(3);
        state.reset();
        assertThat(state.tierConcurrencyOf(backendId, "m@131072")).isZero();
    }

    @Test
    @DisplayName("档位配额与后端总容量取小：配额 1 时即使后端容量 8 也只放行 1 个")
    void tierQuotaTakesPrecedenceOverBackendCapacity() {
        String name = "tierc-cap-" + System.nanoTime() + "-model";
        newTier(name, 131072, 0, 1);

        String backendId = newBackend("tierc-cap-gpu", 8);
        state.setTierConcurrency(backendId, name + "@" + 131072, 1);
        List<String> pool = keyPool(backendId, name, 0, 3);
        configCache.invalidateWeights();

        int admitted = 0;
        for (int i = 0; i < 3; i++) {
            AdmissionScheduler.Decision d =
                    scheduler.decide("tc-" + i, "sess-tc-" + i, pool.get(i), 0, 0, name);
            if (d.admitted()) {
                admitted++;
            }
        }
        assertThat(admitted).as("档位配额 1 优先于后端容量 8").isEqualTo(1);
        assertThat(state.inflightOf(backendId)).isEqualTo(1);
        // 档位名额已满，即使后端还有 7 个空槽也不再放行
        assertThat(state.hasTierFreeSlot(backendId, name + "@" + 131072)).isFalse();
        assertThat(state.hasFreeSlot(backendId)).as("后端总容量仍有空槽").isTrue();
    }
}
