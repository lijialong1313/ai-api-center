package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.model.AiModel;
import com.weacsoft.aiApiCenter.app.service.ModelService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 模型注册表（ai_models）CRUD 与计费测试。
 * <p>
 * 覆盖：创建（含重名拒绝）、更新（null=不改语义）、定价/未定价的费用计算、
 * 物理删除（forceDelete 真正移除行，与 RequestLogService.purgeExpired 同口径）、
 * 启停切换、可选模型列表（AccessRequestService.availableModels 以注册表为准）。
 */
@SpringBootTest
@org.springframework.test.context.ActiveProfiles("test")
class ModelServiceTest {

    @Autowired
    private ModelService modelService;

    @Autowired
    private com.weacsoft.aiApiCenter.app.service.AccessRequestService accessRequestService;

    @Test
    @DisplayName("创建模型：模型名唯一，重名抛 IllegalArgumentException")
    void createRejectsDuplicate() {
        String name = "test-model-" + System.nanoTime();
        try {
            AiModel m = modelService.create(name, "测试模型", 2.0, 6.0, "CNY", true);
            assertThat(m.getId()).isNotNull();
            assertThat(m.getModelName()).isEqualTo(name);
            assertThat(m.resolvedDisplayName()).isEqualTo("测试模型");
            assertThat(m.isPriced()).isTrue();
            assertThat(m.resolvedCurrency()).isEqualTo("CNY");

            // 重名拒绝
            assertThatThrownBy(() -> modelService.create(name, null, null, null, null, true))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("模型已存在");
        } finally {
            cleanup(name);
        }
    }

    @Test
    @DisplayName("更新模型：null 字段不改，非 null 字段生效")
    void updateKeepsNullFields() {
        String name = "test-model-" + System.nanoTime();
        try {
            AiModel m = modelService.create(name, null, 1.0, 2.0, "CNY", true);
            Long id = m.getId();

            // 只改展示名与上下文长度，价格传 null（不改）
            AiModel updated = modelService.update(id, "新展示名", null, null, null, 32768, null);
            assertThat(updated).isNotNull();
            assertThat(updated.resolvedDisplayName()).isEqualTo("新展示名");
            assertThat(updated.getPromptPricePerM()).as("null 表示不改").isEqualTo(1.0);
            assertThat(updated.getCompletionPricePerM()).as("null 表示不改").isEqualTo(2.0);
            assertThat(updated.getContextLength()).isEqualTo(32768);
            assertThat(updated.isEnabled()).as("enabled null 不改").isTrue();

            // id 不存在返回 null
            assertThat(modelService.update(999999L, null, null, null, null, null, null)).isNull();
        } finally {
            cleanup(name);
        }
    }

    @Test
    @DisplayName("计费：已定价模型按 prompt/1e6*p + completion/1e6*c 计算；未定价返回 null")
    void computeCost() {
        String name = "test-model-" + System.nanoTime();
        try {
            AiModel priced = modelService.create(name, null, 2.0, 6.0, "CNY", true);
            // 1M prompt + 1M completion = 2 + 6 = 8 元
            assertThat(priced.computeCost(1_000_000L, 1_000_000L)).isEqualTo(8.0);
            // 500K prompt + 500K completion = 1 + 3 = 4 元
            assertThat(priced.computeCost(500_000L, 500_000L)).isEqualTo(4.0);
            // 0 token = 0 元
            assertThat(priced.computeCost(0L, 0L)).isEqualTo(0.0);

            // 未定价模型
            AiModel unpriced = modelService.create(name + "-unpriced", null, null, null, null, true);
            assertThat(unpriced.isPriced()).isFalse();
            assertThat(unpriced.computeCost(1_000_000L, 1_000_000L)).isNull();
        } finally {
            cleanup(name);
            cleanup(name + "-unpriced");
        }
    }

    @Test
    @DisplayName("删除：物理删除（forceDelete），删除后查不到")
    void deleteIsPhysical() {
        String name = "test-model-" + System.nanoTime();
        AiModel m = modelService.create(name, null, null, null, null, true);
        Long id = m.getId();

        assertThat(modelService.delete(id)).isTrue();
        assertThat(AiModel.findById(id)).as("物理删除后 findById 查不到").isNull();
        // 再次删除返回 false（id 不存在）
        assertThat(modelService.delete(id)).isFalse();
    }

    @Test
    @DisplayName("启停切换：setEnabled 翻转 enabled，禁用后不进 enabled() 列表")
    void toggleEnabled() {
        String name = "test-model-" + System.nanoTime();
        try {
            AiModel m = modelService.create(name, null, null, null, null, true);
            assertThat(m.isEnabled()).isTrue();

            AiModel disabled = modelService.setEnabled(m.getId(), false);
            assertThat(disabled.isEnabled()).isFalse();
            assertThat(AiModel.enabled()).as("禁用后不在 enabled() 列表").noneMatch(x -> name.equals(x.getModelName()));

            AiModel reEnabled = modelService.setEnabled(m.getId(), true);
            assertThat(reEnabled.isEnabled()).isTrue();
            assertThat(AiModel.enabled()).as("重新启用后回到列表").anyMatch(x -> name.equals(x.getModelName()));
        } finally {
            cleanup(name);
        }
    }

    @Test
    @DisplayName("可选模型列表：注册表 enabled 模型 + 后端池 default_model 去重合并")
    void availableModelsMergesRegistryAndBackends() {
        String name = "test-model-" + System.nanoTime();
        try {
            modelService.create(name, null, null, null, null, true);
            assertThat(accessRequestService.availableModels())
                    .as("注册表模型必须出现在可选列表").contains(name);
        } finally {
            cleanup(name);
        }
    }

    private void cleanup(String modelName) {
        AiModel m = AiModel.findByModelName(modelName);
        if (m != null) {
            modelService.delete(m.getId());
        }
    }
}