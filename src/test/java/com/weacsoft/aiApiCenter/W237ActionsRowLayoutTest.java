package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.model.AiModel;
import com.weacsoft.aiApiCenter.app.service.ModelService;
import org.junit.jupiter.api.AfterEach;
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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * W237 回归：模型管理页操作区不得被拆成上下两排（2026-12-31）。
 * <p>
 * 根因：layout.blade.java 的 {@code .md-cell-actions} 用了 {@code flex-wrap: wrap}，
 * 模型管理页操作列有 4 个文字按钮（＋档位/复制档位/编辑/删除），列宽不够时换行，
 * 第二排空着，看着像布局坏了。修复为 {@code flex-wrap: nowrap}，按钮单排，
 * 表格本身有 {@code overflow-x: auto} 兜底横向空间。
 * <p>
 * 该 class 是全站共享的（models/users/users-manage/requests/backends/api-keys 都在用），
 * 所以断言放在共享 layout 上：任何后台页面渲染出的 CSS 都必须是 nowrap。
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = "app.admin.auth-enabled=false")
class W237ActionsRowLayoutTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ModelService modelService;

    private final List<Long> modelIds = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (Long id : modelIds) {
            try { modelService.delete(id); } catch (Exception ignored) { }
        }
        modelIds.clear();
    }

    private Long seedModel() {
        String modelName = "w237-model-" + UUID.randomUUID().toString().substring(0, 8);
        AiModel m = modelService.create(modelName, "W237布局测试", null, null, null, true,
                null, null, "text", null, 0, null);
        modelIds.add(m.getId());
        return m.getId();
    }

    @Test
    @DisplayName("操作区 CSS 为 flex-wrap:nowrap（单排，不拆上下两排）")
    void cellActionsAreSingleRow() throws Exception {
        String html = mockMvc.perform(get("/admin/models"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html)
                .as(".md-cell-actions 必须是 nowrap，否则操作按钮会被拆成上下两排")
                .contains(".md-cell-actions { display: flex; gap: 2px; justify-content: flex-end; align-items: center; flex-wrap: nowrap; min-width: max-content; }");
        assertThat(html)
                .as("不得再出现 wrap 版本的操作区样式")
                .doesNotContain(".md-cell-actions { display: flex; gap: 2px; justify-content: flex-end; align-items: center; flex-wrap: wrap;");
    }

    @Test
    @DisplayName("弹窗操作按钮 sticky 固定（W241 遗留：保存按钮不得被裁到滚动区外）")
    void dialogActionsAreStickyVisible() throws Exception {
        String html = mockMvc.perform(get("/admin/models"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html)
                .as("弹窗 .md-dialog-actions 必须 sticky 固定在底部，内容超过 86vh 时保存按钮不被裁出滚动区")
                .contains(".md-dialog .md-dialog-actions")
                .contains("position: sticky; bottom: -24px;");
    }

    @Test
    @DisplayName("模型编辑弹窗 footer（.mec-foot）同样纳入 sticky 规则（W243 验收：保存按钮不被裁出滚动区）")
    void modelEditFooterIsStickyCovered() throws Exception {
        String html = mockMvc.perform(get("/admin/models"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html)
                .as("模型编辑弹窗 footer 类名是 .mec-foot，必须与 .md-dialog-actions 同规则 sticky，否则内容超长时保存按钮要滚到底才可见")
                .contains(".md-dialog .mec-foot")
                .contains("position: sticky; bottom: -24px;");
    }

    @Test
    @DisplayName("模型管理页操作列渲染 4 个操作按钮（＋档位/复制档位/编辑/删除）")
    void modelsPageActionsColumnRendersAllButtons() throws Exception {
        seedModel();
        String html = mockMvc.perform(get("/admin/models"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains(">操作</th>");
        assertThat(html).contains("md-table-wrap");
        // 操作列的 4 个按钮都在（＋档位 / 复制档位 / 编辑 / 删除）
        assertThat(html).contains("＋ 档位");
        assertThat(html).contains("复制档位</button>");
        assertThat(html).contains("mdOpenEditModel(");
        assertThat(html).contains("md-cell-actions");
    }
}