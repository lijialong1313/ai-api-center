package com.weacsoft.aiApiCenter.database.migration;

import com.weacsoft.jaravel.vendor.database.JdbcExecutor;
import com.weacsoft.jaravel.vendor.migration.Migration;
import com.weacsoft.jaravel.vendor.migration.MigrationAnnotation;
import com.weacsoft.jaravel.vendor.migration.Schema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 放开 {@code ai_models.model_name} 单列唯一约束（W199 上下文档位并发与权限，2026-12-30）。
 * <p>
 * W175 起同一底层模型可按不同 {@code context_length} 登记多条档位记录，因此唯一键须从
 * {@code (model_name)} 放宽为 {@code (model_name, context_length)}。
 * <ul>
 *   <li>若旧表存在单列 {@code UNIQUE(model_name)}（命名索引或 SQLite 内嵌约束）：
 *       优先删除命名唯一索引；内嵌约束无法直接 DROP INDEX，则<b>重建表保数据</b>
 *       （CREATE 新表 → INSERT SELECT 全量列 → DROP 旧表 → RENAME → 恢复索引）。</li>
 *   <li>若本来无单列唯一约束：只补复合唯一索引，不动表数据。</li>
 *   <li>重复执行幂等；{@code down()} 留空避免合并已有档位时丢数据。</li>
 * </ul>
 */
@MigrationAnnotation
public class Migration_2026_12_30_000003_RelaxAiModelsUniqueName implements Migration {

    private static final Logger log = LoggerFactory.getLogger(Migration_2026_12_30_000003_RelaxAiModelsUniqueName.class);

    private static final String TABLE = "ai_models";
    private static final String OLD_INDEX = "ai_models_model_name_unique";
    private static final String NEW_INDEX = "ai_models_model_name_context_length_unique";
    private static final String TMP_TABLE = "ai_models_w199_rebuild";

    @Override
    public void up(Schema schema) {
        if (!schema.hasTable(TABLE)) {
            return;
        }
        JdbcExecutor jdbc = jdbcOf(schema);
        if (jdbc == null || jdbc.getDataSource() == null) {
            // 捕获型 Schema（如只生成 SQL 的离线场景）：无真实连接可判索引
            return;
        }
        try (Connection conn = jdbc.getDataSource().getConnection()) {
            String product = conn.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT);
            if (product.contains("sqlite")) {
                migrateSqlite(conn);
            } else if (product.contains("mysql") || product.contains("mariadb")) {
                migrateMysql(conn);
            } else {
                dropIndexQuiet(conn, "DROP INDEX IF EXISTS " + quote(OLD_INDEX));
                createCompositeUniqueQuiet(conn,
                        "CREATE UNIQUE INDEX IF NOT EXISTS " + quote(NEW_INDEX)
                                + " ON " + quote(TABLE) + " (model_name, context_length)");
            }
            // W216 P3-7：建复合唯一索引前先盘点重复 (model_name, context_length) 组合，
            // 若有重复提前 warn，避免 createCompositeUniqueQuiet 静默吞掉「重复导致建索引失败」。
            warnIfDuplicateTiers(conn);
        } catch (SQLException e) {
            throw new RuntimeException("W199 放宽 ai_models 唯一约束失败", e);
        }
    }

    @Override
    public void down(Schema schema) {
        // 留空：多档位已存在时回退单列唯一会丢数据
    }

    /** 通过 vendor Schema 的私有 jdbc 字段拿到真实数据源（迁移由反射构造，无 Spring DI） */
    private static JdbcExecutor jdbcOf(Schema schema) {
        try {
            Field field = Schema.class.getDeclaredField("jdbc");
            field.setAccessible(true);
            Object value = field.get(schema);
            return value instanceof JdbcExecutor executor ? executor : null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            log.warn("[w199] 无法读取迁移数据源，跳过唯一约束调整: {}", e.getMessage());
            return null;
        }
    }

    private static String quote(String identifier) {
        return "\"" + identifier + "\"";
    }

    private void migrateSqlite(Connection conn) throws SQLException {
        // 1) 读取所有用户创建过的索引（sqlite_autoindex_* 的 sql 为 NULL，单独处理）
        List<String> indexSqls = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT name, sql FROM sqlite_master"
                     + " WHERE type='index' AND tbl_name='" + TABLE + "' AND sql IS NOT NULL")) {
            while (rs.next()) {
                String name = rs.getString(1);
                String sql = rs.getString(2);
                if (name != null && !OLD_INDEX.equalsIgnoreCase(name)
                        && !NEW_INDEX.equalsIgnoreCase(name) && sql != null) {
                    indexSqls.add(sql);
                }
            }
        }

        // 2) 检测内嵌 UNIQUE(model_name)（PRAGMA index_list origin='u' 单列 model_name）
        boolean embeddedUnique = hasEmbeddedSingleModelUnique(conn);
        if (embeddedUnique) {
            rebuildSqliteTablePreservingRows(conn, indexSqls);
        } else {
            // 命名唯一索引可直接删除，数据零改动
            dropIndexQuiet(conn, "DROP INDEX IF EXISTS " + quote(OLD_INDEX));
        }
        createCompositeUniqueQuiet(conn,
                "CREATE UNIQUE INDEX IF NOT EXISTS " + quote(NEW_INDEX)
                        + " ON " + quote(TABLE) + " (model_name, context_length)");
    }

    private boolean hasEmbeddedSingleModelUnique(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA index_list('" + TABLE + "')")) {
            List<String> uniqueIndexes = new ArrayList<>();
            while (rs.next()) {
                boolean unique = rs.getInt("unique") == 1;
                String origin = rs.getString("origin");
                String name = rs.getString("name");
                if (unique && "u".equalsIgnoreCase(origin) && name != null) {
                    uniqueIndexes.add(name);
                }
            }
            for (String indexName : uniqueIndexes) {
                List<String> cols = new ArrayList<>();
                try (Statement st2 = conn.createStatement();
                     ResultSet rs2 = st2.executeQuery("PRAGMA index_info(" + quote(indexName) + ")")) {
                    while (rs2.next()) {
                        cols.add(rs2.getString("name"));
                    }
                }
                if (cols.size() == 1 && "model_name".equalsIgnoreCase(cols.get(0))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * SQLite 内嵌约束无法 DROP INDEX：建新表保数据再换名，并恢复除旧单列唯一外的全部索引。
     */
    private void rebuildSqliteTablePreservingRows(Connection conn, List<String> indexSqls) throws SQLException {
        Map<String, String> columns = new LinkedHashMap<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info('" + TABLE + "')")) {
            while (rs.next()) {
                String name = rs.getString("name");
                String type = rs.getString("type");
                int notNull = rs.getInt("notnull");
                String defaultValue = rs.getString("dflt_value");
                int pk = rs.getInt("pk");
                StringBuilder def = new StringBuilder(quote(name));
                if (type != null && !type.isBlank()) {
                    def.append(' ').append(type);
                }
                if (notNull == 1) {
                    def.append(" NOT NULL");
                }
                if (defaultValue != null) {
                    def.append(" DEFAULT ").append(defaultValue);
                }
                if (pk == 1) {
                    def.append(" PRIMARY KEY");
                }
                columns.put(name, def.toString());
            }
        }
        if (columns.isEmpty()) {
            throw new SQLException("ai_models 表结构读取为空，拒绝重建以免丢数据");
        }
        String colNames = String.join(", ", columns.keySet().stream().map(Migration_2026_12_30_000003_RelaxAiModelsUniqueName::quote).toList());
        String colDefs = String.join(", ", columns.values());

        boolean originalAutoCommit = conn.getAutoCommit();
        try {
            conn.setAutoCommit(false);
            try (Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS " + quote(TMP_TABLE));
                st.execute("CREATE TABLE " + quote(TMP_TABLE) + " (" + colDefs + ")");
                st.execute("INSERT INTO " + quote(TMP_TABLE) + " (" + colNames + ")"
                        + " SELECT " + colNames + " FROM " + quote(TABLE));
                st.execute("DROP TABLE " + quote(TABLE));
                st.execute("ALTER TABLE " + quote(TMP_TABLE) + " RENAME TO " + quote(TABLE));
                for (String sql : indexSqls) {
                    st.execute(sql);
                }
            }
            conn.commit();
        } catch (SQLException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(originalAutoCommit);
        }
    }

    private void migrateMysql(Connection conn) throws SQLException {
        // MySQL 单列 UNIQUE(model_name) 会建名为 model_name 或 ai_models_model_name_unique 的唯一索引
        List<String> dropNames = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT DISTINCT INDEX_NAME FROM information_schema.STATISTICS"
                     + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '" + TABLE + "'"
                     + " AND NON_UNIQUE = 0 AND COLUMN_NAME = 'model_name' AND INDEX_NAME <> 'PRIMARY'")) {
            while (rs.next()) {
                String indexName = rs.getString(1);
                if (indexName != null && isSingleColumnUnique(conn, indexName)) {
                    dropNames.add(indexName);
                }
            }
        }
        for (String indexName : dropNames) {
            dropIndexQuiet(conn, "ALTER TABLE `" + TABLE + "` DROP INDEX `" + indexName + "`");
        }
        boolean alreadyComposite = false;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM information_schema.STATISTICS"
                     + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '" + TABLE + "'"
                     + " AND INDEX_NAME = '" + NEW_INDEX + "'")) {
            if (rs.next() && rs.getInt(1) == 2) {
                alreadyComposite = true;
            }
        }
        if (!alreadyComposite) {
            createCompositeUniqueQuiet(conn,
                    "CREATE UNIQUE INDEX `" + NEW_INDEX + "` ON `" + TABLE + "` (model_name, context_length)");
        }
    }

    private boolean isSingleColumnUnique(Connection conn, String indexName) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM information_schema.STATISTICS"
                     + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '" + TABLE + "'"
                     + " AND INDEX_NAME = '" + indexName + "'")) {
            return rs.next() && rs.getInt(1) == 1;
        }
    }

    private void dropIndexQuiet(Connection conn, String sql) {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        } catch (SQLException e) {
            log.debug("[w199] 删除旧唯一索引跳过（不存在或已处理）: {} / {}", sql, e.getMessage());
        }
    }

    /**
     * W216 P3-7：统计 ai_models 里重复的 (model_name, context_length) 组合并告警。
     * 复合唯一索引建不起来通常就是历史数据里有重复档位；这里把「哪些组合重复、各多少条」
     * 明确打出来，便于人工清理，而不是被 createCompositeUniqueQuiet 的 catch 静默吞掉。
     */
    private void warnIfDuplicateTiers(Connection conn) {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT model_name, context_length, COUNT(*) AS n FROM "
                     + quote(TABLE) + " GROUP BY model_name, context_length HAVING COUNT(*) > 1"
                     + " ORDER BY n DESC, model_name")) {
            List<String> dupes = new ArrayList<>();
            while (rs.next()) {
                dupes.add(rs.getString("model_name") + "@" + rs.getString("context_length")
                        + " x" + rs.getInt("n"));
            }
            if (!dupes.isEmpty()) {
                log.warn("[w199] ai_models 存在重复 (model_name, context_length) 档位，"
                        + "复合唯一索引可能无法建立，请人工清理: {}", String.join("; ", dupes));
            }
        } catch (SQLException e) {
            log.debug("[w199] 重复档位盘点跳过: {}", e.getMessage());
        }
    }

    private void createCompositeUniqueQuiet(Connection conn, String sql) {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        } catch (SQLException e) {
            // 若历史数据已有重复 (model_name, context_length) 组合，保留数据不中断启动，仅告警
            log.warn("[w199] 建立复合唯一索引跳过（可能已存在或存在重复档位）: {}", e.getMessage());
        }
    }
}
