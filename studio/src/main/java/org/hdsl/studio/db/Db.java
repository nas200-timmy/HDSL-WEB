package org.hdsl.studio.db;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The one SQLite database (docs/studio.md §5). Migrations are versioned with
 * PRAGMA user_version; a backup is `VACUUM INTO` on a live database, never a
 * file copy of a hot db.
 */
public final class Db implements AutoCloseable {

    private final Connection conn;
    private final ReentrantLock writeLock = new ReentrantLock();

    public Db(Path file) throws SQLException {
        try {
            Files.createDirectories(file.getParent());
        } catch (java.io.IOException e) {
            throw new SQLException("cannot create data directory " + file.getParent(), e);
        }
        conn = DriverManager.getConnection("jdbc:sqlite:" + file);
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA foreign_keys=ON");
            st.execute("PRAGMA busy_timeout=5000");
        }
        migrate();
    }

    public Connection conn() {
        return conn;
    }

    /** SQLite has one writer; hold this around multi-statement writes. */
    public ReentrantLock writeLock() {
        return writeLock;
    }

    private void migrate() throws SQLException {
        int version;
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery("PRAGMA user_version")) {
            version = rs.next() ? rs.getInt(1) : 0;
        }
        if (version < 1) {
            try (Statement st = conn.createStatement()) {
                st.executeUpdate(SCHEMA_V1);
            }
            setUserVersion(1);
        }
        if (version < 2) {
            // v2：MCP 进向——外部 MCP server 登记（§4.5）
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("""
                        CREATE TABLE mcp_server (
                            id TEXT PRIMARY KEY,
                            name TEXT UNIQUE NOT NULL,
                            url TEXT NOT NULL,
                            created_at INTEGER NOT NULL
                        );
                        """);
            }
            setUserVersion(2);
        }
        if (version < 3) {
            // v3：键值设置（默认模型等），模型管理成为体系的家。
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS setting (
                            key TEXT PRIMARY KEY,
                            value TEXT NOT NULL
                        );
                        """);
            }
            setUserVersion(3);
        }
        if (version < 4) {
            // v4：MCP 授权——部分远端（如 klingai.com/mcp）要 Bearer token。
            // 幂等：早期版本的迁移顺序写反过，库里可能已经有这一列。
            try (Statement st = conn.createStatement()) {
                if (!hasColumn("mcp_server", "token")) {
                    st.executeUpdate("ALTER TABLE mcp_server ADD COLUMN token TEXT");
                }
            }
            setUserVersion(4);
        }
        if (version < 5) {
            // v5：自定义语言模型服务（协议/地址/paths/默认模型），对标面板的
            // 「添加账户 → 模型服务」。内置三家仍在 provider_key 里，不迁。
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("""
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
                            created_at INTEGER NOT NULL
                        );
                        """);
            }
            setUserVersion(5);
        }
        if (version < 6) {
            // v6：对话会话化——每段会话记住自己的语言/媒体模型与思考挡位，
            // 消息补 reasoning 列（思考过程要能重开会话后复看）。
            try (Statement st = conn.createStatement()) {
                for (String[] col : new String[][]{
                        {"conversation", "updated_at", "INTEGER"},
                        {"conversation", "llm_service", "TEXT"},
                        {"conversation", "llm_model", "TEXT"},
                        {"conversation", "media_provider", "TEXT"},
                        {"conversation", "media_model", "TEXT"},
                        {"conversation", "reasoning_effort", "TEXT"},
                        {"message", "reasoning", "TEXT"},
                }) {
                    if (!hasColumn(col[0], col[1])) {
                        st.executeUpdate("ALTER TABLE " + col[0] + " ADD COLUMN " + col[1]
                                + " " + col[2]);
                    }
                }
                st.executeUpdate("UPDATE conversation SET updated_at = created_at"
                        + " WHERE updated_at IS NULL");
            }
            setUserVersion(6);
        }
        if (version < 7) {
            // v7：同一个内容可以被多次生成/导入。sha256 唯一索引会让第二次生成
            // 被 INSERT OR IGNORE 静默吞掉，任务完成后「产物为空」——用户看到
            // 的是一张都没出。改成普通索引，导入侧自己去重。
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("DROP INDEX IF EXISTS idx_asset_sha");
                st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_asset_sha_lookup"
                        + " ON asset(sha256)");
            }
            setUserVersion(7);
        }
        if (version < 8) {
            // v8：模型列表落盘——拉过一次就缓存，离线/限流时选择器仍有内容。
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS llm_model (
                            service_id TEXT NOT NULL,
                            model_id TEXT NOT NULL,
                            fetched_at INTEGER NOT NULL,
                            PRIMARY KEY (service_id, model_id)
                        );
                        """);
            }
            setUserVersion(8);
        }
        if (version < 9) {
            // v9：消息附件关联——输入条上传的图片/视频/文本附件要跟着 user
            // 消息落库，刷新会话时才能显示缩略图，AgentLoop 也能按 assetId 附图。
            try (Statement st = conn.createStatement()) {
                if (!hasColumn("message", "attachments_json")) {
                    st.executeUpdate("ALTER TABLE message ADD COLUMN attachments_json TEXT");
                }
            }
            setUserVersion(9);
        }
        if (version < 10) {
            // v10：风格档案 / 角色卡成为可点名的实体（§2.3/§4.3）——补齐
            // 描述、参考图角色、默认尺寸/档位、启用与内置标记；两张表用同一
            // 套列，接口按 kind 区分。内置二次元预设随迁移播种。
            try (Statement st = conn.createStatement()) {
                for (String[] col : new String[][]{
                        {"style_profile", "description", "TEXT NOT NULL DEFAULT ''"},
                        {"style_profile", "aliases_json", "TEXT NOT NULL DEFAULT '[]'"},
                        {"style_profile", "appearance", "TEXT NOT NULL DEFAULT ''"},
                        {"style_profile", "default_size", "TEXT NOT NULL DEFAULT ''"},
                        {"style_profile", "default_quality", "TEXT NOT NULL DEFAULT ''"},
                        {"style_profile", "enabled", "INTEGER NOT NULL DEFAULT 1"},
                        {"style_profile", "builtin", "INTEGER NOT NULL DEFAULT 0"},
                        {"character", "prompt_fragment", "TEXT NOT NULL DEFAULT ''"},
                        {"character", "negative_fragment", "TEXT NOT NULL DEFAULT ''"},
                        {"character", "params_override_json", "TEXT NOT NULL DEFAULT '{}'"},
                        {"character", "aliases_json", "TEXT NOT NULL DEFAULT '[]'"},
                        {"character", "appearance", "TEXT NOT NULL DEFAULT ''"},
                        {"character", "default_size", "TEXT NOT NULL DEFAULT ''"},
                        {"character", "default_quality", "TEXT NOT NULL DEFAULT ''"},
                        {"character", "enabled", "INTEGER NOT NULL DEFAULT 1"},
                        {"character", "builtin", "INTEGER NOT NULL DEFAULT 0"},
                }) {
                    if (!hasColumn(col[0], col[1])) {
                        st.executeUpdate("ALTER TABLE " + col[0] + " ADD COLUMN " + col[1]
                                + " " + col[2]);
                    }
                }
            }
            StylePresets.seed(conn);
            setUserVersion(10);
        }
        if (version < 11) {
            // v11：会话级「联网搜索」开关。状态跟着会话走，agent 在这个会话里
            // 默认能用/不能用 web_search，不必每次发消息重新点。
            try (Statement st = conn.createStatement()) {
                if (!hasColumn("conversation", "web_search")) {
                    st.executeUpdate("ALTER TABLE conversation ADD COLUMN"
                            + " web_search INTEGER NOT NULL DEFAULT 0");
                }
            }
            setUserVersion(11);
        }
        if (version < 12) {
            // v12：agent 工具轮次进历史。以前只把 assistant 的最终正文落库，
            // 下一轮请求就丢了 tool_calls / tool 结果，模型「跨轮失忆」；
            // 严格网关还会因为历史里只有结果引用而 400。这里把本轮完整的
            // assistant(tool_calls) + tool 消息按顺序存在最终 assistant 行上，
            // loadHistory 展开回去（展示用的 tools 标记仍在 tool_calls_json）。
            try (Statement st = conn.createStatement()) {
                if (!hasColumn("message", "tool_history_json")) {
                    st.executeUpdate("ALTER TABLE message ADD COLUMN tool_history_json TEXT");
                }
            }
            setUserVersion(12);
        }
    }

    private boolean hasColumn(String table, String column) throws SQLException {
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) return true;
            }
            return false;
        }
    }

    private void setUserVersion(int v) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA user_version=" + v);
        }
    }

    /** Consistent snapshot for backups (docs/studio.md §8). */
    public void vacuumInto(Path target) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("VACUUM INTO '" + target.toAbsolutePath() + "'");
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
                created_at INTEGER NOT NULL
            );
            CREATE TABLE session (
                token_hash TEXT PRIMARY KEY,
                user_id TEXT NOT NULL REFERENCES user(id),
                created_at INTEGER NOT NULL,
                expires_at INTEGER NOT NULL
            );
            CREATE TABLE project (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                cover_asset_id TEXT
            );
            CREATE TABLE board (
                id TEXT PRIMARY KEY,
                project_id TEXT REFERENCES project(id),
                name TEXT NOT NULL,
                kind TEXT NOT NULL DEFAULT 'normal',   -- normal | smart
                rule_json TEXT,
                created_at INTEGER NOT NULL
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
                created_at INTEGER NOT NULL
            );
            CREATE TABLE message (
                id TEXT PRIMARY KEY,
                conversation_id TEXT NOT NULL REFERENCES conversation(id),
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                tool_calls_json TEXT,
                created_at INTEGER NOT NULL
            );
            CREATE TABLE job (
                id TEXT PRIMARY KEY,
                project_id TEXT REFERENCES project(id),
                owner_id TEXT NOT NULL,
                actor TEXT NOT NULL DEFAULT 'user',   -- user | agent
                kind TEXT NOT NULL,
                provider TEXT NOT NULL,
                model TEXT NOT NULL,
                request_json TEXT NOT NULL,
                state TEXT NOT NULL,
                progress REAL NOT NULL DEFAULT 0,
                queue_position INTEGER,
                cost_estimate INTEGER NOT NULL DEFAULT 0,  -- cents
                cost_actual INTEGER,
                error_code TEXT,
                error_message TEXT,
                client_request_id TEXT UNIQUE NOT NULL,
                external_id TEXT,
                attempts INTEGER NOT NULL DEFAULT 0,
                approved_by TEXT,
                approved_at INTEGER,
                created_at INTEGER NOT NULL,
                started_at INTEGER,
                finished_at INTEGER
            );
            CREATE INDEX idx_job_state ON job(state);
            CREATE INDEX idx_job_created ON job(created_at DESC);
            CREATE TABLE reference (
                id TEXT PRIMARY KEY,
                job_id TEXT NOT NULL REFERENCES job(id),
                asset_id TEXT NOT NULL,
                role TEXT NOT NULL,   -- subject|style|motion|camera|audio|first|last
                weight REAL NOT NULL DEFAULT 1.0,
                sort INTEGER NOT NULL DEFAULT 0
            );
            CREATE TABLE asset (
                id TEXT PRIMARY KEY,
                project_id TEXT REFERENCES project(id),
                job_id TEXT REFERENCES job(id),
                owner_id TEXT NOT NULL,
                kind TEXT NOT NULL,              -- image | video | audio
                sha256 TEXT NOT NULL,
                phash INTEGER,
                path TEXT NOT NULL,
                thumb_path TEXT,
                mime TEXT NOT NULL,
                width INTEGER, height INTEGER, duration_ms INTEGER,
                dominant_color TEXT,
                prompt TEXT, negative_prompt TEXT,
                model TEXT, provider TEXT, seed INTEGER, params_json TEXT,
                parent_asset_id TEXT,
                source TEXT NOT NULL,            -- generated | uploaded | derived
                rating INTEGER NOT NULL DEFAULT 0,
                nsfw INTEGER NOT NULL DEFAULT 0,
                marked_ai INTEGER NOT NULL DEFAULT 0,
                tags_json TEXT NOT NULL DEFAULT '[]',
                favorite INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                deleted_at INTEGER
            );
            CREATE UNIQUE INDEX idx_asset_sha ON asset(sha256) WHERE deleted_at IS NULL;
            CREATE INDEX idx_asset_created ON asset(created_at DESC);
            CREATE TABLE style_profile (
                id TEXT PRIMARY KEY,
                project_id TEXT REFERENCES project(id),
                name TEXT NOT NULL,
                prompt_fragment TEXT NOT NULL DEFAULT '',
                negative_fragment TEXT NOT NULL DEFAULT '',
                refs_json TEXT NOT NULL DEFAULT '[]',
                params_override_json TEXT NOT NULL DEFAULT '{}',
                created_at INTEGER NOT NULL
            );
            CREATE TABLE character (
                id TEXT PRIMARY KEY,
                project_id TEXT REFERENCES project(id),
                name TEXT NOT NULL,
                refs_json TEXT NOT NULL DEFAULT '[]',
                description TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL
            );
            CREATE TABLE prompt_template (
                id TEXT PRIMARY KEY,
                scene TEXT NOT NULL,
                name TEXT NOT NULL,
                body TEXT NOT NULL,
                builtin INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            );
            CREATE TABLE provider_key (
                id TEXT PRIMARY KEY,
                provider TEXT NOT NULL,
                label TEXT NOT NULL DEFAULT '',
                key_enc TEXT NOT NULL,
                key_tail TEXT NOT NULL,
                base_url TEXT,
                priority INTEGER NOT NULL DEFAULT 0,
                balance_cache TEXT,
                status TEXT NOT NULL DEFAULT 'unknown',
                created_at INTEGER NOT NULL
            );
            CREATE TABLE usage (
                id TEXT PRIMARY KEY,
                owner_id TEXT NOT NULL,
                provider TEXT NOT NULL,
                model TEXT NOT NULL,
                kind TEXT NOT NULL,
                units INTEGER NOT NULL,
                unit_price INTEGER NOT NULL,     -- cents
                amount INTEGER NOT NULL,         -- cents
                created_at INTEGER NOT NULL
            );
            CREATE TABLE audit (
                id TEXT PRIMARY KEY,
                owner_id TEXT NOT NULL,
                action TEXT NOT NULL,
                subject TEXT,
                detail_json TEXT,
                ip TEXT,
                created_at INTEGER NOT NULL
            );
            CREATE TABLE webhook_event (
                request_id TEXT NOT NULL,
                kind TEXT NOT NULL,
                attempt INTEGER NOT NULL,
                received_at INTEGER NOT NULL,
                PRIMARY KEY (request_id, kind)
            );
            """;
}
