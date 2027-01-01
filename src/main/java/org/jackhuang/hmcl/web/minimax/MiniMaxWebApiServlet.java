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
package org.jackhuang.hmcl.web.minimax;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jackhuang.hmcl.web.emergency.EmergencyStop;
import org.jackhuang.hmcl.web.http.Json;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// HTTP bridge from the panel's authenticated `/api` surface to one instance's
/// `mcode app-server` child.
///
/// Mapped at `/api/minimax/*`, so `AuthFilter`, `DeveloperGuardFilter` and the
/// panel's emergency-stop policy already apply before a request reaches here.
/// Routes:
///
/// - `GET  .../{id}/status` — process status without starting it
/// - `POST .../{id}/start` — start (or reuse) `{region?}`; closes PTY terminal
/// - `POST .../{id}/stop` | `restart` — explicit lifecycle control
/// - `GET  .../{id}/logs?tail=N` — stderr tail for diagnostics
/// - `POST .../{id}/control` — whitelisted `account/*` JSON-RPC methods
/// - `POST .../{id}/stage-attachment` — stages non-image attachment bytes into `.minimax/staged-attachments/`
/// - `ANY  .../{id}/http/...` — tunneled HTTP (`desktopService/transport`) with
///   streaming SSE pass-through for `/events` and `SendMessage` streams.
@NotNullByDefault
public final class MiniMaxWebApiServlet extends HttpServlet {

    private static final int MAX_REQUEST_BODY = 32 * 1024 * 1024;
    private static final int MAX_RESPONSE_BYTES = 64 * 1024 * 1024;
    private static final Set<String> ALLOWED_CONTROL_METHODS = Set.of(
            "account/read", "account/login/start", "account/login/cancel", "account/logout");
    private static final String[] ALLOWED_HTTP_PREFIXES = {
            "/minimax-desktop/api/", "/mavis/api/", "/archon/api/v1/"
    };

    private final MiniMaxAppServerManager manager;
    private final EmergencyStop emergency;

    public MiniMaxWebApiServlet(MiniMaxAppServerManager manager, EmergencyStop emergency) {
        this.manager = manager;
        this.emergency = emergency;
    }

    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        String pathInfo = request.getPathInfo();
        if (pathInfo == null || pathInfo.isBlank() || pathInfo.equals("/")) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "not found");
            return;
        }
        String[] segments = pathInfo.substring(1).split("/");
        String instanceId = segments[0];
        if (instanceId.isEmpty() || instanceId.contains("\\") || instanceId.equals("..")) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST, "invalid instance id");
            return;
        }

        boolean stopAction = segments.length >= 2 && "stop".equals(segments[1]);
        if (emergency.isEngaged() && !"GET".equalsIgnoreCase(request.getMethod()) && !stopAction) {
            Json.error(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "紧急停机中，MiniMax 工作台已冻结");
            return;
        }

        try {
            if (segments.length >= 2 && "http".equals(segments[1])) {
                handleHttpProxy(instanceId, request, response);
                return;
            }
            if (segments.length != 2) {
                Json.error(response, HttpServletResponse.SC_NOT_FOUND, "not found");
                return;
            }
            String action = segments[1];
            switch (action) {
                case "status" -> {
                    if (!"GET".equalsIgnoreCase(request.getMethod())) {
                        Json.error(response, 405, "method not allowed");
                        return;
                    }
                    Json.write(response, manager.status(instanceId));
                }
                case "start" -> {
                    if (!"POST".equalsIgnoreCase(request.getMethod())) {
                        Json.error(response, 405, "method not allowed");
                        return;
                    }
                    String region = regionFromBody(request);
                    manager.ensureStarted(instanceId, region);
                    Json.write(response, manager.status(instanceId));
                }
                case "stop" -> {
                    if (!"POST".equalsIgnoreCase(request.getMethod())) {
                        Json.error(response, 405, "method not allowed");
                        return;
                    }
                    manager.stop(instanceId);
                    Json.write(response, Map.of("ok", true, "running", false));
                }
                case "restart" -> {
                    if (!"POST".equalsIgnoreCase(request.getMethod())) {
                        Json.error(response, 405, "method not allowed");
                        return;
                    }
                    String region = regionFromBody(request);
                    manager.stop(instanceId);
                    manager.ensureStarted(instanceId, region);
                    Json.write(response, manager.status(instanceId));
                }
                case "logs" -> {
                    if (!"GET".equalsIgnoreCase(request.getMethod())) {
                        Json.error(response, 405, "method not allowed");
                        return;
                    }
                    int tail = 200;
                    String tailParam = request.getParameter("tail");
                    if (tailParam != null) {
                        try {
                            tail = Integer.parseInt(tailParam);
                        } catch (NumberFormatException ignored) {
                            // Use default tail.
                        }
                    }
                    Json.write(response, Map.of("lines", manager.logs(instanceId, tail)));
                }
                case "control" -> {
                    if (!"POST".equalsIgnoreCase(request.getMethod())) {
                        Json.error(response, 405, "method not allowed");
                        return;
                    }
                    handleControl(instanceId, request, response);
                }
                case "panel-accounts" -> {
                    if (!"GET".equalsIgnoreCase(request.getMethod())) {
                        Json.error(response, 405, "method not allowed");
                        return;
                    }
                    Json.write(response, java.util.Map.of("accounts", MiniMaxPanelAccounts.listPanelAccounts()));
                }
                case "link-panel-account" -> {
                    if (!"POST".equalsIgnoreCase(request.getMethod())) {
                        Json.error(response, 405, "method not allowed");
                        return;
                    }
                    handleLinkPanelAccount(instanceId, request, response);
                }
                case "stage-attachment" -> {
                    if (!"POST".equalsIgnoreCase(request.getMethod())) {
                        Json.error(response, 405, "method not allowed");
                        return;
                    }
                    handleStageAttachment(instanceId, request, response);
                }
                default -> Json.error(response, HttpServletResponse.SC_NOT_FOUND, "not found");
            }
        } catch (MiniMaxAppServerManager.MiniMaxException e) {
            Json.error(response, e.status(), e.getMessage() == null ? "MiniMax 请求失败" : e.getMessage());
        }
    }

    private void handleControl(String instanceId, HttpServletRequest request, HttpServletResponse response)
            throws IOException, MiniMaxAppServerManager.MiniMaxException {
        byte[] body;
        try {
            body = readLimited(request.getInputStream(), MAX_REQUEST_BODY);
        } catch (IOException e) {
            Json.error(response, 400, e.getMessage() == null ? "请求体无效" : e.getMessage());
            return;
        }
        JsonObject json;
        try {
            JsonElement parsed = body.length == 0 ? new JsonObject() : JsonParser.parseString(
                    new String(body, StandardCharsets.UTF_8));
            json = parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            json = null;
        }
        if (json == null) {
            Json.error(response, 400, "请求体必须是 JSON 对象");
            return;
        }
        String method = json.get("method") instanceof com.google.gson.JsonPrimitive p ? p.getAsString() : "";
        if (!ALLOWED_CONTROL_METHODS.contains(method)) {
            Json.error(response, 400, "不支持的控制方法：" + method);
            return;
        }
        JsonObject params = json.get("params") instanceof JsonObject o ? o.getAsJsonObject() : new JsonObject();
        String regionOverride = params.get("region") instanceof com.google.gson.JsonPrimitive p
                ? p.getAsString() : null;
        MiniMaxServerProcess server = manager.ensureStarted(instanceId, regionOverride);
        try {
            JsonObject reply = server.callRpc(method, params, 45_000);
            if (reply.has("error") && !reply.get("error").isJsonNull()) {
                JsonObject errObj = reply.get("error") instanceof JsonObject o ? o : null;
                String detail = errObj != null && errObj.get("message") instanceof com.google.gson.JsonPrimitive mp
                        ? mp.getAsString() : String.valueOf(reply.get("error"));
                Json.error(response, 400, "账号操作失败：" + detail);
                return;
            }
            JsonElement result = reply.get("result");
            if (result == null || result.isJsonNull()) {
                Json.write(response, Map.of("ok", true));
            } else {
                Json.write(response, result);
            }
        } catch (IOException e) {
            Json.error(response, 503, e.getMessage() == null ? "MiniMax 运行时连接失败" : e.getMessage());
        }
    }

    private void handleLinkPanelAccount(String instanceId, HttpServletRequest request,
                                        HttpServletResponse response)
            throws IOException, MiniMaxAppServerManager.MiniMaxException {
        byte[] body;
        try {
            body = readLimited(request.getInputStream(), 64 * 1024);
        } catch (IOException e) {
            Json.error(response, 400, "请求体无效");
            return;
        }
        JsonObject json = new JsonObject();
        if (body.length > 0) {
            try {
                JsonElement parsed = JsonParser.parseString(new String(body, StandardCharsets.UTF_8));
                if (parsed.isJsonObject()) json = parsed.getAsJsonObject();
            } catch (RuntimeException ignored) {
                // Treat malformed JSON as empty options below.
            }
        }
        String accountKey = json.get("accountKey") instanceof com.google.gson.JsonPrimitive p
                ? p.getAsString() : null;
        String modelId = json.get("modelId") instanceof com.google.gson.JsonPrimitive p
                ? p.getAsString() : null;
        MiniMaxServerProcess server = manager.ensureStarted(instanceId, null);
        try {
            JsonObject result = MiniMaxPanelAccounts.syncAccounts(
                    server, accountKey, modelId, manager.instanceRootPath(instanceId));
            Json.write(response, result);
        } catch (IOException e) {
            String msg = e.getMessage() == null ? "同步面板账户失败" : e.getMessage();
            throw new MiniMaxAppServerManager.MiniMaxException(400, msg, e);
        }
    }

    private void handleStageAttachment(String instanceId, HttpServletRequest request, HttpServletResponse response)
            throws IOException, MiniMaxAppServerManager.MiniMaxException {
        Path dataDir = manager.dataDirPath(instanceId);
        byte[] body = readLimited(request.getInputStream(), MAX_REQUEST_BODY);
        JsonObject json;
        try {
            JsonElement parsed = body.length == 0 ? new JsonObject() : JsonParser.parseString(
                    new String(body, StandardCharsets.UTF_8));
            if (!parsed.isJsonObject()) throw new IllegalArgumentException("请求体不是 JSON 对象");
            json = parsed.getAsJsonObject();
        } catch (Exception e) {
            Json.error(response, 400, "请求体不是有效的 JSON");
            return;
        }
        String fileName = json.get("fileName") instanceof com.google.gson.JsonPrimitive fn ? fn.getAsString() : null;
        String mimeType = json.get("mimeType") instanceof com.google.gson.JsonPrimitive mt ? mt.getAsString() : null;
        String dataBase64 = json.get("dataBase64") instanceof com.google.gson.JsonPrimitive db ? db.getAsString() : null;
        try {
            MiniMaxAttachmentStaging.StagedAttachment staged =
                    MiniMaxAttachmentStaging.stage(dataDir, fileName, mimeType, dataBase64);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("filePath", staged.filePath());
            out.put("fileName", staged.fileName());
            out.put("mimeType", staged.mimeType());
            out.put("size", staged.sizeBytes());
            Json.write(response, out);
        } catch (IllegalArgumentException e) {
            Json.error(response, 400, e.getMessage() == null ? "附件参数无效" : e.getMessage());
        } catch (IOException e) {
            LOG.warning("Could not stage MiniMax attachment for " + instanceId + ": " + e.getMessage());
            Json.error(response, 500, "暂存附件失败：" + (e.getMessage() == null ? "IO 错误" : e.getMessage()));
        }
    }

    private void handleHttpProxy(String instanceId, HttpServletRequest request, HttpServletResponse response)
            throws IOException, MiniMaxAppServerManager.MiniMaxException {
        String uri = request.getRequestURI();
        int markerIdx = uri.indexOf("/http/");
        if (markerIdx < 0) {
            Json.error(response, 400, "missing http path");
            return;
        }
        String rawPath = uri.substring(markerIdx + "/http".length());
        String decodedPath;
        try {
            decodedPath = URLDecoder.decode(rawPath, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            Json.error(response, 400, "invalid path encoding");
            return;
        }
        boolean allowed = false;
        for (String prefix : ALLOWED_HTTP_PREFIXES) {
            if (decodedPath.startsWith(prefix)) {
                allowed = true;
                break;
            }
        }
        if (!allowed || decodedPath.contains("..") || decodedPath.contains("\\")) {
            Json.error(response, 403, "该路径不允许通过 MiniMax 桥接调用");
            return;
        }
        String query = request.getQueryString();
        if (decodedPath.startsWith("/archon/api/v1/")) {
            rawPath = "/mavis/api/" + rawPath.substring("/archon/api/v1/".length());
        }
        String upstreamTarget = rawPath + (query != null && !query.isEmpty() ? "?" + query : "");

        Map<String, String> forwardHeaders = new LinkedHashMap<>();
        for (String name : new String[]{"Content-Type", "Accept", "x-mavis-stream-scope"}) {
            String value = request.getHeader(name);
            if (value != null && !value.isBlank()) {
                forwardHeaders.put(name, value);
            }
        }
        byte[] body;
        try {
            body = "GET".equalsIgnoreCase(request.getMethod()) || "HEAD".equalsIgnoreCase(request.getMethod())
                    ? null : readLimited(request.getInputStream(), MAX_REQUEST_BODY);
        } catch (IOException e) {
            Json.error(response, 400, e.getMessage() == null ? "请求体过大或读取失败" : e.getMessage());
            return;
        }

        MiniMaxServerProcess server = manager.ensureStarted(instanceId, null);
        MiniMaxServerProcess.HttpExchange exchange;
        try {
            exchange = server.openRequest(request.getMethod(), upstreamTarget, forwardHeaders, body);
        } catch (IOException e) {
            Json.error(response, 503, e.getMessage() == null ? "无法连接 MiniMax 运行时" : e.getMessage());
            return;
        }

        boolean committed = false;
        try (exchange) {
            // Manual compaction (/request-compaction) blocks until the summarizer LLM finishes;
            // giving it only the 60s default head timeout made browsers see a false 502 and retry.
            long headTimeoutMs = upstreamTarget.contains("/request-compaction") ? 600_000L : 60_000L;
            MiniMaxServerProcess.HttpHead head = exchange.awaitHead(headTimeoutMs);
            String contentType = head.headers().get("content-type");
            boolean isSse = contentType != null && contentType.toLowerCase(Locale.ROOT).contains("text/event-stream");

            response.setStatus(head.status());
            if (contentType != null && !contentType.isBlank()) {
                response.setHeader("Content-Type", contentType);
            } else {
                response.setHeader("Content-Type", "application/json;charset=utf-8");
            }
            for (String h : new String[]{"cache-control", "retry-after", "etag", "last-modified"}) {
                String v = head.headers().get(h);
                if (v != null) {
                    response.setHeader(h, v);
                }
            }
            response.setHeader("X-Content-Type-Options", "nosniff");

            OutputStream out = response.getOutputStream();
            if (isSse) {
                response.setHeader("Cache-Control", "no-cache, no-transform");
                response.setHeader("X-Accel-Buffering", "no");
                committed = true;
                response.flushBuffer();
                try {
                    while (server.isRunning()) {
                        byte[] chunk = exchange.nextChunk(30_000);
                        if (chunk == null) {
                            break;
                        }
                        if (chunk.length == 0) {
                            out.write(": hdsl-ping\n\n".getBytes(StandardCharsets.UTF_8));
                            out.flush();
                        } else {
                            out.write(chunk);
                            out.flush();
                        }
                    }
                } catch (IOException streamError) {
                    LOG.info("MiniMax SSE proxy stream ended for " + instanceId + ": " + streamError.getMessage());
                }
                return;
            }

            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            while (true) {
                byte[] chunk = exchange.nextChunk(60_000);
                if (chunk == null) {
                    break;
                }
                if (chunk.length == 0) {
                    if (!server.isRunning()) {
                        break;
                    }
                    continue;
                }
                buffer.write(chunk, 0, chunk.length);
                if (buffer.size() > MAX_RESPONSE_BYTES) {
                    throw new IOException("MiniMax 响应体超过大小上限");
                }
            }
            byte[] bytes = buffer.toByteArray();
            response.setContentLengthLong(bytes.length);
            out.write(bytes);
            out.flush();
            committed = true;
        } catch (IOException e) {
            if (!committed) {
                Json.error(response, 502, e.getMessage() == null ? "MiniMax 上游调用失败" : e.getMessage());
            }
        }
    }

    private static @Nullable String regionFromBody(HttpServletRequest request) throws IOException {
        byte[] body = readLimited(request.getInputStream(), 64 * 1024);
        if (body.length == 0) {
            return null;
        }
        try {
            JsonElement el = JsonParser.parseString(new String(body, StandardCharsets.UTF_8));
            if (el.isJsonObject()) {
                JsonElement region = el.getAsJsonObject().get("region");
                if (region != null && region.isJsonPrimitive()) {
                    return region.getAsString();
                }
            }
        } catch (RuntimeException ignored) {
            // Treat non-JSON body as empty region override.
        }
        return null;
    }

    private static byte[] readLimited(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int read;
        while ((read = in.read(buf)) != -1) {
            out.write(buf, 0, read);
            if (out.size() > maxBytes) {
                throw new IOException("请求体超过大小上限");
            }
        }
        return out.toByteArray();
    }
}
