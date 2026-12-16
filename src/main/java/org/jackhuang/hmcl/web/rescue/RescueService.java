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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.hdsl.rescue.core.AgentLoop;
import org.hdsl.rescue.core.Approval;
import org.hdsl.rescue.core.ApprovalBroker;
import org.hdsl.rescue.core.DefaultToolContext;
import org.hdsl.rescue.core.LoopEvents;
import org.hdsl.rescue.core.Message;
import org.hdsl.rescue.core.ModelConnection;
import org.hdsl.rescue.core.PermissionGate;
import org.hdsl.rescue.core.PermissionMode;
import org.hdsl.rescue.core.SessionStore;
import org.hdsl.rescue.core.ToolCall;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolRegistry;
import org.hdsl.rescue.tool.CommonTools;
import org.jackhuang.hmcl.util.logging.Logger;
import org.jackhuang.hmcl.web.config.ServerConfig;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/// The panel's built-in last-resort agent, as a single in-process service.
///
/// One instance, created once at panel startup and bound to its lifecycle. It
/// owns the JSONL session store under `<data>/rescue`, drives each session's
/// [AgentLoop] on a virtual thread, fans loop events out to every subscribed
/// surface (the web page and the standalone TUI), and resolves developer
/// elevation for the panel-level tools. It deliberately knows nothing about
/// Jetty or the HTTP layer — that adapter is [RescueApiServlet].
@NotNullByDefault
public final class RescueService {

    private static final Logger LOG = Logger.LOG;
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    /// How long a developer elevation stays valid, after which the session
    /// falls back to its base scopes.
    private static final long ELEVATION_TTL_MILLIS = 15 * 60 * 1000;

    private final ServerConfig config;
    private final SessionStore store;
    private final ToolRegistry extraTools;
    // A cached daemon pool rather than virtual threads: the panel jar compiles to
    // the Java 17 API, and a rescue turn blocks on SSE reads and approval waits,
    // which a platform thread carries just as well at one active turn per session.
    private final ExecutorService executor = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "rescue-turn");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<String, RescueSession> sessions = new ConcurrentHashMap<>();
    private final Path workspace;
    private final Path panelJarPath;

    public RescueService(ServerConfig config, ToolRegistry extraTools) {
        this.config = config;
        this.store = new SessionStore(config.dataDir.resolve("rescue").resolve("sessions"));
        this.extraTools = extraTools == null ? new ToolRegistry() : extraTools;
        this.workspace = defaultWorkspace(config);
        this.panelJarPath = locatePanelJar();
    }

    /// The directory the service was created with.
    public Path dataDir() {
        return config.dataDir;
    }

    /// The trusted workspace root for generic file/command tools.
    public Path workspace() {
        return workspace;
    }

    private static Path defaultWorkspace(ServerConfig config) {
        Path ws = config.dataDir.resolve("workspace");
        try {
            Files.createDirectories(ws);
        } catch (IOException e) {
            LOG.warning("Could not create the rescue workspace " + ws + ": " + e.getMessage());
        }
        return ws;
    }

    private static @Nullable Path locatePanelJar() {
        try {
            return Path.of(RescueService.class.getProtectionDomain().getCodeSource()
                    .getLocation().toURI()).toAbsolutePath().normalize();
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------- sessions

    /// One live session: its history, model connection, loop, approval broker,
    /// event subscribers, and the flag that serializes turns.
    private static final class RescueSession {
        final String id;
        final String title;
        // CopyOnWriteArrayList: the loop appends on its worker thread while an
        // HTTP thread iterates for a bootstrap snapshot, without external locking.
        final List<Message> history = new CopyOnWriteArrayList<>();
        final ModelConnection connection;
        final PermissionMode mode;
        final ApprovalBroker approvals = new ApprovalBroker();
        final List<java.util.function.Consumer<JsonObject>> subscribers = new CopyOnWriteArrayList<>();
        final AtomicBoolean running = new AtomicBoolean(false);
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        // Mutable elevation: elevating must not swap the session object, or a
        // turn already running against it would keep broadcasting to the old
        // subscriber list while new subscribers attach to the new one.
        volatile Set<String> elevatedScopes;
        volatile long elevatedUntil;
        String permissionModeId;

        RescueSession(String id, String title, ModelConnection connection,
                      PermissionMode mode, Set<String> elevatedScopes, long elevatedUntil) {
            this.id = id;
            this.title = title;
            this.connection = connection;
            this.mode = mode;
            this.permissionModeId = mode.id();
            this.elevatedScopes = elevatedScopes;
            this.elevatedUntil = elevatedUntil;
        }

        void elevate(Set<String> scopes, long until) {
            this.elevatedScopes = scopes;
            this.elevatedUntil = until;
        }

        Set<String> activeScopes() {
            return System.currentTimeMillis() < elevatedUntil ? elevatedScopes : Set.of();
        }
    }

    /// Creates a session and returns its bootstrap record.
    public JsonObject createSession(String title, String connectionId, @Nullable String modelOverride,
                                    String permissionMode) {
        ModelConnection connection = RescueConnections.resolve(connectionId, modelOverride);
        if (connection == null) {
            throw new IllegalArgumentException(
                    "无法解析模型连接 '" + connectionId + "'：请检查账户配置或环境变量");
        }
        PermissionMode mode = PermissionMode.parse(permissionMode, PermissionMode.ASK);
        try {
            String id = store.create(title, connection.model(), mode.id(),
                    java.util.Map.of("connectionId", connectionId));
            RescueSession session = new RescueSession(id, title, connection, mode, Set.of(), 0);
            sessions.put(id, session);
            return sessionBootstrap(session);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建会话: " + e.getMessage(), e);
        }
    }

    /// Resumes an existing session from disk.
    public @Nullable JsonObject openSession(String id) {
        RescueSession existing = sessions.get(id);
        if (existing != null) {
            return sessionBootstrap(existing);
        }
        try {
            var meta = store.meta(id);
            if (meta == null) {
                return null;
            }
            String title = meta.has("title") ? meta.get("title").getAsString() : "rescue";
            String model = meta.has("model") ? meta.get("model").getAsString() : "";
            String modeId = meta.has("permissionMode") ? meta.get("permissionMode").getAsString() : "ask";
            // Re-resolve the model connection: the stored id names the account,
            // the live connection is rebuilt from the current store.
            String connectionId = meta.has("connectionId") ? meta.get("connectionId").getAsString()
                    : RescueConnections.defaultConnectionId();
            ModelConnection connection = connectionId == null ? null
                    : RescueConnections.resolve(connectionId, model);
            if (connection == null) {
                connection = RescueConnections.resolve(
                        RescueConnections.defaultConnectionId(), model);
            }
            if (connection == null) {
                return null;
            }
            RescueSession session = new RescueSession(id, title, connection,
                    PermissionMode.parse(modeId, PermissionMode.ASK), Set.of(), 0);
            session.history.addAll(store.load(id));
            sessions.put(id, session);
            return sessionBootstrap(session);
        } catch (IOException e) {
            LOG.warning("Could not open rescue session " + id + ": " + e.getMessage());
            return null;
        }
    }

    /// Lists every session id with its metadata, newest first.
    public JsonArray listSessions() {
        JsonArray out = new JsonArray();
        for (String id : store.list()) {
            try {
                var meta = store.meta(id);
                JsonObject o = new JsonObject();
                o.addProperty("id", id);
                o.addProperty("title", meta != null && meta.has("title")
                        ? meta.get("title").getAsString() : "rescue");
                o.addProperty("model", meta != null && meta.has("model")
                        ? meta.get("model").getAsString() : "");
                o.addProperty("createdAt", meta != null && meta.has("createdAt")
                        ? meta.get("createdAt").getAsLong() : 0);
                o.addProperty("running", sessions.containsKey(id) && sessions.get(id).running.get());
                out.add(o);
            } catch (IOException ignored) {
            }
        }
        return out;
    }

    /// The bootstrap payload a surface needs to render a session.
    private JsonObject sessionBootstrap(RescueSession session) {
        JsonObject o = new JsonObject();
        o.addProperty("id", session.id);
        o.addProperty("title", session.title);
        o.addProperty("model", session.connection.model());
        o.addProperty("protocol", session.connection.protocol());
        o.addProperty("baseUrl", session.connection.base());
        o.addProperty("permissionMode", session.permissionModeId);
        o.addProperty("running", session.running.get());
        o.addProperty("elevated", !session.activeScopes().isEmpty());
        o.addProperty("elevatedUntil", session.elevatedUntil);
        JsonArray history = new JsonArray();
        synchronized (session.history) {
            for (Message m : session.history) {
                history.add(messageToJson(m));
            }
        }
        o.add("history", history);
        return o;
    }

    // ------------------------------------------------------------- messaging

    /// Sends a user message and runs the turn asynchronously.
    ///
    /// @return false when a turn is already running for this session
    public boolean sendMessage(String id, String text) {
        RescueSession session = sessions.get(id);
        if (session == null) {
            throw new IllegalArgumentException("会话不存在: " + id);
        }
        if (!session.running.compareAndSet(false, true)) {
            return false;
        }
        session.cancelled.set(false);
        executor.submit(() -> runTurn(session, text));
        return true;
    }

    private void runTurn(RescueSession session, String text) {
        int baseSize = -1;
        try {
            Message user = Message.user(text);
            synchronized (session.history) {
                session.history.add(user);
                baseSize = session.history.size();
            }
            persist(session, user);
            broadcast(session, event("user", "text", text));

            ToolRegistry registry = CommonTools.registry();
            for (var tool : extraTools.all()) {
                registry.register(tool);
            }
            PermissionGate gate = new PermissionGate(session.mode, session.activeScopes(),
                    panelJarPath, ProcessHandle.current().pid());
            ToolContext context = new DefaultToolContext(workspace, session.cancelled::get);
            AgentLoop loop = new AgentLoop(registry, context, gate, session.approvals,
                    session.cancelled::get);

            String stopReason = loop.runTurn(historyView(session), session.connection,
                    new EventAdapter(session));
            broadcast(session, event("turn_end", "reason", stopReason));
        } catch (Exception e) {
            LOG.warning("Rescue turn failed for " + session.id, e);
            broadcast(session, event("error", "message",
                    e.getMessage() == null ? String.valueOf(e) : e.getMessage()));
        } finally {
            session.running.set(false);
        }
        persistTail(session, baseSize);
    }

    /// Appends the messages the loop produced during the turn to the JSONL
    /// store, so a reload replays the same conversation.
    private void persistTail(RescueSession session, int baseSize) {
        if (baseSize < 0) {
            return;
        }
        List<Message> tail;
        synchronized (session.history) {
            if (session.history.size() <= baseSize) {
                return;
            }
            tail = new ArrayList<>(session.history.subList(baseSize, session.history.size()));
        }
        for (Message m : tail) {
            persist(session, m);
        }
    }

    /// A thread-safe snapshot view of the session history for the loop.
    private List<Message> historyView(RescueSession session) {
        synchronized (session.history) {
            return session.history;
        }
    }

    /// Cancels the running turn.
    public void cancel(String id) {
        RescueSession session = sessions.get(id);
        if (session != null) {
            session.cancelled.set(true);
            session.approvals.cancelAll();
        }
    }

    /// Deletes a session.
    public boolean deleteSession(String id) {
        sessions.remove(id);
        return store.delete(id);
    }

    // ------------------------------------------------------------- approvals

    /// Resolves a pending approval from a surface.
    public boolean resolveApproval(String sessionId, String approvalId, String choice,
                                   @Nullable String reason) {
        RescueSession session = sessions.get(sessionId);
        if (session == null) {
            return false;
        }
        Approval.Choice parsed = switch (choice == null ? "" : choice) {
            case "once" -> Approval.Choice.ONCE;
            case "session" -> Approval.Choice.SESSION;
            case "reject" -> Approval.Choice.REJECT;
            case "reject_with_reason" -> Approval.Choice.REJECT_WITH_REASON;
            default -> Approval.Choice.REJECT;
        };
        return session.approvals.resolve(approvalId, new ApprovalBroker.Answer(parsed, reason));
    }

    // ------------------------------------------------------------- elevation

    /// Verifies a developer password against the panel's developer store and,
    /// when it matches, elevates this session to the granted scopes for a TTL.
    public JsonObject elevate(String sessionId, String password) {
        RescueSession session = sessions.get(sessionId);
        if (session == null) {
            throw new IllegalArgumentException("会话不存在: " + sessionId);
        }
        boolean ok;
        try {
            org.jackhuang.hmcl.web.developer.DeveloperAuth auth =
                    org.jackhuang.hmcl.web.developer.DeveloperAuth.open(config.dataDir);
            ok = auth.isSet() && auth.verify(password);
        } catch (IOException e) {
            throw new IllegalStateException("无法验证开发者密码: " + e.getMessage(), e);
        }
        JsonObject out = new JsonObject();
        if (!ok) {
            out.addProperty("elevated", false);
            out.addProperty("error", "开发者密码不正确或未设置");
            return out;
        }
        // Elevate in place (never swap the session object). The base design
        // grants the panel management scopes together; a future per-scope UI
        // can narrow them.
        session.elevate(Set.of("instances:manage", "mc:admin"),
                System.currentTimeMillis() + ELEVATION_TTL_MILLIS);
        out.addProperty("elevated", true);
        out.addProperty("until", session.elevatedUntil);
        out.addProperty("scopes", String.join(",", session.activeScopes()));
        return out;
    }

    // ------------------------------------------------------------- events

    /// Adapts the loop's events into JSON and fans them out to subscribers.
    private final class EventAdapter implements LoopEvents {
        private final RescueSession session;

        EventAdapter(RescueSession session) {
            this.session = session;
        }

        @Override
        public void assistantText(String delta) {
            broadcast(session, event("assistant_delta", "text", delta));
        }

        @Override
        public void toolCallRequested(ToolCall call) {
            JsonObject o = event("tool_call", "name", call.name());
            o.addProperty("id", call.id());
            o.addProperty("arguments", call.argumentsJson());
            broadcast(session, o);
        }

        @Override
        public void approvalRequested(Approval approval) {
            JsonObject o = event("approval_request", "approvalId", approval.approvalId());
            o.addProperty("tool", approval.call().name());
            o.addProperty("preview", approval.preview());
            o.addProperty("risk", approval.risk());
            if (approval.scope() != null) {
                o.addProperty("scope", approval.scope());
            }
            o.addProperty("arguments", approval.call().argumentsJson());
            broadcast(session, o);
        }

        @Override
        public void toolExecuted(String toolCallId, String name, String result, boolean isError) {
            JsonObject o = event("tool_result", "name", name);
            o.addProperty("id", toolCallId);
            o.addProperty("result", result);
            o.addProperty("isError", isError);
            broadcast(session, o);
        }

        @Override
        public void toolRejected(String toolCallId, String name, String reason) {
            JsonObject o = event("tool_rejected", "name", name);
            o.addProperty("id", toolCallId);
            o.addProperty("reason", reason);
            broadcast(session, o);
        }

        @Override
        public void turnFinished(@Nullable Long inputTokens, @Nullable Long outputTokens,
                                 String stopReason) {
            JsonObject o = event("turn_finished", "reason", stopReason);
            if (inputTokens != null) {
                o.addProperty("inputTokens", inputTokens);
            }
            if (outputTokens != null) {
                o.addProperty("outputTokens", outputTokens);
            }
            broadcast(session, o);
        }

        @Override
        public void error(String message) {
            broadcast(session, event("error", "message", message));
        }
    }

    /// Subscribes a listener to a session's event stream.
    public void subscribe(String sessionId, java.util.function.Consumer<JsonObject> listener) {
        RescueSession session = sessions.get(sessionId);
        if (session != null) {
            session.subscribers.add(listener);
        }
    }

    /// Removes a listener.
    public void unsubscribe(String sessionId, java.util.function.Consumer<JsonObject> listener) {
        RescueSession session = sessions.get(sessionId);
        if (session != null) {
            session.subscribers.remove(listener);
        }
    }

    private void broadcast(RescueSession session, JsonObject event) {
        for (var listener : session.subscribers) {
            try {
                listener.accept(event);
            } catch (RuntimeException ignored) {
                // A subscriber that throws is a dead SSE connection; the stream
                // side flags itself closed and unsubscribes, so this is expected.
            }
        }
    }

    private static JsonObject event(String type, String key, String value) {
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        o.addProperty(key, value);
        return o;
    }

    // ------------------------------------------------------------- history IO

    private void persist(RescueSession session, Message message) {
        try {
            store.appendMessage(session.id, message);
        } catch (IOException e) {
            LOG.warning("Could not persist rescue message for " + session.id + ": " + e.getMessage());
        }
    }

    private static JsonObject messageToJson(Message m) {
        JsonObject o = new JsonObject();
        o.addProperty("role", m.role().name().toLowerCase(java.util.Locale.ROOT));
        if (m.content() != null && !m.content().isEmpty()) {
            o.addProperty("content", m.content());
        }
        if (!m.calls().isEmpty()) {
            JsonArray calls = new JsonArray();
            for (ToolCall c : m.calls()) {
                JsonObject call = new JsonObject();
                call.addProperty("id", c.id());
                call.addProperty("name", c.name());
                call.addProperty("arguments", c.argumentsJson());
                calls.add(call);
            }
            o.add("toolCalls", calls);
        }
        if (m.toolCallId() != null) {
            o.addProperty("toolCallId", m.toolCallId());
            o.addProperty("name", m.name());
            o.addProperty("isError", m.isError());
        }
        return o;
    }

    /// Stops all running turns and releases the executor, on panel shutdown.
    public void stop() {
        for (RescueSession session : sessions.values()) {
            session.cancelled.set(true);
            session.approvals.cancelAll();
        }
        executor.shutdownNow();
        LOG.info("Rescue service stopped (" + sessions.size() + " sessions marked interrupted)");
    }
}
