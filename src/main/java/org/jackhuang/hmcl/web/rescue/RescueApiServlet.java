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
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jackhuang.hmcl.web.auth.AuthFilter;
import org.jackhuang.hmcl.web.auth.AuthService;
import org.jackhuang.hmcl.web.config.ServerConfig;
import org.jackhuang.hmcl.web.developer.DeveloperAuth;
import org.jackhuang.hmcl.web.developer.DeveloperElevation;
import org.jackhuang.hmcl.web.emergency.EmergencyStop;
import org.jackhuang.hmcl.web.http.RequestSecurity;
import org.jackhuang.hmcl.web.terminal.InstanceTerminal;
import org.jackhuang.hmcl.web.terminal.TerminalManager;
import org.jackhuang.hmcl.web.terminal.TerminalTarget;
import org.jackhuang.hmcl.web.terminal.TerminalTickets;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/// The HTTP/SSE adapter for [RescueService].
///
/// Mounted at `/api/rescue/*`, so the panel's session gate ([AuthFilter]) has
/// already authenticated every request before it reaches this servlet. The
/// servlet itself only translates between JSON over HTTP and the service's
/// pure-Java facade; the event stream is one SSE connection per surface.
@NotNullByDefault
public final class RescueApiServlet extends HttpServlet {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    /// Brand/instance key used by the web-shell terminal manager for the rescue TUI.
    public static final String TERMINAL_BRAND = "rescue";
    public static final String TERMINAL_INSTANCE = "rescue";

    private final RescueService service;
    private final ServerConfig config;
    private final DeveloperElevation elevation;
    private final AuthService auth;
    private final BooleanSupplier tlsActive;
    private final InstanceTerminal instanceTerminal;

    public RescueApiServlet(RescueService service, ServerConfig config,
                            DeveloperElevation elevation, AuthService auth,
                            BooleanSupplier tlsActive, TerminalManager terminals,
                            TerminalTickets tickets, DeveloperAuth developerAuth,
                            EmergencyStop emergency) {
        this.service = service;
        this.config = config;
        this.elevation = elevation;
        this.auth = auth;
        this.tlsActive = tlsActive;
        this.instanceTerminal = new InstanceTerminal(config, terminals, tickets, auth,
                developerAuth, elevation, tlsActive, emergency);
    }

    // ------------------------------------------------------------ bootstrap

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String path = path(req);
        try {
            if (path.equals("/status")) {
                send(resp, service.status());
                return;
            }
            if (path.equals("/overview")) {
                RescuePanelTools panelTools = new RescuePanelTools(service.dataDir());
                JsonObject out = new JsonObject();
                out.add("status", service.status());
                out.addProperty("statusText", panelTools.panelStatusText());
                out.addProperty("launchLog", panelTools.launchLogTail(80));
                send(resp, out);
                return;
            }
            if (path.equals("/checkpoints")) {
                JsonObject out = new JsonObject();
                JsonArray list = new JsonArray();
                for (var entry : org.hdsl.rescue.tool.Checkpoints.list(service.workspace())) {
                    JsonObject o = new JsonObject();
                    o.addProperty("backupName", entry.backupName());
                    if (entry.originalPath() != null) {
                        o.addProperty("originalPath", entry.originalPath());
                    }
                    o.addProperty("size", entry.size());
                    o.addProperty("modifiedAt", entry.modifiedAt());
                    list.add(o);
                }
                out.add("checkpoints", list);
                send(resp, out);
                return;
            }
            if (path.equals("/bootstrap") || path.equals("/")) {
                JsonObject out = new JsonObject();
                out.add("connections", connections());
                out.addProperty("defaultConnectionId", RescueConnections.defaultConnectionId());
                out.add("sessions", service.listSessions());
                out.addProperty("workspace", service.workspace().toString());
                out.add("workspaces", service.workspaces());
                out.addProperty("defaultWorkspace", service.workspace().toString());
                out.add("defaults", defaultSessionDefaults());
                out.addProperty("dataDir", service.dataDir().toString());
                out.add("status", service.status());
                send(resp, out);
                return;
            }
            if (path.equals("/files/search")) {
                send(resp, searchWorkspaceFiles(req.getParameter("q"), req.getParameter("sessionId")));
                return;
            }
            if (path.equals("/files")) {
                String rel = req.getParameter("path");
                send(resp, workspaceFiles(rel, req.getParameter("sessionId")));
                return;
            }
            if (path.equals("/file")) {
                send(resp, workspaceFile(req.getParameter("path"), req.getParameter("sessionId")));
                return;
            }
            if (path.equals("/artifact-file")) {
                RescueDeliverables.serveArtifact(req, resp, req.getParameter("sessionId"),
                        req.getParameter("path"), service.sessionWorkspace(req.getParameter("sessionId")),
                        "1".equals(req.getParameter("download")));
                return;
            }
            if (path.equals("/artifact-preview")) {
                send(resp, RescueDeliverables.readPreviewPayload(req.getParameter("path"),
                        service.sessionWorkspace(req.getParameter("sessionId"))));
                return;
            }
            if (path.equals("/deliverables")) {
                JsonObject out = new JsonObject();
                out.add("files", service.deliverables(req.getParameter("sessionId")));
                send(resp, out);
                return;
            }
            if (path.startsWith("/attachments/")) {
                String tail = path.substring("/attachments/".length());
                if (tail.endsWith("/text")) {
                    attachmentText(req, resp, tail.substring(0, tail.length() - "/text".length()));
                    return;
                }
                attachmentDownload(req, resp, tail, "1".equals(req.getParameter("download")));
                return;
            }
            if (path.equals("/permission-rules")) {
                JsonObject out = new JsonObject();
                out.add("rules", service.listPermissionRules());
                send(resp, out);
                return;
            }
            if (path.equals("/ssh/cards")) {
                if (rejectAgent(req, resp)) return;
                send(resp, service.sshHosts().snapshot());
                return;
            }
            if (path.equals("/ssh/browse")) {
                if (rejectAgent(req, resp)) return;
                send(resp, service.sshHosts().browseDirectory(req.getParameter("path")));
                return;
            }
            if (path.equals("/connections")) {
                JsonObject out = new JsonObject();
                out.add("connections", connections());
                send(resp, out);
                return;
            }
            if (path.equals("/sessions")) {
                JsonObject out = new JsonObject();
                out.add("sessions", service.listSessions());
                send(resp, out);
                return;
            }
            if (path.startsWith("/ssh/cards/") && path.endsWith("/stop")) {
                if (rejectAgent(req, resp)) return;
                String cid = path.substring("/ssh/cards/".length(), path.length() - "/stop".length());
                send(resp, service.sshHosts().stopByUser(cid));
                return;
            }
            if (path.startsWith("/ssh/cards/") && path.endsWith("/sftp/ls")) {
                if (rejectAgent(req, resp)) return;
                String cid = path.substring("/ssh/cards/".length(), path.length() - "/sftp/ls".length());
                String rp = req.getParameter("remotePath");
                JsonObject out = JsonParser.parseString(service.sshHosts().sftpList(cid, rp, null)).getAsJsonObject();
                if (out.has("error")) resp.setStatus(HttpServletResponse.SC_BAD_REQUEST);
                send(resp, out);
                return;
            }
            if (path.startsWith("/ssh/cards/") && path.endsWith("/sftp/download")) {
                if (rejectAgent(req, resp)) return;
                String cid = path.substring("/ssh/cards/".length(), path.length() - "/sftp/download".length());
                String remotePath = req.getParameter("remotePath");
                if (remotePath == null || remotePath.isBlank()) { error(resp, HttpServletResponse.SC_BAD_REQUEST, "缺少 remotePath"); return; }
                Path tmp = Files.createTempFile("ssh-dl-", ".bin");
                try {
                    JsonObject res = JsonParser.parseString(service.sshHosts().sftpDownload(cid, remotePath, tmp.toString(), null)).getAsJsonObject();
                    if (res.has("error")) {
                        error(resp, HttpServletResponse.SC_BAD_REQUEST, res.get("message").getAsString());
                        return;
                    }
                    String filename = Path.of(remotePath.replace('\\', '/')).getFileName().toString();
                    resp.setContentType("application/octet-stream");
                    resp.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + java.net.URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20"));
                    resp.setContentLengthLong(Files.size(tmp));
                    Files.copy(tmp, resp.getOutputStream());
                    resp.getOutputStream().flush();
                } finally {
                    Files.deleteIfExists(tmp);
                }
                return;
            }
            if (path.startsWith("/sessions/")) {
                String rest = path.substring("/sessions/".length());
                if (rest.endsWith("/context-archive")) {
                    String id = rest.substring(0, rest.length() - "/context-archive".length());
                    String q = req.getParameter("query");
                    String role = req.getParameter("role");
                    int from = parseIntOr(req.getParameter("from"), 0);
                    int count = parseIntOr(req.getParameter("count"), 30);
                    boolean reverse = "true".equals(req.getParameter("reverse"));
                    send(resp, service.contextArchive(id, q, role, from, count, reverse));
                    return;
                }
                if (rest.endsWith("/stream")) {
                    String id = rest.substring(0, rest.length() - "/stream".length());
                    stream(id, resp);
                    return;
                }
                String id = rest;
                JsonObject session = service.openSession(id);
                if (session == null) {
                    error(resp, HttpServletResponse.SC_NOT_FOUND, "会话不存在: " + id);
                    return;
                }
                send(resp, session);
                return;
            }
            error(resp, HttpServletResponse.SC_NOT_FOUND, "unknown path: " + path);
        } catch (IllegalArgumentException | IllegalStateException e) {
            error(resp, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
        } catch (Exception e) {
            error(resp, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, String.valueOf(e.getMessage()));
        }
    }

    // ------------------------------------------------------------ actions

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String path = path(req);
        try {
            if (path.equals("/attachments")) {
                uploadAttachment(req, resp);
                return;
            }
            if (path.startsWith("/ssh/cards/") && path.endsWith("/sftp/upload")) {
                if (rejectAgent(req, resp)) return;
                String cid = path.substring("/ssh/cards/".length(), path.length() - "/sftp/upload".length());
                String remotePath = req.getParameter("remotePath");
                if (remotePath == null || remotePath.isBlank()) {
                    jakarta.servlet.http.Part p0;
                    try { p0 = req.getPart("remotePath"); } catch (Exception ignored) { p0 = null; }
                    if (p0 != null) remotePath = new String(p0.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                }
                if (remotePath == null || remotePath.isBlank()) { error(resp, HttpServletResponse.SC_BAD_REQUEST, "缺少远端目录 remotePath"); return; }
                jakarta.servlet.http.Part part;
                try { part = req.getPart("file"); } catch (Exception e) { part = null; }
                if (part == null) { error(resp, HttpServletResponse.SC_BAD_REQUEST, "请提供上传文件 file"); return; }
                String originalName = part.getSubmittedFileName() == null ? "upload.bin" : Path.of(part.getSubmittedFileName().replace('\\', '/')).getFileName().toString();
                // The UI sends a DIRECTORY here; always append the uploaded file name.
                String base = remotePath.endsWith("/") || remotePath.endsWith("\\") ? remotePath : remotePath + "/";
                String targetRemote = base + originalName;
                Path tmp = Files.createTempFile("ssh-ul-", ".bin");
                try {
                    Files.copy(part.getInputStream(), tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    JsonObject out = JsonParser.parseString(service.sshHosts().sftpUpload(cid, tmp.toString(), targetRemote, true, null)).getAsJsonObject();
                    if (out.has("error")) resp.setStatus(HttpServletResponse.SC_BAD_REQUEST);
                    send(resp, out);
                } finally {
                    Files.deleteIfExists(tmp);
                }
                return;
            }
            if (path.equals("/start")) {
                JsonObject body = body(req);
                service.startService(body.has("acknowledge") && body.get("acknowledge").getAsBoolean());
                send(resp, service.status());
                return;
            }
            if (path.equals("/stop")) {
                service.stopService();
                instanceTerminal.close(TERMINAL_BRAND, TERMINAL_INSTANCE);
                send(resp, service.status());
                return;
            }
            if (path.equals("/terminal")) {
                openTerminal(req, resp);
                return;
            }
            if (path.equals("/workspaces")) {
                JsonObject body = body(req);
                JsonArray list = service.addWorkspace(require(body, "path"));
                JsonObject out = new JsonObject();
                out.add("workspaces", list);
                send(resp, out);
                return;
            }
            if (path.equals("/checkpoints/restore")) {
                JsonObject body = body(req);
                boolean browserElevated = !AuthFilter.isAgent(req)
                        && AuthFilter.elevationSatisfied(req, elevation, keyOf(req), sessionAlive(req));
                service.restoreCheckpoint(str(body, "sessionId"), require(body, "file"), browserElevated);
                send(resp, ok());
                return;
            }
            if (path.equals("/permission-rules")) {
                JsonObject body = body(req);
                JsonObject out = new JsonObject();
                out.add("rules", service.addPermissionRule(str(body, "decision"), require(body, "pattern"), str(body, "reason")));
                send(resp, out);
                return;
            }
            if (path.equals("/ssh/connect")) {
                if (rejectAgent(req, resp)) return;
                JsonObject result = service.sshHosts().connectFromUser(body(req));
                if (result.has("error")) {
                    resp.setStatus(HttpServletResponse.SC_BAD_REQUEST);
                }
                send(resp, result);
                return;
            }
            if (path.equals("/sessions")) {
                JsonObject body = body(req);
                JsonObject session = service.createSession(
                        str(body, "title"), str(body, "connectionId") == null || str(body, "connectionId").isBlank()
                                ? java.util.Objects.toString(RescueConnections.defaultConnectionId(), "")
                                : str(body, "connectionId"),
                        str(body, "model"), str(body, "permissionMode"), str(body, "workspace"),
                        str(body, "reasoningLevel"));
                send(resp, session);
                return;
            }
            if (path.startsWith("/ssh/cards/") && path.endsWith("/stop")) {
                if (rejectAgent(req, resp)) return;
                String cid = path.substring("/ssh/cards/".length(), path.length() - "/stop".length());
                send(resp, service.sshHosts().stopByUser(cid));
                return;
            }
            if (path.startsWith("/sessions/")) {
                String rest = path.substring("/sessions/".length());
                String[] parts = rest.split("/");
                String id = parts[0];
                String action = parts.length > 1 ? parts[1] : "";
                JsonObject body = body(req);
                switch (action) {
                    case "messages" -> {
                        List<String> images = new ArrayList<>();
                        if (body.has("images") && body.get("images").isJsonArray()) {
                            for (var el : body.getAsJsonArray("images")) {
                                if (el.isJsonPrimitive()) images.add(el.getAsString());
                            }
                        }
                        List<String> attachmentIds = new ArrayList<>();
                        if (body.has("attachments") && body.get("attachments").isJsonArray()) {
                            for (var el : body.getAsJsonArray("attachments")) {
                                if (el.isJsonPrimitive()) {
                                    attachmentIds.add(el.getAsString());
                                } else if (el.isJsonObject() && el.getAsJsonObject().has("id")
                                        && el.getAsJsonObject().get("id").isJsonPrimitive()) {
                                    attachmentIds.add(el.getAsJsonObject().get("id").getAsString());
                                }
                            }
                        }
                        String msgText = str(body, "text");
                        if ((msgText == null || msgText.isBlank()) && images.isEmpty() && attachmentIds.isEmpty()) {
                            throw new IllegalArgumentException("missing field: text");
                        }
                        boolean started = service.sendMessage(id, msgText == null ? "" : msgText, images,
                                attachmentIds, str(body, "delivery"));
                        JsonObject out = new JsonObject();
                        out.addProperty("started", started);
                        send(resp, out);
                    }
                    case "inject-staged" -> {
                        List<String> itemIds = new ArrayList<>();
                        if (body.has("itemIds") && body.get("itemIds").isJsonArray()) {
                            for (var el : body.getAsJsonArray("itemIds")) {
                                if (el.isJsonPrimitive()) itemIds.add(el.getAsString());
                            }
                        }
                        send(resp, service.injectQueuedItems(id, itemIds));
                    }
                    case "cancel" -> {
                        service.cancel(id);
                        send(resp, ok());
                    }
                    case "stop-task" -> {
                        JsonObject out = new JsonObject();
                        out.addProperty("stopped", service.stopTask(id, require(body, "taskId")));
                        send(resp, out);
                    }
                    case "resume-agent" -> send(resp, service.resumeSubagent(id,
                            require(body, "agentId"), require(body, "prompt")));
                    case "mode" -> {
                        service.setPermissionMode(id, require(body, "mode"));
                        JsonObject session = service.openSession(id);
                        send(resp, session != null ? session : ok());
                    }
                    case "plan-mode" -> {
                        service.setPlanMode(id, body.has("enabled") && body.get("enabled").getAsBoolean());
                        send(resp, service.openSession(id));
                    }
                    case "answer" -> {
                        JsonArray answers = body.has("answers") && body.get("answers").isJsonArray()
                                ? body.getAsJsonArray("answers") : new JsonArray();
                        boolean resolved = service.answerQuestion(id, str(body, "questionId"), answers);
                        JsonObject out = new JsonObject();
                        out.addProperty("resolved", resolved);
                        send(resp, out);
                    }
                    case "plan" -> {
                        JsonObject decision = body.has("decision") && body.get("decision").isJsonObject()
                                ? body.getAsJsonObject("decision") : body;
                        service.resolvePlan(id, decision);
                        send(resp, ok());
                    }
                    case "model" -> send(resp, service.setModel(id, str(body, "connectionId"), str(body, "model")));
                    case "subagent-model" -> {
                        List<String[]> pool = new ArrayList<>();
                        if (body.has("models") && body.get("models").isJsonArray()) {
                            for (var el : body.getAsJsonArray("models")) {
                                if (!el.isJsonObject()) continue;
                                JsonObject mo = el.getAsJsonObject();
                                pool.add(new String[]{str(mo, "connectionId"), str(mo, "model")});
                            }
                        } else {
                            pool.add(new String[]{str(body, "connectionId"), str(body, "model")});
                        }
                        send(resp, service.setSubagentModelPolicyPool(id, str(body, "mode"), pool));
                    }
                    case "reasoning" -> send(resp, service.setReasoningLevel(id, str(body, "level")));
                    case "workspace" -> send(resp, service.setWorkspace(id, require(body, "workspace")));
                    case "rename" -> send(resp, service.renameSession(id, require(body, "title")));
                    case "archive" -> send(resp, service.setSessionArchived(id,
                            body.has("archived") && body.get("archived").getAsBoolean()));
                    case "pin" -> send(resp, service.setSessionPinned(id,
                            body.has("pinned") && body.get("pinned").getAsBoolean()));
                    case "fork" -> {
                        Integer afterUserTurn = body.has("afterUserTurnOrdinal")
                                && body.get("afterUserTurnOrdinal").isJsonPrimitive()
                                && !body.get("afterUserTurnOrdinal").isJsonNull()
                                ? body.get("afterUserTurnOrdinal").getAsInt() : null;
                        send(resp, service.forkSession(id, afterUserTurn));
                    }
                    case "undo" -> {
                        if (body.has("userTurnOrdinal") && body.get("userTurnOrdinal").isJsonPrimitive()) {
                            send(resp, service.undoTurn(id, body.get("userTurnOrdinal").getAsInt()));
                        } else if (body.has("count") && body.get("count").isJsonPrimitive()) {
                            send(resp, service.undoLastPrompts(id, body.get("count").getAsInt()));
                        } else {
                            send(resp, service.undoLastPrompt(id));
                        }
                    }
                    case "compact" -> send(resp, service.compactSession(id, str(body, "instruction")));
                    case "export" -> {
                        JsonObject out = new JsonObject();
                        out.addProperty("markdown", service.exportMarkdown(id));
                        send(resp, out);
                    }
                    case "approval" -> {
                        boolean resolved = service.resolveApproval(id,
                                require(body, "approvalId"), str(body, "choice"), str(body, "reason"));
                        JsonObject out = new JsonObject();
                        out.addProperty("resolved", resolved);
                        send(resp, out);
                    }
                    case "elevate" -> {
                        send(resp, service.elevate(id, require(body, "password"), keyOf(req)));
                    }
                    case "agent-auth" -> {
                        List<String> scopes = new ArrayList<>();
                        if (body.has("scopes") && body.get("scopes").isJsonArray()) {
                            for (var el : body.getAsJsonArray("scopes")) {
                                if (el.isJsonPrimitive()) {
                                    scopes.add(el.getAsString());
                                }
                            }
                        }
                        send(resp, service.agentAuth(id, require(body, "password"), scopes));
                    }
                    case "panel-token" -> {
                        String text = str(body, "text");
                        if (text == null || text.isBlank()) {
                            text = str(body, "token");
                        }
                        send(resp, service.setPanelToken(id, text));
                    }
                    case "revoke-auth" -> send(resp, service.revokeAuth(id));
                    default -> error(resp, HttpServletResponse.SC_NOT_FOUND, "unknown action: " + action);
                }
                return;
            }
            error(resp, HttpServletResponse.SC_NOT_FOUND, "unknown path: " + path);
        } catch (IllegalArgumentException | IllegalStateException e) {
            error(resp, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
        } catch (Exception e) {
            error(resp, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, String.valueOf(e.getMessage()));
        }
    }

    /// The developer-mode switch. Turning the rescue agent on or off requires
    /// an active developer elevation — a normal panel session cannot expose a
    /// high-privilege agent by accident.
    @Override
    protected void doPut(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String path = path(req);
        try {
            if (path.equals("/policy")) {
                if (!requireElevation(req, resp)) {
                    return;
                }
                JsonObject body = body(req);
                boolean enabled = body.has("enabled") && body.get("enabled").getAsBoolean();
                service.setEnabled(enabled);
                if (!enabled) {
                    instanceTerminal.close(TERMINAL_BRAND, TERMINAL_INSTANCE);
                }
                send(resp, service.status());
                return;
            }
            error(resp, HttpServletResponse.SC_NOT_FOUND, "unknown path: " + path);
        } catch (IllegalArgumentException | IllegalStateException e) {
            error(resp, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
        } catch (Exception e) {
            error(resp, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, String.valueOf(e.getMessage()));
        }
    }

    /// Refuses a write that did not come through the developer password.
    private boolean requireElevation(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        // Never let an external agent token satisfy a developer-elevation check
        // (AuthFilter#elevationSatisfied passes agents through by design).
        if (AuthFilter.isAgent(request)) {
            JsonObject o = new JsonObject();
            o.addProperty("error", "agent_scope_denied: 应急 Agent 的开关只能由开发者在浏览器中操作");
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json;charset=utf-8");
            response.getWriter().write(GSON.toJson(o));
            return false;
        }
        if (!RequestSecurity.isSecure(request, tlsActive.getAsBoolean(), config)) {
            JsonObject o = new JsonObject();
            o.addProperty("error", "tls_required: 开发者密码仅支持在 HTTPS 下验证");
            response.setStatus(HttpServletResponse.SC_CONFLICT);
            response.setContentType("application/json;charset=utf-8");
            response.getWriter().write(GSON.toJson(o));
            return false;
        }
        if (!AuthFilter.elevationSatisfied(request, elevation, keyOf(request), sessionAlive(request))) {
            JsonObject o = new JsonObject();
            o.addProperty("error", "developer_elevation_required: 请先用开发者密码提权后再修改开关");
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json;charset=utf-8");
            response.getWriter().write(GSON.toJson(o));
            return false;
        }
        return true;
    }

    private String keyOf(HttpServletRequest request) {
        Object token = request.getAttribute(AuthFilter.SESSION_TOKEN_ATTRIBUTE);
        return DeveloperElevation.key(token instanceof String value ? value : null, request.getRemoteAddr());
    }

    private boolean sessionAlive(HttpServletRequest request) {
        Object token = request.getAttribute(AuthFilter.SESSION_TOKEN_ATTRIBUTE);
        return !(token instanceof String value) || value.isBlank() || auth.isAlive(value);
    }

    @Override
    protected void doDelete(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String path = path(req);
        if (path.startsWith("/ssh/history/")) {
            if (rejectAgent(req, resp)) return;
            String hid = path.substring("/ssh/history/".length());
            send(resp, service.sshHosts().deleteHistoryEntry(hid));
            return;
        }
        if (path.startsWith("/ssh/cards/")) {
            if (rejectAgent(req, resp)) return;
            String cid = path.substring("/ssh/cards/".length());
            JsonObject res = service.sshHosts().dismissOfflineCard(cid);
            if (res.has("error")) resp.setStatus(HttpServletResponse.SC_CONFLICT);
            send(resp, res);
            return;
        }
        if (path.equals("/terminal")) {
            JsonObject out = new JsonObject();
            out.addProperty("ok", true);
            out.addProperty("killed", instanceTerminal.close(TERMINAL_BRAND, TERMINAL_INSTANCE));
            send(resp, out);
            return;
        }
        if (path.equals("/permission-rules")) {
            JsonObject body = body(req);
            JsonObject out = new JsonObject();
            out.add("rules", service.removePermissionRule(require(body, "decision"), require(body, "pattern")));
            send(resp, out);
            return;
        }
        if (path.startsWith("/sessions/") && path.contains("/staged/")) {
            String rest = path.substring("/sessions/".length());
            String[] seg = rest.split("/", 2);
            send(resp, service.cancelStagedItem(seg[0], seg.length > 1 ? seg[1] : ""));
            return;
        }
        if (path.startsWith("/sessions/")) {
            String id = path.substring("/sessions/".length());
            JsonObject out = new JsonObject();
            out.addProperty("deleted", service.deleteSession(id));
            send(resp, out);
            return;
        }
        error(resp, HttpServletResponse.SC_NOT_FOUND, "unknown path: " + path);
    }

    // ------------------------------------------------------------ workspace files

    private JsonObject workspaceFiles(@Nullable String rel, @Nullable String sessionId) throws IOException {
        Path root = service.sessionWorkspace(sessionId);
        Path dir = rel == null || rel.isBlank() ? root : root.resolve(rel).normalize();
        if (!dir.startsWith(root) || !Files.isDirectory(dir)
                || !dir.toRealPath().startsWith(root.toRealPath())) {
            throw new IllegalArgumentException("directory not found or outside workspace");
        }
        JsonObject out = new JsonObject();
        out.addProperty("path", root.relativize(dir).toString().replace('\\', '/'));
        JsonArray entries = new JsonArray();
        try (var stream = Files.list(dir)) {
            stream.filter(p -> org.hdsl.rescue.core.PermissionGate.secretMarker(p.toString()) == null)
                    .sorted((a, b) -> {
                        boolean ad = Files.isDirectory(a), bd = Files.isDirectory(b);
                        if (ad != bd) return ad ? -1 : 1;
                        return a.getFileName().toString().compareToIgnoreCase(b.getFileName().toString());
                    })
                    .limit(500)
                    .forEach(p -> {
                        JsonObject e = new JsonObject();
                        e.addProperty("name", p.getFileName().toString());
                        e.addProperty("path", root.relativize(p).toString().replace('\\', '/'));
                        e.addProperty("dir", Files.isDirectory(p));
                        try {
                            if (!Files.isDirectory(p)) e.addProperty("size", Files.size(p));
                        } catch (IOException ignored) {
                        }
                        entries.add(e);
                    });
        }
        out.add("entries", entries);
        return out;
    }

    private record IndexedWorkspace(long builtAt, java.util.List<String> paths) {
    }

    private static final java.util.Map<String, IndexedWorkspace> SEARCH_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    private JsonObject searchWorkspaceFiles(@Nullable String query, @Nullable String sessionId) throws IOException {
        String q = query == null ? "" : query.toLowerCase(java.util.Locale.ROOT);
        Path root = service.sessionWorkspace(sessionId);
        String key = root.toAbsolutePath().normalize().toString();
        IndexedWorkspace cached = SEARCH_CACHE.get(key);
        java.util.List<String> all;
        if (cached == null || System.currentTimeMillis() - cached.builtAt() > 15000) {
            java.util.List<String> list = new java.util.ArrayList<>();
            try (var walk = Files.walk(root, 6)) {
                walk.filter(Files::isRegularFile).forEach(p -> {
                    String rel = root.relativize(p).toString().replace('\\', '/');
                    if (rel.startsWith(".git/") || rel.contains("/node_modules/") || rel.contains("/.gradle/")
                            || rel.contains("/build/") || rel.contains("/dist/") || rel.startsWith(".rescue/")
                            || rel.startsWith(".npm-cache/") || rel.startsWith(".jtmp/")) return;
                    if (org.hdsl.rescue.core.PermissionGate.secretMarker(p.toString()) != null) return;
                    if (list.size() < 5000) list.add(rel);
                });
            } catch (IOException | RuntimeException ignored) {
            }
            cached = new IndexedWorkspace(System.currentTimeMillis(), java.util.List.copyOf(list));
            SEARCH_CACHE.put(key, cached);
        }
        all = cached.paths();
        JsonArray out = new JsonArray();
        for (String rel : all) {
            if (q.isEmpty() || rel.toLowerCase(java.util.Locale.ROOT).contains(q)) {
                out.add(rel);
                if (out.size() >= 60) break;
            }
        }
        JsonObject res = new JsonObject();
        res.add("paths", out);
        return res;
    }

    private JsonObject workspaceFile(@Nullable String rel, @Nullable String sessionId) throws IOException {
        if (rel == null || rel.isBlank()) throw new IllegalArgumentException("path is required");
        Path root = service.sessionWorkspace(sessionId);
        Path file = root.resolve(rel).normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file)
                || org.hdsl.rescue.core.PermissionGate.secretMarker(file.toString()) != null
                || !org.hdsl.rescue.core.AgentAccess.canRead(file)) {
            throw new IllegalArgumentException("file not readable or outside workspace");
        }
        Path real = file.toRealPath();
        if (!real.startsWith(root.toRealPath())
                || org.hdsl.rescue.core.PermissionGate.secretMarker(real.toString()) != null) {
            throw new IllegalArgumentException("file not readable or outside workspace");
        }
        long size = Files.size(real);
        if (size > 512 * 1024) {
            throw new IllegalArgumentException("file too large to preview (" + size + " bytes)");
        }
        String content = Files.readString(real, StandardCharsets.UTF_8);
        JsonObject out = new JsonObject();
        out.addProperty("path", root.relativize(file).toString().replace('\\', '/'));
        out.addProperty("size", size);
        out.addProperty("content", content);
        return out;
    }

    private JsonObject defaultSessionDefaults() {
        JsonObject out = new JsonObject();
        out.add("connections", connections());
        if (RescueConnections.defaultConnectionId() != null) {
            out.addProperty("defaultConnectionId", RescueConnections.defaultConnectionId());
        }
        out.add("workspaces", service.workspaces());
        out.addProperty("workspace", service.workspace().toString());
        return out;
    }

    // ------------------------------------------------------------ web terminal

    /// `POST /api/rescue/terminal` — start (or reattach to) the rescue TUI in
    /// the panel's web-shell PTY, using the same gates as every other terminal
    /// (web-shell enabled, HTTPS, developer password elevation, emergency stop).
    private void openTerminal(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        try {
            instanceTerminal.authorize(req);
            if (!service.isEnabled()) {
                throw new InstanceTerminal.Refused(409,
                        "rescue_disabled: 请先在「设置 → 开发者模式」中启用应急 Agent");
            }
            JsonObject body = instanceTerminal.open(req, TERMINAL_INSTANCE, null,
                    resume -> rescueTerminalTarget(resume));
            send(resp, body);
        } catch (InstanceTerminal.Refused e) {
            InstanceTerminal.write(req, resp, e);
        }
    }

    private TerminalTarget rescueTerminalTarget(@Nullable String resumeSession) {
        List<String> command = new ArrayList<>();
        Path java = Path.of(System.getProperty("java.home"), "bin",
                org.jackhuang.hmcl.util.platform.OperatingSystem.CURRENT_OS
                        == org.jackhuang.hmcl.util.platform.OperatingSystem.WINDOWS ? "java.exe" : "java");
        command.add(java.toString());
        Path jar = service.panelJarPath();
        if (jar != null && Files.isRegularFile(jar) && jar.getFileName().toString().endsWith(".jar")) {
            command.add("-jar");
            command.add(jar.toString());
            command.add("rescue");
        } else {
            command.add("-cp");
            command.add(System.getProperty("java.class.path", ""));
            command.add("org.hdsl.rescue.tui.RescueTui");
        }
        command.add("--data");
        command.add(service.dataDir().toAbsolutePath().normalize().toString());
        if (resumeSession != null && !resumeSession.isBlank()) {
            command.add("--session");
            command.add(resumeSession);
        }
        Map<String, String> environment = new HashMap<>(System.getenv());
        environment.put("TERM", "xterm-256color");
        environment.put("COLORTERM", "truecolor");
        environment.put("HDSL_DATA", service.dataDir().toAbsolutePath().normalize().toString());
        org.jackhuang.hmcl.util.platform.Privileges.prepareDroppedChildEnvironment(environment);
        // Pty.spawn 统一对终端命令做 asAgent 降权；这里只准备环境，不再自行套
        // setpriv（重复降权在非 root 身份下会 setgroups 失败，TUI 直接起不来）。
        return new TerminalTarget(TERMINAL_BRAND, TERMINAL_INSTANCE, command,
                service.workspace(), environment);
    }

    // ------------------------------------------------------------ SSE stream

    /// Streams a session's events as SSE until the client disconnects.
    ///
    /// Every connection starts with one `snapshot` event holding the session's
    /// current state (history, pending approvals/questions/plans and the
    /// partial thinking/text of the step that is streaming right now). It is
    /// built and queued atomically with the subscription, so a client that
    /// reconnects after a dropped connection (mobile network switch, sleeping
    /// laptop, tab resumed hours later) catches up with no gap and no
    /// duplicates. Events are enqueued by the session and drained on this
    /// thread: a slow client never blocks the turn's broadcast, and a write
    /// error ends the connection at the next flush.
    private void stream(String sessionId, HttpServletResponse resp) throws IOException {
        java.util.concurrent.LinkedBlockingQueue<JsonObject> queue =
                new java.util.concurrent.LinkedBlockingQueue<>();
        java.util.function.Consumer<JsonObject> listener = queue::add;
        if (!service.subscribeWithSnapshot(sessionId, listener)) {
            error(resp, HttpServletResponse.SC_NOT_FOUND, "会话不存在: " + sessionId);
            return;
        }
        resp.setStatus(HttpServletResponse.SC_OK);
        resp.setContentType("text/event-stream;charset=utf-8");
        resp.setHeader("Cache-Control", "no-cache, no-transform");
        resp.setHeader("Connection", "keep-alive");
        resp.setHeader("X-Accel-Buffering", "no");
        PrintWriter writer = resp.getWriter();
        try {
            synchronized (writer) {
                JsonObject first = queue.poll();
                if (first != null) {
                    writer.write("data: " + GSON.toJson(first) + "\n\n");
                }
                writer.flush();
            }
            resp.flushBuffer();
            boolean open = !writer.checkError();
            while (open) {
                JsonObject event;
                try {
                    event = queue.poll(15, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                synchronized (writer) {
                    if (writer.checkError()) {
                        break;
                    }
                    if (event != null) {
                        writer.write("data: " + GSON.toJson(event) + "\n\n");
                    } else {
                        // 心跳不只是保活：一并带上会话的 running，让客户端即使
                        // 漏掉一次 turn_end 也能在下一拍把“正在处理…”收敛掉。
                        // 纯 `: keepalive` 注释只能骗过空闲检测，不能纠正状态。
                        JsonObject heartbeat = new JsonObject();
                        heartbeat.addProperty("type", "heartbeat");
                        heartbeat.addProperty("running", service.isSessionRunning(sessionId));
                        writer.write("data: " + GSON.toJson(heartbeat) + "\n\n");
                    }
                    writer.flush();
                    if (writer.checkError()) {
                        open = false;
                    }
                }
            }
        } finally {
            service.unsubscribe(sessionId, listener);
        }
    }

    // ---------------------------------------------------------- attachments

    /// `POST /api/rescue/attachments` (multipart field `file`): stores the
    /// upload in the rescue attachment store and answers 201 with metadata in
    /// the same shape the chat page uses, so [AttachmentPreview] and the
    /// composer chips work unchanged.
    private void uploadAttachment(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        jakarta.servlet.http.Part part;
        try {
            part = req.getPart("file");
        } catch (jakarta.servlet.ServletException e) {
            error(resp, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
            return;
        }
        if (part == null || part.getSize() == 0) {
            error(resp, HttpServletResponse.SC_BAD_REQUEST, "a file part is required");
            return;
        }
        try {
            JsonObject out = service.ingestAttachment(part);
            resp.setStatus(HttpServletResponse.SC_CREATED);
            resp.setContentType("application/json;charset=utf-8");
            resp.getWriter().write(GSON.toJson(out));
        } catch (org.jackhuang.hmcl.web.chat.ChatAttachments.Refused e) {
            error(resp, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
        }
    }

    /// `GET /api/rescue/attachments/{id}` — inline preview or `?download=1`;
    /// supports a single `Range` (PDF viewer and video seeking need 206).
    private void attachmentDownload(HttpServletRequest req, HttpServletResponse resp, String id,
                                    boolean asDownload) throws IOException {
        RescueAttachments.Stored stored = service.findAttachment(id);
        if (stored == null) {
            error(resp, HttpServletResponse.SC_NOT_FOUND, "attachment not found");
            return;
        }
        Path path = service.attachmentFile(stored);
        if (path == null) {
            error(resp, HttpServletResponse.SC_NOT_FOUND, "attachment file is missing");
            return;
        }
        long size = Files.size(path);
        ByteRange range;
        try {
            range = parseRange(req.getHeader("Range"), size);
        } catch (RangeNotSatisfiable e) {
            resp.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
            resp.setHeader("Content-Range", "bytes */" + size);
            return;
        }
        long start = range == null ? 0 : range.start();
        long length = range == null ? size : range.end() - range.start() + 1;
        resp.setStatus(range == null ? 200 : 206);
        String mime = stored.mime() == null || stored.mime().isBlank()
                ? "application/octet-stream" : stored.mime();
        if (textual(mime)) {
            resp.setContentType(mime + "; charset="
                    + org.jackhuang.hmcl.web.chat.ChatAttachments.sniffTextCharset(path).name());
        } else {
            resp.setContentType(mime);
        }
        resp.setHeader("X-Content-Type-Options", "nosniff");
        resp.setHeader("Accept-Ranges", "bytes");
        resp.setHeader("Cache-Control", "private, max-age=3600");
        resp.setContentLengthLong(length);
        if (range != null) {
            resp.setHeader("Content-Range", "bytes " + start + "-" + range.end() + "/" + size);
        }
        String encoded = java.net.URLEncoder.encode(stored.name(), StandardCharsets.UTF_8)
                .replace("+", "%20");
        resp.setHeader("Content-Disposition",
                (asDownload ? "attachment" : "inline") + "; filename*=UTF-8''" + encoded);
        try (java.io.InputStream input = Files.newInputStream(path)) {
            input.skipNBytes(start);
            byte[] buffer = new byte[64 * 1024];
            long remaining = length;
            while (remaining > 0) {
                int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) {
                    break;
                }
                resp.getOutputStream().write(buffer, 0, read);
                remaining -= read;
            }
        }
    }

    /// `GET /api/rescue/attachments/{id}/text?offset=&limit=` — one page of a
    /// text or document attachment's text (same body as the chat endpoint).
    private void attachmentText(HttpServletRequest req, HttpServletResponse resp, String id) throws IOException {
        RescueAttachments.Stored stored = service.findAttachment(id);
        if (stored == null) {
            error(resp, HttpServletResponse.SC_NOT_FOUND, "attachment not found");
            return;
        }
        int offset = intParameter(req, "offset", 0, 0, 10_000_000);
        int limit = intParameter(req, "limit", 65_536, 1, 200_000);
        try {
            send(resp, service.attachmentTextPage(stored, offset, limit));
        } catch (IOException e) {
            error(resp, HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE,
                    e.getMessage() == null ? "attachment text unavailable" : e.getMessage());
        }
    }

    private static boolean textual(String mime) {
        String lower = mime.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("text/") || "application/json".equals(lower)
                || "application/xml".equals(lower) || lower.endsWith("+json");
    }

    private static int intParameter(HttpServletRequest request, String name, int fallback,
                                    int min, int max) {
        String raw = request.getParameter(name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(raw.trim())));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private record ByteRange(long start, long end) {
    }

    private static final class RangeNotSatisfiable extends Exception {
    }

    /// Parses one `bytes=` range (first range only); empty range header = full body.
    private static @Nullable ByteRange parseRange(@Nullable String header, long size)
            throws RangeNotSatisfiable {
        if (header == null || !header.startsWith("bytes=") || size <= 0) {
            return null;
        }
        String spec = header.substring("bytes=".length()).trim();
        int comma = spec.indexOf(',');
        if (comma >= 0) {
            spec = spec.substring(0, comma).trim();
        }
        int dash = spec.indexOf('-');
        if (dash < 0) {
            throw new RangeNotSatisfiable();
        }
        String from = spec.substring(0, dash).trim();
        String to = spec.substring(dash + 1).trim();
        long start;
        long end;
        try {
            if (from.isEmpty()) {
                long suffix = Long.parseLong(to);
                if (suffix <= 0) {
                    throw new RangeNotSatisfiable();
                }
                start = Math.max(0, size - suffix);
                end = size - 1;
            } else {
                start = Long.parseLong(from);
                end = to.isEmpty() ? size - 1 : Long.parseLong(to);
            }
        } catch (NumberFormatException e) {
            throw new RangeNotSatisfiable();
        }
        if (start < 0 || start >= size || start > end) {
            throw new RangeNotSatisfiable();
        }
        return new ByteRange(start, Math.min(end, size - 1));
    }

    // ------------------------------------------------------------ helpers

    private JsonArray connections() {
        JsonArray out = new JsonArray();
        for (RescueConnections.Option option : RescueConnections.list(service.chatStore())) {
            JsonObject o = new JsonObject();
            o.addProperty("id", option.id());
            o.addProperty("displayName", option.displayName());
            o.addProperty("protocol", option.protocol());
            o.addProperty("maskedKey", option.maskedKey());
            if (option.defaultModel() != null) {
                o.addProperty("defaultModel", option.defaultModel());
            }
            o.addProperty("source", option.source());
            o.addProperty("billingKind", option.billingKind());
            o.addProperty("vendor", option.vendor());
            JsonArray models = new JsonArray();
            for (String m : option.models()) {
                models.add(m);
            }
            o.add("models", models);
            JsonObject caps = new JsonObject();
            option.modelCapabilities().forEach(caps::add);
            o.add("modelCapabilities", caps);
            out.add(o);
        }
        return out;
    }

    private static String path(HttpServletRequest req) {
        String info = req.getPathInfo();
        return info == null || info.isEmpty() ? "/" : info;
    }

    private boolean rejectAgent(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if (!org.jackhuang.hmcl.web.auth.AuthFilter.isAgent(req)) return false;
        resp.setStatus(HttpServletResponse.SC_FORBIDDEN);
        resp.setContentType("application/json;charset=utf-8");
        JsonObject o = new JsonObject();
        o.addProperty("error", "agent_scope_denied: SSH 卡片连接与断开只能由用户在浏览器中操作");
        resp.getWriter().write(GSON.toJson(o));
        return true;
    }

    private static JsonObject body(HttpServletRequest req) throws IOException {
        String text = new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (text.isBlank()) {
            return new JsonObject();
        }
        try {
            return JsonParser.parseString(text).getAsJsonObject();
        } catch (RuntimeException e) {
            return new JsonObject();
        }
    }

    private static @Nullable String str(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : null;
    }

    private static String require(JsonObject o, String key) {
        String v = str(o, key);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("missing field: " + key);
        }
        return v;
    }

    private static JsonObject ok() {
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        return o;
    }

    private static void send(HttpServletResponse resp, JsonObject body) throws IOException {
        // Preserve status codes explicitly set by routes (e.g. SC_BAD_REQUEST on /ssh/connect).
        // Previously this method unconditionally set SC_OK, turning failed SSH connects into HTTP 200
        // with an {error,message} body, which the frontend rendered as a green "connected" card.
        int current = resp.getStatus();
        if (current < 400) resp.setStatus(HttpServletResponse.SC_OK);
        resp.setContentType("application/json;charset=utf-8");
        resp.getWriter().write(GSON.toJson(body));
    }

    private static void error(HttpServletResponse resp, int status, String message) throws IOException {
        resp.setStatus(status);
        resp.setContentType("application/json;charset=utf-8");
        JsonObject o = new JsonObject();
        o.addProperty("error", message);
        resp.getWriter().write(GSON.toJson(o));
    }

    private static int parseIntOr(String s, int fallback) {
        try { return s == null || s.isBlank() ? fallback : Integer.parseInt(s.trim()); }
        catch (NumberFormatException e) { return fallback; }
    }
}
