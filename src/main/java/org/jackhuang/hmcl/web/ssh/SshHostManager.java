/*
 * HDSL-web — SSH host card manager, history store and SshSession bridge.
 */
package org.jackhuang.hmcl.web.ssh;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.hdsl.rescue.core.SshSessionBridge;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/// Owns persistent outbound SSH cards, the non-secret connection history table,
/// and private-key hosting (off by default, only when the human opts in). Implements
/// the pure-Java SshSessionBridge used by the model-facing SshSession tool.
/// Never records passwords or key passphrases in history files or JSON snapshots.
public final class SshHostManager implements SshSessionBridge {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private final Path dataDir;
    private final Path historyFile;
    private final Path managedKeyDir;
    private final Consumer<JsonObject> broadcast; // fan-out to subscribed UI surfaces

    private final Map<String, Card> cards = new ConcurrentHashMap<>();
    private final Map<String, SshBackend> backends = new ConcurrentHashMap<>();
    private volatile @Nullable java.util.function.Supplier<SshBackend> testBackendSupplier;

    public SshHostManager(Path dataDir, Consumer<JsonObject> broadcast) {
        this.dataDir = dataDir.toAbsolutePath().normalize();
        this.historyFile = this.dataDir.resolve("ssh-history.json");
        // Managed keys live inside an `auth` credential-store directory (PermissionGate
        // hard-blocks /data/auth* for all model Read/Bash/Archive tools). Never /data/auth itself
        // touched by tests or non-managed paths unless hosting is explicitly opted in.
        this.managedKeyDir = this.dataDir.resolve("auth").resolve("ssh-keys");
        this.broadcast = broadcast;
        // Default backends registered below.
        // Drop stale temp dirs left by interrupted system-ssh runs after a restart.
        try { deleteQuietly(this.dataDir.resolve("ssh").resolve("tmp")); } catch (Exception ignored) {}
    }

    private static final class Card {
        final String id;
        final String host;
        final int port;
        final String username;
        final String authType;
        final String backendId;
        final String keyPathForRecord; // original or managed key path; null for password auth
        final @Nullable String label;
        final SshBackend.Connection conn;
        volatile SshBackend.PersistentShell shell;
        volatile boolean shellRecreated;
        volatile String state = "ready"; // ready / closed_by_user / lost
        volatile @Nullable String currentCommand; // command currently running (for card display)
        volatile @Nullable String statusNote;
        volatile long addedAt = System.currentTimeMillis();
        // ownerSessionId == null 表示人手动连接的卡：对全部会话模型可用；
        // 非 null 表示模型 connect 代连的卡：仅对发起它的对话可见/可用。
        final @Nullable String ownerSessionId;
        final Object execLock = new Object();
        volatile @Nullable String activeExecCaller;
        volatile @Nullable String lastExecCaller;
        volatile long lastCommandAt;
        volatile long stopRequestedAt;

        Card(String id, SshBackend.Connection conn, SshBackend.PersistentShell shell, String host, int port,
             String username, String authType, String backendId, String keyPathForRecord, @Nullable String label,
             @Nullable String ownerSessionId) {
            this.id = id; this.conn = conn; this.shell = shell;
            this.host = host; this.port = port; this.username = username;
            this.authType = authType; this.backendId = backendId;
            this.keyPathForRecord = keyPathForRecord; this.label = label;
            this.ownerSessionId = ownerSessionId;
        }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("host", host);
            o.addProperty("port", port);
            o.addProperty("username", username);
            o.addProperty("target", username + "@" + host + ":" + port);
            o.addProperty("authType", authType);
            o.addProperty("backend", backendId);
            if (keyPathForRecord != null) o.addProperty("keyPath", keyPathForRecord);
            if (label != null) o.addProperty("label", label);
            String st = state;
            if ("ready".equals(st) && (!conn.isAlive() || shell.isRunning())) {
                st = !conn.isAlive() ? "lost" : st;
            }
            o.addProperty("state", st);
            o.addProperty("connected", "ready".equals(st) && shell.isAlive());
            o.addProperty("busy", currentCommand != null);
            o.addProperty("currentCommand", currentCommand == null ? "" : currentCommand);
            o.addProperty("cwd", shell.cwd());
            if (statusNote != null) o.addProperty("statusNote", statusNote);
            o.addProperty("addedAt", addedAt);
            o.addProperty("lastCommandAt", lastCommandAt);
            return o;
        }
    }

    /// Test-only hook so unit tests can drive PersistentShell + card lifecycle against a local shell.
    void useBackendFactoryForTests(java.util.function.Supplier<SshBackend> factory) {
        this.testBackendSupplier = factory;
    }

    private SshBackend backend(String pref) {
        java.util.function.Supplier<SshBackend> factory = testBackendSupplier;
        if (factory != null) return factory.get();
        String key = pref == null || pref.isBlank() || "auto".equals(pref) ? "java" : pref;
        return backends.computeIfAbsent(key, k -> k.equals("system") ? new SystemSshBackend(dataDir) : new JschSshBackend(dataDir));
    }

    // -------------------------------------------------------------- public UI API

    public JsonObject snapshot() {
        JsonArray arr = new JsonArray();
        for (Card c : cards.values()) arr.add(c.toJson());
        JsonObject out = new JsonObject();
        out.add("cards", arr);
        out.add("history", listHistory());
        return out;
    }

    /// Lists directories/files on THIS host for the human's private-key folder picker.
    /// Returns metadata only; never returns file contents. Follows real path safely.
    public JsonObject browseDirectory(@Nullable String rawPath) {
        Path target = (rawPath == null || rawPath.isBlank() ? Path.of(System.getProperty("user.home", "/")) : Path.of(rawPath));
        try {
            target = target.toAbsolutePath().normalize().toRealPath();
            // Never traverse into credential stores like /data/auth or cert stores to keep boundary tight.
            if (target.toString().contains("/auth") && target.toString().startsWith(dataDir.resolve("auth").toString())) {
                return errJson("path_blocked", "该目录为面板凭据目录，不可浏览");
            }
            JsonArray entries = new JsonArray();
            try (var stream = Files.list(target)) {
                List<Path> list = stream.sorted((a, b) -> {
                    boolean da = Files.isDirectory(a);
                    boolean db = Files.isDirectory(b);
                    if (da != db) return da ? -1 : 1;
                    return a.getFileName().toString().compareToIgnoreCase(b.getFileName().toString());
                }).limit(500).toList();
                for (Path p : list) {
                    JsonObject o = new JsonObject();
                    o.addProperty("name", p.getFileName().toString());
                    try { o.addProperty("path", p.toRealPath().toString()); } catch (IOException e) { o.addProperty("path", p.toAbsolutePath().normalize().toString()); }
                    boolean dir = Files.isDirectory(p);
                    o.addProperty("isDirectory", dir);
                    String n = p.getFileName().toString().toLowerCase();
                    boolean looksKey = n.startsWith("id_") || n.endsWith(".pem") || n.equals("nas200") || n.contains("key");
                    o.addProperty("looksLikeKey", !dir && looksKey);
                    try { o.addProperty("size", dir ? 0 : Files.size(p)); } catch (IOException ignored) {}
                    entries.add(o);
                }
            }
            JsonObject out = new JsonObject();
            out.addProperty("path", target.toString());
            Path parent = target.getParent();
            out.addProperty("parent", parent == null ? "" : parent.toString());
            out.add("entries", entries);
            return out;
        } catch (Exception e) {
            return errJson("browse_failed", "无法打开该目录：" + e.getMessage());
        }
    }

    /// Human-initiated connect from the new-connection form (password / key chosen in folder view).
    public JsonObject connectFromUser(JsonObject body) throws Exception {
        String host = str(body, "host");
        String username = str(body, "username");
        if (host == null || host.isBlank()) return errJson("missing_host", "请填写 IP 地址或域名");
        if (username == null || username.isBlank()) return errJson("missing_username", "请填写登录用户名");
        int port = intOr(body, "port", 22);
        String authType = str(body, "authType");
        if (authType == null) authType = body.has("keyPath") && body.get("keyPath").isJsonPrimitive() && !str(body, "keyPath").isBlank() ? "publickey" : "password";
        boolean keyManaged = body.has("keyManaged") && body.get("keyManaged").isJsonPrimitive() && body.get("keyManaged").getAsBoolean();

        String keyPath = str(body, "keyPath");
        String effectiveKeyPath = keyPath;
        if ("publickey".equals(authType)) {
            if (keyPath == null || keyPath.isBlank()) return errJson("missing_key", "请选择私钥文件");
            Path orig = Path.of(keyPath).toAbsolutePath().normalize();
            if (!Files.isRegularFile(orig)) return errJson("key_missing", "找不到私钥文件：" + orig);
            if (keyManaged) {
                // Only explicit human opt-in writes a private key copy into panel hosting.
                try {
                    Path destDir = managedKeyDir;
                    Files.createDirectories(destDir);
                    try { Files.setPosixFilePermissions(destDir, PosixFilePermissions.fromString("rwx------")); } catch (Exception ignored) {}
                    Path dest = destDir.resolve("key-" + UUID.randomUUID().toString().substring(0, 8));
                    Files.copy(orig, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    try { Files.setPosixFilePermissions(dest, PosixFilePermissions.fromString("rw-------")); } catch (Exception ignored) {}
                    effectiveKeyPath = dest.toString();
                } catch (IOException e) {
                    return errJson("key_hosting_failed", "托管私钥副本失败：" + e.getMessage());
                }
            }
        }

        SshBackend.Credentials creds = new SshBackend.Credentials(host, port, username, authType,
                str(body, "password"), effectiveKeyPath, str(body, "passphrase"));
        String backendPref = str(body, "backend");
        String label = str(body, "label");
        emitConnectStatus("connecting", null, username + "@" + host + ":" + port, null, "manual");
        Card card;
        try {
            card = openCard(backend(backendPref), creds, backendPref, label, null);
        } catch (Exception e) {
            if (keyManaged && effectiveKeyPath != null) {
                try { Files.deleteIfExists(Path.of(effectiveKeyPath)); } catch (Exception ignored) {}
            }
            String reason = safeError(e);
            emitConnectStatus("failed", null, username + "@" + host + ":" + port, reason, "manual");
            return errJson("connect_failed", reason);
        }
        emitConnectStatus("connected", card.id, card.username + "@" + card.host + ":" + card.port, null, "manual");
        // Save non-secret history entry (NEVER password/passphrase).
        String historyKeyPath = "publickey".equals(authType) ? (keyManaged ? effectiveKeyPath : keyPath) : null;
        saveHistoryEntry(host, port, username, authType, historyKeyPath, keyManaged);
        JsonObject out = card.toJson();
        out.addProperty("connected", true);
        return out;
    }

    /// Human clicked the Stop button on a card: immediate hard disconnect, no confirmation.
    public JsonObject stopByUser(String cardId) {
        Card c = cards.get(cardId);
        if (c == null) return errJson("not_found", "卡片不存在");
        c.stopRequestedAt = System.currentTimeMillis();
        c.state = "closed_by_user";
        c.currentCommand = null;
        c.statusNote = "已被用户手动断开（不会自动重连）";
        // Close underlying socket/session immediately — do NOT send a polite `exit` that
        // would wait on the remote command finishing.
        c.conn.close();
        notifyCard(c, "stopped");
        return c.toJson();
    }

    public void closeAll() {
        for (Card c : cards.values()) {
            c.state = "closed_by_user";
            c.conn.close();
        }
    }

    public JsonArray listHistory() {
        JsonArray arr = new JsonArray();
        try {
            if (Files.isRegularFile(historyFile)) {
                JsonElement el = JsonParser.parseString(Files.readString(historyFile, StandardCharsets.UTF_8));
                if (el.isJsonArray()) {
                    for (JsonElement item : el.getAsJsonArray()) {
                        if (item.isJsonObject()) arr.add(sanitizeHistoryEntry(item.getAsJsonObject()));
                    }
                }
            }
        } catch (Exception ignored) {}
        return arr;
    }

    private JsonObject sanitizeHistoryEntry(JsonObject o) {
        // Whitelist non-secret fields only — password and passphrase can NEVER persist.
        JsonObject clean = new JsonObject();
        for (String k : new String[]{"id", "host", "port", "username", "authType", "keyPath", "keyManaged", "lastConnectedAt"}) {
            if (o.has(k) && o.get(k) != null && !o.get(k).isJsonNull()) clean.add(k, o.get(k));
        }
        clean.remove("password");
        clean.remove("passphrase");
        return clean;
    }

    private synchronized void saveHistoryEntry(String host, int port, String username, String authType, @Nullable String keyPath, boolean keyManaged) {
        JsonArray existing = listHistory();
        JsonObject record = new JsonObject();
        record.addProperty("id", "sshhist-" + UUID.randomUUID().toString().substring(0, 8));
        record.addProperty("host", host);
        record.addProperty("port", port);
        record.addProperty("username", username);
        record.addProperty("authType", authType);
        if (keyPath != null) record.addProperty("keyPath", keyPath);
        record.addProperty("keyManaged", keyManaged);
        record.addProperty("lastConnectedAt", System.currentTimeMillis());

        JsonArray next = new JsonArray();
        boolean replaced = false;
        for (JsonElement e : existing) {
            JsonObject o = e.getAsJsonObject();
            boolean same = host.equals(o.has("host") ? str(o, "host") : null)
                    && port == (o.has("port") ? intOr(o, "port", 22) : 22)
                    && username.equals(o.has("username") ? str(o, "username") : null)
                    && authType.equals(str(o, "authType"))
                    && java.util.Objects.equals(keyPath, str(o, "keyPath"));
            if (!same) next.add(o);
        }
        next.add(record);
        try {
            Files.createDirectories(historyFile.getParent());
            Path tmp = historyFile.resolveSibling("ssh-history.json.tmp");
            Files.writeString(tmp, GSON.toJson(next), StandardCharsets.UTF_8);
            Files.move(tmp, historyFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ignored) {}
    }

    /// Removes an OFFLINE card from the management list (does not touch live connections).
    public synchronized JsonObject dismissOfflineCard(String cardId) {
        Card c = cards.get(cardId);
        if (c == null) return errJson("not_found", "卡片不存在");
        if ("ready".equals(c.state) && c.shell.isAlive()) {
            return errJson("still_connected", "连接仍在在线状态，请使用停止断开而不是移除卡片");
        }
        cards.remove(cardId);
        JsonObject out = new JsonObject();
        out.addProperty("removed", true);
        out.addProperty("id", cardId);
        return out;
    }

    /// Deletes one entry from the non-secret connection history list.
    public synchronized JsonObject deleteHistoryEntry(String historyId) {
        JsonArray existing = listHistory();
        JsonArray next = new JsonArray();
        boolean removed = false;
        for (JsonElement e : existing) {
            JsonObject o = e.getAsJsonObject();
            if (historyId != null && historyId.equals(str(o, "id"))) { removed = true; continue; }
            next.add(o);
        }
        if (removed) {
            try {
                Files.createDirectories(historyFile.getParent());
                Path tmp = historyFile.resolveSibling("ssh-history.json.tmp");
                Files.writeString(tmp, GSON.toJson(next), StandardCharsets.UTF_8);
                Files.move(tmp, historyFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException ignored) {}
        }
        JsonObject out = new JsonObject();
        out.addProperty("removed", removed);
        out.add("history", next);
        return out;
    }

    // --------------------------------------------------------- SshSessionBridge (model)

    @Override public String listForModel() { return listForModel(null); }

    @Override public String listForModel(@Nullable String callerSessionId) {
        JsonArray out = new JsonArray();
        for (Card c : cards.values()) {
            if (!canUseCard(c, callerSessionId)) continue;
            JsonObject row = new JsonObject();
            row.addProperty("sessionId", c.id);
            row.addProperty("server", c.username + "@" + c.host + ":" + c.port);
            row.addProperty("state", c.state);
            row.addProperty("connected", c.shell.isAlive() && "ready".equals(c.state));
            row.addProperty("currentCommand", c.currentCommand == null ? "" : c.currentCommand);
            row.addProperty("cwd", c.shell.cwd());
            out.add(row);
        }
        JsonObject o = new JsonObject();
        o.add("sessions", out);
        if (out.size() == 0) {
            o.addProperty("hint", "当前没有已连接的 SSH 卡片。请让用户在 SSH 卡片面板连接服务器，或在用户消息里提供密码/私钥后调用 action=connect。");
        }
        return GSON.toJson(o);
    }

    @Override public String connectForModel(JsonObject args) { return connectForModel(args, null); }

    @Override public String connectForModel(JsonObject args, @Nullable String callerSessionId) {
        String host = str(args, "host");
        String username = str(args, "username");
        if (host == null || host.isBlank()) return errJson("missing_host", "connect 需要提供 host（IP 或域名）").toString();
        if (username == null || username.isBlank()) return errJson("missing_username", "connect 需要提供 username").toString();
        int port = intOr(args, "port", 22);
        String authType = str(args, "authType");
        if (authType == null) authType = str(args, "keyPath") != null ? "publickey" : "password";

        String password = str(args, "password");
        String passphrase = str(args, "passphrase");
        // If the model passed the redacted placeholder (from a re-try of a sanitized history entry), never send dots to server.
        if (password != null && password.matches("\u2022+")) password = null;
        if (passphrase != null && passphrase.matches("\u2022+")) passphrase = null;
        if ("password".equals(authType) && (password == null || password.isEmpty())) {
            return errJson("missing_password", "缺少登录口令。密码不会从历史中保存；请让用户直接在卡片上输入口令连接，或在对话中提供。").toString();
        }

        String keyPath = str(args, "keyPath");
        if ("publickey".equals(authType) && (keyPath == null || keyPath.isBlank())) {
            return errJson("missing_key", "私钥登录需要提供 keyPath（本机私钥文件绝对路径）").toString();
        }

        SshBackend.Credentials creds = new SshBackend.Credentials(host, port, username, authType, password, keyPath, passphrase);
        emitConnectStatus("connecting", null, username + "@" + host + ":" + (port > 0 ? port : 22), null, "agent");
        try {
            Card card = openCard(backend(str(args, "backend")), creds, str(args, "backend"), "由 Agent 接入", callerSessionId);
            emitConnectStatus("connected", card.id, card.username + "@" + card.host + ":" + card.port, null, "agent");
            // Write ONLY non-secret host metadata to history (no password/passphrase, keyManaged=false).
            saveHistoryEntry(host, port, username, authType, "publickey".equals(authType) ? keyPath : null, false);
            JsonObject out = new JsonObject();
            out.addProperty("connected", true);
            out.addProperty("sessionId", card.id);
            out.addProperty("cardVisible", true);
            out.addProperty("target", username + "@" + host + ":" + port);
            out.addProperty("authType", authType);
            out.addProperty("credentialsPersisted", false);
            out.addProperty("state", "ready");
            out.addProperty("cwd", card.shell.cwd());
            out.addProperty("reportToUser", "已在面板页面添加常驻 SSH 主机卡片（" + username + "@" + host + ":" + port + "），卡片显示连接成功并带有随时断开连接的停止按钮。你可以立即使用 exec 下发命令。密码与口令未写入历史记录。");
            return GSON.toJson(out);
        } catch (Exception e) {
            String reason = safeError(e);
            emitConnectStatus("failed", null, username + "@" + host + ":" + (port > 0 ? port : 22), reason, "agent");
            JsonObject out = errJson("connect_failed", reason);
            out.addProperty("connected", false);
            out.addProperty("guidance", "连接失败。不要连续猜测或重试密码；请提示用户核对口令/私钥口令，或在页面卡片上手动填写连接。");
            return GSON.toJson(out);
        }
    }

    private Card openCard(SshBackend backend, SshBackend.Credentials creds, @Nullable String backendPref, @Nullable String label,
                          @Nullable String ownerSessionId) throws Exception {
        int timeout = 15000;
        SshBackend.Connection conn = backend.connect(creds, timeout);
        SshBackend.PersistentShell shell = new SshBackend.PersistentShell(conn);
        try {
            shell.init();
            // Prime cwd to an absolute path via a no-op marker command and verify the
            // shell is genuinely alive (catches system-ssh exiting immediately on auth failure).
            SshBackend.PersistentShell.ExecResult r = shell.exec("cd .", 8000, null);
            if (!r.finished || r.disconnected || r.exitCode != 0 || !shell.isAlive()) {
                throw new IOException("SSH 远端 shell 初始化探测失败（远端可能无响应、非交互受限或会话已中断）");
            }
        } catch (Exception e) {
            conn.close();
            throw e;
        }
        String id = "sshs-" + UUID.randomUUID().toString().substring(0, 8);
        Card card = new Card(id, conn, shell, creds.host(), creds.port() > 0 ? creds.port() : 22, creds.username(),
                creds.authType(), backend.id(), "publickey".equals(creds.authType()) ? creds.keyPath() : null, label,
                ownerSessionId);
        cards.put(id, card);
        notifyCard(card, "connected");
        return card;
    }

    @Override public String exec(String sessionId, String command, long timeoutMillis) {
        Card c = cards.get(sessionId);
        if (c == null) return errJson("session_not_found", "找不到该 SSH 会话。请先用 action=list 查看当前卡片列表。").toString();
        if ("closed_by_user".equals(c.state)) {
            return errJson("disconnected_by_user", "用户已手动断开此 SSH 连接（或请求断开已通过）。不要自动重连，请用户决定是否重新连接。").toString();
        }
        if (!c.shell.isAlive()) {
            c.state = "lost";
            c.statusNote = "SSH 连接已断开";
            notifyCard(c, "lost");
            return errJson("session_lost", "SSH 连接已断开（网络中断或远端退出）。连接只能由用户在卡片上重新建立。").toString();
        }
        c.currentCommand = command.length() > 200 ? command.substring(0, 200) + "…" : command;
        c.lastCommandAt = System.currentTimeMillis();
        notifyCard(c, "command_started");
        try {
            String commandToRun = command;
            WindowsCommand windowsCommand = null;
            if (c.shell.isWindows() && c.conn instanceof JschSshBackend.JschConnection
                    && (command.contains("\n") || command.matches("(?is).*\\bset\\s+/p\\b.*"))) {
                try {
                    windowsCommand = prepareWindowsCommand(c, command);
                    commandToRun = windowsCommand.command();
                } catch (IOException e) {
                    if (command.matches("(?is).*\\bset\\s+/p\\b.*")) {
                        return errJson("windows_prepare_failed", e.getMessage()
                                + "；含 set /p 的命令不能用旧包装降级（会错误展开变量），请检查 SFTP/远端目录写权限。").toString();
                    }
                    c.statusNote = "批处理准备失败，已回退普通 Windows 执行：" + safeError(e);
                }
            } else if (c.shell.isWindows() && command.matches("(?is).*\\bset\\s+/p\\b.*")) {
                return errJson("interactive_requires_java_backend",
                        "Windows set /p 交互需要 Java(JSch) 后端的批处理执行；请用 Java 后端重连，避免变量被提前展开。").toString();
            }
            SshBackend.PersistentShell.ExecResult r = windowsCommand != null
                    ? c.shell.execPrepared(commandToRun, windowsCommand.token(), timeoutMillis,
                        () -> c.stopRequestedAt > 0 && "closed_by_user".equals(c.state))
                    : c.shell.exec(commandToRun, timeoutMillis,
                        () -> c.stopRequestedAt > 0 && "closed_by_user".equals(c.state));
            if (r.disconnected || "closed_by_user".equals(c.state)) {
                return errJson("disconnected_by_user", "用户已通过卡片上的停止按钮断开了 SSH 连接。连接已关闭，不要尝试自动重连。").toString();
            }
            JsonObject out = new JsonObject();
            if (r.finished) {
                c.currentCommand = null;
                out.addProperty("exitCode", r.exitCode);
                out.addProperty("status", r.interrupted ? "interrupted" : "done");
                out.addProperty("interrupted", r.interrupted);
                out.addProperty("statusText", r.output);
                out.addProperty("output", r.output);
            } else {
                out.addProperty("status", "still_running");
                out.addProperty("stillRunning", true);
                out.addProperty("output", r.output);
            }
            addOutputMetadata(out, r, sessionId);
            out.addProperty("cwd", r.cwd);
            out.addProperty("connected", c.shell.isAlive());
            notifyCard(c, r.finished ? "command_finished" : "command_progress");
            return GSON.toJson(out);
        } finally {
            // Keep currentCommand if still running remotely; clear otherwise handled above.
            if (!c.shell.isRunning() && "ready".equals(c.state)) c.currentCommand = null;
        }
    }

    private void addOutputMetadata(JsonObject out, SshBackend.PersistentShell.ExecResult r, String sessionId) {
        String full = r.outputFull;
        if (full == null) return;
        out.addProperty("totalChars", full.length());
        final int previewLimit = 16000;
        if (full.length() <= previewLimit) {
            out.addProperty("truncated", false);
            return;
        }
        int head = 5000;
        String preview = full.substring(0, head) + "\n… [中间输出已省略，完整内容见 outputFile] …\n"
                + full.substring(full.length() - (previewLimit - head));
        out.addProperty("output", preview);
        if (out.has("statusText")) out.addProperty("statusText", preview);
        out.addProperty("truncated", true);
        out.addProperty("omittedChars", full.length() - previewLimit);
        try {
            Path dir = dataDir.resolve("ssh").resolve("output");
            Files.createDirectories(dir);
            Path file = dir.resolve(sessionId + "-" + System.currentTimeMillis() + ".log");
            Files.writeString(file, full, StandardCharsets.UTF_8);
            out.addProperty("outputFile", file.toAbsolutePath().normalize().toString());
            out.addProperty("outputFileNote", "完整命令输出；使用 Read(offset/limit) 或 Grep 检索，避免重复执行远端命令");
        } catch (IOException e) {
            out.addProperty("outputFileError", "完整输出写入失败：" + safeError(e));
        }
    }

    /// Runs the user's original cmd text as a real batch file. Unlike `(a & b & c)`
    /// wrappers, batch lines are parsed after the previous line finishes, so
    /// `set /p answer=...` followed by `echo %answer%` observes the supplied value.
    /// The script writes its own completion frame and removes itself on every path.
    private record WindowsCommand(String command, String token) {}

    static String windowsInteractiveScript(String command) {
        String normalized = command.replace("\r", "");
        // Inside a .cmd file, set /p reads the batch stream unless it is explicitly
        // attached to CON. Preserve any redirection the caller already supplied.
        normalized = normalized.replaceAll("(?im)(\\bset\\s+/p\\b(?![^\\r\\n]*<))([^\\r\\n]*)", "$1$2<CON");
        return normalized + (normalized.endsWith("\n") ? "" : "\r\n");
    }

    private WindowsCommand prepareWindowsCommand(Card c, String command) throws IOException {
        String id = "hdsl-exec-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String token = "__HDSL_END_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16) + "__";
        String remoteCwd = c.shell.cwd();
        String dir = remoteCwd == null || remoteCwd.isBlank() || "~".equals(remoteCwd) ? "%TEMP%" : remoteCwd;
        String localPath = dir + "\\." + id + ".cmd";
        String script = "@echo off\r\n" + windowsInteractiveScript(command)
                + "set __HDSL_RC=%errorlevel%\r\n"
                + "call echo " + token + " %__HDSL_RC%\r\n"
                + "cd\r\n"
                + "del /q \"%~f0\" >nul 2>&1\r\n"
                + "exit %__HDSL_RC%\r\n";
        String remotePath = dir + "\\." + id + ".cmd";
        com.jcraft.jsch.ChannelSftp sftp = null;
        try {
            sftp = openSftp(c);
            sftp.put(new java.io.ByteArrayInputStream(script.getBytes(StandardCharsets.UTF_8)),
                    toSftpPath(remotePath), com.jcraft.jsch.ChannelSftp.OVERWRITE);
        } catch (Exception e) {
            throw new IOException("无法准备 Windows 批处理执行环境：" + safeError(e), e);
        } finally {
            if (sftp != null) try { sftp.disconnect(); } catch (Exception ignored) {}
        }
        return new WindowsCommand("cmd /d /s /c \"" + localPath + "\"", token);
    }

    @Override public String read(String sessionId, int maxChars) {
        Card c = cards.get(sessionId);
        if (c == null) return errJson("session_not_found", "找不到该 SSH 会话").toString();
        SshBackend.PersistentShell.ExecResult r = c.shell.readDelta(maxChars);
        if (r.finished) c.currentCommand = null;
        if (!c.shell.isAlive()) { c.state = "lost"; c.statusNote = "连接已断开"; }
        JsonObject out = new JsonObject();
        out.addProperty("state", c.state);
        out.addProperty("finished", r.finished);
        out.addProperty("interrupted", r.interrupted || c.shellRecreated);
        if (c.shellRecreated) {
            out.addProperty("shellRecreated", true);
            out.addProperty("note", "上一次批处理命令已中断，并在同一 SSH 连接上重建 shell 恢复目录；旧命令不会继续执行。");
            c.shellRecreated = false;
        }
        out.addProperty("output", r.output);
        addOutputMetadata(out, r, sessionId);
        out.addProperty("cwd", r.cwd);
        out.addProperty("currentCommand", c.currentCommand == null ? "" : c.currentCommand);
        notifyCard(c, "read");
        return GSON.toJson(out);
    }

    @Override public String send(String sessionId, String input) {
        Card c = cards.get(sessionId);
        if (c == null) return errJson("session_not_found", "找不到该 SSH 会话").toString();
        if (!c.shell.isAlive() || "closed_by_user".equals(c.state)) return errJson("session_lost", "连接已断开").toString();
        try {
            c.shell.send(input);
            JsonObject out = new JsonObject();
            out.addProperty("sent", true);
            out.addProperty("cwd", c.shell.cwd());
            return GSON.toJson(out);
        } catch (Exception e) {
            return errJson("send_failed", safeError(e)).toString();
        }
    }

    @Override public String interrupt(String sessionId) {
        Card c = cards.get(sessionId);
        if (c == null) return errJson("session_not_found", "找不到该 SSH 会话").toString();
        c.shell.interrupt();
        boolean running = c.shell.isRunning();
        JsonObject out = new JsonObject();
        out.addProperty("sent", "SIGINT (Ctrl-C)");
        out.addProperty("connected", c.shell.isAlive());
        if (running && c.shell.isWindows() && c.conn instanceof JschSshBackend.JschConnection jc) {
            String tail = "";
            long deadline = System.currentTimeMillis() + 1500;
            while (System.currentTimeMillis() < deadline) {
                tail = c.shell.readTail(400).toLowerCase(java.util.Locale.ROOT);
                if (tail.contains("terminate batch job")) break;
                try { Thread.sleep(80); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            if (tail.contains("terminate batch job")) {
                try {
                    String oldCwd = c.shell.cwd();
                    jc.channel().disconnect();
                    com.jcraft.jsch.ChannelShell channel = (com.jcraft.jsch.ChannelShell) jc.session().openChannel("shell");
                    channel.setPtyType("xterm");
                    channel.setPtySize(200, 50, 0, 0);
                    channel.connect(15000);
                    SshBackend.PersistentShell replacement = new SshBackend.PersistentShell(
                            new JschSshBackend.JschConnection(jc.session(), channel,
                                    channel.getInputStream(), channel.getOutputStream()));
                    replacement.init();
                    c.shell = replacement;
                    if (oldCwd != null && oldCwd.matches("(?i)^[A-Z]:\\\\.*$")) {
                        replacement.exec("cd /d \"" + oldCwd + "\"", 8000, null);
                    }
                    running = false;
                    synchronized (c.execLock) {
                        c.shell = replacement;
                        c.shellRecreated = true;
                        c.lastExecCaller = null;
                        c.activeExecCaller = null;
                    }
                    c.currentCommand = null;
                    out.addProperty("shellRecreated", true);
                    out.addProperty("note", "CMD 批处理确认无法通过 SSH stdin 可靠回答；已在同一 SSH 连接上重建 shell 并恢复目录。旧批处理已终止，后续命令可继续。");
                } catch (Exception e) {
                    c.state = "lost";
                    out.addProperty("connected", false);
                    out.addProperty("note", "批处理中断后重建 shell 失败：" + safeError(e) + "；请手动重新连接。");
                }
            }
        }
        out.addProperty("stillRunning", running);
        out.addProperty("status", running ? "interrupt_sent" : "interrupted");
        if (!out.has("note") || out.get("note").getAsString().isBlank()) {
            out.addProperty("note", running
                    ? "已发送 Ctrl-C，连接保持。远端命令链尚未确认收尾；请用 read 等待 finished=true，不要假定后续命令已停止。"
                    : "当前没有运行中的命令，连接保持。");
        }
        notifyCard(c, "interrupt");
        return GSON.toJson(out);
    }

    @Override public String disconnectByModel(String sessionId, @Nullable String reason) {
        Card c = cards.get(sessionId);
        if (c == null) return errJson("session_not_found", "找不到该 SSH 会话").toString();
        c.state = "closed_by_user";
        c.currentCommand = null;
        c.statusNote = "经用户确认断开" + (reason != null && !reason.isBlank() ? "：" + reason : "");
        c.conn.close();
        notifyCard(c, "closed");
        JsonObject out = new JsonObject();
        out.addProperty("closed", true);
        out.addProperty("confirmedByUser", true);
        out.addProperty("sessionId", sessionId);
        out.addProperty("note", "用户已通过审批确认断开此 SSH 连接，卡片已更新为断开状态。不要自动重连。");
        return GSON.toJson(out);
    }

    // -------------------------------------------------- SFTP file transfer (reuses existing JSch session)

    /// Hard block list for local files that must NEVER be uploaded to remote hosts.
    static String outboundSecretCheck(String localPath) {
        if (localPath == null || localPath.isBlank()) return "空路径";
        String low = localPath.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        String[] segs = low.split("/+");
        for (int i = 0; i < segs.length; i++) {
            String s = segs[i];
            if (s.isEmpty()) continue;
            String stem = s.replaceAll("\\.(bak|old|orig|save|tmp)$", "");
            if (s.equals(".ssh") || s.equals(".gnupg") || s.equals(".aws")) return ".ssh/.gnupg/.aws 凭据目录";
            if (stem.equals(".env") || stem.startsWith(".env.") || s.startsWith(".env")) {
                if (!stem.endsWith(".example") && !stem.endsWith(".sample") && !stem.endsWith(".template")) return ".env 环境变量密钥文件";
            }
            if (stem.equals("id_rsa") || stem.equals("id_ed25519") || stem.equals("id_dsa") || stem.equals("id_ecdsa")
                    || s.endsWith(".pem") && !s.endsWith(".pub.pem") || s.endsWith(".ppk") || s.endsWith(".key") && !s.endsWith(".pub")
                    || s.equals("authorized_keys") || s.equals("config") && low.contains("/.ssh/")) {
                return "私钥/SSH 配置类敏感文件";
            }
            if (low.contains("/etc/passwd") || low.contains("/etc/shadow") || low.contains("/etc/sudoers")
                    || low.startsWith("etc/passwd") || low.startsWith("etc/shadow") || low.startsWith("etc/sudoers")
                    || low.contains("/etc/gshadow") || s.equals(".netrc") || s.equals(".npmrc") || s.equals(".pgpass")) {
                return "系统账户/密码库/凭证文件";
            }
            if (s.equals("launcher-settings.json") || s.equals("server.yaml") && (low.startsWith("/data/server.yaml") || low.contains("/auth/"))) {
                return "面板配置/账户凭据文件";
            }
            if (low.contains("/data/auth") || s.equals("credentials") || s.equals(".git-credentials") || s.contains(".credentials")) {
                return "面板凭据存储文件";
            }
        }
        // Symlink bypass protection: resolve real path and re-check if it exists.
        try {
            java.nio.file.Path p = java.nio.file.Path.of(localPath);
            if (java.nio.file.Files.exists(p) || java.nio.file.Files.isSymbolicLink(p)) {
                java.nio.file.Path real = java.nio.file.Files.exists(p) ? p.toRealPath() : p.getParent().resolve(java.nio.file.Files.readSymbolicLink(p)).normalize();
                if (!real.toString().equals(localPath)) return outboundSecretCheck(real.toString());
            }
        } catch (Exception ignored) {}
        return null;
    }

    private com.jcraft.jsch.ChannelSftp openSftp(Card c) throws Exception {
        if (!(c.conn instanceof JschSshBackend.JschConnection jc)) {
            throw new IOException("SFTP 目前需要 java(JSch) 后端建立的卡片（当前为 " + c.backendId + " 后端）");
        }
        com.jcraft.jsch.ChannelSftp sftp = (com.jcraft.jsch.ChannelSftp) jc.session().openChannel("sftp");
        sftp.connect(15000);
        return sftp;
    }

    private static String toSftpPath(String raw) {
        String p = raw.replace('\\', '/');
        if (p.length() >= 2 && Character.isLetter(p.charAt(0)) && p.charAt(1) == ':' && !p.startsWith("/")) {
            return "/" + p; // Windows SFTP expects /C:/... format
        }
        return p;
    }

    public String sftpList(String sessionId, @Nullable String remotePath, @Nullable String callerSessionId) {
        Card c = cards.get(sessionId);
        if (c == null) return errJson("session_not_found", "找不到该 SSH 会话").toString();
        if (!canUseCard(c, callerSessionId)) return errJson("session_not_found", "找不到该 SSH 会话。请先用 action=list 查看当前卡片列表。").toString();
        if (!"ready".equals(c.state)) return errJson("disconnected_by_user", "连接已断开").toString();
        String path = toSftpPath(remotePath == null || remotePath.isBlank() ? "." : remotePath);
        com.jcraft.jsch.ChannelSftp sftp = null;
        try {
            sftp = openSftp(c);
            @SuppressWarnings("unchecked")
            java.util.Vector<com.jcraft.jsch.ChannelSftp.LsEntry> entries = sftp.ls(path);
            JsonArray arr = new JsonArray();
            for (var e : entries) {
                String name = e.getFilename();
                if (".".equals(name) || "..".equals(name)) continue;
                JsonObject o = new JsonObject();
                o.addProperty("name", name);
                o.addProperty("isDirectory", e.getAttrs().isDir());
                o.addProperty("size", e.getAttrs().getSize());
                arr.add(o);
            }
            JsonObject out = new JsonObject();
            out.addProperty("remotePath", path);
            out.add("entries", arr);
            return GSON.toJson(out);
        } catch (Exception e) {
            return errJson("sftp_ls_failed", "SFTP 列目录失败：" + safeError(e)).toString();
        } finally {
            if (sftp != null) try { sftp.disconnect(); } catch (Exception ignored) {}
        }
    }

    private void ensureRemoteDir(com.jcraft.jsch.ChannelSftp sftp, String dir) throws Exception {
        String p = dir.replace('\\', '/');
        if (p.isEmpty() || p.equals(".") || p.equals("/")) return;
        // A Windows/SFTP drive root like "/C:" or "C:" cannot be created and the recursion must stop there.
        if (p.matches("/?[A-Za-z]:")) return;
        try { var st = sftp.stat(dir); if (st.isDir()) return; } catch (Exception ignored) {}
        String parent = p.contains("/") ? p.substring(0, p.lastIndexOf('/')) : "";
        if (!parent.isEmpty()) ensureRemoteDir(sftp, parent);
        try { sftp.mkdir(p); } catch (Exception ignored) {}
    }

    public String sftpUpload(String sessionId, String localPath, String remotePath, @Nullable String callerSessionId) {
        return sftpUpload(sessionId, localPath, remotePath, false, callerSessionId);
    }

    public String sftpUpload(String sessionId, String localPath, String remotePath, boolean overwrite, @Nullable String callerSessionId) {
        // Engine-level hard block: never exfiltrate local secrets even if called directly via API.
        String block = outboundSecretCheck(localPath);
        if (block != null) return errJson("upload_blocked_sensitive", "已拦截敏感文件上传（禁止外发凭据/系统敏感文件）：" + block).toString();
        Card c = cards.get(sessionId);
        if (c == null) return errJson("session_not_found", "找不到该 SSH 会话").toString();
        if (!canUseCard(c, callerSessionId)) return errJson("session_not_found", "找不到该 SSH 会话").toString();
        if (!"ready".equals(c.state)) return errJson("disconnected_by_user", "连接已断开").toString();
        com.jcraft.jsch.ChannelSftp sftp = null;
        try {
            Path src = Path.of(localPath).toAbsolutePath().normalize();
            if (!Files.isRegularFile(src)) return errJson("local_not_found", "本地文件不存在：" + src).toString();
            if (Files.size(src) > 512L * 1024 * 1024) return errJson("file_too_large", "文件超过单次 SFTP 512MB 上限").toString();
            sftp = openSftp(c);
            String dest = toSftpPath(remotePath);
            String name = src.getFileName().toString();
            // Decide directory vs exact file BEFORE creating anything: creating a directory named
            // after the intended file used to turn `dir/file.bin` into `dir/file.bin/file.bin`.
            boolean treatAsDir = dest.endsWith("/");
            if (!treatAsDir) {
                try { var st = sftp.stat(dest); if (st.isDir()) treatAsDir = true; } catch (Exception notExists) {
                    // Not existing: treat as a directory unless the last segment looks like a file
                    // name (has an extension). scp-compatible and avoids `dir/form` becoming `dir/form/form`.
                    String last = dest.substring(dest.lastIndexOf('/') + 1);
                    treatAsDir = !last.matches(".*\\.[A-Za-z0-9]{1,10}$");
                }
            }
            if (treatAsDir) {
                String dir = dest.endsWith("/") ? dest : dest + "/";
                ensureRemoteDir(sftp, dir);
                dest = dir + name;
            } else {
                int slash = dest.lastIndexOf('/');
                if (slash > 0) ensureRemoteDir(sftp, dest.substring(0, slash + 1));
            }
            // Never silently overwrite an existing remote file (a model that meant "upload into this
            // directory" must not clobber a same-named file by accident). Explicit overwrite opts in.
            boolean exists;
            try { exists = !sftp.stat(dest).isDir(); } catch (Exception notExists) { exists = false; }
            if (exists && !overwrite) {
                return errJson("remote_file_exists", "远端已存在同名文件：" + dest
                        + "。如确认覆盖，请显式传 overwrite=true；否则请改用其他目标路径/文件名。").toString();
            }
            try (java.io.InputStream in = Files.newInputStream(src)) {
                sftp.put(in, dest, com.jcraft.jsch.ChannelSftp.OVERWRITE);
            }
            long remoteSize = sftp.stat(dest).getSize();
            JsonObject out = new JsonObject();
            out.addProperty("uploaded", true);
            out.addProperty("localPath", src.toString());
            out.addProperty("remotePath", dest);
            out.addProperty("size", remoteSize);
            out.addProperty("verifiedSizeMatch", remoteSize == Files.size(src));
            out.addProperty("note", "remotePath 不带结尾斜杠时：不存在且末段无扩展名按目录处理；带扩展名按精确文件名处理");
            return GSON.toJson(out);
        } catch (Exception e) {
            return errJson("sftp_upload_failed", "SFTP 上传失败：" + safeError(e)).toString();
        } finally {
            if (sftp != null) try { sftp.disconnect(); } catch (Exception ignored) {}
        }
    }

    public String sftpDownload(String sessionId, String remotePath, String localPath, @Nullable String callerSessionId) {
        // Engine-level hard block: never let a download overwrite local credentials/secrets.
        String block = outboundSecretCheck(localPath);
        if (block != null) return errJson("download_blocked_sensitive", "已拦截写入敏感本地路径（禁止覆盖凭据/系统敏感文件）：" + block).toString();
        Card c = cards.get(sessionId);
        if (c == null) return errJson("session_not_found", "找不到该 SSH 会话").toString();
        if (!canUseCard(c, callerSessionId)) return errJson("session_not_found", "找不到该 SSH 会话").toString();
        if (!"ready".equals(c.state)) return errJson("disconnected_by_user", "连接已断开").toString();
        com.jcraft.jsch.ChannelSftp sftp = null;
        try {
            sftp = openSftp(c);
            var attrs = sftp.stat(toSftpPath(remotePath));
            if (attrs.isDir()) return errJson("remote_is_dir", "远端路径是目录，请指定具体文件下载").toString();
            if (attrs.getSize() > 512L * 1024 * 1024) return errJson("file_too_large", "文件超过单次 SFTP 512MB 上限").toString();
            Path dst = Path.of(localPath).toAbsolutePath().normalize();
            if (dst.getParent() != null) Files.createDirectories(dst.getParent());
            try (java.io.OutputStream outStream = Files.newOutputStream(dst, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {
                sftp.get(toSftpPath(remotePath), outStream);
            }
            JsonObject out = new JsonObject();
            out.addProperty("downloaded", true);
            out.addProperty("remotePath", remotePath);
            out.addProperty("localPath", dst.toString());
            out.addProperty("size", attrs.getSize());
            return GSON.toJson(out);
        } catch (Exception e) {
            return errJson("sftp_download_failed", "SFTP 下载失败：" + safeError(e)).toString();
        } finally {
            if (sftp != null) try { sftp.disconnect(); } catch (Exception ignored) {}
        }
    }

    private void emitConnectStatus(String state, @Nullable String cardId, String target, @Nullable String message, String source) {
        if (broadcast == null) return;
        try {
            JsonObject ev = new JsonObject();
            ev.addProperty("type", "ssh_connect_status");
            ev.addProperty("state", state);
            if (cardId != null) ev.addProperty("cardId", cardId);
            ev.addProperty("target", target);
            if (message != null) ev.addProperty("message", message);
            ev.addProperty("source", source);
            broadcast.accept(ev);
        } catch (Exception ignored) {}
    }

    // -------------------------------------------------- 会话归属与跨会话联锁防护

    private static boolean canUseCard(Card c, @Nullable String callerSessionId) {
        return callerSessionId == null || c.ownerSessionId == null || callerSessionId.equals(c.ownerSessionId);
    }

    /// 返回非 null 表示当前连接正被另一个会话的前台命令占用（含超时仍在运行的命令），
    /// 本次调用必须拒绝并明确告知模型“当前有会话正在操作 SSH”，防止并发写、抢缓冲或乱按 Ctrl-C。
    private static @Nullable String lockConflictJson(Card c, @Nullable String callerSessionId) {
        if (callerSessionId == null) return null;
        String busyOwner = c.activeExecCaller != null
                ? c.activeExecCaller : (c.shell.isRunning() ? c.lastExecCaller : null);
        if (busyOwner != null && !busyOwner.equals(callerSessionId)) {
            JsonObject out = errJson("ssh_busy",
                    "当前有其它会话正在操作这条 SSH 连接"
                            + (c.currentCommand != null && !c.currentCommand.isBlank() ? "（正在执行: " + c.currentCommand + "）" : "")
                            + "。为避免目录、命令与输出互相冲突，本次未执行；请稍后重试，或让用户在页面卡片上查看/停止。");
            out.addProperty("busyByOtherSession", true);
            return GSON.toJson(out);
        }
        return null;
    }

    private static @Nullable String checkAccessAndLock(Card c, @Nullable String callerSessionId) {
        if (!canUseCard(c, callerSessionId)) {
            return errJson("session_not_found", "找不到该 SSH 会话。请先用 action=list 查看当前卡片列表。").toString();
        }
        return lockConflictJson(c, callerSessionId);
    }

    @Override public String exec(String sessionId, String command, long timeoutMillis, @Nullable String callerSessionId) {
        Card c = cards.get(sessionId);
        if (c == null) return errJson("session_not_found", "找不到该 SSH 会话。请先用 action=list 查看当前卡片列表。").toString();
        synchronized (c.execLock) {
            String conflict = checkAccessAndLock(c, callerSessionId);
            if (conflict != null) return conflict;
            c.activeExecCaller = callerSessionId;
            if (callerSessionId != null) c.lastExecCaller = callerSessionId;
        }
        try {
            return exec(sessionId, command, timeoutMillis);
        } finally {
            synchronized (c.execLock) {
                if (java.util.Objects.equals(c.activeExecCaller, callerSessionId)) c.activeExecCaller = null;
                if (!c.shell.isRunning()) c.lastExecCaller = null;
            }
        }
    }

    @Override public String read(String sessionId, int maxChars, @Nullable String callerSessionId) {
        Card c = cards.get(sessionId);
        if (c == null) return errJson("session_not_found", "找不到该 SSH 会话").toString();
        String blocked = checkAccessAndLock(c, callerSessionId);
        if (blocked != null) return blocked;
        return read(sessionId, maxChars);
    }

    @Override public String send(String sessionId, String input, @Nullable String callerSessionId) {
        Card c = cards.get(sessionId);
        if (c == null) return errJson("session_not_found", "找不到该 SSH 会话").toString();
        String blocked = checkAccessAndLock(c, callerSessionId);
        if (blocked != null) return blocked;
        return send(sessionId, input);
    }

    @Override public String interrupt(String sessionId, @Nullable String callerSessionId) {
        Card c = cards.get(sessionId);
        if (c == null) return errJson("session_not_found", "找不到该 SSH 会话").toString();
        String blocked = lockConflictJson(c, callerSessionId);
        if (blocked != null) return blocked;
        return interrupt(sessionId);
    }

    @Override public String disconnectByModel(String sessionId, @Nullable String reason, @Nullable String callerSessionId) {
        Card c = cards.get(sessionId);
        if (c == null || !canUseCard(c, callerSessionId)) {
            return errJson("session_not_found", "找不到该 SSH 会话").toString();
        }
        return disconnectByModel(sessionId, reason);
    }

    @Override public String describeCard(String sessionId) {
        Card c = cards.get(sessionId);
        if (c == null) return sessionId;
        StringBuilder sb = new StringBuilder(c.username).append('@').append(c.host).append(':').append(c.port);
        if (c.currentCommand != null && !c.currentCommand.isBlank()) {
            sb.append("（当前正在执行: ").append(c.currentCommand).append('）');
        }
        return sb.toString();
    }

    private void notifyCard(Card c, String change) {
        if (broadcast != null) {
            JsonObject ev = new JsonObject();
            ev.addProperty("type", "ssh_card_changed");
            ev.addProperty("change", change);
            ev.add("card", c.toJson());
            try { broadcast.accept(ev); } catch (Exception ignored) {}
        }
    }

    private static JsonObject errJson(String code, String msg) {
        JsonObject o = new JsonObject();
        o.addProperty("error", code);
        o.addProperty("message", msg);
        return o;
    }

    private static @Nullable String str(JsonObject o, String k) {
        return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : null;
    }

    private static int intOr(JsonObject o, String k, int def) {
        return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsInt() : def;
    }

    private static String safeError(Throwable t) {
        String m = t.getMessage();
        if (m == null || m.isBlank()) m = t.getClass().getSimpleName();
        String low = m.toLowerCase(java.util.Locale.ROOT);
        if (low.contains("auth fail") || low.contains("auth failed") || low.contains("authentication")
                || low.contains("auth cancel") || low.contains("auth cancelled")) {
            if (low.contains("auth cancel")) {
                return "认证未完成（Auth cancel）：常见原因是私钥设置了口令但「私钥口令」留空、或私钥未获目标主机授权；请核对私钥口令和用户名（" + m + "）";
            }
            return "认证失败：用户名、登录口令或私钥口令不正确（" + m + "）";
        }
        if (low.contains("connection refused")) {
            return "连接被拒绝：目标主机的 SSH 端口未开放，或 sshd 服务未启动（" + m + "）";
        }
        if (low.contains("timeout") || low.contains("timed out")) {
            return "连接超时：目标主机 IP 不可达、端口未放行或被防火墙拦截（" + m + "）";
        }
        if (low.contains("no route to host") || low.contains("network is unreachable") || low.contains("unreachable")) {
            return "网络不可达：无法路由到目标主机，请检查 IP 地址与网络连通性（" + m + "）";
        }
        if (low.contains("unknownhost") || low.contains("name or service not known") || low.contains("nodename nor servname")) {
            return "无法解析主机名：域名不存在或 DNS 解析失败（" + m + "）";
        }
        if (low.contains("privatekey") || low.contains("invalid key") || low.contains("passphrase") || low.contains("key is encrypted")) {
            return "私钥读取失败：私钥格式不支持或私钥口令错误（" + m + "）";
        }
        if (low.contains("connection reset") || low.contains("broken pipe") || low.contains("closed")) {
            return "连接被远端断开：请确认对方是 SSH 服务且允许当前用户登录（" + m + "）";
        }
        return m;
    }

    private static void deleteQuietly(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var s = Files.walk(dir)) {
            for (Path p : s.sorted((a, b) -> b.compareTo(a)).toList()) Files.deleteIfExists(p);
        }
    }
}
