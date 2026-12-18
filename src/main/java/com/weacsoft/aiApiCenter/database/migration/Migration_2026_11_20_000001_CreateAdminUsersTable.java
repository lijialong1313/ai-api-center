package com.weacsoft.aiApiCenter.database.migration;

import com.weacsoft.jaravel.vendor.migration.Migration;
import com.weacsoft.jaravel.vendor.migration.MigrationAnnotation;
import com.weacsoft.jaravel.vendor.migration.Schema;

/**
 * 建管理员账号表 {@code admin_users}。
 * <p>
 * 管理员登录走统一身份认证（OAuth2 授权码），本系统不保存口令，因此没有
 * {@code password_hash} 列。{@code staff_no} 为认证系统返回的学工号，是账号的
 * 唯一稳定标识；{@code role} 区分管理员与普通用户。
 */
@MigrationAnnotation
public class Migration_2026_11_20_000001_CreateAdminUsersTable implements Migration {

    static final String TABLE = "admin_users";

    @Override
    public void up(Schema schema) {
        schema.create(TABLE, table -> {
            table.id();
            table.string("staff_no", 64).unique();
            table.string("name", 128).nullable();
            table.string("college", 255).nullable();
            table.string("role_name", 64).nullable();
            table.string("all_roles", 512).nullable();
            table.string("role", 16).notNull().defaultValue("user");
            table.booleanColumn("enabled").notNull().defaultValue(true);
            table.timestamp("last_login_at").nullable();
            table.timestamps();
            // 软删除列：BaseModel 的 softDeleting() 恒为 true，newQuery() 会附加
            // "deleted_at IS NULL"，因此每张继承 BaseModel 的表都必须有这一列。
            table.softDeletes();
            // vendor 0.1.3 的列级 .unique()/.index() 是 no-op（ColumnDefinition 只置标志，
            // Schema.create 只执行 blueprint.indexCommands）。唯一约束与查询索引必须用
            // Blueprint 级方法显式建立，否则 staff_no 既无唯一兜底也无查询索引。
            table.unique("staff_no");
            table.index("role");
        });
    }

    @Override
    public void down(Schema schema) {
        schema.dropIfExists(TABLE);
    }
}
