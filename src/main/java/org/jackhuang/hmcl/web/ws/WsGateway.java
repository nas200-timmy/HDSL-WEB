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
package org.jackhuang.hmcl.web.ws;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import jakarta.websocket.CloseReason;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.OnClose;
import jakarta.websocket.OnError;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.Session;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.ServerEndpoint;
import jakarta.websocket.server.ServerEndpointConfig;
import org.jackhuang.hmcl.web.acp.AcpSessionManager;
import org.jackhuang.hmcl.web.auth.AuthService;
import org.jackhuang.hmcl.web.event.EventBus;
import org.jackhuang.hmcl.web.http.Json;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jackhuang.hmcl.web.crypto.ChatCryptoService;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/// The WebSocket gateway at `/ws` — the panel's live event stream.
///
/// The protocol is JSON text frames both ways. A client manages its
/// subscriptions with
///
/// ```json
/// {"type": "subscribe", "topics": ["instances", "tasks", "instance:<id>"]}
/// {"type": "unsubscribe", "topics": ["instance:<id>"]}
/// ```
///
/// A subscribe without topics (or none at all, as after connect) means
/// "everything"; one with topics replaces the current set. An unsubscribe
/// without topics drops every subscription; one with topics removes just
/// those — while subscribed to everything it adds them to an exclusion set,
/// so "all except the instance I just left" is expressible. Events are the
/// payloads published on the bus: `instance-state`, `log`, `task` and the
/// `instance-created`/`instance-deleted`/`instance-updated` CRUD notices.
///
/// Authentication happens twice: the [AuthFilter] on `/ws` is the gate that
/// answers 401 before an upgrade is ever negotiated, and the configurator
/// below re-checks the session cookie at handshake time as a second line that
/// cannot be bypassed by filter-mapping mistakes.
@NotNullByDefault
@ServerEndpoint(value = "/ws", configurator = WsGateway.SessionConfigurator.class)
public final class WsGateway {

    private static volatile EventBus bus = new EventBus();
    private static volatile AuthService authService;
    private static volatile boolean authDisabled = true;
    /// The ACP console bridge, or `null` before assembly. A console message
    /// arriving without it is answered with `acp-error`.
    private static volatile @Nullable AcpSessionManager acpSessions;
    private static volatile @Nullable org.jackhuang.hmcl.web.crypto.ChatCryptoService chatCrypto;
    private static volatile @Nullable org.jackhuang.hmcl.web.config.ServerConfig serverConfig;
    private static volatile @Nullable org.jackhuang.hmcl.web.developer.DeveloperElevation elevationRegistry;
    private static volatile @Nullable org.jackhuang.hmcl.web.emergency.EmergencyStop emergencyStop;

    /// Guards every mutation of the three subscription fields; the send
    /// callbacks themselves run on publisher threads and only read.
    private final Object lock = new Object();
    /// Explicit per-topic subscriptions; empty while subscribed to all.
    private final Map<String, EventBus.Subscription> byTopic = new HashMap<>();
    /// Topics muted while subscribed to all, by an unsubscribe naming them.
    private final Set<String> excluded = ConcurrentHashMap.newKeySet();
    private volatile @Nullable EventBus.Subscription allSubscription;

    /// Installs the gateway's collaborators. Called once at assembly, before
    /// any connection exists.
    ///
    /// @param eventBus     the bus to forward
    /// @param auth         the session verifier, or `null` with auth off
    /// @param disabledAuth whether authentication is switched off
    /// @param acp          the ACP console bridge, or `null` when there is none
    public static void install(EventBus eventBus, @Nullable AuthService auth, boolean disabledAuth,
                               @Nullable AcpSessionManager acp,
                               @Nullable org.jackhuang.hmcl.web.crypto.ChatCryptoService chatCrypto) {
        install(eventBus, auth, disabledAuth, acp, chatCrypto, null, null, null);
    }

    public static void install(EventBus eventBus, @Nullable AuthService auth, boolean disabledAuth,
                               @Nullable AcpSessionManager acp,
                               @Nullable org.jackhuang.hmcl.web.crypto.ChatCryptoService chatCrypto,
                               @Nullable org.jackhuang.hmcl.web.config.ServerConfig config,
                               @Nullable org.jackhuang.hmcl.web.developer.DeveloperElevation elevation,
                               @Nullable org.jackhuang.hmcl.web.emergency.EmergencyStop estop) {
        serverConfig = config;
        elevationRegistry = elevation;
        emergencyStop = estop;
        bus = eventBus;
        authService = auth;
        authDisabled = disabledAuth;
        acpSessions = acp;
        WsGateway.chatCrypto = chatCrypto;
    }

    @OnOpen
    public void onOpen(Session session, EndpointConfig config) {
        // A connection with no subscribe message gets everything, so the
        // launch view opened in a fresh tab misses nothing while its first
        // frame is in flight.
        synchronized (lock) {
            allSubscription = subscribeAll(session);
        }
    }

    @OnMessage
    public void onMessage(String message, Session session) {
        JsonObject object;
        try {
            object = JsonParser.parseString(message).getAsJsonObject();
        } catch (JsonParseException | IllegalStateException e) {
            send(session, error("a subscription message must be a JSON object"));
            return;
        }
        String type = stringField(object, "type");
        Set<String> topics = new HashSet<>();
        boolean topicsGiven = object.has("topics") && object.get("topics").isJsonArray();
        if (topicsGiven) {
            JsonArray array = object.getAsJsonArray("topics");
            for (var element : array) {
                if (element.isJsonPrimitive()) {
                    topics.add(element.getAsString());
                }
            }
        }
        switch (type == null ? "" : type) {
            case "subscribe" -> subscribe(session, topicsGiven ? topics : null);
            case "unsubscribe" -> unsubscribe(topicsGiven ? topics : null);
            case "chat-hello" -> chatHello(session, object);
            case "acp-start", "acp-prompt", "acp-cancel", "acp-stop" ->
                    handleAcp(session, object, type);
            default -> send(session, error("unknown message type"));
        }
    }

    /// Routes an `acp-*` message to the console bridge.
    ///
    /// Every message names its instance; the bridge answers on the
    /// `instance:<id>` topic, which is where the instance page's subscriptions
    /// already are. A malformed message, or one arriving before the bridge was
    /// installed, is answered with `acp-error` directly.
    private static void handleAcp(Session session, JsonObject object, String type) {
        String instance = stringField(object, "instance");
        if (instance == null || instance.isBlank()) {
            send(session, acpError(null, "an ACP message must name an instance"));
            return;
        }
        // Only starting a console or sending a prompt drives work / spawns a
        // process. Cancel/stop stay open so an already-running console can
        // always be torn down.
        if ("acp-start".equals(type) || "acp-prompt".equals(type)) {
            String refusal = instanceChannelRefusal(session);
            if (refusal != null) {
                send(session, acpError(instance, refusal));
                return;
            }
        }
        AcpSessionManager manager = acpSessions;
        if (manager == null) {
            send(session, acpError(instance, "the ACP console is not available"));
            return;
        }
        switch (type) {
            case "acp-start" -> manager.start(instance, stringField(object, "cwd"));
            case "acp-prompt" -> manager.prompt(instance, stringField(object, "session"),
                    stringField(object, "text"));
            case "acp-cancel" -> manager.cancel(instance, stringField(object, "session"));
            case "acp-stop" -> manager.stop(instance);
            default -> send(session, error("unknown message type"));
        }
    }

    @OnClose
    public void onClose(Session session, CloseReason reason) {
        detach();
    }

    @OnError
    public void onError(Session session, Throwable error) {
        detach();
    }

    /// Binds a chat-key channel to this WebSocket. Chat topics then arrive as
    /// encrypted `{"type":"enc",...}` frames; other topics stay plaintext.
    private static void chatHello(Session session, JsonObject object) {
        String channelId = stringField(object, "channelId");
        ChatCryptoService service = chatCrypto;
        ChatCryptoService.Channel channel = service == null ? null : service.channel(channelId);
        if (channel == null) {
            send(session, error("chat_key_required"));
            return;
        }
        session.getUserProperties().put("chat.channel", channel);
        JsonObject ok = new JsonObject();
        ok.addProperty("type", "chat-hello-ok");
        send(session, ok);
    }

    /// Sends a topic event, encrypting `chat` / `chat:<id>` payloads when this
    /// connection has completed `chat-hello`.
    private static void sendTopic(Session session, String topic, JsonObject payload) {
        ChatCryptoService service = chatCrypto;
        Object bound = session.getUserProperties().get("chat.channel");
        boolean chatTopic = topic.equals("chat") || topic.startsWith("chat:");
        if (chatTopic) {
            if (service == null || !(bound instanceof ChatCryptoService.Channel channel)) {
                // A connection that has not completed chat-hello never sees
                // chat content in cleartext; it can retry after binding.
                return;
            }
            if (!service.isCurrent(channel)) {
                // The channel this socket bound is gone (restart, TTL, or the
                // 1024-channel eviction). Encrypting with it still succeeds,
                // but the browser has already moved to a new key and would
                // drop every frame; tell it to bind again instead.
                session.getUserProperties().remove("chat.channel");
                send(session, error("chat_key_required"));
                return;
            }
            try {
                JsonObject envelope = service.encrypt(channel, false,
                        Json.GSON.toJson(payload).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                envelope.addProperty("type", "enc");
                send(session, envelope);
            } catch (RuntimeException e) {
                send(session, error("chat encryption failed"));
            }
            return;
        }
        send(session, payload);
    }

    /// Replaces the connection's subscriptions: `null` or an empty set means
    /// "everything" (and clears the exclusions), anything else is the exact
    /// topic set from now on.
    private void subscribe(Session session, @Nullable Set<String> topics) {
        synchronized (lock) {
            detachLocked();
            if (topics == null || topics.isEmpty()) {
                allSubscription = subscribeAll(session);
                return;
            }
            for (String topic : topics) {
                byTopic.put(topic, bus.subscribe(topic, (ignored, payload) -> sendTopic(session, topic, payload)));
            }
        }
    }

    /// The "everything" subscription, with the exclusion filter applied.
    private EventBus.Subscription subscribeAll(Session session) {
        return bus.subscribe(EventBus.ALL_TOPIC, (topic, payload) -> {
            if (!excluded.contains(topic)) {
                sendTopic(session, topic, payload);
            }
        });
    }

    /// Guard check for ACP console messages on `/ws`.
    ///
    /// Only `acp-start` and `acp-prompt` are gated: they spawn a console process
    /// or spend tokens driving an agent inside an instance — the action `proxy`
    /// scope locks on `/i/<id>/`. Cancel/stop stay reachable (same rationale as
    /// `/plain`'s ungated `/stop`), and `/ws` read-only topic subscriptions are
    /// deliberately untouched: the docs promise `/ws` event flow stays open so
    /// the UI keeps working and the guard never becomes a circuit breaker.
    private static @Nullable String instanceChannelRefusal(Session session) {
        org.jackhuang.hmcl.web.emergency.EmergencyStop estop = emergencyStop;
        if (estop != null && estop.isEngaged()) {
            return "emergency_stop: 紧急停机中，实例控制台已冻结";
        }
        org.jackhuang.hmcl.web.config.ServerConfig config = serverConfig;
        org.jackhuang.hmcl.web.developer.DeveloperElevation elevation = elevationRegistry;
        if (config == null || !config.developerGuard.scope.coversProxy() || elevation == null) {
            return null;
        }
        Object tokenObj = session.getUserProperties().get("sessionToken");
        String token = tokenObj instanceof String value && !value.isBlank() ? value : null;
        AuthService auth = authService;
        boolean alive = authDisabled || (token != null && auth != null && auth.verify(token).isPresent());
        boolean elevated = elevation.isElevated(
                org.jackhuang.hmcl.web.developer.DeveloperElevation.key(token, null), alive);
        return elevated ? null : "developer_elevation_required: 需要开发者密码提权后才能使用实例控制台";
    }

    /// Removes subscriptions: `null` or an empty set drops everything; named
    /// topics leave the explicit set, or — while subscribed to everything —
    /// join the exclusion set.
    private void unsubscribe(@Nullable Set<String> topics) {
        synchronized (lock) {
            if (topics == null || topics.isEmpty()) {
                detachLocked();
                return;
            }
            if (allSubscription != null) {
                excluded.addAll(topics);
                return;
            }
            for (String topic : topics) {
                EventBus.Subscription subscription = byTopic.remove(topic);
                if (subscription != null) {
                    subscription.close();
                }
            }
        }
    }

    private void detach() {
        synchronized (lock) {
            detachLocked();
        }
    }

    private void detachLocked() {
        if (allSubscription != null) {
            allSubscription.close();
            allSubscription = null;
        }
        for (EventBus.Subscription subscription : byTopic.values()) {
            subscription.close();
        }
        byTopic.clear();
        excluded.clear();
    }

    private static void send(Session session, JsonObject payload) {
        if (!session.isOpen()) {
            return;
        }
        try {
            // EventBus 在发布线程上同步回调：聊天 turn、转码 worker、任务线程会
            // 同时打到同一个会话。BasicRemote 禁止并发 send——IllegalStateException
            // 原先落进下面的 catch，把健康会话当死浏览器关掉（2026-11 审计）。
            // 与 TerminalWebSocket.data 同一把锁纪律；写失败仍按死消费者处理。
            synchronized (session) {
                session.getBasicRemote().sendText(Json.GSON.toJson(payload));
            }
        } catch (IOException | RuntimeException e) {
            // A browser that left mid-frame; the close handler cleans up.
            try {
                session.close();
            } catch (IOException ignored) {
                // Already gone.
            }
        }
    }

    private static JsonObject error(String message) {
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "error");
        payload.addProperty("message", message);
        return payload;
    }

    /// An `acp-error` frame sent straight to one connection — the answer when
    /// the message itself cannot be routed, so there is no instance topic to
    /// publish on.
    private static JsonObject acpError(@Nullable String instance, String message) {
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "acp-error");
        if (instance == null) {
            payload.add("instance", com.google.gson.JsonNull.INSTANCE);
        } else {
            payload.addProperty("instance", instance);
        }
        payload.addProperty("error", message);
        return payload;
    }

    private static @org.jetbrains.annotations.Nullable String stringField(JsonObject object, String name) {
        return object.has(name) && object.get(name).isJsonPrimitive() ? object.get(name).getAsString() : null;
    }

    /// The handshake-time session check. The primary gate is the AuthFilter in
    /// front of `/ws`; this exists so the endpoint itself refuses a handshake
    /// that somehow reached it without a session.
    public static final class SessionConfigurator extends ServerEndpointConfig.Configurator {
        @Override
        public void modifyHandshake(ServerEndpointConfig config, HandshakeRequest request, HandshakeResponse response) {
            if (authDisabled) {
                return;
            }
            AuthService auth = authService;
            if (auth == null) {
                throw new IllegalStateException("no AuthService installed");
            }
            String token = sessionCookie(request);
            Optional<AuthService.Session> session = auth.verify(token);
            if (session.isEmpty()) {
                throw new SecurityException("unauthorized");
            }
            config.getUserProperties().put("username", session.get().username());
            config.getUserProperties().put("sessionToken", token);
        }

        /// Reads the `hdsl_session` cookie out of the handshake's Cookie header.
        private static @org.jetbrains.annotations.Nullable String sessionCookie(HandshakeRequest request) {
            for (Map.Entry<String, List<String>> header : request.getHeaders().entrySet()) {
                if (!"cookie".equalsIgnoreCase(header.getKey())) {
                    continue;
                }
                for (String value : header.getValue()) {
                    for (String pair : value.split(";")) {
                        String trimmed = pair.trim();
                        if (trimmed.startsWith(org.jackhuang.hmcl.web.auth.SessionCookies.name() + "=")) {
                            return trimmed.substring(org.jackhuang.hmcl.web.auth.SessionCookies.name().length() + 1);
                        }
                    }
                }
            }
            return null;
        }
    }
}
