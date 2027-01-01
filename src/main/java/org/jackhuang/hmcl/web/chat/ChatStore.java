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

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;


/// 聊天模块的 H2 存储（docs/chat.md §6）。
///
/// 一个会话就是按 `ordinal` 排列的节点列表；用户节点一条消息，助手节点可以有多个
/// variant，`active_variant_id` 决定当前显示与下一轮上下文。流式内容不逐 token 落库，
/// turn 管理器每隔一秒写一次快照，完成时再写最终文本。
///
/// 自 v0.7.30 起聊天库只使用纯 Java H2（`<data>/chat/chat.mv.db`），不再依赖 SQLite
/// native 库。旧版本留下的 `chat.db`（+ WAL）会在首次启动时由纯 Java 读取器一次性
/// 迁移到 H2；迁移完成后旧文件保持不动，后续启动不再碰它们。
@NotNullByDefault
public final class ChatStore implements AutoCloseable {

    private static final String DEFAULT_ASSISTANT_ID = "default";
    private static final String H2_DB_NAME = "chat";
    private static final String LEGACY_H2_DB_NAME = "chat-h2-mirror";
    private static final String LEGACY_SQLITE_FILE = "chat.db";
    private static final String LEGACY_ENGINE_STATE_FILE = "primary-engine.json";

    private final Path root;
    private final Path filesDir;
    private Connection connection;

    public ChatStore(Path dataDir) throws SQLException, IOException {
        this.root = dataDir.resolve("chat");
        this.filesDir = root.resolve("files");
        Files.createDirectories(filesDir);
        chmodPrivate(root);
        chmodPrivate(filesDir);
        ensureJdbcDriverRegistered();
        migrateLegacyStore();
        Connection h2 = openH2(root.resolve(H2_DB_NAME));
        try {
            ChatSchema.ensureSchema(h2);
            this.connection = h2;
            seedDefaultAssistant();
            seedPresetAssistant();
            recoverStreaming();
        } catch (SQLException | RuntimeException e) {
            closeQuietly(h2);
            this.connection = null;
            throw e;
        }
    }

    /// 显式实例化并注册 H2 JDBC 驱动，不依赖 fat jar 的 `META-INF/services/java.sql.Driver`。
    private static void ensureJdbcDriverRegistered() {
        try {
            Class.forName("org.h2.Driver");
            java.sql.Driver h2 = (java.sql.Driver) Class.forName("org.h2.Driver").getDeclaredConstructor().newInstance();
            boolean already = false;
            var it = DriverManager.getDrivers();
            while (it.hasMoreElements()) {
                if (it.nextElement().getClass().getName().equals("org.h2.Driver")) { already = true; break; }
            }
            if (!already) DriverManager.registerDriver(h2);
        } catch (Throwable t) {
            LOG_WARN.accept("Failed to explicitly register H2 JDBC driver: " + t);
        }
    }

    private static final java.util.function.Consumer<String> LOG_WARN = msg ->
            java.util.logging.Logger.getLogger(ChatStore.class.getName()).warning(msg);

    // -------------------------------------------------------- legacy migration --

    private void migrateLegacyStore() throws IOException {
        Path canonical = root.resolve(H2_DB_NAME + ".mv.db");
        if (Files.isRegularFile(canonical)) {
            return;
        }
        Path legacyH2 = root.resolve(LEGACY_H2_DB_NAME + ".mv.db");
        Path legacySqlite = root.resolve(LEGACY_SQLITE_FILE);
        boolean hasLegacyH2 = Files.isRegularFile(legacyH2);
        boolean hasLegacySqlite = Files.isRegularFile(legacySqlite) && Files.size(legacySqlite) > 0;
        boolean preferH2 = "h2".equals(readLegacyPreferredEngine());

        if (preferH2 && hasLegacyH2) {
            adoptLegacyH2(legacyH2, canonical, "legacy H2 primary");
            return;
        }
        if (hasLegacySqlite) {
            if (migrateLegacySqlite(legacySqlite, root.resolve(LEGACY_SQLITE_FILE + "-wal"), canonical)) {
                return;
            }
        }
        if (hasLegacyH2) {
            adoptLegacyH2(legacyH2, canonical, "legacy H2 mirror");
        }
    }

    private @Nullable String readLegacyPreferredEngine() {
        Path state = root.resolve(LEGACY_ENGINE_STATE_FILE);
        if (!Files.isRegularFile(state)) {
            return null;
        }
        try {
            JsonObject json = com.google.gson.JsonParser.parseString(
                    Files.readString(state, StandardCharsets.UTF_8)).getAsJsonObject();
            return json.has("preferredEngine") && !json.get("preferredEngine").isJsonNull()
                    ? json.get("preferredEngine").getAsString() : null;
        } catch (Exception e) {
            LOG_WARN.accept("Failed to read legacy chat engine state, ignoring it: " + e.getMessage());
            return null;
        }
    }

    private boolean migrateLegacySqlite(Path sqliteFile, Path walFile, Path canonical) {
        Path tempBase = root.resolve("chat-migrating");
        Path tempMv = root.resolve("chat-migrating.mv.db");
        try {
            Files.deleteIfExists(tempMv);
            Files.deleteIfExists(root.resolve("chat-migrating.trace.db"));
            int rows;
            try (Connection target = openH2(tempBase)) {
                ChatSchema.ensureSchema(target);
                rows = ChatSchema.importSqliteSnapshot(target, sqliteFile, walFile);
            }
            try {
                Files.move(tempMv, canonical, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tempMv, canonical, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            LOG_WARN.accept("Migrated legacy SQLite chat.db to pure-Java H2 ("
                    + rows + " rows). Legacy chat.db is kept untouched as a backup.");
            return true;
        } catch (Throwable e) {
            try { Files.deleteIfExists(tempMv); } catch (IOException ignored) {}
            LOG_WARN.accept("Legacy chat.db migration failed; continuing with an empty/legacy H2 store: " + e);
            return false;
        }
    }

    private void adoptLegacyH2(Path legacy, Path canonical, String source) throws IOException {
        try {
            Files.move(legacy, canonical, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(legacy, canonical, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        LOG_WARN.accept("Adopted " + source + " (" + LEGACY_H2_DB_NAME + ".mv.db) as chat.mv.db");
    }

    private static Connection openH2(Path h2Base) throws SQLException {
        String url = ChatSchema.h2Url(h2Base);
        try {
            return DriverManager.getConnection(url, "sa", "");
        } catch (SQLException driverMissing) {
            if (driverMissing.getMessage() == null || !driverMissing.getMessage().contains("No suitable driver")) {
                throw driverMissing;
            }
            // Fat-jar service file 缺失/损坏时的兜底：绕过 DriverManager 直接走 org.h2.Driver.connect。
            try {
                java.util.Properties props = new java.util.Properties();
                props.setProperty("user", "sa");
                props.setProperty("password", "");
                return new org.h2.Driver().connect(url, props);
            } catch (Throwable e) {
                throw new SQLException("H2 direct driver connect failed: " + e.getMessage(), e);
            }
        }
    }

    private static void closeQuietly(Connection... conns) {
        for (Connection c : conns) {
            if (c != null) try { c.close(); } catch (SQLException ignored) {}
        }
    }

    public Path root() {
        return root;
    }

    public Path filesDir() {
        return filesDir;
    }

    /**
     * 使用与正式备份相同的 H2 {@code SCRIPT TO} 一致快照机制，把当前聊天数据库导出到
     * 调用方指定的隔离目录（生成 {@code chat.sql} 与 {@code manifest.json}）。
     *
     * <p>供只读数据库排查工具在副本上分析使用：不写入正式备份目录，不触发正式备份的
     * 保留配额清理（prune），也不复制附件大文件。
     *
     * @param targetDir 目标隔离目录（调用方负责保证为专用临时目录）
     * @return 包含 chat.sql 路径、大小与 sha256 的 manifest JSON
     */
    public JsonObject exportSqlSnapshot(Path targetDir) throws SQLException, IOException {
        Files.createDirectories(targetDir);
        chmodPrivate(targetDir);
        Path database = targetDir.resolve("chat.sql");
        synchronized (this) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("SCRIPT TO '" + database.toString().replace("'", "''") + "'");
            }
            String checksum = sha256(database);
            JsonObject manifest = new JsonObject();
            manifest.addProperty("schemaVersion", 1);
            manifest.addProperty("createdAt", java.time.Instant.now().toString());
            manifest.addProperty("appVersion", org.jackhuang.hmcl.Metadata.VERSION);
            manifest.addProperty("sessions", countSessions());
            manifest.addProperty("messages", countMessages());
            manifest.addProperty("attachments", countAttachments());
            manifest.addProperty("dbSha256", checksum);
            manifest.addProperty("complete", true);
            Files.writeString(targetDir.resolve("manifest.json"), manifest.toString(),
                    StandardCharsets.UTF_8);
            return manifest;
        }
    }

    private static void chmodPrivate(Path path) {
        try {
            if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
            }
        } catch (IOException | UnsupportedOperationException ignored) {
            // Windows and exotic filesystems have no POSIX mode; the directory
            // is still under the panel's data dir.
        }
    }

    private void seedDefaultAssistant() throws SQLException {
        if (assistant(DEFAULT_ASSISTANT_ID) != null) {
            return;
        }
        long now = System.currentTimeMillis();
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO chat_assistant
                  (id, name, avatar, description, system_prompt, opening_message, account_name, model,
                   temperature, max_tokens, reasoning_level, quick_phrases_json, is_builtin, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, NULL, NULL, NULL, NULL, NULL, '[]', 1, ?, ?)""")) {
            statement.setString(1, DEFAULT_ASSISTANT_ID);
            statement.setString(2, "默认助手");
            statement.setString(3, "💬");
            statement.setString(4, "不设系统提示词的通用助手");
            statement.setString(5, "");
            statement.setString(6, "");
            statement.setLong(7, now);
            statement.setLong(8, now);
            statement.executeUpdate();
        }
    }

    /// DeepSeek 官方预设助手。固定协议由 `protocol` 字段携带；用户复制出来的角色
    /// 继承同一对数，但不再带 builtin。
    private void seedPresetAssistant() throws SQLException {
        long now = System.currentTimeMillis();
        try (PreparedStatement exists = connection.prepareStatement(
                "SELECT 1 FROM chat_assistant WHERE id=?")) {
            exists.setString(1, "deepseek-official");
            try (var rs = exists.executeQuery()) {
                if (rs.next()) return;
            }
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO chat_assistant
                  (id, name, avatar, description, system_prompt, opening_message, account_name, model,
                   temperature, max_tokens, reasoning_level, quick_phrases_json, is_builtin,
                   created_at, updated_at, preset, protocol)
                VALUES (?, ?, ?, ?, ?, ?, NULL, NULL, NULL, NULL, NULL, '[]', 1, ?, ?, ?, ?)""")) {
            statement.setString(1, "deepseek-official");
            statement.setString(2, "DeepSeek 官方");
            statement.setString(3, "🐋");
            statement.setString(4, "DeepSeek 官方协议：深度思考、联网搜索、读链接与来源引用");
            statement.setString(5, "该助手为DeepSeek，由深度求索公司创造。");
            statement.setString(6, "你好，我是 DeepSeek。");
            statement.setLong(7, now);
            statement.setLong(8, now);
            statement.setString(9, "deepseek-official");
            statement.setString(10, ChatEndpoints.DEEPSEEK_ANTHROPIC);
            statement.executeUpdate();
        }
    }

    /// 面板上次没有正常结束时留下的 `streaming` 消息，启动后一律改成 `interrupted`。
    /// 它们可以重新生成，但不能再被当成一个还在进行的 turn。
    private void recoverStreaming() throws SQLException {
        synchronized (this) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE chat_message SET status='interrupted' WHERE status='streaming'")) {
                statement.executeUpdate();
            }
        }
    }

    // ---------------------------------------------------------- assistants --

    public record Assistant(
            String id, String name, String avatar, String description,
            String systemPrompt, String openingMessage,
            @Nullable String accountName, @Nullable String model,
            @Nullable Double temperature, @Nullable Integer maxTokens,
            @Nullable String reasoningLevel, String quickPhrasesJson,
            boolean builtin, long createdAt, long updatedAt,
            @Nullable String preset, @Nullable String protocol) {

        public Assistant(String id, String name, String avatar, String description,
                         String systemPrompt, String openingMessage,
                         @Nullable String accountName, @Nullable String model,
                         @Nullable Double temperature, @Nullable Integer maxTokens,
                         @Nullable String reasoningLevel, String quickPhrasesJson,
                         boolean builtin, long createdAt, long updatedAt) {
            this(id, name, avatar, description, systemPrompt, openingMessage, accountName, model,
                    temperature, maxTokens, reasoningLevel, quickPhrasesJson, builtin,
                    createdAt, updatedAt, null, null);
        }

        public Assistant withId(String newId) {
            return new Assistant(newId, name, avatar, description, systemPrompt, openingMessage,
                    accountName, model, temperature, maxTokens, reasoningLevel, quickPhrasesJson,
                    false, createdAt, updatedAt, preset, protocol);
        }
    }

    public synchronized List<Assistant> assistants() throws SQLException {
        List<Assistant> result = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT * FROM chat_assistant ORDER BY is_builtin DESC, created_at")) {
            while (rs.next()) {
                result.add(readAssistant(rs));
            }
        }
        return result;
    }

    public synchronized @Nullable Assistant assistant(String id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM chat_assistant WHERE id=?")) {
            statement.setString(1, id);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? readAssistant(rs) : null;
            }
        }
    }

    private static Assistant readAssistant(ResultSet rs) throws SQLException {
        return new Assistant(
                rs.getString("id"), rs.getString("name"), rs.getString("avatar"),
                rs.getString("description"), rs.getString("system_prompt"),
                rs.getString("opening_message"),
                rs.getString("account_name"), rs.getString("model"),
                nullableDouble(rs, "temperature"), nullableInt(rs, "max_tokens"),
                rs.getString("reasoning_level"), rs.getString("quick_phrases_json"),
                rs.getInt("is_builtin") != 0, rs.getLong("created_at"), rs.getLong("updated_at"),
                rs.getString("preset"), rs.getString("protocol"));
    }

    public synchronized Assistant createAssistant(Assistant draft) throws SQLException {
        long now = System.currentTimeMillis();
        Assistant assistant = new Assistant(
                draft.id() == null || draft.id().isBlank() ? UUID.randomUUID().toString() : draft.id(),
                draft.name(), draft.avatar(), draft.description(), draft.systemPrompt(),
                draft.openingMessage(), draft.accountName(), draft.model(), draft.temperature(),
                draft.maxTokens(), draft.reasoningLevel(), draft.quickPhrasesJson(),
                draft.builtin(), now, now, draft.preset(), draft.protocol());
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO chat_assistant
                  (id, name, avatar, description, system_prompt, opening_message, account_name, model,
                   temperature, max_tokens, reasoning_level, quick_phrases_json, is_builtin,
                   created_at, updated_at, preset, protocol)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")) {
            bindAssistant(statement, assistant);
            statement.executeUpdate();
        }
        return assistant;
    }

    private static void bindAssistant(PreparedStatement statement, Assistant a) throws SQLException {
        statement.setString(1, a.id());
        statement.setString(2, a.name());
        statement.setString(3, a.avatar());
        statement.setString(4, a.description());
        statement.setString(5, a.systemPrompt());
        statement.setString(6, a.openingMessage());
        statement.setString(7, a.accountName());
        statement.setString(8, a.model());
        if (a.temperature() == null) statement.setNull(9, java.sql.Types.REAL);
        else statement.setDouble(9, a.temperature());
        if (a.maxTokens() == null) statement.setNull(10, java.sql.Types.INTEGER);
        else statement.setInt(10, a.maxTokens());
        statement.setString(11, a.reasoningLevel());
        statement.setString(12, a.quickPhrasesJson());
        statement.setInt(13, a.builtin() ? 1 : 0);
        statement.setLong(14, a.createdAt());
        statement.setLong(15, a.updatedAt());
        statement.setString(16, a.preset());
        statement.setString(17, a.protocol());
    }

    public synchronized Assistant updateAssistant(Assistant assistant) throws SQLException {
        Assistant updated = new Assistant(assistant.id(), assistant.name(), assistant.avatar(),
                assistant.description(), assistant.systemPrompt(), assistant.openingMessage(),
                assistant.accountName(), assistant.model(), assistant.temperature(), assistant.maxTokens(),
                assistant.reasoningLevel(), assistant.quickPhrasesJson(), assistant.builtin(),
                assistant.createdAt(), System.currentTimeMillis(), assistant.preset(),
                assistant.protocol());
        try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE chat_assistant SET name=?, avatar=?, description=?, system_prompt=?,
                  opening_message=?, account_name=?, model=?, temperature=?, max_tokens=?,
                  reasoning_level=?, quick_phrases_json=?, updated_at=?, preset=?, protocol=?
                WHERE id=?""")) {
            statement.setString(1, updated.name());
            statement.setString(2, updated.avatar());
            statement.setString(3, updated.description());
            statement.setString(4, updated.systemPrompt());
            statement.setString(5, updated.openingMessage());
            statement.setString(6, updated.accountName());
            statement.setString(7, updated.model());
            if (updated.temperature() == null) statement.setNull(8, java.sql.Types.REAL);
            else statement.setDouble(8, updated.temperature());
            if (updated.maxTokens() == null) statement.setNull(9, java.sql.Types.INTEGER);
            else statement.setInt(9, updated.maxTokens());
            statement.setString(10, updated.reasoningLevel());
            statement.setString(11, updated.quickPhrasesJson());
            statement.setLong(12, updated.updatedAt());
            statement.setString(13, updated.preset());
            statement.setString(14, updated.protocol());
            statement.setString(15, updated.id());
            statement.executeUpdate();
        }
        return updated;
    }

    /// 删除助手：内置助手拒绝；其余助手的会话迁移到默认助手，绝不留下无主会话。
    public synchronized void deleteAssistant(String id) throws SQLException {
        Assistant assistant = assistant(id);
        if (assistant == null) {
            throw new SQLException("assistant not found");
        }
        if (assistant.builtin()) {
            throw new IllegalArgumentException("the built-in assistant cannot be deleted");
        }
        try (PreparedStatement move = connection.prepareStatement(
                "UPDATE chat_session SET assistant_id=? WHERE assistant_id=?")) {
            move.setString(1, DEFAULT_ASSISTANT_ID);
            move.setString(2, id);
            move.executeUpdate();
        }
        try (PreparedStatement delete = connection.prepareStatement(
                "DELETE FROM chat_assistant WHERE id=?")) {
            delete.setString(1, id);
            delete.executeUpdate();
        }
    }

    public synchronized Assistant duplicateAssistant(String id) throws SQLException {
        Assistant source = assistant(id);
        if (source == null) {
            throw new SQLException("assistant not found");
        }
        return createAssistant(new Assistant(UUID.randomUUID().toString(), source.name() + " 副本",
                source.avatar(), source.description(), source.systemPrompt(), source.openingMessage(),
                source.accountName(), source.model(), source.temperature(), source.maxTokens(),
                source.reasoningLevel(), source.quickPhrasesJson(), false, 0, 0,
                source.preset(), source.protocol()));
    }

    // ------------------------------------------------------------ sessions --

    public record SessionSummary(
            String id, String assistantId, String title, @Nullable String model,
            @Nullable String accountName, long createdAt, long updatedAt,
            int messageCount, @Nullable String lastMessage) {
    }

    public record Session(
            String id, String assistantId, String title, @Nullable String model,
            @Nullable String accountName, @Nullable String reasoningLevel,
            @Nullable String systemPrompt,
            long createdAt, long updatedAt, List<Node> nodes) {
    }

    public record Node(
            String id, String sessionId, int ordinal, String role,
            @Nullable String activeVariantId, long createdAt, List<Message> variants) {

        public @Nullable Message active() {
            if (variants.isEmpty()) {
                return null;
            }
            for (Message message : variants) {
                if (message.id().equals(activeVariantId)) {
                    return message;
                }
            }
            return variants.get(variants.size() - 1);
        }
    }

    public record Message(
            String id, String nodeId, int variantIndex, String content, String reasoning,
            String status, @Nullable String model, @Nullable String usageJson,
            long createdAt, @Nullable Long editedAt, @Nullable String blocksJson,
            List<Attachment> attachments) {
    }

    public record Attachment(
            String id, String sessionId, @Nullable String messageId, String name, String mime,
            String kind, long size, String sha256, String path,
            @Nullable String extractedTextPath, String extractStatus, @Nullable String extractError,
            long createdAt) {
    }

    public synchronized List<SessionSummary> sessions(@Nullable String assistantId) throws SQLException {
        String sql = """
                SELECT s.*,
                       (SELECT COUNT(*) FROM chat_message m JOIN chat_node n ON n.id=m.node_id
                         WHERE n.session_id=s.id) AS message_count,
                       (SELECT m.content FROM chat_message m JOIN chat_node n ON n.id=m.node_id
                         WHERE n.session_id=s.id AND m.status='done'
                         ORDER BY n.ordinal DESC, m.variant_index DESC LIMIT 1) AS last_message
                FROM chat_session s
                """ + (assistantId == null ? "" : " WHERE s.assistant_id=? ") + " ORDER BY s.updated_at DESC";
        List<SessionSummary> result = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            if (assistantId != null) {
                statement.setString(1, assistantId);
            }
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    result.add(new SessionSummary(
                            rs.getString("id"), rs.getString("assistant_id"), rs.getString("title"),
                            rs.getString("model"), rs.getString("account_name"),
                            rs.getLong("created_at"), rs.getLong("updated_at"),
                            rs.getInt("message_count"), rs.getString("last_message")));
                }
            }
        }
        return result;
    }

    public synchronized @Nullable Session session(String id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM chat_session WHERE id=?")) {
            statement.setString(1, id);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Session(rs.getString("id"), rs.getString("assistant_id"),
                        rs.getString("title"), rs.getString("model"), rs.getString("account_name"),
                        rs.getString("reasoning_level"), rs.getString("system_prompt"),
                        rs.getLong("created_at"), rs.getLong("updated_at"), nodes(id));
            }
        }
    }

    public synchronized void requireSession(String id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM chat_session WHERE id=?")) {
            statement.setString(1, id);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("session not found");
                }
            }
        }
    }

    public synchronized String sessionAssistant(String sessionId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT assistant_id FROM chat_session WHERE id=?")) {
            statement.setString(1, sessionId);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("session not found");
                }
                return rs.getString(1);
            }
        }
    }

    private List<Node> nodes(String sessionId) throws SQLException {
        List<Node> nodes = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM chat_node WHERE session_id=? ORDER BY ordinal")) {
            statement.setString(1, sessionId);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    String nodeId = rs.getString("id");
                    nodes.add(new Node(nodeId, sessionId, rs.getInt("ordinal"), rs.getString("role"),
                            rs.getString("active_variant_id"), rs.getLong("created_at"),
                            messages(nodeId)));
                }
            }
        }
        return nodes;
    }

    private List<Message> messages(String nodeId) throws SQLException {
        List<Message> messages = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM chat_message WHERE node_id=? ORDER BY variant_index")) {
            statement.setString(1, nodeId);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    String id = rs.getString("id");
                    messages.add(new Message(id, nodeId, rs.getInt("variant_index"),
                            rs.getString("content"), rs.getString("reasoning"), rs.getString("status"),
                            rs.getString("model"), rs.getString("usage_json"), rs.getLong("created_at"),
                            nullableLong(rs, "edited_at"), rs.getString("blocks_json"),
                            attachmentsForMessage(id)));
                }
            }
        }
        return messages;
    }

    /// Compatibility overload: snapshots the assistant's current prompt.
    public synchronized Session createSession(String assistantId, String title,
                                              @Nullable String model,
                                              @Nullable String accountName) throws SQLException {
        ChatStore.Assistant assistant = assistant(assistantId);
        return createSession(assistantId, title, model, accountName,
                assistant == null ? null : assistant.systemPrompt());
    }

    public synchronized Session createSession(String assistantId, String title,
                                              @Nullable String model,
                                              @Nullable String accountName,
                                              @Nullable String systemPrompt) throws SQLException {
        long now = System.currentTimeMillis();
        String id = UUID.randomUUID().toString();
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO chat_session
                  (id, assistant_id, title, model, account_name, created_at, updated_at, system_prompt)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")) {
            statement.setString(1, id);
            statement.setString(2, assistantId);
            statement.setString(3, title);
            statement.setString(4, model);
            statement.setString(5, accountName);
            statement.setLong(6, now);
            statement.setLong(7, now);
            statement.setString(8, systemPrompt);
            statement.executeUpdate();
        }
        return new Session(id, assistantId, title, model, accountName, null, systemPrompt,
                now, now, List.of());
    }

    /// The portable form of one session (`format: hdsl-chat-session`, version 1).
    /// Attachments appear as metadata only: the files are content-addressed and
    /// stay on this panel.
    ///
    /// @return the envelope, or `null` when the session is gone
    public synchronized @Nullable JsonObject exportJson(String sessionId) throws SQLException {
        JsonObject root = new JsonObject();
        root.addProperty("format", "hdsl-chat-session");
        root.addProperty("version", 1);
        root.addProperty("exportedAt", System.currentTimeMillis());
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM chat_session WHERE id=?")) {
            statement.setString(1, sessionId);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                JsonObject session = new JsonObject();
                addNullable(session, "title", rs.getString("title"));
                addNullable(session, "assistantId", rs.getString("assistant_id"));
                addNullable(session, "model", rs.getString("model"));
                addNullable(session, "account", rs.getString("account_name"));
                addNullable(session, "reasoningLevel", rs.getString("reasoning_level"));
                addNullable(session, "systemPrompt", rs.getString("system_prompt"));
                session.addProperty("createdAt", rs.getLong("created_at"));
                session.addProperty("updatedAt", rs.getLong("updated_at"));
                root.add("session", session);
            }
        }

        record NodeRef(String id) {
        }
        List<NodeRef> refs = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT id, role FROM chat_node WHERE session_id=? ORDER BY ordinal")) {
            statement.setString(1, sessionId);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    refs.add(new NodeRef(rs.getString(1) + "\u0000" + rs.getString(2)));
                }
            }
        }

        JsonArray nodes = new JsonArray();
        for (NodeRef ref : refs) {
            int split = ref.id().indexOf('\u0000');
            String nodeId = ref.id().substring(0, split);
            String role = ref.id().substring(split + 1);
            JsonObject node = new JsonObject();
            node.addProperty("role", role);
            JsonArray variants = new JsonArray();
            int activeIndex = 0;
            String active = null;
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT active_variant_id FROM chat_node WHERE id=?")) {
                statement.setString(1, nodeId);
                try (ResultSet rs = statement.executeQuery()) {
                    if (rs.next()) {
                        active = rs.getString(1);
                    }
                }
            }
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT id, variant_index, content, reasoning, status, model, usage_json,
                           created_at, edited_at, parts_json, blocks_json, sources_json, latest_reminder
                    FROM chat_message WHERE node_id=? ORDER BY variant_index""")) {
                statement.setString(1, nodeId);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        if (active != null && active.equals(rs.getString(1))) {
                            activeIndex = variants.size();
                        }
                        JsonObject variant = new JsonObject();
                        addNullable(variant, "content", rs.getString(3));
                        addNullable(variant, "reasoning", rs.getString(4));
                        addNullable(variant, "status", rs.getString(5));
                        addNullable(variant, "model", rs.getString(6));
                        addNullable(variant, "usageJson", rs.getString(7));
                        variant.addProperty("createdAt", rs.getLong(8));
                        Long edited = rs.getObject(9) == null ? null : rs.getLong(9);
                        if (edited != null) {
                            variant.addProperty("editedAt", edited);
                        }
                        addNullable(variant, "partsJson", rs.getString(10));
                        addNullable(variant, "blocksJson", rs.getString(11));
                        addNullable(variant, "sourcesJson", rs.getString(12));
                        addNullable(variant, "latestReminder", rs.getString(13));
                        variants.add(variant);
                    }
                }
            }
            node.add("variants", variants);
            node.addProperty("activeVariantIndex", activeIndex);
            nodes.add(node);
        }
        root.add("nodes", nodes);

        JsonArray attachments = new JsonArray();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT name, mime, kind, size, sha256 FROM chat_attachment WHERE session_id=?")) {
            statement.setString(1, sessionId);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    JsonObject item = new JsonObject();
                    item.addProperty("name", rs.getString(1));
                    item.addProperty("mime", rs.getString(2));
                    item.addProperty("kind", rs.getString(3));
                    item.addProperty("size", rs.getLong(4));
                    item.addProperty("sha256", rs.getString(5));
                    attachments.add(item);
                }
            }
        }
        root.add("attachments", attachments);
        return root;
    }

    /// Writes an imported session: one node per message, one variant each.
    ///
    /// @return the new session id
    public synchronized String importSession(String assistantId, String title,
                                             @Nullable String systemPrompt,
                                             List<ChatArchive.ImportedNode> nodes)
            throws SQLException {
        long now = System.currentTimeMillis();
        String id = UUID.randomUUID().toString();
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO chat_session
                      (id, assistant_id, title, model, account_name, created_at, updated_at,
                       system_prompt, title_auto)
                    VALUES (?, ?, ?, NULL, NULL, ?, ?, ?, 0)""")) {
                statement.setString(1, id);
                statement.setString(2, assistantId);
                statement.setString(3, title);
                statement.setLong(4, now);
                statement.setLong(5, now);
                statement.setString(6, systemPrompt);
                statement.executeUpdate();
            }
            int ordinal = 0;
            for (ChatArchive.ImportedNode node : nodes) {
                String nodeId = UUID.randomUUID().toString();
                String messageId = UUID.randomUUID().toString();
                try (PreparedStatement statement = connection.prepareStatement("""
                        INSERT INTO chat_node (id, session_id, ordinal, role, active_variant_id, created_at)
                        VALUES (?, ?, ?, ?, ?, ?)""")) {
                    statement.setString(1, nodeId);
                    statement.setString(2, id);
                    statement.setInt(3, ordinal++);
                    statement.setString(4, node.role());
                    statement.setString(5, messageId);
                    statement.setLong(6, node.createdAt());
                    statement.executeUpdate();
                }
                try (PreparedStatement statement = connection.prepareStatement("""
                        INSERT INTO chat_message
                          (id, node_id, variant_index, content, reasoning, status, created_at)
                        VALUES (?, ?, 0, ?, ?, ?, ?)""")) {
                    statement.setString(1, messageId);
                    statement.setString(2, nodeId);
                    statement.setString(3, node.content());
                    statement.setString(4, node.reasoning());
                    statement.setString(5, node.status());
                    statement.setLong(6, node.createdAt());
                    statement.executeUpdate();
                }
            }
            connection.commit();
            return id;
        } catch (SQLException | RuntimeException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(autoCommit);
        }
    }

    private static void addNullable(JsonObject object, String name, @Nullable String value) {
        if (value != null) {
            object.addProperty(name, value);
        }
    }

    /// Forks a whole session — nodes, messages (with their variants) and
    /// attachment rows — under another assistant. The attachment files are
    /// content-addressed and shared: pruning keeps a file while any row names
    /// it, so deleting either session cannot break the other.
    ///
    /// @param sourceId    the session to copy
    /// @param assistantId the assistant the copy belongs to
    /// @param title       the copy's title
    /// @return the new session id
    public synchronized String forkSession(String sourceId, String assistantId, String title)
            throws SQLException {
        long now = System.currentTimeMillis();
        String newId = UUID.randomUUID().toString();
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO chat_session
                      (id, assistant_id, title, model, account_name, created_at, updated_at,
                       reasoning_level, title_auto, system_prompt)
                    SELECT ?, ?, ?, model, account_name, ?, ?, reasoning_level, 0, system_prompt
                    FROM chat_session WHERE id=?""")) {
                statement.setString(1, newId);
                statement.setString(2, assistantId);
                statement.setString(3, title);
                statement.setLong(4, now);
                statement.setLong(5, now);
                statement.setString(6, sourceId);
                if (statement.executeUpdate() == 0) {
                    throw new SQLException("session " + sourceId + " disappeared during the fork");
                }
            }

            record SourceNode(String id, int ordinal, String role, @Nullable String activeVariant) {
            }
            List<SourceNode> nodes = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT id, ordinal, role, active_variant_id FROM chat_node
                    WHERE session_id=? ORDER BY ordinal""")) {
                statement.setString(1, sourceId);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        nodes.add(new SourceNode(rs.getString(1), rs.getInt(2), rs.getString(3),
                                rs.getString(4)));
                    }
                }
            }

            Map<String, String> messageIds = new HashMap<>();
            for (SourceNode node : nodes) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT id FROM chat_message WHERE node_id=? ORDER BY variant_index")) {
                    statement.setString(1, node.id());
                    try (ResultSet rs = statement.executeQuery()) {
                        while (rs.next()) {
                            messageIds.put(rs.getString(1), UUID.randomUUID().toString());
                        }
                    }
                }
            }

            for (SourceNode node : nodes) {
                String nodeId = UUID.randomUUID().toString();
                String active = node.activeVariant() == null ? null : messageIds.get(node.activeVariant());
                try (PreparedStatement statement = connection.prepareStatement("""
                        INSERT INTO chat_node (id, session_id, ordinal, role, active_variant_id, created_at)
                        VALUES (?, ?, ?, ?, ?, ?)""")) {
                    statement.setString(1, nodeId);
                    statement.setString(2, newId);
                    statement.setInt(3, node.ordinal());
                    statement.setString(4, node.role());
                    statement.setString(5, active);
                    statement.setLong(6, now);
                    statement.executeUpdate();
                }
                try (PreparedStatement statement = connection.prepareStatement("""
                        SELECT id, variant_index, content, reasoning, status, model, usage_json,
                               created_at, edited_at, parts_json, blocks_json, sources_json,
                               latest_reminder
                        FROM chat_message WHERE node_id=? ORDER BY variant_index""")) {
                    statement.setString(1, node.id());
                    try (ResultSet rs = statement.executeQuery()) {
                        while (rs.next()) {
                            try (PreparedStatement insert = connection.prepareStatement("""
                                    INSERT INTO chat_message
                                      (id, node_id, variant_index, content, reasoning, status, model,
                                       usage_json, created_at, edited_at, parts_json, blocks_json,
                                       sources_json, latest_reminder)
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")) {
                                insert.setString(1, messageIds.get(rs.getString(1)));
                                insert.setString(2, nodeId);
                                insert.setInt(3, rs.getInt(2));
                                insert.setString(4, rs.getString(3));
                                insert.setString(5, rs.getString(4));
                                insert.setString(6, rs.getString(5));
                                insert.setString(7, rs.getString(6));
                                insert.setString(8, rs.getString(7));
                                insert.setLong(9, rs.getLong(8));
                                insert.setObject(10, rs.getObject(9));
                                insert.setString(11, rs.getString(10));
                                insert.setString(12, rs.getString(11));
                                insert.setString(13, rs.getString(12));
                                insert.setString(14, rs.getString(13));
                                insert.executeUpdate();
                            }
                        }
                    }
                }
            }

            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT message_id, name, mime, kind, size, sha256, path, extracted_text_path,
                           extract_status, extract_error, created_at, remote_file_id,
                           remote_file_purpose, remote_uploaded_at
                    FROM chat_attachment WHERE session_id=?""")) {
                statement.setString(1, sourceId);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        String messageId = rs.getString(1);
                        try (PreparedStatement insert = connection.prepareStatement("""
                                INSERT INTO chat_attachment
                                  (id, session_id, message_id, name, mime, kind, size, sha256, path,
                                   extracted_text_path, extract_status, extract_error, created_at,
                                   remote_file_id, remote_file_purpose, remote_uploaded_at)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")) {
                            insert.setString(1, UUID.randomUUID().toString());
                            insert.setString(2, newId);
                            insert.setString(3, messageId == null ? null : messageIds.get(messageId));
                            insert.setString(4, rs.getString(2));
                            insert.setString(5, rs.getString(3));
                            insert.setString(6, rs.getString(4));
                            insert.setLong(7, rs.getLong(5));
                            insert.setString(8, rs.getString(6));
                            insert.setString(9, rs.getString(7));
                            insert.setString(10, rs.getString(8));
                            insert.setString(11, rs.getString(9));
                            insert.setString(12, rs.getString(10));
                            insert.setLong(13, rs.getLong(11));
                            insert.setString(14, rs.getString(12));
                            insert.setString(15, rs.getString(13));
                            insert.setObject(16, rs.getObject(14));
                            insert.executeUpdate();
                        }
                    }
                }
            }

            connection.commit();
            return newId;
        } catch (SQLException | RuntimeException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(autoCommit);
        }
    }

    public synchronized void updateSession(String id, @Nullable String title,
                                           @Nullable String model,
                                           @Nullable String accountName,
                                           @Nullable String reasoningLevel) throws SQLException {
        StringBuilder sql = new StringBuilder("UPDATE chat_session SET updated_at=?");
        List<Object> values = new ArrayList<>();
        values.add(System.currentTimeMillis());
        if (title != null) {
            sql.append(", title=?");
            values.add(title);
        }
        if (model != null) {
            sql.append(", model=?");
            values.add(model.isEmpty() ? null : model);
        }
        if (accountName != null) {
            sql.append(", account_name=?");
            values.add(accountName.isEmpty() ? null : accountName);
        }
        if (reasoningLevel != null) {
            sql.append(", reasoning_level=?");
            values.add(reasoningLevel.isEmpty() ? null : reasoningLevel);
        }
        sql.append(" WHERE id=?");
        values.add(id);
        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            for (int i = 0; i < values.size(); i++) {
                statement.setObject(i + 1, values.get(i));
            }
            statement.executeUpdate();
        }
    }

    public synchronized void touchSession(String id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE chat_session SET updated_at=? WHERE id=?")) {
            statement.setLong(1, System.currentTimeMillis());
            statement.setString(2, id);
            statement.executeUpdate();
        }
    }

    /// 标题是否仍由服务端自动生成；用户手动改名后置 false。
    public synchronized boolean titleAuto(String id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT title_auto FROM chat_session WHERE id=?")) {
            statement.setString(1, id);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() && rs.getInt(1) != 0;
            }
        }
    }

    public synchronized void setTitleAuto(String id, boolean auto) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE chat_session SET title_auto=? WHERE id=?")) {
            statement.setInt(1, auto ? 1 : 0);
            statement.setString(2, id);
            statement.executeUpdate();
        }
    }

    /// 服务端标题只在会话还处于自动模式时写入，避免覆盖用户刚改的名字。
    public synchronized void setTitleIfAuto(String id, String title) throws SQLException {
        if (title == null || title.isBlank()) {
            return;
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE chat_session SET title=?, title_auto=0, updated_at=? WHERE id=? AND title_auto=1")) {
            statement.setString(1, title.trim());
            statement.setLong(2, System.currentTimeMillis());
            statement.setString(3, id);
            statement.executeUpdate();
        }
    }

    /// 删除会话，返回它的附件（调用方负责删除磁盘文件）。
    public synchronized List<Attachment> deleteSession(String id) throws SQLException {
        List<Attachment> attachments = attachmentsForSession(id);
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM chat_session WHERE id=?")) {
            statement.setString(1, id);
            statement.executeUpdate();
        }
        return attachments;
    }

    // --------------------------------------------------------------- nodes --

    private int nextOrdinal(String sessionId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COALESCE(MAX(ordinal), -1) + 1 FROM chat_node WHERE session_id=?")) {
            statement.setString(1, sessionId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private String insertNode(String sessionId, String role, @Nullable String activeVariantId,
                              long createdAt) throws SQLException {
        String id = UUID.randomUUID().toString();
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO chat_node (id, session_id, ordinal, role, active_variant_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?)""")) {
            statement.setString(1, id);
            statement.setString(2, sessionId);
            statement.setInt(3, nextOrdinal(sessionId));
            statement.setString(4, role);
            statement.setString(5, activeVariantId);
            statement.setLong(6, createdAt);
            statement.executeUpdate();
        }
        return id;
    }

    private Message insertMessage(String nodeId, int variantIndex, String content, String reasoning,
                                  String status, @Nullable String model, @Nullable String usageJson,
                                  long createdAt) throws SQLException {
        String id = UUID.randomUUID().toString();
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO chat_message
                  (id, node_id, variant_index, content, reasoning, status, model, usage_json, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""")) {
            statement.setString(1, id);
            statement.setString(2, nodeId);
            statement.setInt(3, variantIndex);
            statement.setString(4, content);
            statement.setString(5, reasoning);
            statement.setString(6, status);
            statement.setString(7, model);
            statement.setString(8, usageJson);
            statement.setLong(9, createdAt);
            statement.executeUpdate();
        }
        return new Message(id, nodeId, variantIndex, content, reasoning, status, model, usageJson,
                createdAt, null, null, List.of());
    }

    private int nextVariant(String nodeId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COALESCE(MAX(variant_index), -1) + 1 FROM chat_message WHERE node_id=?")) {
            statement.setString(1, nodeId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    /// 追加一条用户节点，并把附件挂到这条消息上。
    public synchronized Node appendUserNode(String sessionId, String content,
                                            @Nullable String model,
                                            List<String> attachmentIds) throws SQLException {
        long now = System.currentTimeMillis();
        String nodeId = insertNode(sessionId, "user", null, now);
        Message message = insertMessage(nodeId, 0, content, "", "done", model, null, now);
        setActiveVariant(nodeId, message.id());
        for (String attachmentId : attachmentIds) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE chat_attachment SET message_id=? WHERE id=? AND session_id=?")) {
                statement.setString(1, message.id());
                statement.setString(2, attachmentId);
                statement.setString(3, sessionId);
                statement.executeUpdate();
            }
        }
        touchSession(sessionId);
        return new Node(nodeId, sessionId, 0, "user", message.id(), now,
                List.of(new Message(message.id(), nodeId, 0, content, "", "done", model, null,
                        now, null, null, attachmentsForMessage(message.id()))));
    }

    /// 新建一个空的助手节点（状态 streaming），用于本轮生成。
    public synchronized Node beginAssistantNode(String sessionId, @Nullable String model) throws SQLException {
        long now = System.currentTimeMillis();
        String nodeId = insertNode(sessionId, "assistant", null, now);
        Message message = insertMessage(nodeId, 0, "", "", "streaming", model, null, now);
        setActiveVariant(nodeId, message.id());
        touchSession(sessionId);
        return new Node(nodeId, sessionId, 0, "assistant", message.id(), now, List.of(message));
    }

    public synchronized Message addVariant(String nodeId, String content, String reasoning,
                                           String status, @Nullable String model,
                                           @Nullable String usageJson) throws SQLException {
        long now = System.currentTimeMillis();
        Message message = insertMessage(nodeId, nextVariant(nodeId), content, reasoning, status,
                model, usageJson, now);
        setActiveVariant(nodeId, message.id());
        return message;
    }

    public synchronized void setActiveVariant(String nodeId, String messageId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE chat_node SET active_variant_id=? WHERE id=?")) {
            statement.setString(1, messageId);
            statement.setString(2, nodeId);
            statement.executeUpdate();
        }
    }

    public synchronized @Nullable Message message(String messageId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM chat_message WHERE id=?")) {
            statement.setString(1, messageId);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Message(messageId, rs.getString("node_id"), rs.getInt("variant_index"),
                        rs.getString("content"), rs.getString("reasoning"), rs.getString("status"),
                        rs.getString("model"), rs.getString("usage_json"), rs.getLong("created_at"),
                        nullableLong(rs, "edited_at"), rs.getString("blocks_json"),
                        attachmentsForMessage(messageId));
            }
        }
    }

    public synchronized void updateMessage(String messageId, String content, String reasoning,
                                           String status, @Nullable String usageJson,
                                           boolean edited) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE chat_message SET content=?, reasoning=?, status=?, usage_json=?,
                  edited_at=CASE WHEN ? THEN ? ELSE edited_at END WHERE id=?""")) {
            statement.setString(1, content);
            statement.setString(2, reasoning);
            statement.setString(3, status);
            statement.setString(4, usageJson);
            statement.setInt(5, edited ? 1 : 0);
            statement.setLong(6, System.currentTimeMillis());
            statement.setString(7, messageId);
            statement.executeUpdate();
        }
    }

    /// 助手回合的结构化 parts（thinking / text / tool / notice），每条助手消息都会写入。
    public synchronized void updateParts(String messageId, @Nullable String partsJson)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE chat_message SET parts_json=? WHERE id=?")) {
            statement.setString(1, partsJson);
            statement.setString(2, messageId);
            statement.executeUpdate();
        }
    }

    public synchronized @Nullable String partsJson(String messageId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT parts_json FROM chat_message WHERE id=?")) {
            statement.setString(1, messageId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getString("parts_json") : null;
            }
        }
    }

    /// 排查留底：上游未清洗原始流文本与元数据，仅落库供 SQL 直查，不下发前端也不进模型上下文。
    public synchronized void updateRawTrace(String messageId, @Nullable String rawTraceJson)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE chat_message SET raw_trace_json=? WHERE id=?")) {
            statement.setString(1, rawTraceJson);
            statement.setString(2, messageId);
            statement.executeUpdate();
        }
    }

    public synchronized @Nullable String rawTrace(String messageId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT raw_trace_json FROM chat_message WHERE id=?")) {
            statement.setString(1, messageId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getString("raw_trace_json") : null;
            }
        }
    }

    /// DeepSeek 官方协议的原生内容块（text / thinking / server tool / 结果）。
    public synchronized void updateBlocks(String messageId, @Nullable String blocksJson)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE chat_message SET blocks_json=? WHERE id=?")) {
            statement.setString(1, blocksJson);
            statement.setString(2, messageId);
            statement.executeUpdate();
        }
    }

    public synchronized @Nullable String blocksJson(String messageId) throws SQLException {
        return stringColumn("blocks_json", messageId);
    }

    /// 展示用来源与工具轮次，形状与 `MessageItem` 现有的 `sources` / `tools` 对齐。
    public synchronized void updateSources(String messageId, @Nullable String sourcesJson)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE chat_message SET sources_json=? WHERE id=?")) {
            statement.setString(1, sourcesJson);
            statement.setString(2, messageId);
            statement.executeUpdate();
        }
    }

    public synchronized @Nullable String sourcesJson(String messageId) throws SQLException {
        return stringColumn("sources_json", messageId);
    }

    public synchronized void updateLatestReminder(String messageId, @Nullable String reminder)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE chat_message SET latest_reminder=? WHERE id=?")) {
            statement.setString(1, reminder);
            statement.setString(2, messageId);
            statement.executeUpdate();
        }
    }

    public synchronized @Nullable String latestReminder(String messageId) throws SQLException {
        return stringColumn("latest_reminder", messageId);
    }

    private @Nullable String stringColumn(String column, String messageId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT " + column + " FROM chat_message WHERE id=?")) {
            statement.setString(1, messageId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getString(column) : null;
            }
        }
    }

    public synchronized void truncateAfter(String sessionId, String nodeId) throws SQLException {
        try (PreparedStatement ordinal = connection.prepareStatement(
                "SELECT ordinal FROM chat_node WHERE id=? AND session_id=?")) {
            ordinal.setString(1, nodeId);
            ordinal.setString(2, sessionId);
            try (ResultSet rs = ordinal.executeQuery()) {
                if (!rs.next()) {
                    return;
                }
                int value = rs.getInt(1);
                deleteAttachmentsFrom(sessionId, value, false);
                try (PreparedStatement delete = connection.prepareStatement("""
                        DELETE FROM chat_node WHERE session_id=? AND ordinal>?
                        """)) {
                    delete.setString(1, sessionId);
                    delete.setInt(2, value);
                    delete.executeUpdate();
                }
            }
        }
        touchSession(sessionId);
    }

    public synchronized void deleteNodeAndAfter(String sessionId, String nodeId) throws SQLException {
        try (PreparedStatement ordinal = connection.prepareStatement(
                "SELECT ordinal FROM chat_node WHERE id=? AND session_id=?")) {
            ordinal.setString(1, nodeId);
            ordinal.setString(2, sessionId);
            try (ResultSet rs = ordinal.executeQuery()) {
                if (!rs.next()) {
                    return;
                }
                int value = rs.getInt(1);
                deleteAttachmentsFrom(sessionId, value, true);
                try (PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM chat_node WHERE session_id=? AND ordinal>=?")) {
                    delete.setString(1, sessionId);
                    delete.setInt(2, value);
                    delete.executeUpdate();
                }
            }
        }
        touchSession(sessionId);
    }

    /// 删除节点前先清掉它们的附件记录；磁盘文件由调用方 [ChatAttachments#pruneOrphans] 清。
    private void deleteAttachmentsFrom(String sessionId, int ordinal, boolean inclusive)
            throws SQLException {
        String operator = inclusive ? ">=" : ">";
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM chat_attachment WHERE message_id IN ("
                        + "SELECT m.id FROM chat_message m JOIN chat_node n ON n.id=m.node_id "
                        + "WHERE n.session_id=? AND n.ordinal " + operator + " ?)")) {
            statement.setString(1, sessionId);
            statement.setInt(2, ordinal);
            statement.executeUpdate();
        }
    }

    /// 上下文：每个节点取 active variant，按 ordinal 排列。
    public synchronized List<Node> context(String sessionId) throws SQLException {
        return nodes(sessionId);
    }

    // --------------------------------------------------------- attachments --

    public synchronized Attachment addAttachment(String sessionId, @Nullable String messageId,
                                                 String name, String mime, String kind, long size,
                                                 String sha256, String path,
                                                 @Nullable String extractedTextPath,
                                                 String extractStatus,
                                                 @Nullable String extractError) throws SQLException {
        long now = System.currentTimeMillis();
        String id = UUID.randomUUID().toString();
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO chat_attachment
                  (id, session_id, message_id, name, mime, kind, size, sha256, path,
                   extracted_text_path, extract_status, extract_error, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")) {
            statement.setString(1, id);
            statement.setString(2, sessionId);
            statement.setString(3, messageId);
            statement.setString(4, name);
            statement.setString(5, mime);
            statement.setString(6, kind);
            statement.setLong(7, size);
            statement.setString(8, sha256);
            statement.setString(9, path);
            statement.setString(10, extractedTextPath);
            statement.setString(11, extractStatus);
            statement.setString(12, extractError);
            statement.setLong(13, now);
            statement.executeUpdate();
        }
        touchSession(sessionId);
        return new Attachment(id, sessionId, messageId, name, mime, kind, size, sha256, path,
                extractedTextPath, extractStatus, extractError, now);
    }

    public synchronized @Nullable Attachment attachment(String id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM chat_attachment WHERE id=?")) {
            statement.setString(1, id);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? readAttachment(rs) : null;
            }
        }
    }

    public synchronized List<Attachment> attachmentsForMessage(String messageId) throws SQLException {
        List<Attachment> result = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM chat_attachment WHERE message_id=? ORDER BY created_at")) {
            statement.setString(1, messageId);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    result.add(readAttachment(rs));
                }
            }
        }
        return result;
    }

    public synchronized List<Attachment> attachmentsForSession(String sessionId) throws SQLException {
        List<Attachment> result = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM chat_attachment WHERE session_id=? ORDER BY created_at")) {
            statement.setString(1, sessionId);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    result.add(readAttachment(rs));
                }
            }
        }
        return result;
    }

    private static Attachment readAttachment(ResultSet rs) throws SQLException {
        return new Attachment(rs.getString("id"), rs.getString("session_id"),
                rs.getString("message_id"), rs.getString("name"), rs.getString("mime"),
                rs.getString("kind"), rs.getLong("size"), rs.getString("sha256"),
                rs.getString("path"), rs.getString("extracted_text_path"),
                rs.getString("extract_status"), rs.getString("extract_error"),
                rs.getLong("created_at"));
    }

    public synchronized void setAttachmentExtraction(String id, @Nullable String textPath,
                                                     String status,
                                                     @Nullable String error) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE chat_attachment SET extracted_text_path=?, extract_status=?, extract_error=? WHERE id=?")) {
            statement.setString(1, textPath);
            statement.setString(2, status);
            statement.setString(3, error);
            statement.setString(4, id);
            statement.executeUpdate();
        }
    }

    public synchronized void setRemoteFile(String id, String fileId, @Nullable String purpose)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE chat_attachment SET remote_file_id=?, remote_file_purpose=?, remote_uploaded_at=? WHERE id=?")) {
            statement.setString(1, fileId);
            statement.setString(2, purpose);
            statement.setLong(3, System.currentTimeMillis());
            statement.setString(4, id);
            statement.executeUpdate();
        }
    }

    public synchronized @Nullable String remoteFileId(String attachmentId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT remote_file_id FROM chat_attachment WHERE id=?")) {
            statement.setString(1, attachmentId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    public synchronized void deleteAttachment(String id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM chat_attachment WHERE id=?")) {
            statement.setString(1, id);
            statement.executeUpdate();
        }
    }

    // ------------------------------------------------------------ profiles --

    public record AccountProfile(
            String accountName, @Nullable String protocol, @Nullable String baseOverride,
            @Nullable String modelsPath, @Nullable String chatPath, @Nullable String authStyle,
            String extraHeadersJson, String modelsJson, @Nullable Long modelsFetchedAt,
            @Nullable String lastProbeJson, long updatedAt) {
    }

    public synchronized @Nullable AccountProfile profile(String accountName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM chat_account_profile WHERE account_name=?")) {
            statement.setString(1, accountName);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new AccountProfile(rs.getString("account_name"), rs.getString("protocol"),
                        rs.getString("base_override"), rs.getString("models_path"),
                        rs.getString("chat_path"), rs.getString("auth_style"),
                        rs.getString("extra_headers_json"), rs.getString("models_json"),
                        nullableLong(rs, "models_fetched_at"), rs.getString("last_probe_json"),
                        rs.getLong("updated_at"));
            }
        }
    }

    public synchronized void saveProfile(AccountProfile profile) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement("""
                UPDATE chat_account_profile SET
                  protocol=?, base_override=?, models_path=?, chat_path=?, auth_style=?,
                  extra_headers_json=?, models_json=?, models_fetched_at=?, last_probe_json=?, updated_at=?
                WHERE account_name=?""")) {
            bindProfile(update, profile);
            update.setString(11, profile.accountName());
            if (update.executeUpdate() > 0) return;
        }
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO chat_account_profile
                  (protocol, base_override, models_path, chat_path, auth_style,
                   extra_headers_json, models_json, models_fetched_at, last_probe_json, updated_at, account_name)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")) {
            bindProfile(insert, profile);
            insert.setString(11, profile.accountName());
            insert.executeUpdate();
        }
    }

    private static void bindProfile(PreparedStatement s, AccountProfile profile) throws SQLException {
        s.setString(1, profile.protocol());
        s.setString(2, profile.baseOverride());
        s.setString(3, profile.modelsPath());
        s.setString(4, profile.chatPath());
        s.setString(5, profile.authStyle());
        s.setString(6, profile.extraHeadersJson());
        s.setString(7, profile.modelsJson());
        if (profile.modelsFetchedAt() == null) s.setNull(8, java.sql.Types.INTEGER);
        else s.setLong(8, profile.modelsFetchedAt());
        s.setString(9, profile.lastProbeJson());
        s.setLong(10, profile.updatedAt());
    }

    public record Capability(
            String accountName, String model, boolean vision, boolean files, boolean reasoning,
            boolean tools, int maxContext, int maxOutput, String source, long updatedAt,
            @Nullable String reasoningModeJson) {

        /// 兼容旧调用：没有思考声明。
        public Capability(String accountName, String model, boolean vision, boolean files,
                          boolean reasoning, boolean tools, int maxContext, int maxOutput,
                          String source, long updatedAt) {
            this(accountName, model, vision, files, reasoning, tools, maxContext, maxOutput,
                    source, updatedAt, null);
        }
    }

    public synchronized @Nullable Capability capability(String accountName, String model)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM chat_model_capability WHERE account_name=? AND model=?")) {
            statement.setString(1, accountName);
            statement.setString(2, model);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Capability(accountName, model, rs.getInt("vision") != 0,
                        rs.getInt("files") != 0, rs.getInt("reasoning") != 0,
                        rs.getInt("tools") != 0, rs.getInt("max_context"),
                        rs.getInt("max_output"), rs.getString("source"), rs.getLong("updated_at"),
                        rs.getString("reasoning_mode_json"));
            }
        }
    }

    public synchronized void saveCapability(Capability capability) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement("""
                UPDATE chat_model_capability SET
                  vision=?, files=?, reasoning=?, tools=?, max_context=?, max_output=?,
                  source=?, updated_at=?, reasoning_mode_json=?
                WHERE account_name=? AND model=?""")) {
            bindCapability(update, capability);
            update.setString(10, capability.accountName());
            update.setString(11, capability.model());
            if (update.executeUpdate() > 0) return;
        }
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO chat_model_capability
                  (vision, files, reasoning, tools, max_context, max_output,
                   source, updated_at, reasoning_mode_json, account_name, model)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")) {
            bindCapability(insert, capability);
            insert.setString(10, capability.accountName());
            insert.setString(11, capability.model());
            insert.executeUpdate();
        }
    }

    private static void bindCapability(PreparedStatement s, Capability capability) throws SQLException {
        s.setInt(1, capability.vision() ? 1 : 0);
        s.setInt(2, capability.files() ? 1 : 0);
        s.setInt(3, capability.reasoning() ? 1 : 0);
        s.setInt(4, capability.tools() ? 1 : 0);
        s.setInt(5, capability.maxContext());
        s.setInt(6, capability.maxOutput());
        s.setString(7, capability.source());
        s.setLong(8, capability.updatedAt());
        if (capability.reasoningModeJson() == null) s.setNull(9, java.sql.Types.VARCHAR);
        else s.setString(9, capability.reasoningModeJson());
    }

    public synchronized void deleteCapability(String accountName, String model) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM chat_model_capability WHERE account_name=? AND model=?")) {
            statement.setString(1, accountName);
            statement.setString(2, model);
            statement.executeUpdate();
        }
    }

    public synchronized List<Capability> capabilities(String accountName) throws SQLException {
        List<Capability> result = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM chat_model_capability WHERE account_name=? ORDER BY model")) {
            statement.setString(1, accountName);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    result.add(new Capability(accountName, rs.getString("model"),
                            rs.getInt("vision") != 0, rs.getInt("files") != 0,
                            rs.getInt("reasoning") != 0, rs.getInt("tools") != 0,
                            rs.getInt("max_context"), rs.getInt("max_output"),
                            rs.getString("source"), rs.getLong("updated_at"),
                            rs.getString("reasoning_mode_json")));
                }
            }
        }
        return result;
    }

    // --------------------------------------------------- reasoning health --

    /// 某个 (账户, 模型) 的思考运行时健康快照。`misses` 是「要求了思考却收到 0 字」
    /// 的累计次数，`samples` 是要求思考的轮次总数；`stale` 由上层按 misses 阈值判断。
    /// 连续 2 次「要求了思考却 0 字」即视为声明失效，模型管理里标红提示重测。
    public static final int REASONING_STALE_THRESHOLD = 2;

    public record ReasoningHealth(
            String accountName, String model, String level, int misses, int samples,
            @Nullable Long lastMissedAt, long updatedAt) {

        /// 连续 miss 达到阈值：探测声明可能已过期（端点改了行为），应重新探测。
        public boolean stale() {
            return misses >= REASONING_STALE_THRESHOLD;
        }
    }

    public synchronized @Nullable ReasoningHealth reasoningHealth(String accountName, String model)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM chat_reasoning_health WHERE account_name=? AND model=?")) {
            statement.setString(1, accountName);
            statement.setString(2, model);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return readHealth(rs, accountName, model);
            }
        }
    }

    public synchronized List<ReasoningHealth> reasoningHealths(String accountName) throws SQLException {
        List<ReasoningHealth> result = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM chat_reasoning_health WHERE account_name=? ORDER BY model")) {
            statement.setString(1, accountName);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    result.add(readHealth(rs, accountName, rs.getString("model")));
                }
            }
        }
        return result;
    }

    private static ReasoningHealth readHealth(ResultSet rs, String accountName, String model)
            throws SQLException {
        long missed = rs.getLong("last_missed_at");
        Long lastMissed = rs.wasNull() ? null : missed;
        return new ReasoningHealth(accountName, model, rs.getString("level"),
                rs.getInt("misses"), rs.getInt("samples"), lastMissed, rs.getLong("updated_at"));
    }

    /// 记一次「要求了思考」的回合观测。`thought` 为真时只累加 samples 并把
    /// 连续 misses 归零；为假时累加连续 misses 并更新时间戳。
    /// 同一 (账户, 模型) 一行，UPSERT。
    public synchronized void recordReasoningSample(String accountName, String model,
                                                   String level, boolean thought)
            throws SQLException {
        long now = System.currentTimeMillis();
        // Standard UPDATE-then-INSERT upsert on H2 without dialect-specific SQL.
        try (PreparedStatement update = connection.prepareStatement("""
                UPDATE chat_reasoning_health SET
                  level=?,
                  misses=CASE WHEN ? = 1 THEN 0 ELSE misses + 1 END,
                  samples=samples + 1,
                  last_missed_at=CASE WHEN ? = 1 THEN last_missed_at ELSE ? END,
                  updated_at=?
                WHERE account_name=? AND model=?""")) {
            update.setString(1, level == null ? "" : level);
            update.setInt(2, thought ? 1 : 0);
            update.setInt(3, thought ? 1 : 0);
            update.setLong(4, now);
            update.setLong(5, now);
            update.setString(6, accountName);
            update.setString(7, model);
            if (update.executeUpdate() > 0) return;
        }
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO chat_reasoning_health
                  (level, misses, samples, last_missed_at, updated_at, account_name, model)
                VALUES (?, ?, 1, ?, ?, ?, ?)""")) {
            insert.setString(1, level == null ? "" : level);
            insert.setInt(2, thought ? 0 : 1);
            if (thought) insert.setNull(3, java.sql.Types.INTEGER);
            else insert.setLong(3, now);
            insert.setLong(4, now);
            insert.setString(5, accountName);
            insert.setString(6, model);
            insert.executeUpdate();
        }
    }

    /// 清掉某个模型的健康记录（重新探测成功、手动恢复默认、或用户点「知道了」时）。
    public synchronized void clearReasoningHealth(String accountName, String model) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM chat_reasoning_health WHERE account_name=? AND model=?")) {
            statement.setString(1, accountName);
            statement.setString(2, model);
            statement.executeUpdate();
        }
    }

    // ------------------------------------------------------------ settings --

    public synchronized @Nullable String setting(String key) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT value FROM chat_setting WHERE key=?")) {
            statement.setString(1, key);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    public synchronized void putSetting(String key, String value) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE chat_setting SET value=? WHERE key=?")) {
            update.setString(1, value);
            update.setString(2, key);
            if (update.executeUpdate() > 0) return;
        }
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO chat_setting (value, key) VALUES (?, ?)")) {
            insert.setString(1, value);
            insert.setString(2, key);
            insert.executeUpdate();
        }
    }

    // ------------------------------------------------------------ stats -----

    public synchronized int countSessions() throws SQLException {
        return scalar("SELECT COUNT(*) FROM chat_session");
    }

    public synchronized int countMessages() throws SQLException {
        return scalar("SELECT COUNT(*) FROM chat_message");
    }

    public synchronized int countAttachments() throws SQLException {
        return scalar("SELECT COUNT(*) FROM chat_attachment");
    }

    private int scalar(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    public synchronized List<String> sessionIdsBefore(long cutoff) throws SQLException {
        List<String> result = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT id FROM chat_session WHERE updated_at < ?")) {
            statement.setLong(1, cutoff);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    result.add(rs.getString(1));
                }
            }
        }
        return result;
    }

    /// 所有仍被附件记录引用的磁盘路径（原文件与抽取文本）。
    public synchronized List<String> attachmentFilePaths() throws SQLException {
        List<String> result = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT path, extracted_text_path FROM chat_attachment")) {
            while (rs.next()) {
                result.add(rs.getString(1));
                String text = rs.getString(2);
                if (text != null) {
                    result.add(text);
                }
            }
        }
        return result;
    }

    public synchronized Connection connection() {
        return connection;
    }

    @Override
    public synchronized void close() {
        try {
            connection.close();
        } catch (SQLException ignored) {
            // Closing at shutdown; nothing useful to do with a failure.
        }
    }

    // ------------------------------------------------------------ helpers --

    static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    digest.update(buffer, 0, read);
                }
            }
            StringBuilder hex = new StringBuilder();
            for (byte value : digest.digest()) {
                hex.append(String.format("%02x", value & 0xff));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String sha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            StringBuilder hex = new StringBuilder();
            for (byte value : digest.digest(bytes)) {
                hex.append(String.format("%02x", value & 0xff));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String sha256(String text) {
        return sha256(text.getBytes(StandardCharsets.UTF_8));
    }

    private static @Nullable Double nullableDouble(ResultSet rs, String column) throws SQLException {
        double value = rs.getDouble(column);
        return rs.wasNull() ? null : value;
    }

    private static @Nullable Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static @Nullable Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }
}