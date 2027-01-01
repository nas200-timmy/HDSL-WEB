package org.jackhuang.hmcl.web.chat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.jackhuang.hmcl.dsh.DshAccount;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jackhuang.hmcl.web.TestSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/// 模拟 MiniMax-M4 把思考写成 <mm:think>、工具调用写成残缺 <invoke> 的正文流，
/// 验证新 parts 内核：不执行伪工具、不伪造 user 回灌、思考入 thinking 段、落库与 WS parts 干净。
class ChatMiniMaxMarkupIntegrationTest {

    @Test
    void leakedMmThinkAndInvokeXmlNeverPolluteContentOrTriggerPseudoRefill(@TempDir Path dataDir) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<String> requestBodies = new CopyOnWriteArrayList<>();
        HttpServer provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/v1/chat/completions", exchange -> {
            requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            calls.incrementAndGet();
            String[] contents = {
                    "<mm:thi",
                    "nk>准备查看内容</mm:think>好的，",
                    "我先整理一下。",
                    "<invoke name=\"shell_com",
                    "mand\"><command>ls</command></invoke>\n</content>"
            };
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                for (int i = 0; i < contents.length; i++) {
                    boolean last = i == contents.length - 1;
                    JsonObject delta = new JsonObject();
                    delta.addProperty("content", contents[i]);
                    JsonObject choice = new JsonObject();
                    choice.add("delta", delta);
                    if (last) choice.addProperty("finish_reason", "stop");
                    JsonObject frame = new JsonObject();
                    JsonArray arr = new JsonArray();
                    arr.add(choice);
                    frame.add("choices", arr);
                    out.write(("data: " + frame + "\n\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        });
        provider.start();
        DshAccount acct = new DshAccount(
                DshAccount.AccountKind.THIRD_PARTY, "mm-leak-fake", "test-key",
                "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1",
                null, "fake-model", null);
        try (TestSupport.RunningServer running = TestSupport.start(dataDir, Map.of(),
                config -> {
                    config.auth.disabled = true;
                    config.bindHost = "127.0.0.1";
                })) {
            SettingsManager.settings().getAccounts().add(acct);

            JsonObject create = new JsonObject();
            create.addProperty("account", "mm-leak-fake");
            create.addProperty("model", "fake-model");
            JsonObject session = post(running, "/api/chat/sessions", create);
            String sessionId = session.get("id").getAsString();
            JsonObject body = new JsonObject();
            body.addProperty("text", "帮我翻译");
            post(running, "/api/chat/sessions/" + sessionId + "/messages", body);

            long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            JsonObject lastVariant = null;
            while (System.nanoTime() < deadline) {
                JsonObject detail = get(running, "/api/chat/sessions/" + sessionId);
                JsonArray nodes = detail.getAsJsonArray("nodes");
                if (nodes.size() >= 2) {
                    JsonObject m = nodes.get(1).getAsJsonObject().getAsJsonArray("variants").get(0).getAsJsonObject();
                    lastVariant = m;
                    if ("done".equals(m.get("status").getAsString())) break;
                    if ("error".equals(m.get("status").getAsString())) fail("turn failed: " + m);
                }
                Thread.sleep(80);
            }
            assertNotNull(lastVariant);
            assertEquals("done", lastVariant.get("status").getAsString());
            String stored = lastVariant.get("content").getAsString();
            String reasoning = lastVariant.get("reasoning").getAsString();

            assertEquals("好的，我先整理一下。", stored);
            assertEquals("准备查看内容", reasoning);
            assertTrue(lastVariant.has("parts") && lastVariant.get("parts").isJsonArray());
            JsonArray parts = lastVariant.getAsJsonArray("parts");
            boolean hasNotice = false;
            for (var el : parts) {
                JsonObject p = el.getAsJsonObject();
                if ("notice".equals(p.get("type").getAsString())) hasNotice = true;
                if ("text".equals(p.get("type").getAsString())) {
                    String t = p.get("text").getAsString();
                    assertFalse(t.contains("invoke") || t.contains("command") || t.contains("mm:think") || t.contains("</content>"));
                }
            }
            assertTrue(hasNotice, "伪工具调用应被替换为简洁提示段");
            assertFalse(lastVariant.has("rawTrace") || lastVariant.has("rawTraceJson"),
                    "排查留底字段不得下发前端");
            String rawTraceJson = rawTraceFromDb(dataDir, lastVariant.get("id").getAsString());
            assertNotNull(rawTraceJson, "数据库必须保留未清洗原文供排查");
            JsonObject trace = JsonParser.parseString(rawTraceJson).getAsJsonObject();
            String expectedRaw = "<mm:think>准备查看内容</mm:think>好的，我先整理一下。"
                    + "<invoke name=\"shell_command\"><command>ls</command></invoke>\n</content>";
            assertEquals(expectedRaw, trace.get("rawText").getAsString(),
                    "raw_trace 里的 rawText 必须是上游 delta 原样拼接，不做任何清洗");
            assertTrue(trace.get("rawTextLength").getAsInt() > stored.length());

            // 关键：伪工具不再触发任何回灌或伪造 user 消息，上游只收到一轮请求
            assertEquals(1, calls.get(), "伪工具文本不得触发执行或伪 user 回灌");
            assertEquals(2, get(running, "/api/chat/sessions/" + sessionId).getAsJsonArray("nodes").size());

            // 第二轮追问：发给模型的历史里也不含脏 XML（防污染）
            JsonObject follow = new JsonObject();
            follow.addProperty("text", "继续");
            post(running, "/api/chat/sessions/" + sessionId + "/messages", follow);
            long d2 = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (System.nanoTime() < d2 && calls.get() < 2) Thread.sleep(60);
            Thread.sleep(400);
            assertTrue(calls.get() >= 2);
            String secondReq = requestBodies.get(1);
            assertFalse(secondReq.contains("<command>"), "发给模型的历史不得带旧的伪工具标签");
        } finally {
            SettingsManager.settings().getAccounts().removeIf(a -> "mm-leak-fake".equals(a.key()));
            provider.stop(0);
        }
    }

    private static String rawTraceFromDb(Path dataDir, String messageId) throws Exception {
        String url = ChatSchema.h2Url(dataDir.resolve("chat").resolve("chat"));
        try (java.sql.Connection c = java.sql.DriverManager.getConnection(url, "sa", "");
             java.sql.PreparedStatement st = c.prepareStatement(
                     "SELECT raw_trace_json FROM chat_message WHERE id=?")) {
            st.setString(1, messageId);
            try (java.sql.ResultSet rs = st.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static JsonObject post(TestSupport.RunningServer running, String path, JsonObject body) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (true) {
            HttpRequest req = HttpRequest.newBuilder(URI.create(running.baseUrl() + path))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> r = TestSupport.client().send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (r.statusCode() >= 200 && r.statusCode() < 300) {
                return JsonParser.parseString(r.body()).getAsJsonObject();
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError(r.statusCode() + " " + r.body());
            }
            Thread.sleep(50);
        }
    }

    private static JsonObject get(TestSupport.RunningServer running, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(running.baseUrl() + path))
                .timeout(Duration.ofSeconds(15)).GET().build();
        HttpResponse<String> r = TestSupport.client().send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, r.statusCode(), r.body());
        return JsonParser.parseString(r.body()).getAsJsonObject();
    }
}
