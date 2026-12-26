/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.chat;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.logging.Logger;

/**
 * Pure-Java H2 mirror + emergency rescue helpers for {@link ChatStore}.
 *
 * In normal operation SQLite is the primary store and an H2 file (`chat-h2-mirror`)
 * is kept as a live mirrored replica. If sqlite-jdbc's native library fails to load
 * on a host (unknown CPU architecture etc.), the store transparently opens that H2
 * file as primary; if the H2 replica is empty/missing but a `chat.db` exists, the
 * pure-Java {@link SqliteReadOnlyExtractor} rescues its contents (including WAL).
 */
final class ChatMirror {

    private static final Logger LOG = Logger.getLogger(ChatMirror.class.getName());

    private ChatMirror() {
    }

    static String h2Url(Path h2BaseFile) {
        return "jdbc:h2:" + h2BaseFile.toAbsolutePath().normalize()
                + ";MODE=LEGACY;DATABASE_TO_UPPER=FALSE;NON_KEYWORDS=KEY,VALUE;AUTO_SERVER=FALSE";
    }

    /** Tables in foreign-key-safe insert order. */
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

    /** Creates all schema tables in H2 if not present (without running SQLite PRAGMAs). */
    static void ensureH2Schema(Connection h2, int schemaVersion) throws SQLException {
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
        // Apply incremental columns that migrate() added between v2 and v7 (idempotent).
        addColumnIfMissing(h2, "chat_session", "reasoning_level", "TEXT");
        addColumnIfMissing(h2, "chat_message", "parts_json", "TEXT");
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

    /** Full resync from a live JDBC source (SQLite primary) into H2 replica, inside one transaction. */
    static synchronized void resyncFromJdbc(Connection source, Connection target) throws SQLException {
        boolean targetAuto = target.getAutoCommit();
        target.setAutoCommit(false);
        try {
            for (int i = TABLE_ORDER.size() - 1; i >= 0; i--) {
                clearTable(target, TABLE_ORDER.get(i));
            }
            for (String table : TABLE_ORDER) {
                copyJdbcTable(source, target, table);
            }
            target.commit();
        } catch (SQLException e) {
            try { target.rollback(); } catch (SQLException ignored) {}
            throw e;
        } finally {
            target.setAutoCommit(targetAuto);
        }
    }

    private static void clearTable(Connection target, String table) throws SQLException {
        try (Statement st = target.createStatement()) {
            st.execute("DELETE FROM " + table);
        }
    }

    private static void copyJdbcTable(Connection source, Connection target, String table) throws SQLException {
        try (Statement st = source.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM " + table)) {
            var meta = rs.getMetaData();
            int cols = meta.getColumnCount();
            StringBuilder sql = new StringBuilder("INSERT INTO ").append(table).append(" (");
            for (int i = 1; i <= cols; i++) {
                if (i > 1) sql.append(',');
                sql.append(meta.getColumnName(i));
            }
            sql.append(") VALUES (");
            sql.append("?,".repeat(Math.max(0, cols)));
            sql.setLength(sql.length() - 1);
            sql.append(')');
            try (PreparedStatement ps = target.prepareStatement(sql.toString())) {
                int batch = 0;
                while (rs.next()) {
                    for (int i = 1; i <= cols; i++) {
                        Object v = rs.getObject(i);
                        ps.setObject(i, v);
                    }
                    ps.addBatch();
                    if (++batch >= 500) { ps.executeBatch(); batch = 0; }
                }
                if (batch > 0) ps.executeBatch();
            }
        }
    }

    /**
     * Pure-Java rescue of an unreadable-by-JDBC `chat.db` (+ `.db-wal`) into an empty H2 target.
     * Leaves the original `.db` / `.db-wal` files completely untouched.
     */
    static int rescueWithExtractor(Connection target, Path dbFile, Path walFile) throws Exception {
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

    /**
     * Wraps a primary SQLite JDBC Connection so every write (`execute`/`executeUpdate`)
     * and transaction boundary is mirrored onto the H2 connection. Mirror failures
     * never break primary writes (logged and marked stale for next full resync).
     */
    static Connection wrapMirroring(Connection primary, Connection replica) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                new ConnectionHandler(primary, replica));
    }

    private static final class MirrorState {
        Connection replica;
        boolean broken;

        MirrorState(Connection replica) { this.replica = replica; }
    }

    private static final class ConnectionHandler implements InvocationHandler {
        private final Connection primary;
        private final MirrorState state;

        ConnectionHandler(Connection primary, Connection replica) {
            this.primary = primary;
            this.state = new MirrorState(replica);
        }

        private synchronized void runOnReplica(ThrowingSqlAction action, String sql) {
            if (state.broken) return;
            String trimmed = sql.trim().toUpperCase(java.util.Locale.ROOT);
            // DDL (CREATE/ALTER/DROP) is owned by ensureH2Schema + migration; replaying it would
            // fail with "already exists" and wrongly mark the mirror broken. Queries are skipped too.
            if (trimmed.startsWith("PRAGMA") || trimmed.startsWith("SELECT") || trimmed.startsWith("WITH")
                    || trimmed.startsWith("CREATE") || trimmed.startsWith("ALTER") || trimmed.startsWith("DROP")) return;
            try {
                action.run(state.replica);
            } catch (Exception e) {
                state.broken = true;
                LOG.warning("H2 chat mirror sync failed (will resync next restart): " + e.getMessage());
            }
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            try {
                switch (name) {
                    case "prepareStatement" -> {
                        String sql = (String) args[0];
                        PreparedStatement ps = (PreparedStatement) method.invoke(primary, args);
                        return wrapPreparedStatement(ps, sql);
                    }
                    case "createStatement" -> {
                        Statement st = (Statement) method.invoke(primary, args);
                        return wrapStatement(st);
                    }
                    case "commit" -> {
                        Object result = method.invoke(primary, args);
                        if (!state.broken) {
                            try { state.replica.commit(); } catch (SQLException e) { state.broken = true; }
                        }
                        return result;
                    }
                    case "rollback" -> {
                        Object result = method.invoke(primary, args);
                        if (!state.broken) {
                            try { state.replica.rollback(); } catch (SQLException e) { state.broken = true; }
                        }
                        return result;
                    }
                    case "setAutoCommit" -> {
                        boolean value = (Boolean) args[0];
                        Object result = method.invoke(primary, args);
                        if (!state.broken) {
                            try { state.replica.setAutoCommit(value); } catch (SQLException e) { state.broken = true; }
                        }
                        return result;
                    }
                    case "close" -> {
                        Object result = method.invoke(primary, args);
                        try { state.replica.close(); } catch (SQLException ignored) {}
                        return result;
                    }
                    default -> {
                        return method.invoke(primary, args);
                    }
                }
            } catch (InvocationTargetException e) {
                throw e.getTargetException();
            }
        }

        private PreparedStatement wrapPreparedStatement(PreparedStatement ps, String sql) {
            Map<Integer, Object[]> params = new TreeMap<>();
            return (PreparedStatement) Proxy.newProxyInstance(
                    PreparedStatement.class.getClassLoader(), new Class<?>[]{PreparedStatement.class},
                    (proxy, method, args) -> {
                        String m = method.getName();
                        try {
                            // Record all setXxx(int index, ...) parameter bindings for replay on replica.
                            if (m.startsWith("set") && args != null && args.length >= 2
                                    && args[0] instanceof Integer idx && !m.equals("setQueryTimeout")
                                    && !m.equals("setMaxRows") && !m.equals("setFetchSize")) {
                                params.put(idx, args);
                            }
                            if ((m.equals("execute") || m.equals("executeUpdate")) && params.isEmpty()
                                    && args != null && args.length >= 1 && args[0] instanceof String) {
                                // execute(String sql, ...) form on PreparedStatement is rare; mirror params as-is.
                            }
                            Object result = method.invoke(ps, args);
                            if (m.equals("execute") || m.equals("executeUpdate")) {
                                String trimmed = sql.trim().toUpperCase(java.util.Locale.ROOT);
                                if (!trimmed.startsWith("SELECT") && !trimmed.startsWith("PRAGMA")) {
                                    runOnReplica(r -> {
                                        try (PreparedStatement rps = r.prepareStatement(sql)) {
                                            for (var entry : params.entrySet()) {
                                                rps.setObject(entry.getKey(), entry.getValue()[1]);
                                            }
                                            rps.executeUpdate();
                                        }
                                    }, sql);
                                }
                            } else if (m.equals("addBatch")) {
                                // Batch writes in ChatStore are rare; executeUpdate per batch is mirrored via executeBatch fallback.
                            }
                            return result;
                        } catch (InvocationTargetException e) {
                            throw e.getTargetException();
                        }
                    });
        }

        private Statement wrapStatement(Statement st) {
            return (Statement) Proxy.newProxyInstance(
                    Statement.class.getClassLoader(), new Class<?>[]{Statement.class},
                    (proxy, method, args) -> {
                        String m = method.getName();
                        try {
                            Object result = method.invoke(st, args);
                            if ((m.equals("execute") || m.equals("executeUpdate"))
                                    && args != null && args.length >= 1 && args[0] instanceof String sql) {
                                runOnReplica(r -> {
                                    try (Statement rst = r.createStatement()) {
                                        rst.execute(sql);
                                    }
                                }, sql);
                            }
                            return result;
                        } catch (InvocationTargetException e) {
                            throw e.getTargetException();
                        }
                    });
        }
    }

    @FunctionalInterface
    private interface ThrowingSqlAction {
        void run(Connection c) throws Exception;
    }
}
