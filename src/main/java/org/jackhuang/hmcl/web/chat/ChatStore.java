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

/// 聊天模块的 SQLite 存储（docs/chat.md §6）。
///
/// 一个会话就是按 `ordinal` 排列的节点列表；用户节点一条消息，助手节点可以有多个
/// variant，`active_variant_id` 决定当前显示与下一轮上下文。流式内容不逐 token 落库，
/// turn 管理器每隔一秒写一次快照，完成时再写最终文本。
///
/// 单用户面板，一个连接、方法级同步就够了：SQLite 的写锁本来就只有一把，连接池只会
/// 把并发换成 `SQLITE_BUSY`。
@NotNullByDefault
public final class ChatStore implements AutoCloseable {

    private static final int SCHEMA_VERSION = 7;
    private static final String DEFAULT_ASSISTANT_ID = "default";

    /** 冷却时长与急停（E-Stop）保持一致：1 小时。 */
    public static final java.time.Duration SWITCH_COOLDOWN =
            org.jackhuang.hmcl.web.emergency.EmergencyStop.COOLDOWN;
    private static final String ENGINE_STATE_FILE = "primary-engine.json";
    private static final String PREF_AUTO = "auto";

    private final Path root;
    private final Path filesDir;
    private final Path engineStateFile;
    private Connection connection;
    private volatile String engine; // "sqlite" (primary + H2 mirror) or "h2" (H2 primary / fallback)
    private volatile String fallbackNotice;
    private String preferredEngine = PREF_AUTO; // auto | sqlite | h2
    private long lastSwitchAtMillis;

    public ChatStore(Path dataDir) throws SQLException, IOException {
        this(dataDir, false);
    }

    /** Package-private test entry allowing simulated native-SQLite failure to test H2 fallback + rescue. */
    ChatStore(Path dataDir, boolean forceSqliteUnavailable) throws SQLException, IOException {
        this.root = dataDir.resolve("chat");
        this.filesDir = root.resolve("files");
        this.engineStateFile = root.resolve(ENGINE_STATE_FILE);
        Files.createDirectories(filesDir);
        chmodPrivate(root);
        chmodPrivate(filesDir);
        ensureJdbcDriversRegistered();
        loadEngineState();

        String pref = preferredEngine;
        if ("h2".equals(pref) && !forceSqliteUnavailable) {
            openAsH2Primary("user preference: h2 primary");
            return;
        }
        openWithPreference(pref, forceSqliteUnavailable);
    }

    /**
     * 显式实例化并注册 JDBC 驱动，不依赖 fat jar 的 {@code META-INF/services/java.sql.Driver}：
     * 该 service 文件一旦因打包合并被截断（例如 Gradle 9 默认 duplicatesStrategy=EXCLUDE
     * 把同名 service 合并前删掉），DriverManager 会报 "No suitable driver found"，
     * 而 {@code DriverManager.registerDriver(new org.h2.Driver())} 与类加载解耦，永远可靠。
     */
    private static void ensureJdbcDriversRegistered() {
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
        try {
            java.sql.Driver sqlite = (java.sql.Driver) Class.forName("org.sqlite.JDBC").getDeclaredConstructor().newInstance();
            boolean already = false;
            var it = DriverManager.getDrivers();
            while (it.hasMoreElements()) {
                if (it.nextElement().getClass().getName().equals("org.sqlite.JDBC")) { already = true; break; }
            }
            if (!already) DriverManager.registerDriver(sqlite);
        } catch (Throwable t) {
            // org.sqlite.JDBC 类本身通常不加载 native；真正加载失败发生在 getConnection 时，
            // 由 openSqlite 的调用方按「主库不可用才切 H2」处理，这里只记录不阻断。
            LOG_WARN.accept("Failed to pre-register SQLite JDBC driver class: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private void openWithPreference(String pref, boolean forceNativeUnavailable) throws SQLException, IOException {
        Path sqliteFile = root.resolve("chat.db");
        Path h2File = root.resolve("chat-h2-mirror");
        String notice = null;

        if (!forceNativeUnavailable) {
            // 第一步：只尝试 SQLite 主库。只有 SQLite 自己打不开（native 缺失、noexec 等）才切 H2。
            Connection sqlite = null;
            try {
                sqlite = openSqlite(sqliteFile);
            } catch (Throwable sqliteFailure) {
                closeQuietly(sqlite);
                notice = sqliteFailure.getClass().getSimpleName() + ": " + sqliteFailure.getMessage();
                LOG_WARN.accept("SQLite primary unavailable; switching chat store to pure-Java H2. Reason: " + notice);
                openAsH2Primary(notice);
                return;
            }

            // 第二步：SQLite 主库已确认可用！迁移与恢复先行，保证聊天主库绝不被备库故障拖垮。
            this.connection = sqlite;
            this.engine = "sqlite";
            try {
                migrateInternal(true);
                seedDefaultAssistant();
                seedPresetAssistant();
                recoverStreaming();
            } catch (SQLException migrateError) {
                closeQuietly(sqlite);
                this.connection = null;
                throw migrateError;
            }

            // 第三步：H2 热备镜像是可选增强——备库打不开/同步失败只降级为「无镜像 SQLite 模式」，
            // 绝不关闭健康的 SQLite 主库、绝不把用户强切到 H2（之前因 openH2 放在同一 try 里导致
            // H2 缺驱动时把健康的 SQLite 关掉，最终聊天 404）。
            try {
                Connection h2 = openH2(h2File);
                try {
                    ChatMirror.ensureH2Schema(h2, SCHEMA_VERSION);
                    // 种子助手是在挂镜像前写入 SQLite 的，新库可能还没有 chat_session 但已有
                    // chat_assistant 行；必须同时核对 chat_assistant 行数，否则 H2 缺父行导致
                    // 后续插入 chat_session 外键失败。
                    boolean assistantMismatch =
                            ChatMirror.countRows(h2, "chat_assistant") != ChatMirror.countRows(sqlite, "chat_assistant");
                    if ((assistantMismatch || !ChatMirror.hasAnyChatData(h2)) && hasExistingSqliteOrAssistants(sqlite)) {
                        ChatMirror.resyncFromJdbc(sqlite, h2);
                    }
                } catch (Throwable h2SetupError) {
                    closeQuietly(h2);
                    throw h2SetupError;
                }
                this.connection = ChatMirror.wrapMirroring(sqlite, h2);
                this.fallbackNotice = null;
                return;
            } catch (Throwable mirrorFailure) {
                String mirrorMsg = mirrorFailure.getClass().getSimpleName() + ": " + mirrorFailure.getMessage();
                LOG_WARN.accept("H2 chat mirror unavailable; continuing with SQLite primary only (no live mirror). Reason: " + mirrorMsg);
                this.connection = sqlite;
                this.engine = "sqlite";
                this.fallbackNotice = "H2 备库暂不可用（主库 SQLite 正常读写）：" + mirrorMsg;
                return;
            }
        } else {
            notice = "forced test fallback";
        }

        openAsH2Primary(notice);
    }

    private void openAsH2Primary(@Nullable String notice) throws SQLException, IOException {
        Path sqliteFile = root.resolve("chat.db");
        Path h2File = root.resolve("chat-h2-mirror");
        // Fallback: H2 is now primary. First try the hot mirror; if the H2 database file
        // itself was missing/lost (and only before openH2 creates a fresh empty file!),
        // rescue directly from chat.db + WAL using the pure-Java file reader.
        Path h2MvDb = Path.of(h2File.toAbsolutePath().normalize() + ".mv.db");
        boolean h2FileExisted = Files.isRegularFile(h2MvDb);
        Connection h2Primary = openH2(h2File);
        try {
            ChatMirror.ensureH2Schema(h2Primary, SCHEMA_VERSION);
            // 只有当 H2 数据文件本身不存在（备库从未建立或丢失）时才从旧 chat.db 做文件级抢救；
            // 若 H2 文件已存在（热备库或用户选定的 H2 主库），即使会话数为 0 也绝不能拿旧 chat.db 反向覆盖。
            boolean needRescue = !h2FileExisted
                    && (Files.isRegularFile(sqliteFile) && Files.size(sqliteFile) > 1024);
            if (needRescue) {
                try {
                    int imported = ChatMirror.rescueWithExtractor(h2Primary,
                            sqliteFile, root.resolve("chat.db-wal"));
                    notice = (notice == null ? "" : notice + "; ") + "rescued " + imported + " rows via pure-Java extractor";
                } catch (Exception rescueError) {
                    notice = (notice == null ? "" : notice + "; ") + "pure-Java rescue error: " + rescueError.getMessage();
                }
            }
            this.engine = "h2";
            this.fallbackNotice = notice;
            this.connection = h2Primary;
            migrateInternal(false);
            seedDefaultAssistant();
            seedPresetAssistant();
            recoverStreaming();
        } catch (SQLException | IOException | RuntimeException e) {
            closeQuietly(h2Primary);
            this.connection = null;
            throw e;
        }
    }

    private static final java.util.function.Consumer<String> LOG_WARN = msg ->
            java.util.logging.Logger.getLogger(ChatStore.class.getName()).warning(msg);

    private static Connection openSqlite(Path sqliteFile) throws SQLException {
        String url = "jdbc:sqlite:" + sqliteFile;
        Connection c;
        try {
            c = DriverManager.getConnection(url);
        } catch (SQLException driverMissing) {
            if (driverMissing.getMessage() == null || !driverMissing.getMessage().contains("No suitable driver")) {
                throw driverMissing;
            }
            try {
                java.util.Properties props = new java.util.Properties();
                c = new org.sqlite.JDBC().connect(url, props);
            } catch (Throwable e) {
                throw new SQLException("SQLite direct driver connect failed: " + e.getMessage(), e);
            }
        }
        try (Statement st = c.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA synchronous=NORMAL");
            st.execute("PRAGMA busy_timeout=5000");
            st.execute("PRAGMA foreign_keys=ON");
        } catch (SQLException e) {
            c.close();
            throw e;
        }
        return c;
    }

    private static Connection openH2(Path h2Base) throws SQLException {
        String url = ChatMirror.h2Url(h2Base);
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

    private static boolean hasExistingSqliteOrAssistants(Connection sqlite) throws SQLException {
        if (ChatMirror.countRows(sqlite, "chat_assistant") > 0) return true;
        return hasExistingSqliteSessions(sqlite);
    }

    private static boolean hasExistingSqliteSessions(Connection sqlite) throws SQLException {
        try (Statement st = sqlite.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM chat_session")) {
            return rs.next() && rs.getLong(1) > 0;
        } catch (SQLException e) {
            return false;
        }
    }

    private static void closeQuietly(Connection... conns) {
        for (Connection c : conns) {
            if (c != null) try { c.close(); } catch (SQLException ignored) {}
        }
    }

    public String engine() { return engine; }

    public String fallbackNotice() { return fallbackNotice; }

    public String preferredEngine() { return preferredEngine; }

    public long cooldownRemainingSeconds() {
        return cooldownRemainingSeconds(System.currentTimeMillis());
    }

    public long cooldownRemainingSeconds(long nowMillis) {
        long remaining = (lastSwitchAtMillis + SWITCH_COOLDOWN.toMillis()) - nowMillis;
        return remaining <= 0 || lastSwitchAtMillis <= 0 ? 0 : (remaining + 999) / 1000;
    }

    public long cooldownReleasesAtMillis() {
        return lastSwitchAtMillis > 0 ? lastSwitchAtMillis + SWITCH_COOLDOWN.toMillis() : 0;
    }

    private void loadEngineState() {
        try {
            if (Files.isRegularFile(engineStateFile)) {
                JsonObject json = com.google.gson.JsonParser.parseString(
                        Files.readString(engineStateFile, StandardCharsets.UTF_8)).getAsJsonObject();
                String pref = json.has("preferredEngine") && !json.get("preferredEngine").isJsonNull()
                        ? json.get("preferredEngine").getAsString() : PREF_AUTO;
                if ("sqlite".equals(pref) || "h2".equals(pref)) preferredEngine = pref;
                if (json.has("lastSwitchAtMillis") && json.get("lastSwitchAtMillis").isJsonPrimitive()) {
                    lastSwitchAtMillis = json.get("lastSwitchAtMillis").getAsLong();
                }
            }
        } catch (Exception e) {
            LOG_WARN.accept("Failed to read chat engine state, using defaults: " + e.getMessage());
        }
    }

    private void saveEngineState() throws IOException {
        JsonObject json = new JsonObject();
        json.addProperty("preferredEngine", preferredEngine);
        json.addProperty("lastSwitchAtMillis", lastSwitchAtMillis);
        Path tmp = engineStateFile.resolveSibling(ENGINE_STATE_FILE + ".tmp");
        Files.writeString(tmp, json.toString(), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, engineStateFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp, engineStateFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * 用户主动切换主数据库（H2 ↔ SQLite），或首次把当前主库固定为用户偏好。
     *
     * <p>谨慎规则：
     * <ul>
     *   <li>除「首次将当前已运行的引擎固化为偏好（未发生引擎改变）」外，任何切换都受
     *       {@link #SWITCH_COOLDOWN}（e-stop 同款 1 小时）冷却限制，冷却锚点持久化，重启面板不重置。</li>
     *   <li>切换前把当前主库的全部数据全量同步进目标库（双向对账），同步失败则放弃切换、原主库继续服务。</li>
     *   <li>切换期间关闭旧连接并重建新连接（H2 主库时不包 H2 自镜像；SQLite 主库时挂 H2 热备镜像），
     *       调用方 {@link ChatService} 持有的是本对象引用，无需重启面板。</li>
     * </ul>
     *
     * @throws EngineSwitchCooldownException 冷却中且确实要改变当前运行引擎
     */
    public synchronized void switchPrimaryEngine(String target, long nowMillis)
            throws SQLException, IOException, EngineSwitchCooldownException {
        if (!"h2".equals(target) && !"sqlite".equals(target)) {
            throw new IllegalArgumentException("unsupported engine: " + target);
        }
        boolean engineChanges = !target.equals(this.engine);
        boolean firstAnchorFree = lastSwitchAtMillis <= 0 && !engineChanges;
        if (engineChanges && !firstAnchorFree) {
            long remaining = (lastSwitchAtMillis + SWITCH_COOLDOWN.toMillis()) - nowMillis;
            if (remaining > 0) {
                throw new EngineSwitchCooldownException((remaining + 999) / 1000);
            }
        }

        String previousEngine = this.engine;
        Connection oldConnection = this.connection;

        if (engineChanges) {
            if ("h2".equals(target)) {
                // SQLite primary (possibly mirrored) -> H2 primary: full sync into H2 first.
                Connection targetH2 = openH2(root.resolve("chat-h2-mirror"));
                try {
                    ChatMirror.ensureH2Schema(targetH2, SCHEMA_VERSION);
                    ChatMirror.resyncFromJdbc(oldConnection, targetH2);
                } catch (SQLException e) {
                    closeQuietly(targetH2);
                    throw e;
                }
                // Close old SQLite+mirror connection before reopening H2 as standalone primary.
                closeQuietly(oldConnection);
                this.connection = null;
                openAsH2Primary("user selected H2 as primary database");
            } else {
                // H2 primary -> SQLite primary: full sync back into chat.db (including chats made during H2 mode).
                Connection targetSqlite = null;
                try {
                    targetSqlite = openSqlite(root.resolve("chat.db"));
                    ChatMirror.resyncFromJdbc(oldConnection, targetSqlite);
                    targetSqlite.close();
                    targetSqlite = null;
                } catch (SQLException | RuntimeException e) {
                    closeQuietly(targetSqlite);
                    throw new SQLException("sync H2 data back to SQLite failed: " + e.getMessage(), e);
                }
                closeQuietly(oldConnection);
                this.connection = null;
                Connection sqlite = openSqlite(root.resolve("chat.db"));
                Connection h2Mirror = openH2(root.resolve("chat-h2-mirror"));
                try {
                    ChatMirror.ensureH2Schema(h2Mirror, SCHEMA_VERSION);
                    // Ensure the mirror matches SQLite from now on (no stale deletes needed if identical).
                    this.engine = "sqlite";
                    this.connection = ChatMirror.wrapMirroring(sqlite, h2Mirror);
                    this.fallbackNotice = null;
                    migrateInternal(true);
                    seedDefaultAssistant();
                    seedPresetAssistant();
                    recoverStreaming();
                } catch (SQLException | RuntimeException e) {
                    closeQuietly(this.connection, sqlite, h2Mirror);
                    this.connection = null;
                    this.engine = previousEngine;
                    // Roll back to the untouched H2 primary so the user is not stranded on a dead store.
                    openAsH2Primary("switch back to SQLite failed; restored H2 primary: " + e.getMessage());
                    throw e;
                }
            }
        }

        preferredEngine = target;
        if (engineChanges) {
            lastSwitchAtMillis = nowMillis;
        }
        try {
            saveEngineState();
        } catch (IOException e) {
            // State persistence failed: report it, engine is still switched and in-memory consistent.
            fallbackNotice = (fallbackNotice == null ? "" : fallbackNotice + "; ")
                    + "engine switched but saving preference failed: " + e.getMessage();
        }
        LOG_WARN.accept("Chat primary engine switched: " + previousEngine + " -> " + engine
                + " (preferred=" + preferredEngine + ")");
    }

    /** 冷却期内拒绝切换主引擎。 */
    public static final class EngineSwitchCooldownException extends Exception {
        private final long remainingSeconds;

        EngineSwitchCooldownException(long remainingSeconds) {
            super("chat_engine_switch_cooldown: primary database switch cooldown is still active");
            this.remainingSeconds = remainingSeconds;
        }

        public long remainingSeconds() {
            return remainingSeconds;
        }
    }

    public Path root() {
        return root;
    }

    public Path filesDir() {
        return filesDir;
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

    // ------------------------------------------------------------- schema --

    private void migrate() throws SQLException {
        migrateInternal(true);
    }

    private void migrateInternal(boolean runSqlitePragmas) throws SQLException {
        int version = userVersion();
        if (version >= SCHEMA_VERSION) {
            return;
        }
        connection.setAutoCommit(false);
        try (Statement statement = connection.createStatement()) {
            if (version < 1) {
                statement.execute("""
                        CREATE TABLE chat_assistant (
                          id TEXT PRIMARY KEY,
                          name TEXT NOT NULL,
                          avatar TEXT NOT NULL DEFAULT '',
                          description TEXT NOT NULL DEFAULT '',
                          system_prompt TEXT NOT NULL DEFAULT '',
                          opening_message TEXT NOT NULL DEFAULT '',
                          account_name TEXT,
                          model TEXT,
                          temperature REAL,
                          max_tokens INTEGER,
                          reasoning_level TEXT,
                          quick_phrases_json TEXT NOT NULL DEFAULT '[]',
                          is_builtin INTEGER NOT NULL DEFAULT 0,
                          created_at INTEGER NOT NULL,
                          updated_at INTEGER NOT NULL
                        )""");
                statement.execute("""
                        CREATE TABLE chat_session (
                          id TEXT PRIMARY KEY,
                          assistant_id TEXT NOT NULL REFERENCES chat_assistant(id),
                          title TEXT NOT NULL,
                          model TEXT,
                          account_name TEXT,
                          created_at INTEGER NOT NULL,
                          updated_at INTEGER NOT NULL
                        )""");
                statement.execute("CREATE INDEX chat_session_assistant ON chat_session(assistant_id, updated_at DESC)");
                statement.execute("""
                        CREATE TABLE chat_node (
                          id TEXT PRIMARY KEY,
                          session_id TEXT NOT NULL REFERENCES chat_session(id) ON DELETE CASCADE,
                          ordinal INTEGER NOT NULL,
                          role TEXT NOT NULL,
                          active_variant_id TEXT,
                          created_at INTEGER NOT NULL
                        )""");
                statement.execute("CREATE INDEX chat_node_session ON chat_node(session_id, ordinal)");
                statement.execute("""
                        CREATE TABLE chat_message (
                          id TEXT PRIMARY KEY,
                          node_id TEXT NOT NULL REFERENCES chat_node(id) ON DELETE CASCADE,
                          variant_index INTEGER NOT NULL DEFAULT 0,
                          content TEXT NOT NULL DEFAULT '',
                          reasoning TEXT NOT NULL DEFAULT '',
                          status TEXT NOT NULL DEFAULT 'done',
                          model TEXT,
                          usage_json TEXT,
                          created_at INTEGER NOT NULL,
                          edited_at INTEGER
                        )""");
                statement.execute("CREATE INDEX chat_message_node ON chat_message(node_id, variant_index)");
                statement.execute("""
                        CREATE TABLE chat_attachment (
                          id TEXT PRIMARY KEY,
                          session_id TEXT NOT NULL REFERENCES chat_session(id) ON DELETE CASCADE,
                          message_id TEXT,
                          name TEXT NOT NULL,
                          mime TEXT NOT NULL,
                          kind TEXT NOT NULL,
                          size INTEGER NOT NULL,
                          sha256 TEXT NOT NULL,
                          path TEXT NOT NULL,
                          extracted_text_path TEXT,
                          extract_status TEXT NOT NULL DEFAULT 'pending',
                          extract_error TEXT,
                          created_at INTEGER NOT NULL
                        )""");
                statement.execute("CREATE INDEX chat_attachment_session ON chat_attachment(session_id)");
                statement.execute("CREATE INDEX chat_attachment_message ON chat_attachment(message_id)");
                statement.execute("""
                        CREATE TABLE chat_account_profile (
                          account_name TEXT PRIMARY KEY,
                          protocol TEXT,
                          base_override TEXT,
                          models_path TEXT,
                          chat_path TEXT,
                          auth_style TEXT,
                          extra_headers_json TEXT NOT NULL DEFAULT '{}',
                          models_json TEXT NOT NULL DEFAULT '[]',
                          models_fetched_at INTEGER,
                          last_probe_json TEXT,
                          updated_at INTEGER NOT NULL
                        )""");
                statement.execute("""
                        CREATE TABLE chat_model_capability (
                          account_name TEXT NOT NULL,
                          model TEXT NOT NULL,
                          vision INTEGER NOT NULL,
                          files INTEGER NOT NULL,
                          reasoning INTEGER NOT NULL,
                          tools INTEGER NOT NULL,
                          max_context INTEGER NOT NULL,
                          max_output INTEGER NOT NULL,
                          source TEXT NOT NULL,
                          updated_at INTEGER NOT NULL,
                          PRIMARY KEY (account_name, model)
                        )""");
                statement.execute("""
                        CREATE TABLE chat_setting (
                          key TEXT PRIMARY KEY,
                          value TEXT NOT NULL
                        )""");
            }
            if (version < 2) {
                // 会话级的思考挡位：NULL = 跟随助手默认；空串/off = 明确关掉
                statement.execute("ALTER TABLE chat_session ADD COLUMN reasoning_level TEXT");
            }
            if (version < 3) {
                // 这一轮的完整工具链路（text / tool_calls / tool）。NULL = 老消息或用户关掉了保留。
                statement.execute("ALTER TABLE chat_message ADD COLUMN parts_json TEXT");
            }
            if (version < 4) {
                // DeepSeek 官方预设：助手固定协议，会话保留自动标题状态。
                statement.execute("ALTER TABLE chat_assistant ADD COLUMN preset TEXT");
                statement.execute("ALTER TABLE chat_assistant ADD COLUMN protocol TEXT");
                statement.execute("ALTER TABLE chat_session ADD COLUMN title_auto INTEGER NOT NULL DEFAULT 1");
                // 服务端工具的原生内容块、展示用来源，以及每轮注入的时间快照。
                statement.execute("ALTER TABLE chat_message ADD COLUMN blocks_json TEXT");
                statement.execute("ALTER TABLE chat_message ADD COLUMN sources_json TEXT");
                statement.execute("ALTER TABLE chat_message ADD COLUMN latest_reminder TEXT");
                // Files API 上传结果，按附件缓存，避免每轮重传同一张图。
                statement.execute("ALTER TABLE chat_attachment ADD COLUMN remote_file_id TEXT");
                statement.execute("ALTER TABLE chat_attachment ADD COLUMN remote_file_purpose TEXT");
                statement.execute("ALTER TABLE chat_attachment ADD COLUMN remote_uploaded_at INTEGER");
            }
            if (version < 5) {
                // 会话配置快照：助手提示词在首个消息时冻结，之后改助手不再追溯
                // 影响老会话；NULL = 升级前的会话，按助手现值回退。
                statement.execute("ALTER TABLE chat_session ADD COLUMN system_prompt TEXT");
            }
            if (version < 6) {
                // 思考探测/统一档位声明：实测得出的方言与档位（ReasoningMode JSON）。
                // NULL = 还没探测过，按模型名与目录推断。
                statement.execute("ALTER TABLE chat_model_capability ADD COLUMN reasoning_mode_json TEXT");
            }
            if (version < 7) {
                // 思考运行时健康：要求了思考（档位非 off）却连续收到 0 字思考时记下来，
                // 模型管理里标红提示重测。探测之外的第二道防线（探测可能过期）。
                statement.execute("""
                        CREATE TABLE chat_reasoning_health (
                          account_name TEXT NOT NULL,
                          model TEXT NOT NULL,
                          level TEXT NOT NULL DEFAULT '',
                          misses INTEGER NOT NULL DEFAULT 0,
                          samples INTEGER NOT NULL DEFAULT 0,
                          last_missed_at INTEGER,
                          updated_at INTEGER NOT NULL,
                          PRIMARY KEY (account_name, model)
                        )""");
            }
            statement.execute(runSqlitePragmas ? ("PRAGMA user_version=" + SCHEMA_VERSION)
                    : "SELECT 1 WHERE 1=0");
            connection.commit();
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private int userVersion() throws SQLException {
        if ("h2".equals(engine)) {
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM chat_assistant")) {
                return rs.next() ? SCHEMA_VERSION : 0;
            }
        }
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("PRAGMA user_version")) {
            return rs.next() ? rs.getInt(1) : 0;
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

    /// 这一轮的完整工具链路（text / tool_calls / tool）。只在用户打开「保留检索记录」时写。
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
        // Standard UPDATE-then-INSERT upsert (works identically on SQLite and H2 without dialect SQL).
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