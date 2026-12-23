package com.weacsoft.aiApiCenter.database.migration;

import com.weacsoft.jaravel.vendor.migration.Migration;
import com.weacsoft.jaravel.vendor.migration.MigrationAnnotation;
import com.weacsoft.jaravel.vendor.migration.Schema;

/**
 * 服务商卡片式改造（2026-12-23，参考三张 UI 截图）补列：
 * <ul>
 *   <li>{@code backend_pools.protocol}（VARCHAR 32）——协议/连接方式，当前仅
 *       {@code OpenAI Chat Completions}（与截图一致；其余协议网关尚未实现，先留可配列）；</li>
 *   <li>{@code ai_models.max_output_tokens}（INT）——最大输出 token（截图「最大输出」）；</li>
 *   <li>{@code ai_models.input_types}（VARCHAR 64）——输入类型，逗号分隔
 *       （{@code text} / {@code text,image}，截图「输入」）；</li>
 *   <li>{@code ai_models.reasoning_level}（VARCHAR 32）——推理档位
 *       （off/minimal/low/medium/high/xhigh/max，截图「推理」开关+档位）。</li>
 * </ul>
 * 全部可空列，旧数据零迁移：路由 / 计费对缺失值退化为旧行为。
 * 采用 {@link Schema#hasColumn} 守卫，重复执行幂等；老库换 jar 重启自动补列。
 * <p>
 * {@code down()} 不做删列：SQLite 的 {@code DROP COLUMN} 兼容性差（旧版本不支持），
 * 且这些列留着不影响旧逻辑，按项目惯例留空。
 */
@MigrationAnnotation
public class Migration_2026_12_23_000001_AddProviderCardFields implements Migration {

    static final String BACKENDS = "backend_pools";
    static final String AI_MODELS = "ai_models";

    @Override
    public void up(Schema schema) {
        if (schema.hasTable(BACKENDS)) {
            if (!schema.hasColumn(BACKENDS, "protocol")) {
                schema.table(BACKENDS, table -> table.string("protocol", 32).nullable());
            }
        }
        if (schema.hasTable(AI_MODELS)) {
            if (!schema.hasColumn(AI_MODELS, "max_output_tokens")) {
                schema.table(AI_MODELS, table -> table.integer("max_output_tokens").nullable());
            }
            if (!schema.hasColumn(AI_MODELS, "input_types")) {
                schema.table(AI_MODELS, table -> table.string("input_types", 64).nullable());
            }
            if (!schema.hasColumn(AI_MODELS, "reasoning_level")) {
                schema.table(AI_MODELS, table -> table.string("reasoning_level", 32).nullable());
            }
        }
    }

    @Override
    public void down(Schema schema) {
        // 留空：SQLite DROP COLUMN 兼容性差，且这些列保留不影响旧逻辑
    }
}