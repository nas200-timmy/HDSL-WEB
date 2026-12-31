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
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jackhuang.hmcl.web.auth.AuthFilter;
import org.jackhuang.hmcl.web.config.ServerConfig;
import org.jackhuang.hmcl.web.developer.DeveloperElevation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.StringReader;
import java.io.StringWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RescueExtApiServletTest {

    private static final Set<String> TRUSTED_LOCAL = Set.of("127.0.0.1", "::1");

    @TempDir
    Path tempDir;

    private ExternalTokenStore newStore() {
        DeveloperElevation elevation = new DeveloperElevation();
        elevation.elevate(DeveloperElevation.key("test-session", null));
        return new ExternalTokenStore(tempDir, elevation);
    }

    // ---------- 回环判定纯函数 ----------

    @Test
    void directLoopbackIpv4Accepted() {
        assertTrue(RescueExtApiServlet.isDirectLoopback(req("127.0.0.1"), Set.of()));
        assertTrue(RescueExtApiServlet.isDirectLoopback(req("127.0.0.1"), TRUSTED_LOCAL));
    }

    @Test
    void directLoopbackIpv6AndLocalhostAccepted() {
        assertTrue(RescueExtApiServlet.isDirectLoopback(req("::1"), Set.of()));
        assertTrue(RescueExtApiServlet.isDirectLoopback(req("localhost"), Set.of()));
    }

    @Test
    void forgedXForwardedForRejectedEvenWithLoopbackPeer() {
        Map<String, String> h = new HashMap<>();
        h.put("X-Forwarded-For", "127.0.0.1");
        assertFalse(RescueExtApiServlet.isDirectLoopback(req("127.0.0.1", h), Set.of()));
        assertFalse(RescueExtApiServlet.isDirectLoopback(req("127.0.0.1", h), TRUSTED_LOCAL));
    }

    @Test
    void forwardedHeaderRejectedEvenWhenXffAbsent() {
        Map<String, String> h = Map.of("Forwarded", "for=127.0.0.1");
        assertFalse(RescueExtApiServlet.isDirectLoopback(req("127.0.0.1", h), Set.of()));
    }

    @Test
    void nonLoopbackRemoteAddrRejected() {
        assertFalse(RescueExtApiServlet.isDirectLoopback(req("192.168.1.10"), Set.of()));
        assertFalse(RescueExtApiServlet.isDirectLoopback(req("8.8.8.8"), TRUSTED_LOCAL));
    }

    @Test
    void nonLoopbackClientBehindTrustedProxyRejected() {
        Map<String, String> h = Map.of("X-Forwarded-For", "203.0.113.9");
        assertFalse(RescueExtApiServlet.isDirectLoopback(req("127.0.0.1", h), TRUSTED_LOCAL));
    }

    @Test
    void blankForwardingHeadersIgnored() {
        Map<String, String> h = Map.of("X-Forwarded-For", "  ", "Forwarded", "");
        assertTrue(RescueExtApiServlet.isDirectLoopback(req("127.0.0.1", h), TRUSTED_LOCAL));
    }

    @Test
    void loopbackRefusalReturns403JsonCode() throws Exception {
        FakeResp resp = new FakeResp();
        servlet(null).service(req("127.0.0.1", Map.of("X-Forwarded-For", "1.2.3.4"), "POST", "/submit", "{}"), resp.raw);
        assertEquals(403, resp.status);
        assertEquals("loopback_direct_only", JsonParser.parseString(resp.body()).getAsJsonObject().get("error").getAsString());
    }

    // ---------- 纯辅助方法 ----------

    @Test
    void bearerParsingIsCaseInsensitiveAndStrict() {
        assertEquals("rescue-ext-x.y", RescueExtApiServlet.bearerToken(
                req("127.0.0.1", Map.of("Authorization", "bearer rescue-ext-x.y"))));
        assertNull(RescueExtApiServlet.bearerToken(req("127.0.0.1", Map.of("Authorization", "Basic abc"))));
        assertNull(RescueExtApiServlet.bearerToken(req("127.0.0.1")));
    }

    @Test
    void elevationActionsRecognisedCaseInsensitively() {
        for (String action : List.of("elevate", "agent-auth", "panel-token", "mode", "plan-mode", "subagent-model")) {
            JsonObject body = new JsonObject();
            body.addProperty("action", action.toUpperCase());
            assertTrue(RescueExtApiServlet.isElevationActionRequest(req("127.0.0.1"), body), action);
        }
        assertFalse(RescueExtApiServlet.isElevationActionRequest(req("127.0.0.1"), new JsonObject()));
    }

    // ---------- HTTP 路由薄测 ----------

    @Test
    void submitRejectsMissingOrBadBearerWith401AndAcceptsValidToken() throws Exception {
        ExternalTokenStore store = newStore();
        ExternalTokenStore.IssuedToken issued = store.issue("cli", "readonly", null, null,
                null, null, null, null, null);
        RecordingScheduler scheduler = new RecordingScheduler(store);
        RescueExtApiServlet servlet = new RescueExtApiServlet(store, scheduler, null, null);

        FakeResp r1 = invoke(servlet, reqWithBearer(null, "POST", "/submit", "{}"));
        assertEquals(401, r1.status);
        assertEquals("unauthorized", JsonParser.parseString(r1.body()).getAsJsonObject().get("error").getAsString());

        FakeResp r2 = invoke(servlet, reqWithBearer("rescue-ext-bad.token", "POST", "/submit", "{}"));
        assertEquals(401, r2.status);

        JsonObject body = new JsonObject();
        body.addProperty("prompt", "hi");
        body.addProperty("requestId", "req-1");
        FakeResp r3 = invoke(servlet, reqWithBearer(issued.plainToken(), "POST", "/submit", body.toString()));
        assertEquals(200, r3.status);
        assertEquals("ext-task-fake", JsonParser.parseString(r3.body()).getAsJsonObject().get("taskId").getAsString());
        assertEquals(1, scheduler.submitCalls);
        assertEquals(issued.plainToken(), scheduler.lastRawToken);
    }

    @Test
    void submitBodyWithElevationActionReturns403WithoutCallingScheduler() throws Exception {
        ExternalTokenStore store = newStore();
        ExternalTokenStore.IssuedToken issued = store.issue("cli", "readonly", null, null,
                null, null, null, null, null);
        RecordingScheduler scheduler = new RecordingScheduler(store);
        RescueExtApiServlet servlet = new RescueExtApiServlet(store, scheduler, null, null);

        for (String action : List.of("elevate", "agent-auth", "panel-token", "mode", "plan-mode", "subagent-model")) {
            FakeResp r = invoke(servlet, reqWithBearer(issued.plainToken(), "POST", "/submit",
                    "{\"prompt\":\"x\",\"requestId\":\"r\",\"action\":\"" + action + "\"}"));
            assertEquals(403, r.status, action);
        }
        assertEquals(0, scheduler.submitCalls);
    }

    @Test
    void pollAndCancelUseAuthenticatedTokenId() throws Exception {
        ExternalTokenStore store = newStore();
        ExternalTokenStore.IssuedToken issued = store.issue("cli", "readonly", null, null,
                null, null, null, null, null);
        RecordingScheduler scheduler = new RecordingScheduler(store);
        RescueExtApiServlet servlet = new RescueExtApiServlet(store, scheduler, null, null);

        FakeResp p = invoke(servlet, reqWithBearer(issued.plainToken(), "GET", "/tasks/task-9", null));
        assertEquals(200, p.status);
        assertEquals("task-9", scheduler.lastPolledTaskId);

        FakeResp missing = invoke(servlet, reqWithBearer(issued.plainToken(), "GET", "/tasks/missing", null));
        assertEquals(404, missing.status);

        FakeResp c = invoke(servlet, reqWithBearer(issued.plainToken(), "POST", "/tasks/task-9/cancel", "{}"));
        assertEquals(200, c.status);
        assertEquals(issued.token().id, scheduler.lastCancelTokenId);
        assertEquals("task-9", scheduler.lastCancelTaskId);
    }

    @Test
    void adminEndpointsRequireDeveloperElevationNotExternalToken() throws Exception {
        DeveloperElevation elevation = new DeveloperElevation();
        String sessionToken = "admin-session";
        elevation.elevate(DeveloperElevation.key("issuer-session", null));
        ExternalTokenStore store = new ExternalTokenStore(tempDir, elevation);
        ExternalTokenStore.IssuedToken issued = store.issue("cli", "readonly", null, null,
                null, null, null, null, null);
        RecordingScheduler scheduler = new RecordingScheduler(store);
        RescueExtApiServlet servlet = new RescueExtApiServlet(store, scheduler, elevation, null);

        // 外部 token 访问管理端点 → 拒绝
        FakeResp withExtToken = invoke(servlet, reqWithBearer(issued.plainToken(), "GET", "/admin/tokens", null));
        assertEquals(403, withExtToken.status);

        // 无提权会话 → 403 developer_elevation_required
        HttpServletRequest unelevatedReq = req("127.0.0.1", Map.of(), "GET", "/admin/tokens", null);
        unelevatedReq.setAttribute(AuthFilter.SESSION_TOKEN_ATTRIBUTE, sessionToken);
        FakeResp unelevated = invoke(servlet, unelevatedReq);
        assertEquals(403, unelevated.status);
        assertEquals("developer_elevation_required",
                JsonParser.parseString(unelevated.body()).getAsJsonObject().get("error").getAsString());

        // 提升后：列表脱敏（无 tokenHash），签发只返回一次明文
        elevation.elevate(DeveloperElevation.key(sessionToken, null));
        HttpServletRequest adminGet = req("127.0.0.1", Map.of(), "GET", "/admin/tokens", null);
        adminGet.setAttribute(AuthFilter.SESSION_TOKEN_ATTRIBUTE, sessionToken);
        FakeResp list = invoke(servlet, adminGet);
        assertEquals(200, list.status);
        assertFalse(list.body().contains("tokenHash"));
        assertTrue(JsonParser.parseString(list.body()).getAsJsonObject().getAsJsonArray("tokens").size() >= 1);

        HttpServletRequest issueReq = req("127.0.0.1", Map.of(), "POST", "/admin/tokens",
                "{\"label\":\"new-cli\",\"tier\":\"readonly\"}");
        issueReq.setAttribute(AuthFilter.SESSION_TOKEN_ATTRIBUTE, sessionToken);
        FakeResp issue = invoke(servlet, issueReq);
        assertEquals(200, issue.status, issue.body());
        JsonObject issuedJson = JsonParser.parseString(issue.body()).getAsJsonObject();
        String plain = issuedJson.get("token").getAsString();
        assertTrue(plain.startsWith("rescue-ext-"));
        assertTrue(issuedJson.has("tokenInfo"));
        assertNotNull(store.authenticate(plain));

        String newId = issuedJson.getAsJsonObject("tokenInfo").get("id").getAsString();
        HttpServletRequest revokeReq = req("127.0.0.1", Map.of(), "POST",
                "/admin/tokens/" + newId + "/revoke", "{}");
        revokeReq.setAttribute(AuthFilter.SESSION_TOKEN_ATTRIBUTE, sessionToken);
        FakeResp revoke = invoke(servlet, revokeReq);
        assertEquals(200, revoke.status);
        assertEquals(1, JsonParser.parseString(revoke.body()).getAsJsonObject().get("cancelledTasks").getAsInt());

        HttpServletRequest revokeAllReq = req("127.0.0.1", Map.of(), "POST", "/admin/revoke-all", "{}");
        revokeAllReq.setAttribute(AuthFilter.SESSION_TOKEN_ATTRIBUTE, sessionToken);
        FakeResp revokeAll = invoke(servlet, revokeAllReq);
        assertEquals(200, revokeAll.status);
        assertTrue(JsonParser.parseString(revokeAll.body()).getAsJsonObject().get("revoked").getAsInt() >= 1);
        assertNull(store.authenticate(issued.plainToken()));
    }

    @Test
    void monitorTaskListAndBrowserCancelRequireElevation() throws Exception {
        DeveloperElevation elevation = new DeveloperElevation();
        ExternalTokenStore store = new ExternalTokenStore(tempDir, elevation);
        RecordingScheduler scheduler = new RecordingScheduler(store);
        RescueExtApiServlet servlet = new RescueExtApiServlet(store, scheduler, elevation, null);

        assertEquals(403, invoke(servlet, req("127.0.0.1", Map.of(), "GET", "/tasks", null)).status);
        elevation.elevate(DeveloperElevation.key(null, "127.0.0.1"));
        assertEquals(200, invoke(servlet, req("127.0.0.1", Map.of(), "GET", "/tasks", null)).status);
        FakeResp cancel = invoke(servlet, req("127.0.0.1", Map.of(), "POST", "/tasks/task-9/cancel", "{}"));
        assertEquals(200, cancel.status);
        assertEquals("token-owner", scheduler.lastCancelTokenId);
    }

    private static RescueExtApiServlet servlet(RecordingScheduler s) {
        DeveloperElevation elevation = new DeveloperElevation();
        elevation.elevate(DeveloperElevation.key("test-session", null));
        ExternalTokenStore store = new ExternalTokenStore(
                java.nio.file.Path.of("/tmp/unused-rescue-ext-test"), elevation);
        return new RescueExtApiServlet(store, s != null ? s : new RecordingScheduler(store), null, null);
    }

    private static FakeResp invoke(RescueExtApiServlet servlet, HttpServletRequest req) throws Exception {
        FakeResp resp = new FakeResp();
        servlet.service(req, resp.raw);
        return resp;
    }

    private static HttpServletRequest reqWithBearer(String token, String method, String path, String body) {
        Map<String, String> headers = new HashMap<>();
        if (token != null) headers.put("Authorization", "Bearer " + token);
        return req("127.0.0.1", headers, method, path, body);
    }

    private static HttpServletRequest req(String remoteAddr) {
        return req(remoteAddr, Map.of(), "GET", "/", null);
    }

    private static HttpServletRequest req(String remoteAddr, Map<String, String> headers) {
        return req(remoteAddr, headers, "GET", "/", null);
    }

    private static HttpServletRequest req(String remoteAddr, Map<String, String> headers,
                                          String method, String path, String body) {
        Map<String, Object> attrs = new HashMap<>();
        Map<String, String> lowerHeaders = new HashMap<>();
        for (Map.Entry<String, String> e : headers.entrySet()) {
            lowerHeaders.put(e.getKey().toLowerCase(), e.getValue());
        }
        InvocationHandler handler = (proxy, m, args) -> switch (m.getName()) {
            case "getHeader" -> lowerHeaders.get(((String) args[0]).toLowerCase());
            case "getRemoteAddr" -> remoteAddr;
            case "getMethod" -> method;
            case "getPathInfo" -> path;
            case "getServletPath" -> "";
            case "getRequestURI" -> "/api/rescue-ext" + path;
            case "getParameter" -> null;
            case "getReader" -> new BufferedReader(new StringReader(body == null ? "" : body));
            case "getAttribute" -> attrs.get(args[0]);
            case "setAttribute" -> {
                attrs.put((String) args[0], args[1]);
                yield null;
            }
            case "isSecure" -> false;
            case "toString" -> "FakeReq[" + method + " " + path + "]";
            default -> defaultValue(m.getReturnType());
        };
        return (HttpServletRequest) Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(), new Class<?>[]{HttpServletRequest.class}, handler);
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == int.class || type == long.class || type == short.class || type == byte.class) return 0;
        return null;
    }

    private static final class FakeResp {
        int status = 200;
        final StringWriter buffer = new StringWriter();
        final java.io.PrintWriter writer = new java.io.PrintWriter(buffer);
        final HttpServletResponse raw;

        FakeResp() {
            raw = (HttpServletResponse) Proxy.newProxyInstance(
                    HttpServletResponse.class.getClassLoader(), new Class<?>[]{HttpServletResponse.class},
                    (proxy, m, args) -> switch (m.getName()) {
                        case "setStatus" -> {
                            status = (Integer) args[0];
                            yield null;
                        }
                        case "getStatus" -> status;
                        case "getWriter" -> writer;
                        case "toString" -> "FakeResp";
                        default -> defaultValue(m.getReturnType());
                    });
        }

        String body() {
            writer.flush();
            return buffer.toString();
        }
    }

    private static final class RecordingScheduler extends ExternalTaskScheduler {
        int submitCalls;
        String lastRawToken;
        String lastPolledTaskId;
        String lastCancelTokenId;
        String lastCancelTaskId;

        RecordingScheduler(ExternalTokenStore store) {
            super(store, new TurnClient() {
                @Override
                public JsonObject createSession(String title, String connectionId, String modelOverride,
                                                String permissionMode, String workspacePath, String reasoningLevel) {
                    return new JsonObject();
                }

                @Override public boolean sendMessage(String sessionId, String text) { return false; }
                @Override public void cancel(String sessionId) { }
                @Override public boolean isBusy(String sessionId) { return false; }
                @Override public JsonObject turnResult(String sessionId, long sinceEpochMs) { return null; }
            });
        }

        @Override
        public JsonObject submit(JsonObject body, String rawToken) {
            submitCalls++;
            lastRawToken = rawToken;
            JsonObject o = new JsonObject();
            o.addProperty("taskId", "ext-task-fake");
            o.addProperty("status", "completed");
            return o;
        }

        @Override
        public JsonObject poll(String taskId) {
            lastPolledTaskId = taskId;
            if ("missing".equals(taskId)) return null;
            JsonObject o = new JsonObject();
            o.addProperty("taskId", taskId);
            o.addProperty("tokenId", "token-owner");
            o.addProperty("status", "completed");
            return o;
        }

        @Override
        public JsonObject cancelResult(String taskId, String tokenId) {
            lastCancelTaskId = taskId;
            lastCancelTokenId = tokenId;
            JsonObject o = new JsonObject();
            o.addProperty("taskId", taskId);
            o.addProperty("status", "cancelled");
            return o;
        }

        @Override
        public int cancelByToken(String tokenId) {
            return 1;
        }

        @Override
        public int cancelAll() {
            return 2;
        }

        @Override
        public List<JsonObject> listTasks() {
            List<JsonObject> out = new ArrayList<>();
            out.add(poll("task-9"));
            return out;
        }
    }

    @Test
    void adminEndpointsNotBlockedByLoopbackEvenFromRemoteDomainAccess() throws Exception {
        RescueExtApiServlet s = servlet(null);
        FakeResp extBlocked = invoke(s, req("192.168.1.11",
                Map.of("X-Forwarded-For", "8.8.8.8"), "POST", "/submit", "{\"prompt\":\"x\",\"requestId\":\"r1\"}"));
        assertEquals(403, extBlocked.status);
        assertEquals("loopback_direct_only",
                JsonParser.parseString(extBlocked.body()).getAsJsonObject().get("error").getAsString());

        FakeResp adminAllowed = invoke(s, req("192.168.1.11",
                Map.of("X-Forwarded-For", "8.8.8.8"), "POST", "/admin/tokens", "{\"tier\":\"diagnose\"}"));
        assertNotEquals("loopback_direct_only",
                JsonParser.parseString(adminAllowed.body()).getAsJsonObject().get("error").getAsString());
    }
}
