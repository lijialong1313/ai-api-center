package com.weacsoft.aiApiCenter.database.migration;

import com.weacsoft.jaravel.vendor.migration.Migration;
import com.weacsoft.jaravel.vendor.migration.MigrationAnnotation;
import com.weacsoft.jaravel.vendor.migration.Schema;

/**
 * 第二轮功能底座（四）：请求日志表 {@code request_logs}（需求 6/7 的数据源）。
 * <p>
 * 网关每次准入决策与转发都落一行，管理员按 7 天窗口统计、按 14 天窗口清理。
 * <b>这是全库第一条用量落库</b>——此前一条调用记录都不落（调研结论）。
 * <ul>
 *   <li>{@code api_key_id / owner_id}：归属（需求 6 按用户/Key 聚合）。</li>
 *   <li>{@code session_id}：可空——为空即「不合法请求（不带 session-id 进入排队）」的判定点。</li>
 *   <li>{@code outcome}：ADMITTED / REJECTED / QUEUE_ABANDONED / FORWARD_ERROR。</li>
 *   <li>{@code wait_millis}：从准入决策到放行的等待毫秒（排队耗时）。</li>
 *   <li>{@code exec_millis}：转发到响应体读完的执行毫秒。</li>
 *   <li>{@code abandoned}：是否「排队了但没用」（客户端按 Retry-After 重试后放弃/超时未回来）。</li>
 *   <li>{@code created_at}：清理窗口（14 天）依据。</li>
 * </ul>
 * 不放软删除列：日志表按 created_at 物理清理，软删除反而拖慢清理与聚合。
 */
@MigrationAnnotation
public class Migration_2026_12_17_000004_CreateRequestLogsTable implements Migration {

    static final String TABLE = "request_logs";

    @Override
    public void up(Schema schema) {
        schema.create(TABLE, table -> {
            table.id();
            table.bigInteger("api_key_id").nullable().index();
            table.bigInteger("owner_id").nullable().index();
            table.string("key_hash", 128).nullable();
            table.string("session_id", 128).nullable();
            table.string("outcome", 24).notNull().index();
            table.integer("http_status").nullable();
            table.string("backend_id", 64).nullable();
            table.bigInteger("wait_millis").nullable();
            table.bigInteger("exec_millis").nullable();
            table.booleanColumn("abandoned").notNull().defaultValue(false);
            table.timestamp("created_at").notNull().index();
        });
    }

    @Override
    public void down(Schema schema) {
        schema.dropIfExists(TABLE);
    }
}