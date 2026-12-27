package org.hdsl.studio.db;

import org.h2.tools.RunScript;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The one pure-Java H2 database for Studio (docs/studio.md §5, v0.7.30 起不再使用 SQLite).
 * Versioned migrations use the {@code studio_meta} table's {@code user_version} row
 * (replacing SQLite's {@code PRAGMA user_version}); backups are H2 {@code SCRIPT TO}
 * consistent snapshots, never a file copy of a hot db.
 *
 * <p>Callers pass a path such as {@code <data>/studio.db} (kept for compatibility);
 * the live H2 database file is its sibling {@code studio.mv.db}. If that file does
 * not exist yet and a non-empty legacy {@code studio.db} is present, it is migrated
 * once by pure-Java {@link SqliteLegacyReader} without modifying the original file.
 */
public final class Db implements AutoCloseable {

    private static final String H2_PARAMS =
            ";MODE=LEGACY;DATABASE_TO_UPPER=FALSE;NON_KEYWORDS=KEY,VALUE,USER,USAGE"
                    + ";AUTO_SERVER=FALSE;LOCK_TIMEOUT=10000;TRACE_LEVEL_FILE=0";

    private final Connection conn;
    private final ReentrantLock writeLock = new ReentrantLock();

    public Db(Path file) throws SQLException {
        Path base = basePathOf(file);
        Path canonical = Path.of(base.toString() + ".mv.db");
        Path legacyDb = isPlainDbPath(file) ? file : Path.of(base.toString() + ".db");
        Path legacyWal = Path.of(legacyDb.toString() + "-wal");
        try {
            if (base.getParent() != null) {
                Files.createDirectories(base.getParent());
            }
        } catch (java.io.IOException e) {
            throw new SQLException("cannot create data directory " + base.getParent(), e);
        }

        if (!Files.isRegularFile(canonical) && Files.isRegularFile(legacyDb)) {
            LegacySqliteMigration.migrateIfPresent(legacyDb, legacyWal, base, canonical);
        }

        this.conn = openH2(base);
        try {
            migrateSchema(this.conn);
        } catch (SQLException | RuntimeException e) {
            closeQuietly(this.conn);
            throw e;
        }
    }

    static Path basePathOf(Path file) {
        String name = file.getFileName().toString();
        if (name.endsWith(".mv.db")) {
            name = name.substring(0, name.length() - 6);
        } else if (name.endsWith(".db")) {
            name = name.substring(0, name.length() - 3);
        }
        return file.resolveSibling(name);
    }

    private static boolean isPlainDbPath(Path file) {
        String name = file.getFileName().toString();
        return name.endsWith(".db") && !name.endsWith(".mv.db");
    }

    static String h2Url(Path base) {
        return "jdbc:h2:" + base.toAbsolutePath().normalize() + H2_PARAMS;
    }

    private static Connection openH2(Path base) throws SQLException {
        ensureH2Driver();
        String url = h2Url(base);
        try {
            return DriverManager.getConnection(url, "sa", "");
        } catch (SQLException e) {
            if (e.getMessage() != null && e.getMessage().contains("No suitable driver")) {
                try {
                    java.util.Properties props = new java.util.Properties();
                    props.setProperty("user", "sa");
                    props.setProperty("password", "");
                    return new org.h2.Driver().connect(url, props);
                } catch (Throwable t) {
                    throw new SQLException("H2 direct driver connect failed: " + t.getMessage(), t);
                }
            }
            throw e;
        }
    }

    private static void ensureH2Driver() throws SQLException {
        try {
            Class.forName("org.h2.Driver");
        } catch (ClassNotFoundException e) {
            throw new SQLException("H2 driver class not found", e);
        }
        boolean registered = false;
        var it = java.sql.DriverManager.getDrivers();
        while (it.hasMoreElements()) {
            if ("org.h2.Driver".equals(it.nextElement().getClass().getName())) {
                registered = true;
                break;
            }
        }
        if (!registered) {
            try {
                DriverManager.registerDriver(new org.h2.Driver());
            } catch (SQLException ignored) {
            }
        }
    }

    private static void closeQuietly(Connection c) {
        try { c.close(); } catch (Exception ignored) {
        }
    }

    public Connection conn() {
        return conn;
    }

    /** Studio uses one writer; hold this around multi-statement writes. */
    public ReentrantLock writeLock() {
        return writeLock;
    }

    static void migrateSchema(Connection c) throws SQLException {
        runSql(c, "CREATE TABLE IF NOT EXISTS studio_meta ("
                + "meta_key VARCHAR(64) PRIMARY KEY, meta_val VARCHAR(128) NOT NULL)");
        int version = readUserVersion(c);
        if (version < 1) {
            runSql(c, SCHEMA_V1);
            setUserVersion(c, 1);
        }
        if (version < 2) {
            // v2：MCP 进向——外部 MCP server 登记（§4.5）
            runSql(c, """
                    CREATE TABLE IF NOT EXISTS mcp_server (
                        id TEXT PRIMARY KEY,
                        name TEXT UNIQUE NOT NULL,
                        url TEXT NOT NULL,
                        created_at BIGINT NOT NULL
                    );
                    """);
            setUserVersion(c, 2);
        }
        if (version < 3) {
            // v3：键值设置（默认模型等），模型管理成为体系的家。
            runSql(c, """
                    CREATE TABLE IF NOT EXISTS setting (
                        key TEXT PRIMARY KEY,
                        value TEXT NOT NULL
                    );
                    """);
            setUserVersion(c, 3);
        }
        if (version < 4) {
            // v4：MCP 授权——部分远端（如 klingai.com/mcp）要 Bearer token。
            // 幂等：早期版本的迁移顺序写反过，库里可能已经有这一列。
            try (Statement st = c.createStatement()) {
                if (!hasColumn(c, "mcp_server", "token")) {
                    st.executeUpdate("ALTER TABLE mcp_server ADD COLUMN token TEXT");
                }
            }
            setUserVersion(c, 4);
        }
        if (version < 5) {
            // v5：自定义语言模型服务（协议/地址/paths/默认模型）。
            runSql(c, """
                    CREATE TABLE IF NOT EXISTS llm_service (
                        id TEXT PRIMARY KEY,
                        label TEXT NOT NULL,
                        base_url TEXT NOT NULL,
                        protocol TEXT NOT NULL,
                        models_path TEXT NOT NULL,
                        chat_path TEXT NOT NULL,
                        key_enc TEXT NOT NULL,
                        key_tail TEXT NOT NULL,
                        default_model TEXT NOT NULL,
                        created_at BIGINT NOT NULL
                    );
                    """);
            setUserVersion(c, 5);
        }
        if (version < 6) {
            // v6：对话会话化与思考过程列。
            try (Statement st = c.createStatement()) {
                for (String[] col : new String[][]{
                        {"conversation", "updated_at", "BIGINT"},
                        {"conversation", "llm_service", "TEXT"},
                        {"conversation", "llm_model", "TEXT"},
                        {"conversation", "media_provider", "TEXT"},
                        {"conversation", "media_model", "TEXT"},
                        {"conversation", "reasoning_effort", "TEXT"},
                        {"message", "reasoning", "TEXT"},
                }) {
                    if (!hasColumn(c, col[0], col[1])) {
                        st.executeUpdate("ALTER TABLE " + col[0] + " ADD COLUMN " + col[1]
                                + " " + col[2]);
                    }
                }
                st.executeUpdate("UPDATE conversation SET updated_at = created_at"
                        + " WHERE updated_at IS NULL");
            }
            setUserVersion(c, 6);
        }
        if (version < 7) {
            // v7：sha256 普通索引（同内容允许重复生成/导入）。
            try (Statement st = c.createStatement()) {
                st.execute("DROP INDEX IF EXISTS idx_asset_sha");
                st.execute("CREATE INDEX IF NOT EXISTS idx_asset_sha_lookup ON asset(sha256)");
            }
            setUserVersion(c, 7);
        }
        if (version < 8) {
            // v8：模型列表落盘缓存。
            runSql(c, """
                    CREATE TABLE IF NOT EXISTS llm_model (
                        service_id TEXT NOT NULL,
                        model_id TEXT NOT NULL,
                        fetched_at BIGINT NOT NULL,
                        PRIMARY KEY (service_id, model_id)
                    );
                    """);
            setUserVersion(c, 8);
        }
        if (version < 9) {
            try (Statement st = c.createStatement()) {
                if (!hasColumn(c, "message", "attachments_json")) {
                    st.executeUpdate("ALTER TABLE message ADD COLUMN attachments_json TEXT");
                }
            }
            setUserVersion(c, 9);
        }
        if (version < 10) {
            // v10：风格档案 / 角色卡补齐列并播种内置预设（只补缺不覆盖）。
            try (Statement st = c.createStatement()) {
                for (String[] col : new String[][]{
                        {"style_profile", "description", "TEXT NOT NULL DEFAULT ''"},
                        {"style_profile", "aliases_json", "TEXT NOT NULL DEFAULT '[]'"},
                        {"style_profile", "appearance", "TEXT NOT NULL DEFAULT ''"},
                        {"style_profile", "default_size", "TEXT NOT NULL DEFAULT ''"},
                        {"style_profile", "default_quality", "TEXT NOT NULL DEFAULT ''"},
                        {"style_profile", "enabled", "BIGINT NOT NULL DEFAULT 1"},
                        {"style_profile", "builtin", "BIGINT NOT NULL DEFAULT 0"},
                        {"character", "prompt_fragment", "TEXT NOT NULL DEFAULT ''"},
                        {"character", "negative_fragment", "TEXT NOT NULL DEFAULT ''"},
                        {"character", "params_override_json", "TEXT NOT NULL DEFAULT '{}'"},
                        {"character", "aliases_json", "TEXT NOT NULL DEFAULT '[]'"},
                        {"character", "appearance", "TEXT NOT NULL DEFAULT ''"},
                        {"character", "default_size", "TEXT NOT NULL DEFAULT ''"},
                        {"character", "default_quality", "TEXT NOT NULL DEFAULT ''"},
                        {"character", "enabled", "BIGINT NOT NULL DEFAULT 1"},
                        {"character", "builtin", "BIGINT NOT NULL DEFAULT 0"},
                }) {
                    if (!hasColumn(c, col[0], col[1])) {
                        st.executeUpdate("ALTER TABLE " + col[0] + " ADD COLUMN " + col[1]
                                + " " + col[2]);
                    }
                }
            }
            StylePresets.seed(c);
            setUserVersion(c, 10);
        }
        if (version < 11) {
            try (Statement st = c.createStatement()) {
                if (!hasColumn(c, "conversation", "web_search")) {
                    st.executeUpdate("ALTER TABLE conversation ADD COLUMN"
                            + " web_search BIGINT NOT NULL DEFAULT 0");
                }
            }
            setUserVersion(c, 11);
        }
        if (version < 12) {
            try (Statement st = c.createStatement()) {
                if (!hasColumn(c, "message", "tool_history_json")) {
                    st.executeUpdate("ALTER TABLE message ADD COLUMN tool_history_json TEXT");
                }
            }
            setUserVersion(c, 12);
        }
        if (version < 13) {
            // v13（v0.7.30 起 H2 专用）：自增行序列替代 SQLite rowid，保证同毫秒插入顺序稳定。
            try (Statement st = c.createStatement()) {
                for (String table : new String[]{"asset", "message", "job"}) {
                    if (!hasColumn(c, table, "row_seq")) {
                        st.executeUpdate("ALTER TABLE " + table
                                + " ADD COLUMN row_seq BIGINT AUTO_INCREMENT");
                    }
                }
            }
            setUserVersion(c, 13);
        }
    }

    static int readUserVersion(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT meta_val FROM studio_meta WHERE meta_key = 'user_version'")) {
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Integer.parseInt(rs.getString(1)) : 0;
            }
        }
    }

    static void setUserVersion(Connection c, int v) throws SQLException {
        int updated;
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE studio_meta SET meta_val = ? WHERE meta_key = 'user_version'")) {
            ps.setString(1, String.valueOf(v));
            updated = ps.executeUpdate();
        }
        if (updated == 0) {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO studio_meta(meta_key, meta_val) VALUES('user_version', ?)")) {
                ps.setString(1, String.valueOf(v));
                ps.executeUpdate();
            }
        }
    }

    static boolean hasColumn(Connection c, String table, String column) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS"
                        + " WHERE TABLE_SCHEMA = CURRENT_SCHEMA"
                        + " AND LOWER(TABLE_NAME) = LOWER(?)"
                        + " AND LOWER(COLUMN_NAME) = LOWER(?)")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void runSql(Connection c, String sql) throws SQLException {
        RunScript.execute(c, new StringReader(sql));
    }

    /** Consistent SQL snapshot for backups (docs/studio.md §8), replacing SQLite VACUUM INTO. */
    public void backupTo(Path target) throws SQLException {
        writeLock.lock();
        try {
            if (target.getParent() != null) {
                try {
                    Files.createDirectories(target.getParent());
                } catch (java.io.IOException e) {
                    throw new SQLException("cannot create backup directory: " + e.getMessage(), e);
                }
            }
            Files.deleteIfExists(target);
            String escaped = target.toAbsolutePath().normalize().toString().replace("'", "''");
            try (Statement st = conn.createStatement()) {
                st.execute("SCRIPT TO '" + escaped + "'");
            }
        } catch (java.io.IOException e) {
            throw new SQLException("backup failed: " + e.getMessage(), e);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public void close() throws SQLException {
        conn.close();
    }

    private static final String SCHEMA_V1 = """
            CREATE TABLE user (
                id TEXT PRIMARY KEY,
                username TEXT UNIQUE NOT NULL,
                password_hash TEXT NOT NULL,
                created_at BIGINT NOT NULL
            );
            CREATE TABLE session (
                token_hash TEXT PRIMARY KEY,
                user_id TEXT NOT NULL REFERENCES user(id),
                created_at BIGINT NOT NULL,
                expires_at BIGINT NOT NULL
            );
            CREATE TABLE project (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                created_at BIGINT NOT NULL,
                cover_asset_id TEXT
            );
            CREATE TABLE board (
                id TEXT PRIMARY KEY,
                project_id TEXT REFERENCES project(id),
                name TEXT NOT NULL,
                kind TEXT NOT NULL DEFAULT 'normal',
                rule_json TEXT,
                created_at BIGINT NOT NULL
            );
            CREATE TABLE board_asset (
                board_id TEXT NOT NULL REFERENCES board(id),
                asset_id TEXT NOT NULL,
                PRIMARY KEY (board_id, asset_id)
            );
            CREATE TABLE conversation (
                id TEXT PRIMARY KEY,
                project_id TEXT REFERENCES project(id),
                title TEXT NOT NULL,
                created_at BIGINT NOT NULL
            );
            CREATE TABLE message (
                id TEXT PRIMARY KEY,
                conversation_id TEXT NOT NULL REFERENCES conversation(id),
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                tool_calls_json TEXT,
                created_at BIGINT NOT NULL
            );
            CREATE TABLE job (
                id TEXT PRIMARY KEY,
                project_id TEXT REFERENCES project(id),
                owner_id TEXT NOT NULL,
                actor TEXT NOT NULL DEFAULT 'user',
                kind TEXT NOT NULL,
                provider TEXT NOT NULL,
                model TEXT NOT NULL,
                request_json TEXT NOT NULL,
                state TEXT NOT NULL,
                progress REAL NOT NULL DEFAULT 0,
                queue_position BIGINT,
                cost_estimate BIGINT NOT NULL DEFAULT 0,
                cost_actual BIGINT,
                error_code TEXT,
                error_message TEXT,
                client_request_id TEXT UNIQUE NOT NULL,
                external_id TEXT,
                attempts BIGINT NOT NULL DEFAULT 0,
                approved_by TEXT,
                approved_at BIGINT,
                created_at BIGINT NOT NULL,
                started_at BIGINT,
                finished_at BIGINT
            );
            CREATE INDEX IF NOT EXISTS idx_job_state ON job(state);
            CREATE INDEX IF NOT EXISTS idx_job_created ON job(created_at DESC);
            CREATE TABLE reference (
                id TEXT PRIMARY KEY,
                job_id TEXT NOT NULL REFERENCES job(id),
                asset_id TEXT NOT NULL,
                role TEXT NOT NULL,
                weight REAL NOT NULL DEFAULT 1.0,
                sort BIGINT NOT NULL DEFAULT 0
            );
            CREATE TABLE asset (
                id TEXT PRIMARY KEY,
                project_id TEXT REFERENCES project(id),
                job_id TEXT REFERENCES job(id),
                owner_id TEXT NOT NULL,
                kind TEXT NOT NULL,
                sha256 TEXT NOT NULL,
                phash BIGINT,
                path TEXT NOT NULL,
                thumb_path TEXT,
                mime TEXT NOT NULL,
                width BIGINT, height BIGINT, duration_ms BIGINT,
                dominant_color TEXT,
                prompt TEXT, negative_prompt TEXT,
                model TEXT, provider TEXT, seed BIGINT, params_json TEXT,
                parent_asset_id TEXT,
                source TEXT NOT NULL,
                rating BIGINT NOT NULL DEFAULT 0,
                nsfw BIGINT NOT NULL DEFAULT 0,
                marked_ai BIGINT NOT NULL DEFAULT 0,
                tags_json TEXT NOT NULL DEFAULT '[]',
                favorite BIGINT NOT NULL DEFAULT 0,
                created_at BIGINT NOT NULL,
                deleted_at BIGINT
            );
            CREATE INDEX IF NOT EXISTS idx_asset_sha ON asset(sha256);
            CREATE INDEX IF NOT EXISTS idx_asset_created ON asset(created_at DESC);
            CREATE TABLE style_profile (
                id TEXT PRIMARY KEY,
                project_id TEXT REFERENCES project(id),
                name TEXT NOT NULL,
                prompt_fragment TEXT NOT NULL DEFAULT '',
                negative_fragment TEXT NOT NULL DEFAULT '',
                refs_json TEXT NOT NULL DEFAULT '[]',
                params_override_json TEXT NOT NULL DEFAULT '{}',
                created_at BIGINT NOT NULL
            );
            CREATE TABLE character (
                id TEXT PRIMARY KEY,
                project_id TEXT REFERENCES project(id),
                name TEXT NOT NULL,
                refs_json TEXT NOT NULL DEFAULT '[]',
                description TEXT NOT NULL DEFAULT '',
                created_at BIGINT NOT NULL
            );
            CREATE TABLE prompt_template (
                id TEXT PRIMARY KEY,
                scene TEXT NOT NULL,
                name TEXT NOT NULL,
                body TEXT NOT NULL,
                builtin BIGINT NOT NULL DEFAULT 0,
                created_at BIGINT NOT NULL
            );
            CREATE TABLE provider_key (
                id TEXT PRIMARY KEY,
                provider TEXT NOT NULL,
                label TEXT NOT NULL DEFAULT '',
                key_enc TEXT NOT NULL,
                key_tail TEXT NOT NULL,
                base_url TEXT,
                priority BIGINT NOT NULL DEFAULT 0,
                balance_cache TEXT,
                status TEXT NOT NULL DEFAULT 'unknown',
                created_at BIGINT NOT NULL
            );
            CREATE TABLE usage (
                id TEXT PRIMARY KEY,
                owner_id TEXT NOT NULL,
                provider TEXT NOT NULL,
                model TEXT NOT NULL,
                kind TEXT NOT NULL,
                units BIGINT NOT NULL,
                unit_price BIGINT NOT NULL,
                amount BIGINT NOT NULL,
                created_at BIGINT NOT NULL
            );
            CREATE TABLE audit (
                id TEXT PRIMARY KEY,
                owner_id TEXT NOT NULL,
                action TEXT NOT NULL,
                subject TEXT,
                detail_json TEXT,
                ip TEXT,
                created_at BIGINT NOT NULL
            );
            CREATE TABLE webhook_event (
                request_id TEXT NOT NULL,
                kind TEXT NOT NULL,
                attempt BIGINT NOT NULL,
                received_at BIGINT NOT NULL,
                PRIMARY KEY (request_id, kind)
            );
            """;
}
