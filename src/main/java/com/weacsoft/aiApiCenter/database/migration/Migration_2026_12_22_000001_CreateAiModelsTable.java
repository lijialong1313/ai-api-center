package com.weacsoft.aiApiCenter.database.migration;

import com.weacsoft.jaravel.vendor.migration.Migration;
import com.weacsoft.jaravel.vendor.migration.MigrationAnnotation;
import com.weacsoft.jaravel.vendor.migration.Schema;

/**
 * 建模型注册表 {@code ai_models}：模型管理 / 定价 / 计费 / 用量统计的核心实体。
 * <p>
 * 以「模型名」为唯一键登记每个模型，承载计费单价（每百万 prompt / completion token）
 * 与路由开关。计费口径见 {@link com.weacsoft.aiApiCenter.app.model.AiModel#computeCost}。
 * <p>
 * {@code prompt_price_per_m} / {@code completion_price_per_m} 用 {@code REAL}
 * （SQLite 浮点列）；单价为 {@code NULL} 表示未定价：照常记 token 用量、费用按 0 计。
 * 建表走方言感知的 {@link Schema#createIfAbsent}，重复启动不报错。
 */
@MigrationAnnotation
public class Migration_2026_12_22_000001_CreateAiModelsTable implements Migration {

    static final String TABLE = "ai_models";

    @Override
    public void up(Schema schema) {
        schema.createIfAbsent(TABLE, table -> {
            table.id();
            table.string("model_name", 191).notNull();
            table.string("display_name", 191).nullable();
            table.doubleColumn("prompt_price_per_m").nullable();
            table.doubleColumn("completion_price_per_m").nullable();
            table.string("currency", 8).nullable();
            table.integer("context_length").nullable();
            table.booleanColumn("enabled").notNull().defaultValue(true);
            table.string("created_at", 32).nullable();
            table.string("updated_at", 32).nullable();
            table.softDeletes();
            // vendor 列级 .unique()/.index() 是 no-op：model_name 是唯一键，
            // 必须 Blueprint 级建唯一索引（同 backend_pools 的 backend_id 约定）。
            table.index("model_name");
            table.unique("model_name");
        });
    }

    @Override
    public void down(Schema schema) {
        schema.dropIfExists(TABLE);
    }
}