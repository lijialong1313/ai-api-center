package com.weacsoft.aiApiCenter.database.migration;

import com.weacsoft.jaravel.vendor.migration.Migration;
import com.weacsoft.jaravel.vendor.migration.MigrationAnnotation;
import com.weacsoft.jaravel.vendor.migration.Schema;

/**
 * 第二轮功能底座（二）：系统设置表 {@code settings}（需求 4 等用 Setting 控制阈值）。
 * <p>
 * 键值对 + 可选分组/描述。管理员在后台「系统设置」页维护；服务层带缓存读取。
 * <b>必须带软删除列</b>：jaravel 0.1.3 的 BaseModel.softDeleting() 恒为 true，
 * 所有查询自动注入 deleted_at IS NULL，缺列会导致每次读写报 no such column。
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
            // jaravel 软删除默认启用：每张继承 BaseModel 的表都必须有这一列
            table.softDeletes();
            // vendor 列级 .unique() 是 no-op：settings.key 是配置查找键，必须 Blueprint 级建唯一索引。
            table.unique("key");
        });
    }

    @Override
    public void down(Schema schema) {
        schema.dropIfExists(TABLE);
    }
}