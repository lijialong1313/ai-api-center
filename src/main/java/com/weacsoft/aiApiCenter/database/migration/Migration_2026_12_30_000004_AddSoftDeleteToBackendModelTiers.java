package com.weacsoft.aiApiCenter.database.migration;

import com.weacsoft.jaravel.vendor.migration.Migration;
import com.weacsoft.jaravel.vendor.migration.MigrationAnnotation;
import com.weacsoft.jaravel.vendor.migration.Schema;

/**
 * 兼容已建好的 backend_model_tiers 表补 deleted_at 软删除列（W199，2026-12-30）。
 * <p>
 * BackendModelTier 继承 vendor Model 自带软删除作用域；若表由旧版 000002 迁移创建，
 * 需补该列。{@link Schema#hasColumn} 守卫保证幂等；{@code down()} 留空。
 */
@MigrationAnnotation
public class Migration_2026_12_30_000004_AddSoftDeleteToBackendModelTiers implements Migration {

    @Override
    public void up(Schema schema) {
        if (schema.hasTable("backend_model_tiers")
                && !schema.hasColumn("backend_model_tiers", "deleted_at")) {
            schema.table("backend_model_tiers", table -> table.softDeletes());
        }
    }

    @Override
    public void down(Schema schema) {
        // 留空：避免破坏软删除数据
    }
}
