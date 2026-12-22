package com.weacsoft.aiApiCenter.database.migration;

import com.weacsoft.jaravel.vendor.migration.Migration;
import com.weacsoft.jaravel.vendor.migration.MigrationAnnotation;
import com.weacsoft.jaravel.vendor.migration.Schema;

/**
 * 为 {@code backend_pools} 增加「多模型承载」与「上下文长度」两列，并扩展
 * {@code backend_pools} 之外的计费落点：
 * <ul>
 *   <li>{@code models_json}（TEXT）——该后端承载的模型清单（JSON 字符串数组），
 *       按模型路由据此筛选后端；</li>
 *   <li>{@code context_length}（INT）——该后端上下文长度（token），健康探测可回填；</li>
 *   <li>{@code request_logs.model}（VARCHAR）——请求命中的模型名（计费用）；</li>
 *   <li>{@code request_logs.cost}（REAL）——该请求费用（未定价记 0）。</li>
 * </ul>
 * 全部为可空列，旧数据零迁移：路由 / 计费对缺失值退化为「不限模型 / 0 费用」。
 * 采用 {@link Schema#hasColumn} 守卫，重复执行幂等。
 * <p>
 * {@code down()} 不做删列：SQLite 的 {@code DROP COLUMN} 兼容性差（旧版本不支持），
 * 且这些列留着不影响旧逻辑，按项目惯例留空。
 */
@MigrationAnnotation
public class Migration_2026_12_22_000002_AddModelRoutingAndCost implements Migration {

    static final String BACKENDS = "backend_pools";
    static final String REQUEST_LOGS = "request_logs";

    @Override
    public void up(Schema schema) {
        if (schema.hasTable(BACKENDS)) {
            if (!schema.hasColumn(BACKENDS, "models_json")) {
                schema.table(BACKENDS, table -> table.text("models_json").nullable());
            }
            if (!schema.hasColumn(BACKENDS, "context_length")) {
                schema.table(BACKENDS, table -> table.integer("context_length").nullable());
            }
        }
        if (schema.hasTable(REQUEST_LOGS)) {
            if (!schema.hasColumn(REQUEST_LOGS, "model")) {
                schema.table(REQUEST_LOGS, table -> table.string("model", 191).nullable());
            }
            if (!schema.hasColumn(REQUEST_LOGS, "cost")) {
                schema.table(REQUEST_LOGS, table -> table.doubleColumn("cost").nullable());
            }
        }
    }

    @Override
    public void down(Schema schema) {
        // 留空：SQLite DROP COLUMN 兼容性差，且这些列保留不影响旧逻辑
    }
}