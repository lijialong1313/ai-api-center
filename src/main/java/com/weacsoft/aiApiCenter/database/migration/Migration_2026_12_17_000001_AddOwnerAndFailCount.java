package com.weacsoft.aiApiCenter.database.migration;

import com.weacsoft.jaravel.vendor.migration.Migration;
import com.weacsoft.jaravel.vendor.migration.MigrationAnnotation;
import com.weacsoft.jaravel.vendor.migration.Schema;

/**
 * 第二轮功能底座（一）：为既有表补列。
 * <ul>
 *   <li>{@code api_keys.owner_id}：Key 归属的管理员/用户主键（需求 5/8：管理员从用户看其 Key；
 *       用户门户申请批准后把 Key 挂到申请人名下）。可空——历史 Key 与系统 Key 无归属。</li>
 *   <li>{@code admin_users.weight}：用户级调度权重 0-9（需求 8：与 Key 权重相加）。</li>
 *   <li>{@code backend_pools.consecutive_failures}：连续健康检查失败计数（需求 4：
 *       达到 Setting 阈值后自动下线）。</li>
 * </ul>
 * 用 {@code hasColumn} 守卫，重复启动幂等。
 */
@MigrationAnnotation
public class Migration_2026_12_17_000001_AddOwnerAndFailCount implements Migration {

    @Override
    public void up(Schema schema) {
        if (schema.hasTable("api_keys") && !schema.hasColumn("api_keys", "owner_id")) {
            schema.table("api_keys", table ->
                    table.integer("owner_id").nullable().index());
        }
        if (schema.hasTable("admin_users") && !schema.hasColumn("admin_users", "weight")) {
            schema.table("admin_users", table ->
                    table.integer("weight").notNull().defaultValue(1));
        }
        if (schema.hasTable("backend_pools") && !schema.hasColumn("backend_pools", "consecutive_failures")) {
            schema.table("backend_pools", table ->
                    table.integer("consecutive_failures").notNull().defaultValue(0));
        }
    }

    @Override
    public void down(Schema schema) {
        // 补列迁移不做逆向删列（SQLite 不支持 DROP COLUMN 的旧版本兼容问题）
    }
}