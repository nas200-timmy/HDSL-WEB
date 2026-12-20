/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * HDSL-web is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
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
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RescueSubagentManagementTest {

    @TempDir
    Path dataDir;

    private RescueService service() {
        var config = new org.jackhuang.hmcl.web.config.ServerConfig();
        config.dataDir = dataDir;
        return new RescueService(config, null);
    }

    private static void respond(HttpExchange exchange, String text) throws IOException {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":" + jsonString(text) + "}}]}\n\n"
                + "data: [DONE]\n\n";
        byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static String jsonString(String value) {
        return new com.google.gson.Gson().toJson(value);
    }

    private static void awaitCondition(BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(40);
        }
        throw new AssertionError(message);
    }

    private static JsonObject onlyAgent(JsonObject snapshot) {
        JsonArray agents = snapshot.getAsJsonArray("subagents");
        assertNotNull(agents, snapshot::toString);
        assertEquals(1, agents.size(), snapshot::toString);
        return agents.get(0).getAsJsonObject();
    }

    @Test
    void backgroundCompletionWakesParentAndResumeReusesTheWholeContext() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService httpExecutor = Executors.newCachedThreadPool();
        server.setExecutor(httpExecutor);
        CountDownLatch childStarted = new CountDownLatch(1);
        CountDownLatch releaseChild = new CountDownLatch(1);
        List<String> childRequests = Collections.synchronizedList(new ArrayList<>());
        List<String> wakeRequests = Collections.synchronizedList(new ArrayList<>());
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            try {
                if (body.contains("你是主 Agent 派生的")) {
                    childRequests.add(body);
                    if (body.contains("继续第二轮")) {
                        respond(exchange, "第二轮恢复完成");
                    } else {
                        childStarted.countDown();
                        if (!releaseChild.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("test did not release the child");
                        }
                        respond(exchange, "第一轮后台完成");
                    }
                } else if (body.contains("task.completed")) {
                    wakeRequests.add(body);
                    respond(exchange, "主 Agent 已收到后台完成通知");
                } else if (body.contains("\"role\":\"tool\"")) {
                    respond(exchange, "主 Agent 已先返回");
                } else {
                    String arguments = "{\"description\":\"后台巡检\",\"subagent_type\":\"explore\","
                            + "\"prompt\":\"执行第一轮后台巡检\",\"run_in_background\":true}";
                    String sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                            + "\"id\":\"call_background_agent\",\"type\":\"function\",\"function\":{"
                            + "\"name\":\"Agent\",\"arguments\":" + jsonString(arguments) + "}}]}}]}\n\n"
                            + "data: [DONE]\n\n";
                    byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                    exchange.close();
                }
            } catch (Exception e) {
                byte[] error = String.valueOf(e).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(500, error.length);
                exchange.getResponseBody().write(error);
                exchange.close();
            }
        });
        server.start();
        RescueService rescue = service();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            rescue.setEnabled(true);
            rescue.startService(true);
            String id = rescue.createSession("后台子代理测试", "local:" + baseUrl, "m", "ask")
                    .get("id").getAsString();
            assertTrue(rescue.sendMessage(id, "派一个后台子 Agent"));
            assertTrue(childStarted.await(10, TimeUnit.SECONDS), "child request did not start");
            awaitCondition(() -> {
                JsonObject snapshot = rescue.openSession(id);
                return !snapshot.get("running").getAsBoolean()
                        && snapshot.getAsJsonArray("history").toString().contains("主 Agent 已先返回");
            }, "parent did not finish while the background child was blocked");

            JsonObject runningAgent = onlyAgent(rescue.openSession(id));
            assertEquals("running", runningAgent.get("status").getAsString());
            assertTrue(runningAgent.get("runInBackground").getAsBoolean());
            assertFalse(runningAgent.has("history"), "snapshot must not duplicate the model history");
            String agentId = runningAgent.get("id").getAsString();
            String firstTaskId = runningAgent.get("taskId").getAsString();

            releaseChild.countDown();
            awaitCondition(() -> {
                JsonObject snapshot = rescue.openSession(id);
                JsonObject agent = onlyAgent(snapshot);
                return !snapshot.get("running").getAsBoolean()
                        && "done".equals(agent.get("status").getAsString())
                        && snapshot.getAsJsonArray("history").toString().contains("主 Agent 已收到后台完成通知");
            }, "background completion did not wake the parent");
            assertEquals(1, wakeRequests.size());
            assertTrue(wakeRequests.get(0).contains("第一轮后台完成"));
            JsonObject done = onlyAgent(rescue.openSession(id));
            assertEquals(agentId, done.get("id").getAsString());
            assertEquals(1, done.get("runCount").getAsInt());
            assertEquals("done", done.getAsJsonArray("runs").get(0).getAsJsonObject()
                    .get("status").getAsString());
            assertEquals("agent", rescue.openSession(id).getAsJsonArray("tasks").get(0)
                    .getAsJsonObject().get("kind").getAsString());

            JsonObject resumed = rescue.resumeSubagent(id, agentId, "请继续第二轮");
            assertEquals(agentId, resumed.get("agentId").getAsString());
            assertNotEquals(firstTaskId, resumed.get("taskId").getAsString());
            awaitCondition(() -> {
                JsonObject agent = onlyAgent(rescue.openSession(id));
                return "done".equals(agent.get("status").getAsString())
                        && agent.get("runCount").getAsInt() == 2
                        && !rescue.openSession(id).get("running").getAsBoolean();
            }, "resumed agent did not finish");

            JsonObject second = onlyAgent(rescue.openSession(id));
            assertEquals(2, second.getAsJsonArray("runs").size());
            assertEquals("第二轮恢复完成", second.get("result").getAsString(), second::toString);
            assertNotEquals(firstTaskId, second.get("taskId").getAsString());
            String resumeRequest = childRequests.get(childRequests.size() - 1);
            assertTrue(resumeRequest.contains("执行第一轮后台巡检"), resumeRequest);
            assertTrue(resumeRequest.contains("第一轮后台完成"), resumeRequest);
            assertTrue(resumeRequest.contains("请继续第二轮"), resumeRequest);
            assertEquals(2, wakeRequests.size());
        } finally {
            releaseChild.countDown();
            rescue.stopService();
            rescue.shutdown();
            server.stop(0);
            httpExecutor.shutdownNow();
        }
    }

    @Test
    void reopeningAnInterruptedRunMarksTheAgentAndTaskLost() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService httpExecutor = Executors.newCachedThreadPool();
        server.setExecutor(httpExecutor);
        CountDownLatch childStarted = new CountDownLatch(1);
        CountDownLatch releaseChild = new CountDownLatch(1);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            try {
                if (body.contains("你是主 Agent 派生的")) {
                    childStarted.countDown();
                    releaseChild.await(10, TimeUnit.SECONDS);
                    respond(exchange, "迟到的结果");
                } else if (body.contains("\"role\":\"tool\"")) {
                    respond(exchange, "主 Agent 已返回");
                } else {
                    String arguments = "{\"description\":\"重启恢复\",\"subagent_type\":\"explore\","
                            + "\"prompt\":\"等待面板重启\",\"run_in_background\":true}";
                    String sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                            + "\"id\":\"call_interrupted_agent\",\"type\":\"function\",\"function\":{"
                            + "\"name\":\"Agent\",\"arguments\":" + jsonString(arguments) + "}}]}}]}\n\n"
                            + "data: [DONE]\n\n";
                    byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                    exchange.close();
                }
            } catch (Exception e) {
                exchange.close();
            }
        });
        server.start();
        RescueService rescue = service();
        RescueService reopened = null;
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            rescue.setEnabled(true);
            rescue.startService(true);
            String id = rescue.createSession("重启子代理测试", "local:" + baseUrl, "m", "ask")
                    .get("id").getAsString();
            assertTrue(rescue.sendMessage(id, "启动后台子 Agent"));
            assertTrue(childStarted.await(10, TimeUnit.SECONDS));
            awaitCondition(() -> !rescue.openSession(id).get("running").getAsBoolean(),
                    "parent did not finish");
            String agentId = onlyAgent(rescue.openSession(id)).get("id").getAsString();

            reopened = service();
            JsonObject snapshot = reopened.openSession(id);
            JsonObject agent = onlyAgent(snapshot);
            assertEquals(agentId, agent.get("id").getAsString());
            assertEquals("lost", agent.get("status").getAsString());
            assertEquals("panel_restart", agent.get("stopReason").getAsString());
            assertFalse(agent.has("history"));
            JsonObject task = snapshot.getAsJsonArray("tasks").get(0).getAsJsonObject();
            assertEquals(agent.get("taskId").getAsString(), task.get("id").getAsString());
            assertEquals(agentId, task.get("agentId").getAsString());
            assertEquals("lost", task.get("status").getAsString());
        } finally {
            releaseChild.countDown();
            rescue.shutdown();
            if (reopened != null) reopened.shutdown();
            server.stop(0);
            httpExecutor.shutdownNow();
        }
    }
}
