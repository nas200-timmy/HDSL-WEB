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

import java.io.IOException;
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

/// 模拟 MiniMax-M4 在 coding-plan 下把思考写成 <mm:think>、工具调用写成残缺 <invoke> 的正文流，
/// 验证流式清洗、能力提示回灌与最终 H2 落库结果。
class ChatMiniMaxMarkupIntegrationTest {

    @Test
    void leakedMmThinkAndInvokeXmlAreCleanedWithRefillBeforePersisting(@TempDir Path dataDir) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<String> requestBodies = new CopyOnWriteArrayList<>();
        HttpServer provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/v1/chat/completions", exchange -> {
            requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            int n = calls.incrementAndGet();
            String[] contents;
            if (n == 1) {
                contents = new String[] {
                        "<mm:thi",
                        "nk>准备读取文件</mm:think>收到。",
                        "<invoke name=\"shell_com",
                        "mand\"><command>ls</command></invoke>\n</content>"
                };
            } else {
                contents = new String[] { "这是最终译文。" };
            }
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                for (int i = 0; i < contents.length; i++) {
                    boolean last = i == contents.length - 1;
                    JsonObject delta = new JsonObject();
                    delta.addProperty("content", contents[i]);
                    JsonObject choice = new JsonObject();
                    choice.add("delta", delta);
                    choice.addProperty("finish_reason", last ? "stop" : null);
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
        try (TestSupport.RunningServer running = TestSupport.start(dataDir, Map.of(),
                config -> {
                    config.auth.disabled = true;
                    config.bindHost = "127.0.0.1";
                })) {
            DshAccount acct = new DshAccount(
                    DshAccount.AccountKind.THIRD_PARTY, "mm-leak-fake", "test-key",
                    "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1",
                    null, "fake-model", null);
            SettingsManager.settings().getAccounts().add(acct);

            JsonObject create = new JsonObject();
            create.addProperty("account", "mm-leak-fake");
            create.addProperty("model", "fake-model");
            JsonObject session = post(running, "/api/chat/sessions", create);
            String sessionId = session.get("id").getAsString();
            post(running, "/api/chat/sessions/" + sessionId + "/messages",
                    JsonBuilder.obj("text", "帮我翻译"));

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
            assertTrue(stored.contains("译文正文") || stored.contains("最终译文"), "应保留干净回答：" + stored);
            assertFalse(stored.contains("invoke"), "落库正文不应含 invoke 标签：" + stored);
            assertFalse(stored.contains("<command>"), "落库正文不应含 command 标签：" + stored);
            assertFalse(stored.contains("mm:think"), "落库正文不应含 mm:think：" + stored);
            assertFalse(stored.contains("</content>"), "落库正文不应含 </content>：" + stored);
            assertTrue(reasoning.contains("准备读取文件"), "内联 mm:think 内容应进思考字段：" + reasoning);

            assertTrue(calls.get() >= 2, "伪工具调用应触发一次能力提示回灌");
            assertTrue(requestBodies.get(1).contains("面板能力提示"), "第二次请求应带无本地工具提示");
        } finally {
            SettingsManager.settings().getAccounts().removeIf(a -> "mm-leak-fake".equals(a.key()));
            provider.stop(0);
        }
    }

    private static JsonObject post(TestSupport.RunningServer running, String path, JsonObject body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(running.baseUrl() + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> r = TestSupport.client().send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertTrue(r.statusCode() >= 200 && r.statusCode() < 300, r.statusCode() + " " + r.body());
        return JsonParser.parseString(r.body()).getAsJsonObject();
    }

    private static JsonObject get(TestSupport.RunningServer running, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(running.baseUrl() + path))
                .timeout(Duration.ofSeconds(15)).GET().build();
        HttpResponse<String> r = TestSupport.client().send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, r.statusCode(), r.body());
        return JsonParser.parseString(r.body()).getAsJsonObject();
    }

    private static final class JsonBuilder {
        static JsonObject obj(String k, String v) {
            JsonObject o = new JsonObject();
            o.addProperty(k, v);
            return o;
        }
    }
}
