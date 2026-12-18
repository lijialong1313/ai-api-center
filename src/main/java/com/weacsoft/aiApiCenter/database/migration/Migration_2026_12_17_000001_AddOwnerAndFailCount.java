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
            // owner_id 用 bigInteger：指向 admin_users.id（bigIncrements，BIGINT 列），
            // integer 类型在 MySQL 严格模式下与 JOIN/比较语义存在窄化风险。
            // 列级 .index() 在 vendor 0.1.3 是 no-op（ColumnDefinition 只置标志，
            // Schema.create 只执行 blueprint.indexCommands），故此处不依赖它建索引；
            // 幂等由 hasColumn 守卫保证：owner_id 已存在（含已建索引）时整块跳过。
            schema.table("api_keys", table ->
                    table.bigInteger("owner_id").nullable().index());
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