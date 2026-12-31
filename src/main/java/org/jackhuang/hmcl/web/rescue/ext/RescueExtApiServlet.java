/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.rescue.ext;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.hdsl.rescue.core.ExternalSessionPolicy;
import org.jackhuang.hmcl.web.auth.AuthFilter;
import org.jackhuang.hmcl.web.auth.AuthService;
import org.jackhuang.hmcl.web.config.ServerConfig;
import org.jackhuang.hmcl.web.developer.DeveloperElevation;
import org.jackhuang.hmcl.web.http.ClientAddresses;
import org.jackhuang.hmcl.web.http.Json;
import org.jackhuang.hmcl.web.http.RequestSecurity;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Rescue 回环外部调用通道（/api/rescue-ext/*）。
 *
 * <p>外部端点要求「无转发头的本机回环直连」+ Bearer {@code rescue-ext-...} token；
 * 管理端点要求「浏览器会话 + 开发者密码提权」，绝不接受外部 token 作为管理凭据。
 */
public class RescueExtApiServlet extends HttpServlet {

    private static final String LOOPBACK_ERROR = "loopback_direct_only";
    private static final String LOOPBACK_MESSAGE = "本接口仅接受未经过任何代理的本机回环直连";

    private final ExternalTokenStore tokenStore;
    private final ExternalTaskScheduler scheduler;
    private final DeveloperElevation elevation;
    private final AuthService authService;
    private final ServerConfig config;
    private final BooleanSupplier tlsActive;

    public RescueExtApiServlet(ExternalTokenStore tokenStore,
                               ExternalTaskScheduler scheduler,
                               DeveloperElevation elevation,
                               AuthService authService,
                               ServerConfig config,
                               BooleanSupplier tlsActive) {
        this.tokenStore = tokenStore;
        this.scheduler = scheduler;
        this.elevation = elevation;
        this.authService = authService;
        this.config = config;
        this.tlsActive = tlsActive != null ? tlsActive : () -> false;
    }

    public RescueExtApiServlet(ExternalTokenStore tokenStore,
                               ExternalTaskScheduler scheduler,
                               DeveloperElevation elevation,
                               AuthService authService,
                               ServerConfig config) {
        this(tokenStore, scheduler, elevation, authService, config, null);
    }

    /** 测试用简化构造：不强制 TLS 检查（生产请使用完整构造并传入 config/tlsActive）。 */
    RescueExtApiServlet(ExternalTokenStore tokenStore,
                        ExternalTaskScheduler scheduler,
                        DeveloperElevation elevation,
                        AuthService authService) {
        this(tokenStore, scheduler, elevation, authService, null, () -> true);
    }

    /**
     * 回环直连判定（纯判定，不修改响应）：
     * <ol>
     *   <li>{@code X-Forwarded-For} 或 {@code Forwarded} 头存在且非空白 → false（拒绝经任何反代/转发）。</li>
     *   <li>用 {@link ClientAddresses#resolve} 结合可信代理集解析对端地址，解析结果必须是
     *       {@code 127.0.0.1} / {@code ::1} / {@code localhost}（含其它回环字面量，如 127.0.0.0/8）。</li>
     * </ol>
     */
    static boolean isDirectLoopback(HttpServletRequest req, Set<String> trustedProxies) {
        if (req == null) return false;
        String xff = req.getHeader("X-Forwarded-For");
        String forwarded = req.getHeader("Forwarded");
        if ((xff != null && !xff.isBlank()) || (forwarded != null && !forwarded.isBlank())) {
            return false;
        }
        String resolved = ClientAddresses.resolve(req.getRemoteAddr(), xff,
                trustedProxies == null ? Set.of() : trustedProxies);
        if (resolved == null || resolved.isBlank()) return false;
        if ("localhost".equalsIgnoreCase(resolved.trim())) return true;
        // 只对 IP 字面量走 InetAddress，避免把客户端可控字符串送进 DNS。
        if (!ClientAddresses.ipLiteral(resolved.trim())) return false;
        return AuthFilter.isLoopback(resolved.trim());
    }

    static String bearerToken(HttpServletRequest req) {
        String header = req.getHeader("Authorization");
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) return null;
        String token = header.substring(7).trim();
        return token.isEmpty() ? null : token;
    }

    static boolean isElevationActionRequest(HttpServletRequest req, JsonObject body) {
        String action = req.getParameter("action");
        if (ExternalSessionPolicy.isHttpElevationAction(action)) return true;
        if (body != null && body.has("action") && body.get("action").isJsonPrimitive()) {
            return ExternalSessionPolicy.isHttpElevationAction(body.get("action").getAsString());
        }
        return false;
    }

    @Override
    protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setCharacterEncoding("utf-8");
        String path = routePath(req);
        String method = req.getMethod();
        // 回环直连限制只作用于外部调用端点（外部 token 的 submit / tasks/{id}）；网页管理端点（/admin/*、
        // 监视列表、无外部 Bearer 的取消）面向操作员浏览器（可能经域名/HTTPS/反代访问），由开发者密码提权把关。
        String bearerHeader = bearerToken(req);
        boolean isExtBearer = bearerHeader != null && bearerHeader.startsWith("rescue-ext-");
        boolean isAdminRoute = path.startsWith("/admin")
                || (path.equals("/tasks") && "GET".equals(method))
                || (path.startsWith("/tasks/") && path.endsWith("/cancel") && "POST".equals(method) && !isExtBearer);
        if (!isAdminRoute) {
            Set<String> trusted = config != null && config.network != null
                    ? config.network.trustedProxies : Set.of();
            if (!isDirectLoopback(req, trusted)) {
                JsonObject o = new JsonObject();
                o.addProperty("error", LOOPBACK_ERROR);
                o.addProperty("message", LOOPBACK_MESSAGE);
                Json.write(resp, HttpServletResponse.SC_FORBIDDEN, o);
                return;
            }
        }
        try {
            String bearer = bearerToken(req);
            boolean externalBearer = bearer != null && bearer.startsWith("rescue-ext-");

            // 管理/监视端点：浏览器会话 + 开发者密码，外部 token 不可使用。
            // 监视页取消单个任务（POST /tasks/{id}/cancel）未带外部 token 时也走管理鉴权。
            boolean adminCancel = path.startsWith("/tasks/") && path.endsWith("/cancel")
                    && "POST".equals(method) && !externalBearer;
            if (path.equals("/admin/tokens")
                    || path.equals("/admin/revoke-all")
                    || (path.startsWith("/admin/tokens/") && path.endsWith("/revoke"))
                    || path.equals("/admin/proposals")
                    || (path.startsWith("/admin/proposals/") && (path.endsWith("/approve") || path.endsWith("/reject")))
                    || path.equals("/admin/simulate")
                    || adminCancel
                    || (path.equals("/tasks") && "GET".equals(method))) {
                handleAdmin(req, resp, path, method);
                return;
            }

            // 外部端点：Bearer rescue-ext token。
            if ((path.equals("/submit") && "POST".equals(method))
                    || (path.startsWith("/tasks/") && !path.substring("/tasks/".length()).contains("/") && "GET".equals(method))
                    || (path.startsWith("/tasks/") && path.endsWith("/cancel") && "POST".equals(method))) {
                handleExternal(req, resp, path, method);
                return;
            }

            Json.error(resp, HttpServletResponse.SC_NOT_FOUND, "not_found");
        } catch (IllegalArgumentException e) {
            Json.error(resp, HttpServletResponse.SC_BAD_REQUEST, "bad_request: " + safeMsg(e));
        }
    }

    private void handleExternal(HttpServletRequest req, HttpServletResponse resp,
                                String path, String method) throws IOException {
        String rawToken = bearerToken(req);
        ExternalTokenStore.ExternalToken token = tokenStore.authenticate(rawToken);
        if (token == null) {
            Json.error(resp, HttpServletResponse.SC_UNAUTHORIZED, "unauthorized");
            return;
        }

        JsonObject body = null;
        if ("POST".equals(method)) {
            body = readJsonObject(req);
            if (body == null) {
                Json.error(resp, HttpServletResponse.SC_BAD_REQUEST, "invalid_json_body");
                return;
            }
        }

        if (isElevationActionRequest(req, body)) {
            JsonObject o = new JsonObject();
            o.addProperty("error", "external_elevation_forbidden");
            o.addProperty("message", "外部调用通道禁止提权、模式切换与子代理模型修改动作");
            Json.write(resp, HttpServletResponse.SC_FORBIDDEN, o);
            return;
        }

        if ("/submit".equals(path)) {
            JsonObject result = scheduler.submit(body, rawToken);
            writeSchedulerResult(resp, result, HttpServletResponse.SC_OK);
            return;
        }

        if ("GET".equals(method) && path.startsWith("/tasks/")) {
            String taskId = path.substring("/tasks/".length());
            JsonObject result = scheduler.poll(taskId);
            if (result == null) {
                Json.error(resp, HttpServletResponse.SC_NOT_FOUND, "task_not_found");
            } else {
                Json.write(resp, HttpServletResponse.SC_OK, result);
            }
            return;
        }

        if ("POST".equals(method) && path.startsWith("/tasks/") && path.endsWith("/cancel")) {
            String taskId = path.substring("/tasks/".length(), path.length() - "/cancel".length());
            JsonObject result = scheduler.cancelResult(taskId, token.id);
            writeSchedulerResult(resp, result, HttpServletResponse.SC_OK);
            return;
        }

        Json.error(resp, HttpServletResponse.SC_NOT_FOUND, "not_found");
    }

    private void handleAdmin(HttpServletRequest req, HttpServletResponse resp,
                             String path, String method) throws IOException {
        if (!requireAdmin(req, resp)) return;

        if (path.equals("/admin/tokens") && "GET".equals(method)) {
            JsonArray arr = new JsonArray();
            List<JsonObject> tasks = safeListTasks();
            for (ExternalTokenStore.ExternalToken t : tokenStore.list()) {
                JsonObject o = JsonParser.parseString(Json.GSON.toJson(t)).getAsJsonObject();
                o.remove("tokenHash");
                int used = 0;
                int running = 0;
                for (JsonObject task : tasks) {
                    if (task.has("tokenId") && task.get("tokenId").isJsonPrimitive()
                            && t.id.equals(task.get("tokenId").getAsString())) {
                        used++;
                        String st = task.has("status") && task.get("status").isJsonPrimitive()
                                ? task.get("status").getAsString() : "";
                        if ("running".equals(st) || "queued".equals(st)) running++;
                    }
                }
                o.addProperty("usedCount", used);
                o.addProperty("runningCount", running);
                arr.add(o);
            }
            JsonObject out = new JsonObject();
            out.add("tokens", arr);
            Json.write(resp, HttpServletResponse.SC_OK, out);
            return;
        }

        if (path.equals("/admin/tokens") && "POST".equals(method)) {
            JsonObject body = readJsonObject(req);
            if (body == null) {
                Json.error(resp, HttpServletResponse.SC_BAD_REQUEST, "invalid_json_body");
                return;
            }
            String label = optString(body, "label", "");
            String tier = optString(body, "tier", ExternalTokenStore.TIER_READONLY);
            String workspace = optString(body, "workspace", null);
            List<String> roots = null;
            if (body.has("workspaceRoots") && body.get("workspaceRoots").isJsonArray()) {
                roots = new ArrayList<>();
                for (JsonElement el : body.getAsJsonArray("workspaceRoots")) {
                    if (el.isJsonPrimitive()) roots.add(el.getAsString());
                }
            }
            Integer rateLimit = optInt(body, "rateLimitPerMin");
            Integer maxConcurrent = optInt(body, "maxConcurrent");
            Integer maxToolCalls = optInt(body, "maxToolCalls");
            Integer maxWallSeconds = optInt(body, "maxWallSeconds");
            Boolean allowThinking = body.has("allowThinking") && body.get("allowThinking").isJsonPrimitive()
                    ? body.get("allowThinking").getAsBoolean() : null;

            ExternalTokenStore.IssuedToken issued = tokenStore.issue(label, tier, workspace, roots,
                    rateLimit, maxConcurrent, maxToolCalls, maxWallSeconds, allowThinking);
            JsonObject tokenInfo = JsonParser.parseString(
                    Json.GSON.toJson(issued.token().toRedactedView())).getAsJsonObject();
            tokenInfo.remove("tokenHash");
            JsonObject out = new JsonObject();
            out.addProperty("token", issued.plainToken());
            out.add("tokenInfo", tokenInfo);
            Json.write(resp, HttpServletResponse.SC_OK, out);
            return;
        }

        if (path.startsWith("/admin/tokens/") && path.endsWith("/revoke") && "POST".equals(method)) {
            String id = path.substring("/admin/tokens/".length(), path.length() - "/revoke".length());
            if (id.isEmpty() || id.contains("/")) {
                Json.error(resp, HttpServletResponse.SC_BAD_REQUEST, "invalid_token_id");
                return;
            }
            boolean revoked = tokenStore.revoke(id);
            if (!revoked) {
                Json.error(resp, HttpServletResponse.SC_NOT_FOUND, "token_not_found");
                return;
            }
            int cancelled = cancelTasksOfToken(id);
            JsonObject out = new JsonObject();
            out.addProperty("revoked", true);
            out.addProperty("cancelledTasks", cancelled);
            Json.write(resp, HttpServletResponse.SC_OK, out);
            return;
        }

        if (path.equals("/admin/revoke-all") && "POST".equals(method)) {
            int revoked = tokenStore.revokeAll();
            int cancelled = scheduler.cancelAll();
            JsonObject out = new JsonObject();
            out.addProperty("revoked", revoked);
            out.addProperty("cancelledTasks", cancelled);
            Json.write(resp, HttpServletResponse.SC_OK, out);
            return;
        }

        if (path.equals("/admin/proposals") && "GET".equals(method)) {
            JsonObject out = new JsonObject();
            JsonArray arr = new JsonArray();
            for (JsonObject t : safeListTasks()) {
                if (t.has("status") && t.get("status").isJsonPrimitive()
                        && "propose_pending".equals(t.get("status").getAsString())) arr.add(t);
            }
            out.add("proposals", arr);
            Json.write(resp, HttpServletResponse.SC_OK, out);
            return;
        }

        if (path.startsWith("/admin/proposals/") && path.endsWith("/approve") && "POST".equals(method)) {
            String id = path.substring("/admin/proposals/".length(), path.length() - "/approve".length());
            if (id.isEmpty() || id.contains("/")) { Json.error(resp, 400, "invalid_task_id"); return; }
            JsonObject result = scheduler.approveProposal(id);
            writeSchedulerResult(resp, result, 200);
            return;
        }

        if (path.startsWith("/admin/proposals/") && path.endsWith("/reject") && "POST".equals(method)) {
            String id = path.substring("/admin/proposals/".length(), path.length() - "/reject".length());
            if (id.isEmpty() || id.contains("/")) { Json.error(resp, 400, "invalid_task_id"); return; }
            JsonObject body = readJsonObject(req);
            String reason = body != null && body.has("reason") && body.get("reason").isJsonPrimitive()
                    ? body.get("reason").getAsString() : null;
            JsonObject result = scheduler.rejectProposal(id, reason);
            writeSchedulerResult(resp, result, 200);
            return;
        }

        if (path.equals("/admin/simulate") && "POST".equals(method)) {
            JsonObject body = readJsonObject(req);
            if (body == null || !body.has("prompt") || !body.get("prompt").isJsonPrimitive()) {
                Json.error(resp, 400, "missing_prompt");
                return;
            }
            String reqTier = body.has("tier") && body.get("tier").isJsonPrimitive()
                    ? body.get("tier").getAsString() : ExternalSessionPolicy.TIER_DIAGNOSE;
            ExternalTokenStore.IssuedToken issued = tokenStore.issue(
                    "网页模拟无头调用", reqTier, null, null, 60, 2, 25, 300, true);
            body.addProperty("requestId", "sim-" + java.util.UUID.randomUUID());
            JsonObject result = scheduler.submit(body, issued.plainToken());
            writeSchedulerResult(resp, result, 200);
            return;
        }

        if (path.startsWith("/tasks/") && path.endsWith("/cancel") && "POST".equals(method)) {
            String taskId = path.substring("/tasks/".length(), path.length() - "/cancel".length());
            JsonObject task = scheduler.poll(taskId);
            if (task == null) {
                Json.error(resp, HttpServletResponse.SC_NOT_FOUND, "task_not_found");
                return;
            }
            String tokenId = task.has("tokenId") && task.get("tokenId").isJsonPrimitive()
                    ? task.get("tokenId").getAsString() : null;
            JsonObject result = scheduler.cancelResult(taskId, tokenId);
            writeSchedulerResult(resp, result, HttpServletResponse.SC_OK);
            return;
        }

        if (path.equals("/tasks") && "GET".equals(method)) {
            JsonObject out = new JsonObject();
            JsonArray arr = new JsonArray();
            for (JsonObject task : safeListTasks()) arr.add(task);
            out.add("tasks", arr);
            Json.write(resp, HttpServletResponse.SC_OK, out);
            return;
        }

        Json.error(resp, HttpServletResponse.SC_NOT_FOUND, "not_found");
    }

    /** 管理页对单个外部任务的取消（无外部 Bearer 时以管理员身份取消指定任务）。 */
    private boolean requireAdmin(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String bearer = bearerToken(req);
        if ((bearer != null && bearer.startsWith("rescue-ext-")) || AuthFilter.isAgent(req)) {
            Json.error(resp, HttpServletResponse.SC_FORBIDDEN, "browser_session_required");
            return false;
        }
        if (config != null && !RequestSecurity.isSecure(req, tlsActive.getAsBoolean(), config)) {
            Json.error(resp, HttpServletResponse.SC_CONFLICT, "tls_required");
            return false;
        }
        if (elevation == null || !elevation.require(keyOf(req), sessionAlive(req))) {
            JsonObject o = new JsonObject();
            o.addProperty("error", "developer_elevation_required");
            o.addProperty("message", "请先用开发者密码提权后再操作外部接入设置");
            Json.write(resp, HttpServletResponse.SC_FORBIDDEN, o);
            return false;
        }
        return true;
    }

    private String keyOf(HttpServletRequest req) {
        Object token = req.getAttribute(AuthFilter.SESSION_TOKEN_ATTRIBUTE);
        return DeveloperElevation.key(token instanceof String s ? s : null, req.getRemoteAddr());
    }

    private boolean sessionAlive(HttpServletRequest req) {
        Object token = req.getAttribute(AuthFilter.SESSION_TOKEN_ATTRIBUTE);
        return authService == null || !(token instanceof String s) || s.isBlank() || authService.isAlive(s);
    }

    private int cancelTasksOfToken(String tokenId) {
        return scheduler.cancelByToken(tokenId);
    }

    private List<JsonObject> safeListTasks() {
        List<JsonObject> list = scheduler.listTasks();
        return list != null ? list : List.of();
    }

    private static void writeSchedulerResult(HttpServletResponse resp, JsonObject result, int defaultStatus)
            throws IOException {
        if (result == null) {
            Json.error(resp, HttpServletResponse.SC_NOT_FOUND, "task_not_found");
            return;
        }
        int status = defaultStatus;
        if (result.has("httpStatus") && result.get("httpStatus").isJsonPrimitive()) {
            try {
                status = result.get("httpStatus").getAsInt();
            } catch (RuntimeException ignored) {
                // 保持 defaultStatus
            }
            result.remove("httpStatus");
        }
        Json.write(resp, status, result);
    }

    private static JsonObject readJsonObject(HttpServletRequest req) throws IOException {
        try {
            String raw = req.getReader().lines().reduce("", (a, b) -> a.isEmpty() ? b : a + "\n" + b);
            if (raw.isBlank()) return new JsonObject();
            JsonElement el = JsonParser.parseString(raw);
            return el != null && el.isJsonObject() ? el.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String routePath(HttpServletRequest req) {
        String p = req.getPathInfo();
        if (p != null && !p.isEmpty()) return p.length() > 1 && p.endsWith("/") ? p.substring(0, p.length() - 1) : p;
        String uri = req.getRequestURI();
        if (uri != null) {
            int idx = uri.indexOf("/api/rescue-ext");
            if (idx >= 0) {
                String sub = uri.substring(idx + "/api/rescue-ext".length());
                if (sub.isEmpty()) return "/";
                return sub.length() > 1 && sub.endsWith("/") ? sub.substring(0, sub.length() - 1) : sub;
            }
        }
        return p == null ? "/" : p;
    }

    private static String optString(JsonObject o, String key, String fallback) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : fallback;
    }

    private static Integer optInt(JsonObject o, String key) {
        if (!o.has(key) || !o.get(key).isJsonPrimitive()) return null;
        try {
            return o.get(key).getAsInt();
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("字段 " + key + " 必须是整数");
        }
    }

    private static String safeMsg(Throwable t) {
        return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
    }
}
