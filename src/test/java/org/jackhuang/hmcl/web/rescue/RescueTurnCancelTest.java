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
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RescueTurnCancelTest {

    @TempDir
    Path dataDir;

    private RescueService service() {
        var config = new org.jackhuang.hmcl.web.config.ServerConfig();
        config.dataDir = dataDir;
        return new RescueService(config, null);
    }

    @Test
    void cancelDuringStalledModelStreamClosesStreamAndPersistsPartialText() throws Exception {
        CountDownLatch firstChunkSent = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService httpPool = Executors.newCachedThreadPool();
        server.setExecutor(httpPool);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            String first = sse("{\"reasoning_content\":\"已思考一半\"}")
                    + sse("{\"content\":\"已输出一半\"}");
            try {
                exchange.getResponseBody().write(first.getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                firstChunkSent.countDown();
                release.await(20, TimeUnit.SECONDS);
                exchange.getResponseBody().write(sse("{\"content\":\"迟到结尾\"}")
                        .getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {
            } finally {
                try { exchange.close(); } catch (Exception ignored) { }
            }
        });
        server.start();
        RescueService rescue = service();
        try {
            assertTrue(firstChunkSent.getCount() == 1);
            rescue.setEnabled(true);
            rescue.startService(true);
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            String id = rescue.createSession("取消模型流", "local:" + base, "m", "ask")
                    .get("id").getAsString();
            List<JsonObject> events = Collections.synchronizedList(new ArrayList<>());
            assertTrue(rescue.subscribeWithSnapshot(id, events::add));
            assertTrue(rescue.sendMessage(id, "持续输出但先停住"));
            assertTrue(firstChunkSent.await(3, TimeUnit.SECONDS));
            awaitCondition(() -> {
                JsonObject snap = rescue.openSession(id);
                return snap != null && (snap.get("liveText").getAsString().contains("已输出一半")
                        || snap.get("liveThinking").getAsString().contains("已思考一半"));
            }, 3000);

            long start = System.nanoTime();
            rescue.cancel(id);
            awaitCondition(() -> !rescue.openSession(id).get("running").getAsBoolean(), 3000);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertTrue(elapsedMs < 2000, "cancelled turn stayed running for " + elapsedMs + "ms");

            JsonObject snapshot = rescue.openSession(id);
            JsonObject partial = lastAssistant(snapshot.getAsJsonArray("history"));
            assertNotNull(partial, snapshot.toString());
            assertEquals("已输出一半", partial.get("content").getAsString());
            assertEquals("已思考一半", partial.get("thinking").getAsString());
            assertFalse(events.stream().anyMatch(e ->
                    ("turn_finished".equals(str(e, "type")) || "turn_end".equals(str(e, "type")))
                            && "error".equals(str(e, "reason"))));

            rescue.stopService();
            rescue.shutdown();
            RescueService reopened = service();
            try {
                JsonObject disk = reopened.openSession(id);
                assertNotNull(disk);
                assertEquals("已输出一半", lastAssistant(disk.getAsJsonArray("history"))
                        .get("content").getAsString());
            } finally {
                reopened.shutdown();
            }
        } finally {
            release.countDown();
            if (rescue != null) rescue.shutdown();
            server.stop(0);
            httpPool.shutdownNow();
        }
    }

    @Test
    void cancelDuringForegroundBashKillsChildAndClearsQueuedTurn() throws Exception {
        AtomicInteger modelCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int n = modelCalls.incrementAndGet();
            String body = n == 1 ? toolCallSse("sleep 30 & c=$!; echo $c > child.pid; wait $c")
                    : textSse("第二次请求不应发生");
            writeSse(exchange, body);
        });
        server.start();
        RescueService rescue = service();
        try {
            rescue.setEnabled(true);
            rescue.startService(true);
            Path ws = Files.createDirectories(dataDir.resolve("ws"));
            Path pidFile = ws.resolve("child.pid");
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            String id = rescue.createSession("取消 Bash", "local:" + base, "m", "yolo", ws.toString())
                    .get("id").getAsString();
            assertTrue(rescue.sendMessage(id, "运行长命令"));
            long deadline = System.currentTimeMillis() + 5000;
            while (!Files.isRegularFile(pidFile) && System.currentTimeMillis() < deadline) {
                Thread.sleep(25);
            }
            assertTrue(Files.isRegularFile(pidFile), "Bash did not start child");
            assertTrue(rescue.sendMessage(id, "排队下一条"), "message should be queued while running");
            rescue.cancel(id);
            awaitCondition(() -> !rescue.openSession(id).get("running").getAsBoolean(), 3000);
            Thread.sleep(500);

            long childPid = Long.parseLong(Files.readString(pidFile).trim());
            assertFalse(ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false),
                    "sleep child survived cancel: pid=" + childPid);
            assertEquals(1, modelCalls.get(), "queued turn must not start after cancel");
            assertFalse(rescue.openSession(id).get("running").getAsBoolean());
        } finally {
            rescue.shutdown();
            server.stop(0);
        }
    }

    private static void awaitCondition(Check check, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (check.ok()) return;
            Thread.sleep(25);
        }
        assertTrue(check.ok(), "condition was not met within " + timeoutMs + "ms");
    }

    @FunctionalInterface
    private interface Check {
        boolean ok() throws Exception;
    }

    private static JsonObject lastAssistant(JsonArray history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            JsonObject item = history.get(i).getAsJsonObject();
            if ("assistant".equals(str(item, "role"))) return item;
        }
        return null;
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
    }

    private static String sse(String delta) {
        return "data: {\"choices\":[{\"delta\":" + delta + "}]}\n\n";
    }

    private static String textSse(String text) {
        JsonObject content = new JsonObject();
        content.addProperty("content", text);
        return sse(content.toString()) + "data: [DONE]\n\n";
    }

    private static String toolCallSse(String command) {
        JsonObject arguments = new JsonObject();
        arguments.addProperty("command", command);
        JsonObject fn = new JsonObject();
        fn.addProperty("name", "Bash");
        fn.addProperty("arguments", arguments.toString());
        JsonObject tc = new JsonObject();
        tc.addProperty("index", 0);
        tc.addProperty("id", "call_cancel_bash");
        tc.addProperty("type", "function");
        tc.add("function", fn);
        JsonArray calls = new JsonArray();
        calls.add(tc);
        JsonObject delta = new JsonObject();
        delta.add("tool_calls", calls);
        return sse(delta.toString()) + "data: [DONE]\n\n";
    }

    private static void writeSse(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
