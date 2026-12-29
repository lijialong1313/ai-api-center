package com.weacsoft.aiApiCenter.database.migration;

import com.weacsoft.jaravel.vendor.migration.Migration;
import com.weacsoft.jaravel.vendor.migration.MigrationAnnotation;
import com.weacsoft.jaravel.vendor.migration.Schema;

/**
 * 后端模型档位表（W199 上下文档位并发与权限，2026-12-30）。
 * <p>
 * 一台后端（{@code backend_pools}）上同一模型可按不同上下文窗口拆成多条档位，
 * 各自绑定独立的并发配额与 Key 等级门槛：
 * <ul>
 *   <li>{@code backend_id}：后端标识，对齐 {@code backend_pools.backend_id}；</li>
 *   <li>{@code model_name}：模型名（小写归一，匹配时忽略大小写）；</li>
 *   <li>{@code context_length}：该档位上下文窗口（token，&gt;0）；</li>
 *   <li>{@code tier_concurrency}：该档位并发上限（可空=不限）；</li>
 *   <li>{@code min_level}：最低 Key 等级（默认 0）；</li>
 *   <li>{@code enabled}：是否启用（默认 1）。</li>
 * </ul>
 * 唯一约束 {@code (backend_id, model_name, context_length)} 保证同一后端同一模型同一窗口只登记一次。
 * 采用 {@link Schema#hasTable} 守卫，重复执行幂等；{@code down()} 留空避免丢数据。
 */
@MigrationAnnotation
public class Migration_2026_12_30_000002_CreateBackendModelTiers implements Migration {

    static final String TABLE = "backend_model_tiers";

    @Override
    public void up(Schema schema) {
        if (schema.hasTable(TABLE)) {
            return;
        }
        schema.create(TABLE, table -> {
            table.id();
            table.string("backend_id", 255).notNull();
            table.string("model_name", 255).notNull();
            table.integer("context_length").notNull();
            table.integer("tier_concurrency").nullable();
            table.integer("min_level").defaultValue(0);
            table.booleanColumn("enabled").defaultValue(true);
            table.timestamps();
            table.softDeletes();
            table.unique("backend_id", "model_name", "context_length");
        });
    }

    @Override
    public void down(Schema schema) {
        // 留空：删表会丢用户配置的后端档位
    }
}
