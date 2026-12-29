package com.weacsoft.aiApiCenter.database.migration;

import com.weacsoft.jaravel.vendor.migration.Migration;
import com.weacsoft.jaravel.vendor.migration.MigrationAnnotation;
import com.weacsoft.jaravel.vendor.migration.Schema;

/**
 * 同模型多上下文档位（2026-12-29，W175）：
 * <ul>
 *   <li>{@code ai_models.min_level}（INT，默认 0）——该档位要求的最低 Key 等级，
 *       数值越大档位越高；默认 0 表示不限制（与既有数据兼容）。</li>
 *   <li>唯一约束从「model_name 单列唯一」改为「(model_name, context_length) 复合唯一」：
 *       同一底层模型允许登记多条不同上下文长度的档位记录。</li>
 * </ul>
 * SQLite 唯一索引对 NULL 视为互异：同名且上下文均为 NULL 的多行不会被 DB 拦下，
 * 由 {@link com.weacsoft.aiApiCenter.app.service.ModelService} 的组合唯一校验兜底。
 * <p>
 * 采用 {@link Schema#hasColumn} 守卫，重复执行幂等；老库换 jar 重启自动补列。
 * 旧单列唯一索引名 {@code ai_models_model_name_unique} 在生产与测试库实测存在，
 * {@code dropIndex} 生成 {@code DROP INDEX IF EXISTS}，重复执行安全。
 * <p>
 * {@code down()} 不做逆向：恢复旧唯一索引前需先确认不存在同模型多档位数据
 * （否则建唯一索引会失败），留空更安全。
 */
@MigrationAnnotation
public class Migration_2026_12_29_000001_AddModelTierMinLevel implements Migration {

    static final String AI_MODELS = "ai_models";
    static final String OLD_UNIQUE_INDEX = "ai_models_model_name_unique";

    @Override
    public void up(Schema schema) {
        if (!schema.hasTable(AI_MODELS)) {
            return;
        }
        schema.table(AI_MODELS, table -> {
            // 补列（幂等守卫在 Schema 层：列已存在则不重复添加）
            if (!schema.hasColumn(AI_MODELS, "min_level")) {
                table.integer("min_level").notNull().defaultValue(0);
            }
            // 唯一约束从 model_name 单列唯一改为 (model_name, context_length) 复合唯一
            table.dropIndex(OLD_UNIQUE_INDEX);
            table.unique("model_name", "context_length");
        });
    }

    @Override
    public void down(Schema schema) {
        // 留空：恢复旧单列唯一索引前需先确认不存在同模型多档位数据
    }
}
