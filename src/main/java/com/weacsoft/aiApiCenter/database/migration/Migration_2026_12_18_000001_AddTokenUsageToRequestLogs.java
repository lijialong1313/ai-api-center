package com.weacsoft.aiApiCenter.database.migration;

import com.weacsoft.jaravel.vendor.migration.Migration;
import com.weacsoft.jaravel.vendor.migration.MigrationAnnotation;
import com.weacsoft.jaravel.vendor.migration.Schema;

/**
 * 功能扩展（一）：为 {@code request_logs} 表补 token 用量列。
 * <ul>
 *   <li>{@code prompt_tokens}：上游响应 {@code usage.prompt_tokens}（输入 token 数），
 *       非流式从响应 JSON 解析、流式从最后一块 SSE 的 usage 解析。默认 0。</li>
 *   <li>{@code completion_tokens}：上游响应 {@code usage.completion_tokens}（输出 token 数）。默认 0。</li>
 * </ul>
 * 两列是功能二（每 Key 日 token 配额 + TPM 限速）的数据源：
 * 日配额按当日 request_logs 的 prompt_tokens + completion_tokens 聚合；
 * TPM 限速依赖逐请求 token 解析在准入后即时累计。
 * <p>
 * 用 {@code hasColumn} 守卫，重复启动幂等；补列迁移不做逆向删列
 * （与 {@link Migration_2026_12_17_000001_AddOwnerAndFailCount} 同一约定）。
 */
@MigrationAnnotation
public class Migration_2026_12_18_000001_AddTokenUsageToRequestLogs implements Migration {

    @Override
    public void up(Schema schema) {
        if (schema.hasTable("request_logs") && !schema.hasColumn("request_logs", "prompt_tokens")) {
            schema.table("request_logs", table ->
                    table.integer("prompt_tokens").notNull().defaultValue(0));
        }
        if (schema.hasTable("request_logs") && !schema.hasColumn("request_logs", "completion_tokens")) {
            schema.table("request_logs", table ->
                    table.integer("completion_tokens").notNull().defaultValue(0));
        }
    }

    @Override
    public void down(Schema schema) {
        // 补列迁移不做逆向删列（SQLite 旧版本不支持 DROP COLUMN 的兼容问题）
    }
}