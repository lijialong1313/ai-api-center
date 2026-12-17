package com.weacsoft.aiApiCenter.database.migration;

import com.weacsoft.jaravel.vendor.migration.Migration;
import com.weacsoft.jaravel.vendor.migration.MigrationAnnotation;
import com.weacsoft.jaravel.vendor.migration.Schema;

/**
 * 第二轮功能底座（二）：系统设置表 {@code settings}（需求 4 等用 Setting 控制阈值）。
 * <p>
 * 键值对 + 可选分组/描述。管理员在后台「系统设置」页维护；服务层带缓存读取。
 * 不放软删除列（设置项无删除审计价值，直接物理删）。
 */
@MigrationAnnotation
public class Migration_2026_12_17_000002_CreateSettingsTable implements Migration {

    static final String TABLE = "settings";

    @Override
    public void up(Schema schema) {
        schema.create(TABLE, table -> {
            table.id();
            table.string("key", 128).unique().notNull();
            table.text("value").nullable();
            table.string("group", 64).nullable();
            table.string("description", 255).nullable();
            table.timestamps();
        });
    }

    @Override
    public void down(Schema schema) {
        schema.dropIfExists(TABLE);
    }
}