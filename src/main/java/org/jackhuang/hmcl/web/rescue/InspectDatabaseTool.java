/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.rescue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/// `inspect_database`：仅供开发者授权后使用的聊天 H2 数据库**只读排查工具**。
///
/// 安全模型：绝不把生产库连接或生产 `.mv.db` 文件交给 Agent。
/// 每次新建快照时调用 {@link org.jackhuang.hmcl.web.chat.ChatStore#exportSqlSnapshot}
/// 用面板备份同款 `SCRIPT TO` 导出一致性 `chat.sql` 到独立隔离目录
/// `<data>/rescue/db-inspection/snap-*`（不写入正式 `/data/backup`、不占正式备份配额），
/// 再由面板进程把 SQL 导入一个独立的副本 H2 库。后续 schema/query 全部在该副本上执行，
/// 每次查询结束立即关闭连接释放文件锁。结果里同时返回 `sqlPath` 供模型用 Python 等自行分析。
@NotNullByDefault
public final class InspectDatabaseTool implements Tool {

    private static final String SQL_NAME = "chat.sql";
    private static final int MAX_ROWS = 200;
    private static final int MAX_CELL_CHARS = 1500;
    private static final int QUERY_TIMEOUT_SECONDS = 15;
    private static final int KEEP_SNAPSHOTS = 5;

    /// 独立目录只保留最近 5 份临时快照，与正式备份无关。
    private static final Pattern FORBIDDEN_SQL_KEYWORDS = Pattern.compile(
            "\\b(INSERT|UPDATE|DELETE|MERGE|DROP|ALTER|TRUNCATE|CREATE|GRANT|REVOKE|CALL|EXEC|EXECUTE|INTO|"
                    + "RUNSCRIPT|SCRIPT|BACKUP|FILE_READ|FILE_WRITE|CSVREAD|CSVWRITE|LINK_SCHEMA|SHUTDOWN|LOCK|SET|COMMIT|ROLLBACK)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern FOR_UPDATE_CLAUSE = Pattern.compile(
            "\\bFOR\\s+UPDATE\\b", Pattern.CASE_INSENSITIVE);

    private final @Nullable org.jackhuang.hmcl.web.chat.ChatStore chatStore;
    private final Path dataDir;
    /// 检查当前会话是否已获得开发者授权（会话 scope 或面板开发者提权窗口）。
    private final Supplier<Boolean> developerAuthorized;

    public InspectDatabaseTool(Path dataDir,
                               @Nullable org.jackhuang.hmcl.web.chat.ChatStore chatStore,
                               Supplier<Boolean> developerAuthorized) {
        this.dataDir = dataDir;
        this.chatStore = chatStore;
        this.developerAuthorized = developerAuthorized;
    }

    @Override
    public String name() {
        return "inspect_database";
    }

    @Override
    public String description() {
        return "Read-only troubleshooting tool for the chat database (pure-Java H2). REQUIRES developer "
                + "authorization (human developer elevation window, or chat-read/config/instances:manage scope). Never touches the live production database: "
                + "it first creates a consistent snapshot via the panel's own H2 backup mechanism (SCRIPT TO into "
                + "an isolated folder, NOT consuming the normal backup quota), imports it into a separate copy H2 "
                + "database served by the panel process, and runs read-only SQL only on that copy. "
                + "Workflow: action='snapshot' (or just call query without snapshotId) to back up now and inspect; "
                + "action='schema' to list tables/columns/row counts on a snapshotId; action='query' with a SELECT/WITH "
                + "sql string (reusing snapshotId to keep querying the same point-in-time copy, or omit snapshotId to "
                + "force a fresh backup first). Returns sqlPath too so you can also analyze the exported SQL snapshot "
                + "yourself (e.g. with Python) if needed. Results are capped at 200 rows and 1500 chars per cell.";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("action", prop("string",
                "snapshot=立即备份并生成可查询副本；schema=查看副本表结构；query=在副本上执行只读 SELECT 查询；"
                        + "cleanup=删除指定临时副本目录。默认 query（给了 sql 时）"));
        props.add("sql", prop("string",
                "只读 SQL 语句（仅限 SELECT 或 WITH ... SELECT，单条语句，禁止写操作/FILE_READ 等文件函数/FOR UPDATE）。query 动作必填"));
        props.add("snapshotId", prop("string",
                "复用之前返回的快照副本 ID（保持同一个时间点数据继续查，不重新备份）；留空则新建最新备份副本"));
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", props);
        return schema;
    }

    @Override
    public boolean mutates() {
        // 不修改任何用户数据与生产库：仅生成只读排查快照副本，走会话开发者授权门禁而非变更审批。
        return false;
    }

    @Override
    public String execute(JsonObject args, @Nullable ToolContext ctx) throws ToolException {
        if (chatStore == null) {
            throw new ToolException("chat_unavailable: 面板聊天模块未启动，无法备份数据库快照");
        }
        if (!Boolean.TRUE.equals(developerAuthorized.get())) {
            throw new ToolException("developer_elevation_required: inspect_database 需要开发者授权。"
                    + "请先在面板 Rescue 界面完成「开发者授权 / 提权」，或给会话授予 chat-read / config / instances:manage 权限。");
        }

        String action = optStr(args, "action", "").trim().toLowerCase(Locale.ROOT);
        String sql = optStr(args, "sql", "");
        String snapshotId = optStr(args, "snapshotId", "").trim();
        if (action.isEmpty()) {
            action = !sql.isBlank() ? "query" : "snapshot";
        }

        try {
            switch (action) {
                case "snapshot", "backup" -> {
                    Path dir = createSnapshot();
                    pruneOldSnapshots();
                    JsonObject out = describeSnapshot(dir, true);
                    out.addProperty("note", "快照已生成并导入独立副本数据库。后续可用 snapshotId 复用本副本继续 query/schema，"
                            + "或用 Python 等工具直接读取 sqlPath 自行分析。");
                    return out.toString();
                }
                case "schema", "tables" -> {
                    Path dir = resolveSnapshotDir(snapshotId, false);
                    JsonObject out = baseSnapshotJson(dir);
                    out.add("tables", readSchema(dir.resolve("copy").resolve("copy")));
                    return out.toString();
                }
                case "query" -> {
                    if (sql.isBlank()) {
                        throw new ToolException("sql_required: action=query 时必须提供 sql 参数");
                    }
                    String checkedSql = validateReadOnlySql(sql);
                    Path dir = snapshotId.isEmpty()
                            ? createSnapshot()
                            : resolveSnapshotDir(snapshotId, true);
                    pruneOldSnapshots();
                    JsonObject out = baseSnapshotJson(dir);
                    appendQueryResult(out, dir.resolve("copy").resolve("copy"), checkedSql);
                    return out.toString();
                }
                case "cleanup" -> {
                    if (snapshotId.isEmpty()) {
                        throw new ToolException("snapshotId_required: action=cleanup 需指定要清理的 snapshotId");
                    }
                    Path dir = resolveSnapshotDir(snapshotId, true);
                    org.jackhuang.hmcl.web.chat.ChatBackupService.deleteRecursively(dir);
                    JsonObject out = new JsonObject();
                    out.addProperty("cleaned", true);
                    out.addProperty("snapshotId", snapshotId);
                    return out.toString();
                }
                default -> throw new ToolException("invalid_action: 不支持的 action=" + action
                        + "，可用 snapshot / schema / query / cleanup");
            }
        } catch (ToolException e) {
            throw e;
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            // SQL 语法/列名错误直接友好返回给模型，便于它修正 SQL 重新查询副本。
            JsonObject err = new JsonObject();
            err.addProperty("error", msg);
            err.addProperty("action", action);
            if (!snapshotId.isBlank()) {
                err.addProperty("snapshotId", snapshotId);
            }
            throw new ToolException("inspect_database 失败: " + msg
                    + "（若是 SQL 语法或列名错误，可先调 action='schema' 查看表结构后再改 SQL；"
                    + "也可直接用 Python 读取返回过的 sqlPath 文件分析）");
        }
    }

    private Path inspectionRoot() throws IOException {
        Path root = dataDir.resolve("rescue").resolve("db-inspection");
        Files.createDirectories(root);
        return root;
    }

    private Path createSnapshot() throws java.sql.SQLException, java.io.IOException {
        Path root = inspectionRoot();
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        String id = "snap-" + stamp + "-" + UUID.randomUUID().toString().substring(0, 6);
        Path dir = root.resolve(id);
        Files.createDirectories(dir);
        // 1. 复用面板备份的 H2 SCRIPT TO 一致快照机制导出到隔离目录（不占正式备份配额）
        JsonObject manifest = chatStore.exportSqlSnapshot(dir);
        Path sqlFile = dir.resolve(SQL_NAME);
        // 2. 由面板进程把导出的 SQL 导入独立的副本 H2 库（与生产 chat.mv.db 完全隔离）
        Path copyBase = dir.resolve("copy").resolve("copy");
        Files.createDirectories(copyBase.getParent());
        try (Connection c = openCopyDb(copyBase, false)) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("RUNSCRIPT FROM '" + escapeSqlPath(sqlFile) + "'");
                c.commit();
            }
        }
        return dir;
    }

    private static String escapeSqlPath(Path p) {
        return p.toAbsolutePath().normalize().toString().replace("'", "''");
    }

    private static Connection openCopyDb(Path base, boolean readOnlySession) throws SQLException {
        ensureH2Driver();
        String url = "jdbc:h2:" + base.toAbsolutePath().normalize()
                + ";MODE=LEGACY;DATABASE_TO_UPPER=FALSE;NON_KEYWORDS=KEY,VALUE;AUTO_SERVER=FALSE;TRACE_LEVEL_FILE=0"
                + (readOnlySession ? ";ACCESS_MODE_DATA=r" : "");
        Connection c = DriverManager.getConnection(url, "sa", "");
        if (readOnlySession) {
            c.setReadOnly(true);
        }
        return c;
    }

    private static void ensureH2Driver() throws SQLException {
        try {
            Class.forName("org.h2.Driver");
        } catch (ClassNotFoundException e) {
            throw new SQLException("H2 driver class not found", e);
        }
    }

    private Path resolveSnapshotDir(String snapshotId, boolean mustExist) throws IOException, SQLException, ToolException {
        if (snapshotId.isEmpty()) {
            // 找最近一份已存在的快照；没有则新建
            Path root = inspectionRoot();
            if (mustExist && Files.isDirectory(root)) {
                List<Path> latest = listSnapshots(root);
                if (!latest.isEmpty()) {
                    return latest.get(latest.size() - 1);
                }
            }
            return createSnapshot();
        }
        // 防路径穿越：只允许合法的 snap-* 目录名
        if (!snapshotId.startsWith("snap-") || snapshotId.contains("/") || snapshotId.contains("\\")
                || snapshotId.contains("..")) {
            throw new ToolException("invalid_snapshot_id: 非法 snapshotId " + snapshotId);
        }
        Path dir = inspectionRoot().resolve(snapshotId);
        if (!Files.isDirectory(dir)) {
            throw new ToolException("snapshot_not_found: 临时快照目录不存在（可能已被自动清理）: " + snapshotId
                    + "，请省略 snapshotId 重新生成最新快照");
        }
        return dir;
    }

    private static List<Path> listSnapshots(Path root) throws IOException {
        List<Path> list = new ArrayList<>();
        try (var stream = Files.list(root)) {
            for (Path p : stream.toList()) {
                if (Files.isDirectory(p) && p.getFileName().toString().startsWith("snap-")) {
                    list.add(p);
                }
            }
        }
        list.sort(Comparator.comparing(p -> p.getFileName().toString()));
        return list;
    }

    private void pruneOldSnapshots() {
        try {
            Path root = inspectionRoot();
            List<Path> all = listSnapshots(root);
            int remove = all.size() - KEEP_SNAPSHOTS;
            for (int i = 0; i < remove; i++) {
                try {
                    org.jackhuang.hmcl.web.chat.ChatBackupService.deleteRecursively(all.get(i));
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    private JsonObject baseSnapshotJson(Path dir) throws IOException {
        JsonObject out = new JsonObject();
        out.addProperty("snapshotId", dir.getFileName().toString());
        out.addProperty("snapshotDir", dir.toAbsolutePath().normalize().toString());
        out.addProperty("sqlPath", dir.resolve(SQL_NAME).toAbsolutePath().normalize().toString());
        Path manifestFile = dir.resolve("manifest.json");
        if (Files.isRegularFile(manifestFile)) {
            JsonObject m = com.google.gson.JsonParser.parseString(
                    Files.readString(manifestFile, StandardCharsets.UTF_8)).getAsJsonObject();
            out.add("manifest", m);
        }
        out.addProperty("note", "以上 sqlPath 可用 Python 等自行读取分析；query/schema 操作只针对本快照副本，绝不影响生产库。");
        return out;
    }

    private JsonObject describeSnapshot(Path dir, boolean includeSchema) throws IOException, SQLException {
        JsonObject out = baseSnapshotJson(dir);
        if (includeSchema) {
            out.add("tables", readSchema(dir.resolve("copy").resolve("copy")));
        }
        return out;
    }

    private JsonArray readSchema(Path base) throws SQLException {
        JsonArray tables = new JsonArray();
        try (Connection c = openCopyDb(base, true);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT TABLE_NAME, COLUMN_NAME, DATA_TYPE, IS_NULLABLE FROM INFORMATION_SCHEMA.COLUMNS "
                             + "WHERE TABLE_SCHEMA='PUBLIC' ORDER BY TABLE_NAME, ORDINAL_POSITION")) {
            String currentTable = null;
            JsonObject tableObj = null;
            JsonArray columns = null;
            List<String[]> raw = new ArrayList<>();
            while (rs.next()) {
                raw.add(new String[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)});
            }
            for (String[] row : raw) {
                if (!row[0].equals(currentTable)) {
                    currentTable = row[0];
                    tableObj = new JsonObject();
                    tableObj.addProperty("table", currentTable);
                    columns = new JsonArray();
                    tableObj.add("columns", columns);
                    tableObj.addProperty("rowCount", countRows(c, currentTable));
                    tables.add(tableObj);
                }
                JsonObject col = new JsonObject();
                col.addProperty("name", row[1]);
                col.addProperty("type", row[2]);
                col.addProperty("nullable", "YES".equalsIgnoreCase(row[3]));
                columns.add(col);
            }
        }
        return tables;
    }

    private static long countRows(Connection c, String table) throws SQLException {
        String safe = table.replace("\"", "\"\"");
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM \"" + safe + "\"")) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    private void appendQueryResult(JsonObject out, Path base, String sql) throws SQLException {
        long started = System.currentTimeMillis();
        try (Connection c = openCopyDb(base, true);
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            ps.setMaxRows(MAX_ROWS + 1);
            ps.setFetchSize(200);
            try (ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData meta = rs.getMetaData();
                int cols = meta.getColumnCount();
                JsonArray colNames = new JsonArray();
                for (int i = 1; i <= cols; i++) {
                    colNames.add(meta.getColumnLabel(i));
                }
                JsonArray rows = new JsonArray();
                boolean truncated = false;
                int count = 0;
                while (rs.next()) {
                    if (count >= MAX_ROWS) {
                        truncated = true;
                        break;
                    }
                    JsonArray row = new JsonArray();
                    for (int i = 1; i <= cols; i++) {
                        String val = rs.getString(i);
                        if (val != null && val.length() > MAX_CELL_CHARS) {
                            val = val.substring(0, MAX_CELL_CHARS) + "…[truncated " + val.length() + " chars total]";
                        }
                        row.add(val);
                    }
                    rows.add(row);
                    count++;
                }
                out.addProperty("rowCount", count);
                out.addProperty("truncated", truncated);
                out.addProperty("elapsedMs", System.currentTimeMillis() - started);
                out.add("columns", colNames);
                out.add("rows", rows);
            }
        }
    }

    /**
     * SQL 只读静态校验：剥离注释与字符串字面量后，仅允许 SELECT / WITH 开头的单条语句，
     * 拒绝写关键字、文件/脚本函数（含 FILE_READ / CSVREAD）与 FOR UPDATE 锁查询。
     * 再配合 H2 副本连接级 {@code ACCESS_MODE_DATA=r} 与 {@link Connection#setReadOnly(boolean)}
     * 构成双重只读防线。
     */
    static String validateReadOnlySql(String rawSql) throws ToolException {
        String cleaned = stripCommentsAndStrings(rawSql).trim();
        while (cleaned.endsWith(";")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
        }
        if (cleaned.isEmpty()) {
            throw new ToolException("sql_empty: SQL 语句为空");
        }
        if (cleaned.contains(";")) {
            throw new ToolException("sql_multi_statement_forbidden: 一次只允许执行一条只读 SELECT 语句（不允许多语句分号）");
        }
        String upper = cleaned.toUpperCase(Locale.ROOT);
        if (!upper.startsWith("SELECT ") && !upper.equals("SELECT")
                && !upper.startsWith("WITH ") && !upper.equals("WITH")) {
            throw new ToolException("sql_not_readonly: 只允许 SELECT 或 WITH ... SELECT 查询语句");
        }
        var m = FORBIDDEN_SQL_KEYWORDS.matcher(cleaned);
        if (m.find()) {
            throw new ToolException("sql_keyword_forbidden: 语句包含非只读关键字或函数 '" + m.group(1)
                    + "'（只允许纯 SELECT 查询，禁止写表/DDL/RUNSCRIPT/CSV 文件操作/SET 等）");
        }
        if (FOR_UPDATE_CLAUSE.matcher(cleaned).find()) {
            throw new ToolException("sql_lock_forbidden: 禁止 FOR UPDATE 锁行查询（生产库只读分析不需要加锁）");
        }
        // 校验只用去掉注释/字符串的 cleaned；真正执行的 SQL 必须保留原始字符串字面量（如 status = 'done'）。
        String executable = rawSql.trim();
        while (executable.endsWith(";")) {
            executable = executable.substring(0, executable.length() - 1).trim();
        }
        return executable;
    }

    /// 去掉 `--` 行注释、`/* */` 块注释以及 `'...'`（含转义 `''`）字符串字面量内容，避免误判字面量里的词；
    /// 双引号 `"..."` 在 SQL 中是标识符而不是字符串，保留其内部文本——否则 `"FILE_READ"(...)` 会把函数名
    /// 藏进双引号里绕过文件函数黑名单（已在 H2 2.3.232 只读连接上实测可执行）。
    static String stripCommentsAndStrings(String input) {
        StringBuilder sb = new StringBuilder(input.length());
        int i = 0;
        int n = input.length();
        while (i < n) {
            char ch = input.charAt(i);
            if (ch == '-' && i + 1 < n && input.charAt(i + 1) == '-') {
                i += 2;
                while (i < n && input.charAt(i) != '\n') i++;
                sb.append(' ');
            } else if (ch == '/' && i + 1 < n && input.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(input.charAt(i) == '*' && input.charAt(i + 1) == '/')) i++;
                i = Math.min(n, i + 2);
                sb.append(' ');
            } else if (ch == '\'') {
                i++;
                while (i < n) {
                    if (input.charAt(i) == '\'') {
                        if (i + 1 < n && input.charAt(i + 1) == '\'') {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                sb.append("' '");
            } else if (ch == '"') {
                int start = i;
                i++;
                while (i < n) {
                    if (input.charAt(i) == '"') {
                        if (i + 1 < n && input.charAt(i + 1) == '"') {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                sb.append(input, start, i);
            } else {
                sb.append(ch);
                i++;
            }
        }
        return sb.toString();
    }

    private static JsonObject prop(String type, String description) {
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        o.addProperty("description", description);
        return o;
    }

    private static String optStr(JsonObject obj, String key, String fallback) {
        if (obj != null && obj.has(key) && obj.get(key).isJsonPrimitive()) {
            return obj.get(key).getAsString();
        }
        return fallback;
    }
}
