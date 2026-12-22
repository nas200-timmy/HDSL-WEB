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
package org.jackhuang.hmcl.web.pi;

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
import org.jackhuang.hmcl.util.logging.Logger;
import org.jackhuang.hmcl.web.auth.AuthService;
import org.jackhuang.hmcl.web.auth.SessionCookies;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/// WebSocket transport for the pi-desktop frontend at `/ws/pi-native/{instanceId}`.
///
/// Text frames carry pi-desktop's five `WireMessage` kinds verbatim. Closing
/// the socket only detaches the viewer: the Agent Host keeps running so a
/// reload or a second tab reattaches to the same sessions.
@NotNullByDefault
@ServerEndpoint(value = "/ws/pi-native/{instanceId}", configurator = PiNativeWebSocket.SessionConfigurator.class)
public final class PiNativeWebSocket {

    private static volatile PiNativeManager manager;
    private static volatile AuthService authService;
    private static volatile boolean authDisabled = true;

    private volatile @Nullable Session ws;
    private volatile @Nullable PiHostProcess.Viewer viewer;
    private volatile @Nullable String instanceId;
    private volatile @Nullable Thread pump;

    public static void configure(PiNativeManager nativeManager, AuthService auth, boolean disabled) {
        manager = nativeManager;
        authService = auth;
        authDisabled = disabled;
    }

    @OnOpen
    public void onOpen(Session session, EndpointConfig config) {
        this.ws = session;
        session.setMaxIdleTimeout(0);
        if (session instanceof org.eclipse.jetty.ee10.websocket.jakarta.common.JakartaWebSocketSession jettySession) {
            jettySession.getCoreSession().setMaxTextMessageSize(PiHostProcess.MAX_FRAME_CHARS);
            jettySession.getCoreSession().setMaxFrameSize(PiHostProcess.MAX_FRAME_CHARS);
        }
        PiNativeManager nativeManager = manager;
        if (nativeManager == null) {
            close(session, 1011, "Pi native service is not available");
            return;
        }
        if (!authDisabled) {
            Object token = config.getUserProperties().get("token");
            AuthService auth = authService;
            if (auth == null || !(token instanceof String value) || auth.verify(value).isEmpty()) {
                close(session, 1008, "unauthorized");
                return;
            }
        }
        String id = session.getPathParameters().get("instanceId");
        if (id == null || id.isBlank()) {
            close(session, 1008, "missing instance id");
            return;
        }
        try {
            PiHostProcess.Viewer attached = nativeManager.attachHost(id);
            this.instanceId = id;
            this.viewer = attached;
            Thread thread = new Thread(() -> pump(session, attached), "pi-ws-" + id);
            thread.setDaemon(true);
            this.pump = thread;
            thread.start();
        } catch (RuntimeException e) {
            Logger.LOG.warning("Pi WebSocket refused for " + id + ": " + e.getMessage());
            close(session, 1011, String.valueOf(e.getMessage()));
        }
    }

    @OnMessage
    public void onText(String text, Session session) {
        PiNativeManager nativeManager = manager;
        String id = instanceId;
        if (nativeManager == null || id == null || text == null || text.isBlank()) {
            return;
        }
        if (text.length() > PiHostProcess.MAX_FRAME_CHARS || !PiHostProcess.isJsonObject(text)) {
            close(session, 1008, "invalid Pi RPC frame");
            return;
        }
        try {
            nativeManager.sendHost(id, text);
        } catch (RuntimeException e) {
            close(session, 1011, String.valueOf(e.getMessage()));
        }
    }

    @OnClose
    public void onClose(Session session, CloseReason reason) {
        detach();
    }

    @OnError
    public void onError(Throwable error) {
        detach();
    }

    private void pump(Session session, PiHostProcess.Viewer attached) {
        try {
            while (!attached.closed && session.isOpen()) {
                String line = attached.queue.poll(15, TimeUnit.SECONDS);
                if (line == null) {
                    synchronized (session) {
                        if (session.isOpen()) {
                            session.getBasicRemote().sendPing(ByteBuffer.allocate(0));
                        }
                    }
                } else {
                    synchronized (session) {
                        if (!session.isOpen()) {
                            break;
                        }
                        session.getBasicRemote().sendText(line);
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            // The browser went away; detach below.
        } finally {
            detach();
            if (session.isOpen()) {
                close(session, 1000, "Pi Agent Host disconnected");
            }
        }
    }

    private void detach() {
        Thread thread = pump;
        pump = null;
        if (thread != null && thread != Thread.currentThread()) {
            thread.interrupt();
        }
        PiNativeManager nativeManager = manager;
        String id = instanceId;
        PiHostProcess.Viewer attached = viewer;
        instanceId = null;
        viewer = null;
        if (nativeManager != null && id != null && attached != null) {
            nativeManager.detachHost(id, attached);
        } else if (attached != null) {
            attached.closed = true;
        }
    }

    private static void close(Session session, int code, String reason) {
        try {
            String safe = reason.length() > 120 ? reason.substring(0, 120) : reason;
            session.close(new CloseReason(CloseReason.CloseCodes.getCloseCode(code), safe));
        } catch (IOException ignored) {
            // Already closing.
        }
    }

    public static final class SessionConfigurator extends ServerEndpointConfig.Configurator {
        @Override
        public void modifyHandshake(ServerEndpointConfig config, HandshakeRequest request,
                                    HandshakeResponse response) {
            String token = sessionCookie(request);
            if (!authDisabled) {
                AuthService auth = authService;
                if (auth == null || token == null || auth.verify(token).isEmpty()) {
                    throw new SecurityException("unauthorized");
                }
            }
            config.getUserProperties().put("token", token);
        }

        private static @Nullable String sessionCookie(HandshakeRequest request) {
            for (Map.Entry<String, List<String>> header : request.getHeaders().entrySet()) {
                if (!"cookie".equalsIgnoreCase(header.getKey())) {
                    continue;
                }
                for (String value : header.getValue()) {
                    for (String pair : value.split(";")) {
                        String trimmed = pair.trim();
                        if (trimmed.startsWith(SessionCookies.name() + "=")) {
                            return trimmed.substring(SessionCookies.name().length() + 1);
                        }
                    }
                }
            }
            return null;
        }
    }
}
