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

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.hdsl.rescue.core.Message;
import org.hdsl.rescue.core.ModelConnection;
import org.hdsl.rescue.core.SessionStore;
import org.hdsl.rescue.core.ToolException;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.DefaultToolContext;
import org.hdsl.rescue.core.SessionRuntime;
import org.hdsl.rescue.tool.RuntimeTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class RescueSubagentModelPolicyTest {

    @TempDir
    Path dataDir;

    private static void respond(HttpExchange exchange, String text) throws IOException {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":" + JsonParser.parseString("\"" + escape(text) + "\"") + "}}]}\n\n"
                + "data: [DONE]\n\n";
        byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void awaitTrue(java.util.function.BooleanSupplier cond, String msg) throws Exception {
        long end = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < end) {
            if (cond.getAsBoolean()) return;
            Thread.sleep(50);
        }
        throw new AssertionError(msg);
    }

    private static String[] policyFields(RescueService service, String id) throws Exception {
        Method resolve = RescueService.class.getDeclaredMethod("resolveSession", String.class);
        resolve.setAccessible(true);
        Object session = resolve.invoke(service, id);
        Field m = session.getClass().getDeclaredField("subagentModel");
        m.setAccessible(true);
        Field c = session.getClass().getDeclaredField("subagentModelConnectionId");
        c.setAccessible(true);
        return new String[] {(String) m.get(session), (String) c.get(session)};
    }

    private static SessionStore storeOf(RescueService service) throws Exception {
        Field f = RescueService.class.getDeclaredField("store");
        f.setAccessible(true);
        return (SessionStore) f.get(service);
    }

    @Test
    void policyEnforcesSingleModelForNewAndResumedSubagentsAndSurvivesRewriteAndReload() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService pool = Executors.newCachedThreadPool();
        server.setExecutor(pool);
        List<String> childModels = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean allowFinish = new AtomicBoolean(true);

        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            try {
                if (body.contains("\"model\":\"flash-lite\"")) {
                    childModels.add("flash-lite");
                    respond(exchange, "子代理用 flash-lite 完成执行");
                } else if (body.contains("\"role\":\"tool\"") || body.contains("task.completed")) {
                    respond(exchange, "主模型已收到 flash 子代理结果并完成验收");
                } else {
                    // Parent asks to spawn a child WITHOUT model parameter -> policy applies.
                    String arguments = "{\"description\":\"执行子任务\",\"subagent_type\":\"explore\","
                            + "\"prompt\":\"跑批量子任务\",\"run_in_background\":true}";
                    String sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                            + "\"id\":\"call_p\",\"type\":\"function\",\"function\":{"
                            + "\"name\":\"Agent\",\"arguments\":" + new com.google.gson.Gson().toJson(arguments) + "}}]}}]}\n\n"
                            + "data: [DONE]\n\n";
                    byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                    exchange.close();
                }
            } catch (Exception e) {
                byte[] b = e.toString().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(500, b.length);
                exchange.getResponseBody().write(b);
                exchange.close();
            }
        });
        server.start();

        org.jackhuang.hmcl.web.config.ServerConfig cfg = new org.jackhuang.hmcl.web.config.ServerConfig();
        cfg.dataDir = dataDir;
        RescueService service = new RescueService(cfg, null);
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            String cid = "local:" + base;
            service.setEnabled(true);
            service.startService(true);

            String id = service.createSession("策略测试", cid, "flagship-pro", "yolo").get("id").getAsString();

            // 1. Default unset -> no forced model.
            JsonObject s0 = service.openSession(id);
            assertEquals("", s0.get("subagentModel").getAsString());

            // 2. Set forced policy to flash-lite on this local connection.
            JsonObject s1 = service.setSubagentModelPolicy(id, cid, "flash-lite");
            assertEquals("flash-lite", s1.get("subagentModel").getAsString());
            assertEquals(cid, s1.get("subagentModelConnectionId").getAsString());

            // 3. SubagentModels tool only exposes the forced model and marks policy enforced.
            SessionRuntime rt = new SessionRuntime();
            rt.setSubagentModelCatalog(() -> {
                try {
                    Method m = RescueService.class.getDeclaredMethod("subagentModelCatalogJson", Class.forName(
                            "org.jackhuang.hmcl.web.rescue.RescueService$RescueSession"));
                    m.setAccessible(true);
                    return (JsonArray) m.invoke(service, policySessionObj(service, id));
                } catch (Exception e) { throw new RuntimeException(e); }
            });
            rt.setSubagentModelPolicyInfo(() -> new JsonObject().deepCopy());
            ToolContext tctx = new DefaultToolContext(dataDir, () -> false, rt);
            JsonObject catalogRes = JsonParser.parseString(
                    new RuntimeTools.SubagentModelsTool().execute(new JsonObject(), tctx)).getAsJsonObject();
            assertEquals(1, catalogRes.getAsJsonArray("models").size(), catalogRes.toString());
            assertEquals("flash-lite", catalogRes.getAsJsonArray("models").get(0).getAsJsonObject()
                    .get("model").getAsString());

            // 4. Rewrite via SessionStore (simulates compaction) must preserve the policy line.
            SessionStore store = storeOf(service);
            List<Message> msgs = new ArrayList<>();
            msgs.add(Message.user("压缩后保留约束"));
            JsonObject meta = store.meta(id);
            store.rewriteWithUsage(id, meta, msgs, null);
            String[] stored = store.lastSubagentModelPolicy(id);
            assertNotNull(stored, "policy event must survive rewriteWithUsage");
            assertEquals("flash-lite", stored[1]);

            // 5. Reload in a brand-new service instance -> policy restored.
            RescueService reloaded = new RescueService(cfg, null);
            reloaded.setEnabled(true);
            reloaded.startService(true);
            JsonObject reopened = reloaded.openSession(id);
            assertEquals("flash-lite", reopened.get("subagentModel").getAsString());

            // 6. Run a real turn: parent emits Agent(model omitted) -> child runs on flash-lite.
            assertTrue(reloaded.sendMessage(id, "去执行"));
            StringBuilder sbDebug = new StringBuilder();
            boolean finished = false;
            long endWait = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < endWait) {
                JsonObject snap = reloaded.openSession(id);
                if (!snap.get("running").getAsBoolean()
                        && snap.getAsJsonArray("subagents").size() == 1
                        && "done".equals(snap.getAsJsonArray("subagents").get(0).getAsJsonObject()
                                .get("status").getAsString())
                        && snap.getAsJsonArray("history").toString().contains("完成验收")) {
                    finished = true;
                    break;
                }
                sbDebug.setLength(0);
                sbDebug.append("running=").append(snap.get("running")).append(" agents=")
                        .append(snap.getAsJsonArray("subagents")).append(" childModels=").append(childModels);
                Thread.sleep(50);
            }
            assertTrue(finished, "turn did not complete: " + sbDebug);
            assertEquals(List.of("flash-lite"), childModels);
            JsonObject agent = reloaded.openSession(id).getAsJsonArray("subagents").get(0).getAsJsonObject();
            assertEquals("flash-lite", agent.get("model").getAsString());
            assertEquals(List.of("flash-lite"), childModels);

            // 7. Passing an explicitly forbidden model is rejected by subagentConnection policy check.
            Method subConn = RescueService.class.getDeclaredMethod("subagentConnection",
                    Class.forName("org.jackhuang.hmcl.web.rescue.RescueService$RescueSession"),
                    JsonObject.class, String.class, String.class);
            subConn.setAccessible(true);
            Object sessionObj = policySessionObj(reloaded, id);
            InvocationTargetExceptionCheck: {
                try {
                    subConn.invoke(reloaded, sessionObj, null, "other-flagship", null);
                    fail("expected policy rejection for explicit other model");
                } catch (java.lang.reflect.InvocationTargetException e) {
                    assertTrue(String.valueOf(e.getCause().getMessage()).contains("policy"),
                            "rejection explains policy: " + e.getCause().getMessage());
                }
            }

            // 8. preferred mode: explicit override is allowed; multi-model candidate pool persists.
            reloaded.setSubagentModelPolicyPool(id, "preferred",
                    List.of(new String[]{cid, "flash-lite"}, new String[]{cid, "flash-pro"}));
            Object preferredSession = policySessionObj(reloaded, id);
            ModelConnection preferredConn = (ModelConnection) subConn.invoke(reloaded, preferredSession,
                    null, "other-flagship", null);
            assertEquals("other-flagship", preferredConn.model(), "preferred mode must allow explicit override");
            ModelConnection preferredDefault = (ModelConnection) subConn.invoke(reloaded, preferredSession,
                    null, null, null);
            assertEquals("flash-lite", preferredDefault.model(), "preferred pool uses its first entry as default");
            assertEquals(2, reloaded.openSession(id).getAsJsonArray("subagentModelPool").size(),
                    "pool of 2 models returned in bootstrap");
            assertEquals(2, storeOf(reloaded).lastSubagentModelPolicyPool(id).size(),
                    "pool of 2 persisted in JSONL policy event");
            // enforced rejects a multi-model pool
            try {
                reloaded.setSubagentModelPolicyPool(id, "enforced",
                        List.of(new String[]{cid, "flash-lite"}, new String[]{cid, "flash-pro"}));
                fail("enforced mode must reject more than 1 model");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("只能指定 1 个"));
            }

            // 9. Clearing the policy restores inherit-main behavior.
            JsonObject sClear = reloaded.setSubagentModelPolicy(id, null, "");
            assertEquals("", sClear.get("subagentModel").getAsString());
        } finally {
            server.stop(0);
            pool.shutdownNow();
        }
    }

    private static Object policySessionObj(RescueService service, String id) throws Exception {
        Method resolve = RescueService.class.getDeclaredMethod("resolveSession", String.class);
        resolve.setAccessible(true);
        return resolve.invoke(service, id);
    }
}
