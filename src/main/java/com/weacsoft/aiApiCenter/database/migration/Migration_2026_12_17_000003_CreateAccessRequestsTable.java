package com.weacsoft.aiApiCenter.database.migration;

import com.weacsoft.jaravel.vendor.migration.Migration;
import com.weacsoft.jaravel.vendor.migration.MigrationAnnotation;
import com.weacsoft.jaravel.vendor.migration.Schema;

/**
 * 第二轮功能底座（三）：访问申请表 {@code access_requests}（需求 2/5）。
 * <p>
 * 普通用户（admin_users.role=user）登录后提交申请：选择要用的模型 + 填写用途。
 * 管理员批准后才生成 API Key 挂到申请人名下（api_keys.owner_id）。
 * <ul>
 *   <li>{@code user_id}：申请人（admin_users.id）。</li>
 *   <li>{@code model}：申请使用的模型名（只允许选模型，需求 2）。</li>
 *   <li>{@code purpose}：用途说明（需求 5：管理员从用户看到用途）。</li>
 *   <li>{@code status}：PENDING / APPROVED / REJECTED。</li>
 *   <li>{@code api_key_id}：批准后生成的 Key 主键（驳回为 null）。</li>
 *   <li>{@code reviewed_by / reviewed_at / review_note}：审批留痕。</li>
 * </ul>
 */
@MigrationAnnotation
public class Migration_2026_12_17_000003_CreateAccessRequestsTable implements Migration {

    static final String TABLE = "access_requests";

    @Override
    public void up(Schema schema) {
        schema.create(TABLE, table -> {
            table.id();
            table.bigInteger("user_id").notNull().index();
            table.string("model", 128).notNull();
            table.text("purpose").nullable();
            table.string("status", 16).notNull().defaultValue("PENDING").index();
            table.bigInteger("api_key_id").nullable();
            table.bigInteger("reviewed_by").nullable();
            table.timestamp("reviewed_at").nullable();
            table.string("review_note", 255).nullable();
            table.timestamps();
            table.softDeletes();
            // vendor 列级 .index() 是 no-op（ColumnDefinition 只置标志，Schema.create 只执行
            // blueprint.indexCommands）。按 user_id / status 聚合查询必须 Blueprint 级建索引。
            // user_id 用 bigInteger：指向 admin_users.id（bigIncrements，BIGINT 列），
            // integer 类型在 MySQL 严格模式下与 JOIN/比较语义存在窄化风险。
            table.index("user_id");
            table.index("status");
        });
    }

    @Override
    public void down(Schema schema) {
        schema.dropIfExists(TABLE);
    }
}