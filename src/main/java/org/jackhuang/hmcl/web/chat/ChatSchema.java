/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.jackhuang.hmcl.web.chat;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/// 聊天 H2 库的建表、校验与旧 SQLite 数据导入（docs/chat.md §6）。
///
/// H2 是唯一的运行时数据库；这里的 SQLite 解析只服务于旧 `chat.db` 的一次性迁移，
/// 通过纯 Java 的 {@link SqliteReadOnlyExtractor} 读取，不依赖任何 native 库。
final class ChatSchema {

    private static final Logger LOG = Logger.getLogger(ChatSchema.class.getName());

    private ChatSchema() {
    }

    static String h2Url(Path h2BaseFile) {
        return "jdbc:h2:" + h2BaseFile.toAbsolutePath().normalize()
                + ";MODE=LEGACY;DATABASE_TO_UPPER=FALSE;NON_KEYWORDS=KEY,VALUE;AUTO_SERVER=FALSE;TRACE_LEVEL_FILE=0";
    }

    /// Tables in foreign-key-safe insert order.
    static final List<String> TABLE_ORDER = List.of(
            "chat_assistant",
            "chat_session",
            "chat_node",
            "chat_message",
            "chat_attachment",
            "chat_account_profile",
            "chat_model_capability",
            "chat_reasoning_health",
            "chat_setting");

    /// Creates all schema tables in H2 if not present and applies columns added by
    /// later schema versions (idempotent).
    static void ensureSchema(Connection h2) throws SQLException {
        boolean auto = h2.getAutoCommit();
        h2.setAutoCommit(false);
        try (Statement st = h2.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS chat_assistant (
                      id TEXT PRIMARY KEY, name TEXT NOT NULL, avatar TEXT NOT NULL DEFAULT '',
                      description TEXT NOT NULL DEFAULT '', system_prompt TEXT NOT NULL DEFAULT '',
                      opening_message TEXT NOT NULL DEFAULT '', account_name TEXT, model TEXT,
                      temperature REAL, max_tokens INTEGER, reasoning_level TEXT,
                      quick_phrases_json TEXT NOT NULL DEFAULT '[]', is_builtin INTEGER NOT NULL DEFAULT 0,
                      created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS chat_session (
                      id TEXT PRIMARY KEY, assistant_id TEXT NOT NULL REFERENCES chat_assistant(id),
                      title TEXT NOT NULL, model TEXT, account_name TEXT,
                      created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS chat_node (
                      id TEXT PRIMARY KEY, session_id TEXT NOT NULL REFERENCES chat_session(id) ON DELETE CASCADE,
                      ordinal INTEGER NOT NULL, role TEXT NOT NULL, active_variant_id TEXT, created_at BIGINT NOT NULL)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS chat_message (
                      id TEXT PRIMARY KEY, node_id TEXT NOT NULL REFERENCES chat_node(id) ON DELETE CASCADE,
                      variant_index INTEGER NOT NULL DEFAULT 0, content TEXT NOT NULL DEFAULT '',
                      reasoning TEXT NOT NULL DEFAULT '', status TEXT NOT NULL DEFAULT 'done',
                      model TEXT, usage_json TEXT, created_at BIGINT NOT NULL, edited_at BIGINT)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS chat_attachment (
                      id TEXT PRIMARY KEY, session_id TEXT NOT NULL REFERENCES chat_session(id) ON DELETE CASCADE,
                      message_id TEXT, name TEXT NOT NULL, mime TEXT NOT NULL, kind TEXT NOT NULL,
                      size BIGINT NOT NULL, sha256 TEXT NOT NULL, path TEXT NOT NULL,
                      extracted_text_path TEXT, extract_status TEXT NOT NULL DEFAULT 'pending',
                      extract_error TEXT, created_at BIGINT NOT NULL)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS chat_account_profile (
                      account_name TEXT PRIMARY KEY, protocol TEXT, base_override TEXT, models_path TEXT,
                      chat_path TEXT, auth_style TEXT, extra_headers_json TEXT NOT NULL DEFAULT '{}',
                      models_json TEXT NOT NULL DEFAULT '[]', models_fetched_at BIGINT,
                      last_probe_json TEXT, updated_at BIGINT NOT NULL)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS chat_model_capability (
                      account_name TEXT NOT NULL, model TEXT NOT NULL, vision INTEGER NOT NULL,
                      files INTEGER NOT NULL, reasoning INTEGER NOT NULL, tools INTEGER NOT NULL,
                      max_context INTEGER NOT NULL, max_output INTEGER NOT NULL, source TEXT NOT NULL,
                      updated_at BIGINT NOT NULL, PRIMARY KEY (account_name, model))""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS chat_setting (
                      key TEXT PRIMARY KEY, value TEXT NOT NULL)""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS chat_reasoning_health (
                      account_name TEXT NOT NULL, model TEXT NOT NULL, level TEXT NOT NULL DEFAULT '',
                      misses INTEGER NOT NULL DEFAULT 0, samples INTEGER NOT NULL DEFAULT 0,
                      last_missed_at BIGINT, updated_at BIGINT NOT NULL,
                      PRIMARY KEY (account_name, model))""");
            try { st.execute("CREATE INDEX IF NOT EXISTS chat_session_assistant ON chat_session(assistant_id, updated_at DESC)"); } catch (SQLException ignored) {}
            try { st.execute("CREATE INDEX IF NOT EXISTS chat_node_session ON chat_node(session_id, ordinal)"); } catch (SQLException ignored) {}
            try { st.execute("CREATE INDEX IF NOT EXISTS chat_message_node ON chat_message(node_id, variant_index)"); } catch (SQLException ignored) {}
            try { st.execute("CREATE INDEX IF NOT EXISTS chat_attachment_session ON chat_attachment(session_id)"); } catch (SQLException ignored) {}
            try { st.execute("CREATE INDEX IF NOT EXISTS chat_attachment_message ON chat_attachment(message_id)"); } catch (SQLException ignored) {}
        }
        h2.commit();
        h2.setAutoCommit(auto);
        // Apply incremental columns that older H2 files may lack (idempotent).
        addColumnIfMissing(h2, "chat_session", "reasoning_level", "TEXT");
        addColumnIfMissing(h2, "chat_message", "parts_json", "TEXT");
        addColumnIfMissing(h2, "chat_message", "raw_trace_json", "TEXT");
        addColumnIfMissing(h2, "chat_assistant", "preset", "TEXT");
        addColumnIfMissing(h2, "chat_assistant", "protocol", "TEXT");
        addColumnIfMissing(h2, "chat_session", "title_auto", "BIGINT NOT NULL DEFAULT 1");
        addColumnIfMissing(h2, "chat_message", "blocks_json", "TEXT");
        addColumnIfMissing(h2, "chat_message", "sources_json", "TEXT");
        addColumnIfMissing(h2, "chat_message", "latest_reminder", "TEXT");
        addColumnIfMissing(h2, "chat_attachment", "remote_file_id", "TEXT");
        addColumnIfMissing(h2, "chat_attachment", "remote_file_purpose", "TEXT");
        addColumnIfMissing(h2, "chat_attachment", "remote_uploaded_at", "BIGINT");
        addColumnIfMissing(h2, "chat_session", "system_prompt", "TEXT");
        addColumnIfMissing(h2, "chat_model_capability", "reasoning_mode_json", "TEXT");
    }

    private static void addColumnIfMissing(Connection h2, String table, String column, String type) {
        try (Statement st = h2.createStatement()) {
            st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
        } catch (SQLException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(java.util.Locale.ROOT);
            if (!msg.contains("already") && !msg.contains("duplicate") && !msg.contains("exists")) {
                LOG.fine("H2 add column skipped: " + table + "." + column + " (" + e.getMessage() + ")");
            }
        }
    }

    static long countRows(Connection c, String table) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    static boolean hasAnyChatData(Connection c) {
        try { return countRows(c, "chat_message") > 0 || countRows(c, "chat_session") > 0; }
        catch (SQLException e) { return false; }
    }

    /// Imports a legacy SQLite `chat.db` (+ optional WAL) into an H2 connection using
    /// the pure-Java reader. The target connection must already have the H2 schema.
    /// Returns the number of imported rows.
    static int importSqliteSnapshot(Connection target, Path dbFile, Path walFile) throws Exception {
        SqliteReadOnlyExtractor.ExtractionResult extracted =
                SqliteReadOnlyExtractor.extract(dbFile, walFile);
        Map<String, SqliteReadOnlyExtractor.TableData> byName = new LinkedHashMap<>();
        for (var t : extracted.tables()) byName.put(t.name(), t);

        boolean auto = target.getAutoCommit();
        target.setAutoCommit(false);
        try {
            for (int i = TABLE_ORDER.size() - 1; i >= 0; i--) clearTable(target, TABLE_ORDER.get(i));
            int total = 0;
            for (String table : TABLE_ORDER) {
                var data = byName.get(table);
                if (data == null || data.rows().isEmpty()) continue;
                List<String> cols = data.columns();
                if (cols.isEmpty()) continue;
                StringBuilder sql = new StringBuilder("INSERT INTO ").append(table).append(" (");
                for (int i = 0; i < cols.size(); i++) {
                    if (i > 0) sql.append(',');
                    sql.append('"').append(cols.get(i).replace("\"", "\"\"")).append('"');
                }
                sql.append(") VALUES (");
                sql.append("?,".repeat(cols.size()));
                sql.setLength(sql.length() - 1);
                sql.append(')');
                try (PreparedStatement ps = target.prepareStatement(sql.toString())) {
                    int batch = 0;
                    for (Object[] row : data.rows()) {
                        for (int i = 0; i < cols.size(); i++) {
                            ps.setObject(i + 1, row[i]);
                        }
                        ps.addBatch();
                        if (++batch >= 500) { ps.executeBatch(); batch = 0; }
                    }
                    if (batch > 0) ps.executeBatch();
                }
                total += data.rows().size();
            }
            target.commit();
            return total;
        } catch (Exception e) {
            try { target.rollback(); } catch (SQLException ignored) {}
            throw e;
        } finally {
            target.setAutoCommit(auto);
        }
    }

    private static void clearTable(Connection target, String table) throws SQLException {
        try (Statement st = target.createStatement()) {
            st.execute("DELETE FROM " + table);
        }
    }
}
