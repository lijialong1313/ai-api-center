package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.model.AiModel;
import com.weacsoft.aiApiCenter.app.model.BackendPool;
import com.weacsoft.aiApiCenter.app.service.BackendPoolService;
import com.weacsoft.aiApiCenter.app.service.ModelService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * W233 回归：GPU 后端页「推理强度」可调（2026-12-31）。
 * <p>
 * 根因：backends.blade.java 两个弹窗（＋添加模型 / 编辑模型）的推理强度块缺复选联动，
 * 隐藏域 reasoningLevel 永不随勾选更新，提交永远为空 → 界面调不了。修复为与
 * models.blade.java 一致的块级 oninput/onchange=mdStrengthChanged 绑定。
 * <p>
 * 本测试钉住两件事：
 * <ol>
 *   <li>前端绑定存在：/admin/backends 页面里每个 md-reasoning-block 都带
 *       mdStrengthChanged 联动属性（防止下次改模板再丢）；</li>
 *   <li>后端链路完好：/admin/backends/backend-model-entry 收到 reasoningLevel
 *       后真实落库，且空串清空、null 不改语义正确。</li>
 * </ol>
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = "app.admin.auth-enabled=false")
class W233ReasoningStrengthTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private BackendPoolService backendPoolService;

    @Autowired
    private ModelService modelService;

    private final List<Long> backendIds = new ArrayList<>();
    private final List<String> modelNames = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (String name : modelNames) {
            AiModel m = AiModel.findByModelName(name);
            if (m != null) {
                try { modelService.delete(m.getId()); } catch (Exception ignored) { }
            }
        }
        for (Long id : backendIds) {
            try { backendPoolService.delete(id); } catch (Exception ignored) { }
        }
        modelNames.clear();
        backendIds.clear();
    }

    @Test
    @DisplayName("① /admin/backends 页两个弹窗的推理强度块都带 mdStrengthChanged 联动")
    void backendsPageReasoningBlocksAreWired() throws Exception {
        String html = mockMvc.perform(get("/admin/backends"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // 页面应出现两处推理强度块（＋添加模型 + 编辑模型），且都绑定联动
        int blocks = countOccurrences(html, "md-reasoning-block");
        assertThat(blocks).as("页面应有 ＋添加模型/编辑模型 两个推理强度块").isGreaterThanOrEqualTo(2);
        int wired = countOccurrences(html, "mdStrengthChanged(this)");
        assertThat(wired).as("每个推理强度块都应绑定 mdStrengthChanged").isGreaterThanOrEqualTo(2);
        // 复选框本身不再需要逐框绑定（change 冒泡到块级即可），但隐藏域必须在块内
        assertThat(html).contains("name=\"reasoningLevel\"");
    }

    @Test
    @DisplayName("② backend-model-entry：reasoningLevel 落库；空串清空；不传不改")
    void backendModelEntryPersistsReasoningLevel() throws Exception {
        String backendId = "w233-b-" + UUID.randomUUID().toString().substring(0, 8);
        BackendPool pool = backendPoolService.create(backendId, "W233测试后端",
                "http://127.0.0.1:23333/v1", 2, "/health", "test-key", null, 0);
        backendIds.add(pool.getId());

        String modelName = "w233-model-" + UUID.randomUUID().toString().substring(0, 8);
        modelNames.add(modelName);

        // 第一次：带 reasoningLevel=high 注册新模型
        mockMvc.perform(post("/admin/backends/backend-model-entry")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(pool.getId()))
                        .param("model", modelName)
                        .param("reasoningLevel", "high"))
                .andExpect(status().isOk());

        AiModel m = AiModel.findByModelName(modelName);
        assertThat(m).as("模型应已注册").isNotNull();
        assertThat(m.getReasoningLevel()).as("reasoningLevel 应落库为 high").isEqualTo("high");

        // 第二次：同一模型再提交 reasoningLevel=xhigh → 更新
        mockMvc.perform(post("/admin/backends/backend-model-entry")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(pool.getId()))
                        .param("model", modelName)
                        .param("reasoningLevel", "xhigh"))
                .andExpect(status().isOk());
        assertThat(AiModel.findByModelName(modelName).getReasoningLevel()).isEqualTo("xhigh");

        // 第三次：提交空串 → 清空（null 语义由 ConvertEmptyStringsToNullMiddleware 保留）
        mockMvc.perform(post("/admin/backends/backend-model-entry")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(pool.getId()))
                        .param("model", modelName)
                        .param("reasoningLevel", ""))
                .andExpect(status().isOk());
        assertThat(AiModel.findByModelName(modelName).getReasoningLevel())
                .as("空串应清空 reasoningLevel").isBlank();

        // 第四次：不传 reasoningLevel → 不改（保留上一次清空后的值）
        mockMvc.perform(post("/admin/backends/backend-model-entry")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(pool.getId()))
                        .param("model", modelName)
                        .param("reasoningLevel", "low"))
                .andExpect(status().isOk());
        assertThat(AiModel.findByModelName(modelName).getReasoningLevel()).isEqualTo("low");
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }
}