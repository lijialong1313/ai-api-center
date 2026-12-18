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
 * <b>必须带软删除列</b>：jaravel 0.1.3 的 BaseModel.softDeleting() 恒为 true，
 * 查询/插入自动涉及 deleted_at，缺列会导致每次落库与统计报 no such column。
 * 清理走物理 delete（purgeExpired），软删除列仅作 ORM 兼容。
 */
@MigrationAnnotation
public class Migration_2026_12_17_000004_CreateRequestLogsTable implements Migration {

    static final String TABLE = "request_logs";

    @Override
    public void up(Schema schema) {
        schema.create(TABLE, table -> {
            table.id();
            table.bigInteger("api_key_id").nullable();
            table.bigInteger("owner_id").nullable();
            table.string("key_hash", 128).nullable();
            table.string("session_id", 128).nullable();
            table.string("outcome", 24).notNull().index();
            table.integer("http_status").nullable();
            table.string("backend_id", 64).nullable();
            table.bigInteger("wait_millis").nullable();
            table.bigInteger("exec_millis").nullable();
            table.booleanColumn("abandoned").notNull().defaultValue(false);
            // timestamps() 提供 created_at + updated_at：软删除的 UPDATE 会同时写
            // deleted_at 与 updated_at（BaseModel.softDelete 字节码证实），缺 updated_at
            // 会让 purgeExpired 的 UPDATE 报 no such column: updated_at。
            table.timestamps();
            // jaravel 软删除默认启用：每张继承 BaseModel 的表都必须有这一列
            table.softDeletes();
            table.index("created_at");
            // vendor 列级 .index() 是 no-op。按 api_key_id/owner_id/outcome 聚合统计（需求 6）
            // 必须 Blueprint 级建索引，否则每轮 stats() 全表扫描。
            // owner_id 另为 BigInteger：指向 admin_users.id（bigIncrements，BIGINT 列），
            // integer 类型在 MySQL 严格模式下与 JOIN/比较语义存在窄化风险。
            table.index("api_key_id");
            table.index("owner_id");
            table.index("outcome");
        });
    }

    @Override
    public void down(Schema schema) {
        schema.dropIfExists(TABLE);
    }
}
