package com.weacsoft.aiApiCenter.database.migration;

import com.weacsoft.jaravel.vendor.migration.Migration;
import com.weacsoft.jaravel.vendor.migration.MigrationAnnotation;
import com.weacsoft.jaravel.vendor.migration.Schema;

/**
 * 功能扩展（二）：为 {@code api_keys} 表补配额与限速列。
 * <ul>
 *   <li>{@code quota_tokens}：每 Key 日 token 配额（prompt + completion 合计），
 *       0 = 不限。超限返回 429 + Retry-After。</li>
 *   <li>{@code rpm_limit}：每分钟请求数上限（Requests Per Minute），0 = 不限。</li>
 *   <li>{@code tpm_limit}：每分钟 token 数上限（Tokens Per Minute），0 = 不限。</li>
 * </ul>
 * 三列均默认 0（不限），旧 Key 行为不变。限速检查在准入之后、转发之前执行，
 * 不占准入槽位（与 {@code AdmissionScheduler.decide} 的放行语义正交）。
 * <p>
 * 用 {@code hasColumn} 守卫，重复启动幂等；补列迁移不做逆向删列
 * （与 {@link Migration_2026_12_18_000001_AddTokenUsageToRequestLogs} 同一约定）。
 */
@MigrationAnnotation
public class Migration_2026_12_18_000002_AddQuotaAndRateLimitToApiKeys implements Migration {

    @Override
    public void up(Schema schema) {
        if (schema.hasTable("api_keys") && !schema.hasColumn("api_keys", "quota_tokens")) {
            schema.table("api_keys", table ->
                    table.integer("quota_tokens").notNull().defaultValue(0));
        }
        if (schema.hasTable("api_keys") && !schema.hasColumn("api_keys", "rpm_limit")) {
            schema.table("api_keys", table ->
                    table.integer("rpm_limit").notNull().defaultValue(0));
        }
        if (schema.hasTable("api_keys") && !schema.hasColumn("api_keys", "tpm_limit")) {
            schema.table("api_keys", table ->
                    table.integer("tpm_limit").notNull().defaultValue(0));
        }
    }

    @Override
    public void down(Schema schema) {
        // 补列迁移不做逆向删列（SQLite 旧版本不支持 DROP COLUMN 的兼容问题）
    }
}