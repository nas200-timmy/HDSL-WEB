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

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jackhuang.hmcl.web.http.Json;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;

/// The native Pi page's REST + SSE surface, mounted at `/api/pi-native/*`.
///
/// - `GET  /api/pi-native/{instance}/bootstrap` — instance, account, sessions,
///   Pi state/messages/models/thinking levels/stats
/// - `GET  /api/pi-native/{instance}/sessions` — the session list alone
/// - `GET  /api/pi-native/{instance}/events` — SSE stream of raw Pi events
/// - `POST /api/pi-native/{instance}/command` — one whitelisted RPC command
/// - `POST /api/pi-native/{instance}/stop` — stop the agent process
/// - `POST /api/pi-native/{instance}/restart` — stop, start, return bootstrap
/// - `POST /api/pi-native/{instance}/default-model` — `{provider, model}`
///
/// The browser is the only caller; `/api/*` already carries the panel session
/// gate, so there is no second credential here.
@NotNullByDefault
public final class PiNativeApiServlet extends HttpServlet {

    private final PiNativeManager manager;

    public PiNativeApiServlet(PiNativeManager manager) {
        this.manager = manager;
    }

    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String[] segments = split(request.getPathInfo());
        try {
            if (segments.length == 0) {
                Json.error(response, HttpServletResponse.SC_NOT_FOUND, "not found");
                return;
            }
            String instanceId = segments[0];
            String action = segments.length > 1 ? segments[1] : "";
            if ("agegr".equals(action)) {
                manager.proxyAgegr(instanceId, request, response);
                return;
            }
            String method = request.getMethod();
            if ("GET".equals(method)) {
                switch (action) {
                    case "info" -> Json.write(response, manager.info(instanceId));
                    case "host-log" -> {
                        response.setStatus(HttpServletResponse.SC_OK);
                        response.setContentType("text/plain; charset=utf-8");
                        response.setHeader("Cache-Control", "no-store");
                        response.getOutputStream().write(
                                manager.hostLog(instanceId).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    }
                    case "" , "bootstrap" -> Json.write(response, manager.bootstrap(instanceId));
                    case "sessions" -> Json.write(response, manager.sessions(instanceId));
                    case "providers" -> Json.write(response, manager.providers(instanceId));
                    case "events" -> manager.events(instanceId, response);
                    default -> Json.error(response, HttpServletResponse.SC_NOT_FOUND, "not found");
                }
                return;
            }
            if ("POST".equals(method)) {
                switch (action) {
                    case "command" -> Json.write(response, manager.command(instanceId, body(request)));
                    case "stop" -> {
                        manager.stop(instanceId);
                        JsonObject ok = new JsonObject();
                        ok.addProperty("ok", true);
                        Json.write(response, ok);
                    }
                    case "restart" -> Json.write(response, manager.restart(instanceId));
                    case "default-model" -> {
                        JsonObject body = body(request);
                        Json.write(response, manager.setDefaultModel(instanceId,
                                string(body, "provider"), string(body, "model")));
                    }
                    case "auth" -> {
                        JsonObject body = body(request);
                        Json.write(response, manager.setProviderKey(instanceId,
                                string(body, "provider"), string(body, "key")));
                    }
                    case "custom-provider" ->
                            Json.write(response, manager.addCustomProvider(instanceId, body(request)));
                    case "workspace" -> {
                        JsonObject body = body(request);
                        Json.write(response, manager.setWorkspace(instanceId, string(body, "path")));
                    }
                    default -> Json.error(response, HttpServletResponse.SC_NOT_FOUND, "not found");
                }
                return;
            }
            if ("DELETE".equals(method)) {
                if ("auth".equals(action) && segments.length > 2) {
                    Json.write(response, manager.removeProvider(instanceId, segments[2]));
                    return;
                }
                if ("sessions".equals(action)) {
                    Json.write(response, manager.deleteSession(instanceId,
                            request.getParameter("path")));
                    return;
                }
                Json.error(response, HttpServletResponse.SC_NOT_FOUND, "not found");
                return;
            }
            Json.error(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, "method not allowed");
        } catch (PiNativeManager.PiNativeException e) {
            Json.error(response, e.status, e.getMessage());
        } catch (RuntimeException e) {
            org.jackhuang.hmcl.util.logging.Logger.LOG.warning(
                    "Pi native request failed", e);
            Json.error(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    "Pi native request failed: " + e.getMessage());
        }
    }

    private static JsonObject body(HttpServletRequest request) throws IOException {
        String text = request.getReader().lines()
                .reduce("", (left, right) -> left + right);
        if (text.isBlank()) {
            return new JsonObject();
        }
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(text);
        } catch (RuntimeException e) {
            throw new PiNativeManager.PiNativeException(
                    HttpServletResponse.SC_BAD_REQUEST, "body is not valid JSON");
        }
        if (!parsed.isJsonObject()) {
            throw new PiNativeManager.PiNativeException(
                    HttpServletResponse.SC_BAD_REQUEST, "body must be a JSON object");
        }
        return parsed.getAsJsonObject();
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }

    private static String[] split(String path) {
        if (path == null || path.isBlank() || "/".equals(path)) {
            return new String[0];
        }
        String trimmed = path.startsWith("/") ? path.substring(1) : path;
        if (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed.isEmpty() ? new String[0] : trimmed.split("/");
    }
}
