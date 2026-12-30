package com.weacsoft.aiApiCenter.database.migration;

import com.weacsoft.jaravel.vendor.migration.Migration;
import com.weacsoft.jaravel.vendor.migration.MigrationAnnotation;
import com.weacsoft.jaravel.vendor.migration.Schema;

/**
 * API Key 上下文上限（W199 上下文档位并发与权限，2026-12-30）：
 * {@code api_keys.max_context_length}（INT，可空）——该 Key 可见模型的最大上下文窗口。
 * {@code null} 或 {@code <= 0} 表示不限；正数时 /v1/models 与选档只暴露
 * {@code context_length <= max_context_length} 的档位。
 * <p>
 * 采用 {@link Schema#hasColumn} 守卫，重复执行幂等；{@code down()} 留空避免丢数据。
 */
@MigrationAnnotation
public class Migration_2026_12_30_000001_AddMaxContextToApiKeys implements Migration {

    static final String API_KEYS = "api_keys";

    @Override
    public void up(Schema schema) {
        if (!schema.hasTable(API_KEYS)) {
            return;
        }
        schema.table(API_KEYS, table -> {
            if (!schema.hasColumn(API_KEYS, "max_context_length")) {
                // vendor integer() 默认 NOT NULL，必须显式 nullable()
                table.integer("max_context_length").nullable();
            }
        });
    }

    @Override
    public void down(Schema schema) {
        // 留空：删列可能丢用户配置的 Key 上下文上限
    }
}
