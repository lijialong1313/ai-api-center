package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.model.AiModel;
import com.weacsoft.aiApiCenter.app.service.ModelService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 同模型多上下文档位 + Key 等级选档测试（W175，2026-12-29）。
 * <p>
 * 覆盖：同一 model_name 不同 context_length 可并存登记；(model_name, context_length)
 * 组合唯一（重名拒绝）；min_level 落库与按等级选档（selectTier 取满足等级的最大上下文档、
 * 等级不足返回 null）；禁用档不参与选档。
 */
@SpringBootTest
@org.springframework.test.context.ActiveProfiles("test")
class ModelTierTest {

    @Autowired
    private ModelService modelService;

    @Test
    @DisplayName("同模型名不同上下文长度可并存；同组合重名拒绝")
    void sameModelDifferentContextAllowed() {
        String base = "tier-" + System.nanoTime();
        String name = base + "-model";
        List<Long> ids = new ArrayList<>();
        try {
            AiModel a = modelService.create(name, "档A", 1.0, 2.0, "CNY", true, 131072, 4096, "text", "off", 0);
            AiModel b = modelService.create(name, "档B", 2.0, 4.0, "CNY", true, 262144, 8192, "text", "off", 1);
            ids.add(a.getId());
            ids.add(b.getId());
            assertThat(a.getContextLength()).isEqualTo(131072);
            assertThat(b.getContextLength()).isEqualTo(262144);

            // 同组合（同名 + 同上下文）重名拒绝
            assertThatThrownBy(() -> modelService.create(name, "档C", null, null, null, true, 131072, null, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("模型已存在");
        } finally {
            cleanupByName(name, ids);
        }
    }

    @Test
    @DisplayName("min_level 落库；selectTier 按等级选最大上下文档，等级不足返回 null")
    void selectTierPicksMaxContextWithinLevel() {
        String base = "tier-" + System.nanoTime();
        String name = base + "-model";
        List<Long> ids = new ArrayList<>();
        try {
            // 档1：min_level=0，ctx=131072；档2：min_level=1，ctx=262144；档3：min_level=2，ctx=524288
            AiModel t1 = modelService.create(name, "档1", null, null, null, true, 131072, null, "text", "off", 0);
            AiModel t2 = modelService.create(name, "档2", null, null, null, true, 262144, null, "text", "off", 1);
            AiModel t3 = modelService.create(name, "档3", null, null, null, true, 524288, null, "text", "off", 2);
            ids.add(t1.getId());
            ids.add(t2.getId());
            ids.add(t3.getId());

            // level=0：只有档1 满足 → 选档1
            AiModel pick0 = modelService.selectTier(name, 0);
            assertThat(pick0).isNotNull();
            assertThat(pick0.getId()).isEqualTo(t1.getId());

            // level=1：档1、档2 满足 → 选上下文最大的档2
            AiModel pick1 = modelService.selectTier(name, 1);
            assertThat(pick1).isNotNull();
            assertThat(pick1.getId()).isEqualTo(t2.getId());

            // level=2：三档都满足 → 选上下文最大的档3
            AiModel pick2 = modelService.selectTier(name, 2);
            assertThat(pick2).isNotNull();
            assertThat(pick2.getId()).isEqualTo(t3.getId());

            // 大小写不敏感
            assertThat(modelService.selectTier(name.toUpperCase(), 2)).isNotNull();
            assertThat(modelService.selectTier(name.toUpperCase(), 2).getId()).isEqualTo(t3.getId());
        } finally {
            cleanupByName(name, ids);
        }
    }

    @Test
    @DisplayName("selectTier：无匹配（未登记 / 等级不足 / 全部禁用）返回 null")
    void selectTierReturnsNullWhenNoMatch() {
        String base = "tier-" + System.nanoTime();
        String name = base + "-model";
        List<Long> ids = new ArrayList<>();
        try {
            AiModel t = modelService.create(name, "档", null, null, null, true, 131072, null, "text", "off", 1);
            ids.add(t.getId());

            // 等级不足（level=0 < min_level=1）
            assertThat(modelService.selectTier(name, 0)).isNull();
            // 未登记模型
            assertThat(modelService.selectTier(base + "-nonexistent", 9)).isNull();
            // 全部禁用
            modelService.setEnabled(t.getId(), false);
            assertThat(modelService.selectTier(name, 9)).isNull();
        } finally {
            cleanupByName(name, ids);
        }
    }

    @Test
    @DisplayName("update 改 contextLength 触发组合唯一校验：与其他档冲突拒绝")
    void updateContextRejectsTierConflict() {
        String base = "tier-" + System.nanoTime();
        String name = base + "-model";
        List<Long> ids = new ArrayList<>();
        try {
            AiModel a = modelService.create(name, "档A", null, null, null, true, 131072, null, "text", "off", 0);
            AiModel b = modelService.create(name, "档B", null, null, null, true, 262144, null, "text", "off", 1);
            ids.add(a.getId());
            ids.add(b.getId());

            // 把档A 上下文改成档B 的 262144 → 组合冲突拒绝
            assertThatThrownBy(() -> modelService.update(a.getId(), null, null, null, null, 262144, null, null, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("模型已存在");

            // 改成不冲突的 196608 → 成功
            AiModel updated = modelService.update(a.getId(), null, null, null, null, 196608, null, null, null, null, null);
            assertThat(updated).isNotNull();
            assertThat(updated.getContextLength()).isEqualTo(196608);
        } finally {
            cleanupByName(name, ids);
        }
    }

    /** 按模型名（大小写不敏感）删掉该名下所有档位记录。 */
    private void cleanupByName(String modelName, List<Long> ids) {
        for (Long id : ids) {
            modelService.delete(id);
        }
        String target = modelName.trim();
        for (AiModel m : new ArrayList<>(AiModel.all())) {
            if (m.getModelName() != null && m.getModelName().trim().equalsIgnoreCase(target)) {
                modelService.delete(m.getId());
            }
        }
    }
}
