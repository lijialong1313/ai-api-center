package com.weacsoft.aiApiCenter.database.migration;

import com.weacsoft.jaravel.vendor.migration.Migration;
import com.weacsoft.jaravel.vendor.migration.MigrationAnnotation;
import com.weacsoft.jaravel.vendor.migration.Schema;

/**
 * 档位并发配额（2026-12-29，W176 上下文换并发）：
 * <ul>
 *   <li>{@code ai_models.tier_concurrency}（INT，可空）——该「上下文档位」允许的同时请求数。
 *       上下文窗口调小 → KV cache 显存占用小 → 该档位并发配额可更高；null=未设置，
 *       回退后端自身容量（不启用档位配额，保持 W175 行为）。</li>
 * </ul>
 * 准入调度按命中档位的该配额分配并发名额（小上下文档多放、大上下文档少放）。
 * 上游 vLLM 的 max-num-seqs 是启动参数，中间件改不了；本字段只控中间件侧准入名额。
 * <p>
 * 采用 {@link Schema#hasColumn} 守卫，重复执行幂等；老库换 jar 重启自动补列。
 * {@code down()} 不做逆向（删列可能丢数据），留空更安全。
 */
@MigrationAnnotation
public class Migration_2026_12_29_000002_AddTierConcurrency implements Migration {

    static final String AI_MODELS = "ai_models";

    @Override
    public void up(Schema schema) {
        if (!schema.hasTable(AI_MODELS)) {
            return;
        }
        schema.table(AI_MODELS, table -> {
            if (!schema.hasColumn(AI_MODELS, "tier_concurrency")) {
                // 可空：null=未设置，回退后端容量。vendor 的 integer() 默认 NOT NULL，必须显式 nullable()
                table.integer("tier_concurrency").nullable();
            }
        });
    }

    @Override
    public void down(Schema schema) {
        // 留空：删列可能丢用户配置的档位并发配额
    }
}
