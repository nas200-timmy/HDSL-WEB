/*
 * HDSL-web — end-to-end sub-agent engineering management integration tests
 */
package org.jackhuang.hmcl.web.rescue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.hdsl.rescue.core.ApprovalBroker;
import org.hdsl.rescue.core.PermissionGate;
import org.hdsl.rescue.core.PermissionMode;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class RescueSubagentControlIntegrationTest {

    @TempDir
    Path dataDir;

    private RescueService service() {
        var config = new org.jackhuang.hmcl.web.config.ServerConfig();
        config.dataDir = dataDir;
        return new RescueService(config, null);
    }

    private static String jsonString(String value) {
        return new com.google.gson.Gson().toJson(value);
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

    private static void toolCall(HttpExchange exchange, String callId, String name, String arguments) throws IOException {
        String sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                + "\"id\":\"" + callId + "\",\"type\":\"function\",\"function\":{"
                + "\"name\":\"" + name + "\",\"arguments\":" + jsonString(arguments) + "}}]}}]}\n\n"
                + "data: [DONE]\n\n";
        byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static void awaitCondition(BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 25_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(50);
        }
        throw new AssertionError(message);
    }

    @Test
    void foregroundTimeoutDetachesInsteadOfKillingAndSteerReachesRunningChild() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService httpExecutor = Executors.newCachedThreadPool();
        server.setExecutor(httpExecutor);
        List<String> childRequests = new CopyOnWriteArrayList<>();
        List<String> parentToolResults = new CopyOnWriteArrayList<>();

        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            try {
                if (body.contains("你是主 Agent 派生的")) {
                    childRequests.add(body);
                    if (!body.contains("\"role\":\"tool\"")) {
                        // Step 1: write a file
                        toolCall(exchange, "c_write", "Write",
                                "{\"path\":\"child-proof.txt\",\"content\":\"child wrote this\"}");
                    } else if (!body.contains("[主 Agent 实时纠偏]") && !body.contains("SLOW_STEP_DONE")) {
                        // Step 2: run a command longer than the parent's 1s timeout_seconds
                        toolCall(exchange, "c_sleep", "Bash",
                                "{\"command\":\"sleep 3 && echo SLOW_STEP_DONE\"}");
                    } else if (body.contains("[主 Agent 实时纠偏]")) {
                        respond(exchange, "已收到主 Agent 纠偏并完成");
                    } else {
                        respond(exchange, "命令跑完了");
                    }
                } else if (body.contains("\"role\":\"tool\"")) {
                    int idx = body.lastIndexOf("tool");
                    parentToolResults.add(body);
                    respond(exchange, "主 Agent 已接手");
                } else {
                    String args = "{\"description\":\"慢写文件\",\"subagent_type\":\"coder\","
                            + "\"prompt\":\"先写文件再执行慢命令\",\"run_in_background\":false,\"timeout_seconds\":1}";
                    toolCall(exchange, "p_agent", "Agent", args);
                }
            } catch (Exception e) {
                byte[] err = String.valueOf(e).getBytes(StandardCharsets.UTF_8);
                try {
                    exchange.sendResponseHeaders(500, err.length);
                    exchange.getResponseBody().write(err);
                } catch (IOException ignored) { }
                exchange.close();
            }
        });
        server.start();
        RescueService rescue = service();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            rescue.setEnabled(true);
            rescue.startService(true);
            long t0 = System.currentTimeMillis();
            String ws = Files.createDirectory(dataDir.resolve("ws-timeout")).toString();
            String id = rescue.createSession("超时转后台与steer", "local:" + baseUrl, "m", "yolo", ws).get("id").getAsString();
            assertTrue(rescue.sendMessage(id, "派子代理"));

            // 前台 1 秒超时必须很快把控制权还给主模型（远小于 sleep 3s），且工具结果明确告知仍在后台运行
            awaitCondition(() -> !rescue.openSession(id).get("running").getAsBoolean(), "parent did not finish after timeout");
            long elapsed = System.currentTimeMillis() - t0;
            assertTrue(elapsed < 2_900, "parent waited too long (blocked on child instead of detaching): " + elapsed + "ms");
            assertFalse(parentToolResults.isEmpty());
            String agentToolResult = parentToolResults.get(0);
            assertTrue(agentToolResult.contains("foreground wait timed out"), agentToolResult.substring(Math.max(0, agentToolResult.length() - 800)));

            // 子代理仍在运行，并且仍在请求流中（没有被超时杀掉）
            JsonObject agent = rescue.openSession(id).getAsJsonArray("subagents").get(0).getAsJsonObject();
            String agentId = agent.get("id").getAsString();
            assertEquals("running", agent.get("status").getAsString());
            assertTrue(agent.get("runInBackground").getAsBoolean());

            // 发送 steer 纠偏
            var rt = rescueRuntime(rescue, id);
            String steerJson = rt.subagentControl().steer(agentId, "不要再跑别的命令，直接回复完成");
            assertTrue(JsonParser.parseString(steerJson).getAsJsonObject().get("steered").getAsBoolean());

            // 子代理在下一轮模型请求里收到了纠偏消息并最终正常完成，文件也真实落盘
            awaitCondition(() -> "done".equals(rescue.openSession(id).getAsJsonArray("subagents")
                    .get(0).getAsJsonObject().get("status").getAsString()), "steered child did not finish cleanly");
            assertTrue(childRequests.stream().anyMatch(r -> r.contains("[主 Agent 实时纠偏]")));
            Path proof = Path.of(ws).resolve("child-proof.txt");
            assertTrue(Files.exists(proof), "child file missing: " + proof);
            assertEquals("child wrote this", Files.readString(proof));
        } finally {
            rescue.stopService();
            rescue.shutdown();
            server.stop(0);
            httpExecutor.shutdownNow();
        }
    }

    @Test
    void handoverStopsChildAndCleansOwnedBackgroundShells() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService httpExecutor = Executors.newCachedThreadPool();
        server.setExecutor(httpExecutor);
        AtomicBoolean startedForegroundSleep = new AtomicBoolean(false);

        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            try {
                if (body.contains("你是主 Agent 派生的")) {
                    if (!body.contains("\"role\":\"tool\"")) {
                        // First spawn a background shell sleep 60 owned by this sub-agent
                        toolCall(exchange, "c_bg", "Bash",
                                "{\"command\":\"sleep 60\",\"run_in_background\":true}");
                    } else if (!startedForegroundSleep.get()) {
                        startedForegroundSleep.set(true);
                        toolCall(exchange, "c_fg_sleep", "Bash",
                                "{\"command\":\"sleep 60\"}");
                    } else {
                        respond(exchange, "should never reach here");
                    }
                } else if (body.contains("\"role\":\"tool\"")) {
                    respond(exchange, "主 Agent 已返回");
                } else {
                    String args = "{\"description\":\"sleepy child\",\"subagent_type\":\"coder\","
                            + "\"prompt\":\"sleep\",\"run_in_background\":true}";
                    toolCall(exchange, "p_agent_bg", "Agent", args);
                }
            } catch (Exception e) {
                exchange.close();
            }
        });
        server.start();
        RescueService rescue = service();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            rescue.setEnabled(true);
            rescue.startService(true);
            String id = rescue.createSession("handover 接手测试", "local:" + baseUrl, "m", "yolo",
                    Files.createDirectory(dataDir.resolve("ws-handover")).toString()).get("id").getAsString();
            assertTrue(rescue.sendMessage(id, "后台派子代理"));
            awaitCondition(() -> startedForegroundSleep.get() && rescue.openSession(id).getAsJsonArray("tasks").size() >= 2,
                    "child did not start background shell + foreground sleep");
            // Let child runtime tasks() table receive the owner tag
            Thread.sleep(200);

            String agentId = rescue.openSession(id).getAsJsonArray("subagents").get(0)
                    .getAsJsonObject().get("id").getAsString();
            var rt = rescueRuntime(rescue, id);
            long t0 = System.currentTimeMillis();
            String hoJson = rt.subagentControl().handover(agentId, true);
            long elapsed = System.currentTimeMillis() - t0;
            JsonObject ho = JsonParser.parseString(hoJson).getAsJsonObject();

            assertTrue(elapsed < 12_000, "handover should stop the child quickly, took " + elapsed + "ms");
            assertEquals("stopped", ho.get("status").getAsString(), hoJson);
            assertTrue(ho.get("stop_result").getAsJsonObject().get("exited").getAsBoolean(), hoJson);

            // Verify the sub-agent's background shell was also stopped (not orphaned)
            org.hdsl.rescue.core.BackgroundTasks tasks = rt.tasks();
            boolean anyOwnedStillRunning = tasks.all().stream()
                    .anyMatch(t -> agentId.equals(t.ownerAgentId) && "running".equals(t.status));
            assertFalse(anyOwnedStillRunning, "sub-agent background shells must be stopped by handover");
            assertTrue(ho.get("recent_live_activity") != null, hoJson);
        } finally {
            rescue.stopService();
            rescue.shutdown();
            server.stop(0);
            httpExecutor.shutdownNow();
        }
    }

    private static org.hdsl.rescue.core.SessionRuntime rescueRuntime(RescueService rescue, String sessionId) throws Exception {
        var f = RescueService.class.getDeclaredField("sessions");
        f.setAccessible(true);
        var map = (java.util.Map<String, ?>) f.get(rescue);
        Object session = map.get(sessionId);
        var rf = session.getClass().getDeclaredField("runtime");
        rf.setAccessible(true);
        return (org.hdsl.rescue.core.SessionRuntime) rf.get(session);
    }
}
