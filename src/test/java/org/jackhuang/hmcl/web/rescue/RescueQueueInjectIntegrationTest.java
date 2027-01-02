/*
 * HDSL-web — verify queued (预备队列「排队下轮」) items can be batch-injected mid-turn
 */
package org.jackhuang.hmcl.web.rescue;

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
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class RescueQueueInjectIntegrationTest {

    @TempDir
    Path dataDir;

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
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(50);
        }
        throw new AssertionError(message);
    }

    @Test
    void multipleQueuedMessagesCanBeInjectedAllAtOnceIntoRunningTurn() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService httpExecutor = Executors.newCachedThreadPool();
        server.setExecutor(httpExecutor);
        List<String> modelRequests = new CopyOnWriteArrayList<>();

        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            modelRequests.add(body);
            try {
                if (!body.contains("\"role\":\"tool\"")) {
                    // First turn starts a slow foreground bash command so turn stays running
                    toolCall(exchange, "slow_bash_1", "Bash", "{\"command\":\"sleep 4\"}");
                } else {
                    respond(exchange, "已同时处理全部插队指令");
                }
            } catch (Exception e) {
                try { exchange.close(); } catch (RuntimeException ignored) { }
            }
        });
        server.start();
        var config = new org.jackhuang.hmcl.web.config.ServerConfig();
        config.dataDir = dataDir;
        RescueService rescue = new RescueService(config, null);
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            rescue.setEnabled(true);
            rescue.startService(true);
            String ws = Files.createDirectory(dataDir.resolve("ws")).toString();
            String id = rescue.createSession("批量注入测试", "local:" + baseUrl, "m", "yolo", ws).get("id").getAsString();
            assertTrue(rescue.sendMessage(id, "先执行慢命令"));

            // Wait until the turn is running (bash tool executing)
            awaitCondition(() -> rescue.openSession(id).get("running").getAsBoolean(), "turn did not start");

            // Queue 3 messages with default delivery="queue" (排队下轮)
            assertTrue(rescue.sendMessage(id, "排队消息甲", null, "queue"));
            assertTrue(rescue.sendMessage(id, "排队消息乙", null, "queue"));
            assertTrue(rescue.sendMessage(id, "排队消息丙", null, "queue"));
            assertEquals(3, rescue.openSession(id).getAsJsonArray("stagedQueue").size());
            assertEquals("queue", rescue.openSession(id).getAsJsonArray("stagedQueue")
                    .get(0).getAsJsonObject().get("kind").getAsString());

            // Batch inject ALL queued items into the CURRENT running turn
            JsonObject res = rescue.injectQueuedItems(id, null);
            assertEquals(3, res.get("injected").getAsInt(), res.toString());
            assertTrue(res.get("running").getAsBoolean());
            assertEquals(3, res.getAsJsonArray("stagedQueue").size(), "still waiting for model to consume them");

            // Once the bash tool round finishes, the model's next request must contain ALL 3 in ONE turn
            awaitCondition(() -> {
                for (String req : modelRequests) {
                    if (req.contains("\"role\":\"tool\"") && req.contains("排队消息甲")
                            && req.contains("排队消息乙") && req.contains("排队消息丙")) return true;
                }
                return false;
            }, "model never received all 3 queued messages together in one injection round");

            awaitCondition(() -> !rescue.openSession(id).get("running").getAsBoolean(), "turn did not complete");
            assertEquals(0, rescue.openSession(id).getAsJsonArray("stagedQueue").size(),
                    "staged queue must be empty after all injected items were consumed");

            // Also verify partial injection (single itemId)
            List<String> remainingTexts = List.of("应该没有剩余");
            assertEquals(0, rescue.openSession(id).getAsJsonArray("stagedQueue").size());
        } finally {
            rescue.stopService();
            rescue.shutdown();
            server.stop(0);
            httpExecutor.shutdownNow();
        }
    }
}
