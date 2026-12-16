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
package org.jackhuang.hmcl.web.media;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jackhuang.hmcl.web.http.Json;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/// The panel's media-service surface, mapped at `/api/media/*`:
///
/// - `GET    /api/media/providers`                — service groups, keys (tails only), models
/// - `POST   /api/media/providers/{id}/keys`      — save `{key, baseUrl?, label?}`
/// - `DELETE /api/media/providers/{id}/keys/{id}` — delete one saved key
/// - `GET    /api/media/providers/{id}/models`    — the static catalogue rows for one provider
///
/// Keys are never echoed: the list and the save answer carry tails only. The
/// full values leave the panel only through the loopback Studio handoff.
@NotNullByDefault
public final class MediaApiServlet extends HttpServlet {

    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        String[] segments = split(request.getPathInfo());
        try {
            if (segments.length == 1 && "providers".equals(segments[0])) {
                if ("GET".equals(request.getMethod())) {
                    JsonObject body = new JsonObject();
                    body.add("services", MediaProviderService.services());
                    Json.writePreservingNulls(response, body);
                } else {
                    Json.error(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, "method not allowed");
                }
                return;
            }
            if (segments.length >= 3 && "providers".equals(segments[0])) {
                String provider = decode(segments[1]);
                if ("keys".equals(segments[2])) {
                    if (segments.length == 3 && "POST".equals(request.getMethod())) {
                        addKey(request, response, provider);
                    } else if (segments.length == 4 && "DELETE".equals(request.getMethod())) {
                        boolean removed = MediaProviderService.removeKey(provider, decode(segments[3]));
                        Json.write(response, java.util.Map.of("ok", removed));
                    } else {
                        Json.error(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED,
                                "method not allowed");
                    }
                    return;
                }
                if (segments.length == 3 && "binding".equals(segments[2])
                        && "PUT".equals(request.getMethod())) {
                    JsonObject body = body(request, response);
                    if (body == null) return;
                    String accountKey = stringField(body, "accountKey");
                    MediaProviderService.bindAccount(provider, accountKey);
                    Json.write(response, java.util.Map.of("ok", true));
                    return;
                }
                if (segments.length == 3 && "models".equals(segments[2])
                        && "GET".equals(request.getMethod())) {
                    listModels(response, provider);
                    return;
                }
            }
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "not found");
        } catch (IllegalArgumentException e) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
        }
    }

    private void addKey(HttpServletRequest request, HttpServletResponse response, String provider)
            throws IOException {
        JsonObject body = body(request, response);
        if (body == null) return;
        String key = stringField(body, "key");
        if (key == null || key.isBlank()) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST, "key is required");
            return;
        }
        MediaProviderService.addKey(provider, key, stringField(body, "baseUrl"),
                stringField(body, "label"));
        Json.write(response, java.util.Map.of("ok", true));
    }

    private void listModels(HttpServletResponse response, String provider) throws IOException {
        for (MediaCatalog.Group group : MediaCatalog.groups()) {
            for (MediaCatalog.Provider item : group.providers()) {
                if (!item.id().equals(provider)) continue;
                JsonArray models = new JsonArray();
                for (MediaCatalog.Model model : item.models()) {
                    JsonObject row = new JsonObject();
                    row.addProperty("id", model.id());
                    row.addProperty("kind", model.kind());
                    row.addProperty("version", model.version());
                    row.addProperty("unitCents", model.unitCents());
                    row.addProperty("unit", model.unit());
                    models.add(row);
                }
                JsonObject body = new JsonObject();
                body.addProperty("provider", provider);
                body.addProperty("source", "static");
                body.add("models", models);
                Json.write(response, body);
                return;
            }
        }
        Json.error(response, HttpServletResponse.SC_NOT_FOUND, "unknown provider");
    }

    private static String decode(String value) {
        try {
            return java.net.URLDecoder.decode(value, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    private static String[] split(@Nullable String pathInfo) {
        if (pathInfo == null || pathInfo.isEmpty() || "/".equals(pathInfo)) {
            return new String[0];
        }
        String trimmed = pathInfo.startsWith("/") ? pathInfo.substring(1) : pathInfo;
        return trimmed.split("/");
    }

    private static @Nullable JsonObject body(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        try {
            String raw = new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (raw.isBlank()) return new JsonObject();
            JsonObject object = JsonParser.parseString(raw).getAsJsonObject();
            if (object.isJsonNull()) throw new JsonParseException("not an object");
            return object;
        } catch (JsonParseException | IllegalStateException e) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                    "request body must be a JSON object");
            return null;
        }
    }

    private static @Nullable String stringField(JsonObject object, String name) {
        return object.has(name) && object.get(name).isJsonPrimitive()
                ? object.get(name).getAsString() : null;
    }
}
