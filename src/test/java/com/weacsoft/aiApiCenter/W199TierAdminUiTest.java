package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.model.AiModel;
import com.weacsoft.aiApiCenter.app.model.ApiKey;
import com.weacsoft.aiApiCenter.app.model.BackendPool;
import com.weacsoft.aiApiCenter.app.model.BackendModelTier;
import com.weacsoft.aiApiCenter.app.service.ApiKeyService;
import com.weacsoft.aiApiCenter.app.service.BackendModelTierService;
import com.weacsoft.aiApiCenter.app.service.BackendPoolService;
import com.weacsoft.aiApiCenter.app.service.ModelService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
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
 * W199 管理端/用户端页面与路由集成测试（2026-12-30）。
 * <p>
 * 走真实 MockMvc + jaravel 路由管线，覆盖：
 * <ol>
 *   <li>API Key 上下文上限创建/更新/清零；</li>
 *   <li>后端「模型档位与并发」保存、回显与删除（backend_model_tiers）；</li>
 *   <li>模型页复制同名档位、聚合候选确认入库幂等、示例档位幂等不覆盖手工值；</li>
 *   <li>管理端三页渲染新区块，用户端 /portal 只展示可用模型与上下文、无后端/并发/等级等敏感字段。</li>
 * </ol>
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = "app.admin.auth-enabled=false")
class W199TierAdminUiTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ApiKeyService apiKeyService;
    @Autowired
    private BackendPoolService backendPoolService;
    @Autowired
    private BackendModelTierService backendModelTierService;
    @Autowired
    private ModelService modelService;

    private final List<Long> keyIds = new ArrayList<>();
    private final List<Long> backendIds = new ArrayList<>();
    private final List<Long> modelIds = new ArrayList<>();
    private final List<Long> tierIds = new ArrayList<>();

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        for (Long id : tierIds) {
            try { backendModelTierService.deleteTier(id); } catch (Exception ignored) { }
        }
        for (Long id : modelIds) {
            try { modelService.delete(id); } catch (Exception ignored) { }
        }
        for (Long id : backendIds) {
            try { backendPoolService.delete(id); } catch (Exception ignored) { }
        }
        for (Long id : keyIds) {
            try { apiKeyService.delete(id); } catch (Exception ignored) { }
        }
        tierIds.clear();
        modelIds.clear();
        backendIds.clear();
        keyIds.clear();
    }

    @Test
    @DisplayName("API Key 上下文上限：创建指定、更新改值、0 清空为不限")
    void apiKeyMaxContextLengthRoundTrip() throws Exception {
        String label = "w199-key-" + UUID.randomUUID().toString().substring(0, 8);
        String html = mockMvc.perform(post("/admin/api-keys")
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                        .param("label", label)
                        .param("level", "2")
                        .param("concurrency", "1")
                        .param("weight", "1")
                        .param("maxContextLength", "524288"))
                .andExpect(status().is3xxRedirection())
                .andReturn().getResponse().getContentAsString();

        ApiKey key = apiKeyService.list().stream()
                .filter(k -> label.equals(k.getLabel()))
                .findFirst().orElseThrow();
        keyIds.add(key.getId());
        assertThat(key.getMaxContextLength()).isEqualTo(524288);

        String listHtml = mockMvc.perform(get("/admin/api-keys"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(listHtml).contains("512K token").contains("仅管理端可配置");

        mockMvc.perform(post("/admin/api-keys/update")
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(key.getId()))
                        .param("label", label)
                        .param("maxContextLength", "0"))
                .andExpect(status().is3xxRedirection());
        assertThat(apiKeyService.get(key.getId()).getMaxContextLength()).isNull();
    }

    @Test
    @DisplayName("后端模型档位与并发：保存 → 回显 → 删除")
    void backendTierCrud() throws Exception {
        String backendId = "w199-b-" + UUID.randomUUID().toString().substring(0, 8);
        BackendPool pool = backendPoolService.create(backendId, "W199测试后端",
                "http://127.0.0.1:19999/v1", 2, "/health", "test-key", null, 0);
        backendIds.add(pool.getId());

        String modelName = "w199-tier-model";
        mockMvc.perform(post("/admin/backends/tiers/save")
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                        .param("backendId", backendId)
                        .param("modelName", modelName)
                        .param("contextLength", "262144")
                        .param("tierConcurrency", "8")
                        .param("minLevel", "1")
                        .param("enabled", "1"))
                .andDo(org.springframework.test.web.servlet.result.MockMvcResultHandlers.print())
                .andExpect(status().is3xxRedirection());

        List<BackendModelTier> tiers = backendModelTierService.tiersOf(backendId);
        assertThat(tiers).anySatisfy(t -> {
            assertThat(t.getModelName()).isEqualTo(modelName);
            assertThat(t.getContextLength()).isEqualTo(262144);
            assertThat(t.getTierConcurrency()).isEqualTo(8);
            assertThat(t.getMinLevel()).isEqualTo(1);
        });
        tierIds.add(tiers.stream().filter(t -> modelName.equals(t.getModelName())).findFirst().orElseThrow().getId());

        String html = mockMvc.perform(get("/admin/backends"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("模型档位与并发").contains("256K token").contains("8");

        Long tid = tierIds.get(tierIds.size() - 1);
        mockMvc.perform(post("/admin/backends/tiers/delete")
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(tid)))
                .andExpect(status().is3xxRedirection());
        assertThat(backendModelTierService.tiersOf(backendId))
                .noneMatch(t -> modelName.equals(t.getModelName()));
        tierIds.clear();
    }

    @Test
    @DisplayName("模型页：复制同名档位 + 聚合候选确认入库幂等 + 示例档位幂等不覆盖手工值")
    void modelTierDuplicateAggregateAndExamples() throws Exception {
        String baseName = "w199-dup-model";
        AiModel base = modelService.create(baseName, null, 1.0, 2.0, "CNY", true,
                262144, null, "text", null, 0, 4);
        modelIds.add(base.getId());

        mockMvc.perform(post("/admin/models/tiers/duplicate")
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                        .param("id", String.valueOf(base.getId()))
                        .param("contextLength", "524288")
                        .param("minLevel", "2")
                        .param("tierConcurrency", "4"))
                .andExpect(status().is3xxRedirection());
        List<AiModel> dupTiers = modelService.list().stream()
                .filter(m -> baseName.equals(m.getModelName()) && Integer.valueOf(524288).equals(m.getContextLength()))
                .toList();
        assertThat(dupTiers).hasSize(1);
        modelIds.add(dupTiers.get(0).getId());
        assertThat(dupTiers.get(0).getMinLevel()).isEqualTo(2);
        assertThat(dupTiers.get(0).getTierConcurrency()).isEqualTo(4);

        // 聚合候选确认入库（含重复提交，验证幂等）
        String candName = "w199-agg-model";
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/admin/models/aggregate-confirm")
                            .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                            .param("candidateCount", "1")
                            .param("cand_0_selected", "1")
                            .param("cand_0_model", candName)
                            .param("cand_0_ctx", "131072")
                            .param("cand_0_minlevel", "0")
                            .param("cand_0_tiercon", "6"))
                    .andExpect(status().is3xxRedirection());
        }
        List<AiModel> agg = modelService.list().stream().filter(m -> candName.equals(m.getModelName())).toList();
        assertThat(agg).hasSize(1);
        modelIds.add(agg.get(0).getId());
        assertThat(agg.get(0).getTierConcurrency()).isEqualTo(6);

        // 示例档位幂等：调用两次不重复、不覆盖已有 qwen4-35b-a3b 256K 手工并发值
        AiModel manual = modelService.create("qwen4-35b-a3b", null, null, null, null, true,
                262144, null, null, null, 0, 7);
        modelIds.add(manual.getId());
        mockMvc.perform(post("/admin/models/apply-example-tiers")
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)).andExpect(status().is3xxRedirection());
        mockMvc.perform(post("/admin/models/apply-example-tiers")
                        .contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)).andExpect(status().is3xxRedirection());
        assertThat(modelService.list().stream()
                .filter(m -> "qwen4-35b-a3b".equals(m.getModelName()) && Integer.valueOf(262144).equals(m.getContextLength()))
                .count()).isEqualTo(1);
        assertThat(modelService.get(manual.getId()).getTierConcurrency()).isEqualTo(7);
    }

    @Test
    @DisplayName("管理端三页渲染新区块；用户端 /portal 只展示可用模型与上下文、不泄露敏感字段")
    void pagesRenderAndPortalHasNoSensitiveFields() throws Exception {
        String modelsHtml = mockMvc.perform(get("/admin/models"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(modelsHtml).contains("同名模型档位分组").contains("聚合后端模型与示例档位")
                .contains("复制档位").contains("档位并发");

        String backendsHtml = mockMvc.perform(get("/admin/backends"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(backendsHtml).contains("模型档位与并发");

        String keysHtml = mockMvc.perform(get("/admin/api-keys"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(keysHtml).contains("上下文上限").contains("仅管理端可配置");

        String portalHtml = mockMvc.perform(get("/portal"))
                .andDo(org.springframework.test.web.servlet.result.MockMvcResultHandlers.print())
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(portalHtml).contains("可用模型与上下文");
        for (String forbidden : List.of("后端", "并发", "档位", "min_level", "等级", "地址", "配额", "限速")) {
            assertThat(portalHtml).as("portal 不得出现 %s", forbidden).doesNotContain(forbidden);
        }
    }
}
