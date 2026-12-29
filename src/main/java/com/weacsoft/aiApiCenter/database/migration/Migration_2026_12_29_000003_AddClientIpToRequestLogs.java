package com.weacsoft.aiApiCenter.database.migration;

import com.weacsoft.jaravel.vendor.migration.Migration;
import com.weacsoft.jaravel.vendor.migration.MigrationAnnotation;
import com.weacsoft.jaravel.vendor.migration.Schema;

/**
 * W181（调用流水与使用记录）：为 {@code request_logs} 表补 {@code client_ip} 列。
 * <p>
 * 来源 IP 在网关入口解析（{@code X-Forwarded-For} 最左 token → {@code X-Real-IP} →
 * {@code remoteAddr}），随每行请求日志落库，供后台「调用流水」页按 Key 展示逐条
 * 明细（时间/模型/用量/耗时/状态/来源 IP）。可空：历史行与解析失败的行为 null，
 * 页面显示「—」。
 * <p>
 * 用 {@code hasColumn} 守卫，重复启动幂等；补列迁移不做逆向删列
 * （与 {@link Migration_2026_12_18_000001_AddTokenUsageToRequestLogs} 同一约定）。
 */
@MigrationAnnotation
public class Migration_2026_12_29_000003_AddClientIpToRequestLogs implements Migration {

    @Override
    public void up(Schema schema) {
        if (schema.hasTable("request_logs") && !schema.hasColumn("request_logs", "client_ip")) {
            schema.table("request_logs", table ->
                    table.string("client_ip", 64).nullable());
        }
    }

    @Override
    public void down(Schema schema) {
        // 补列迁移不做逆向删列（SQLite 旧版本不支持 DROP COLUMN 的兼容问题）
    }
}