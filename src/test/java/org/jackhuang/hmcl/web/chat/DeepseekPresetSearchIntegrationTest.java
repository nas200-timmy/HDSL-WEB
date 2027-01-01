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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/// DeepSeek 官方预设（deepseek-official / deepseek-anthropic）在 parts 重构后的全链路回归：
/// 服务端搜索 + 读链接 + 交错思考 + 引用角标 + 自动标题 + 历史只回传正文与带签名 read_link。
class DeepseekPresetSearchIntegrationTest {

    @Test
    void serverSearchReadLinkCitationsAndReplayStayIntact(@TempDir Path dataDir) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<String> requestBodies = new CopyOnWriteArrayList<>();
        HttpServer provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            byte[] bodyBytes = exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            if (!path.endsWith("/anthropic/v1/messages")) {
                byte[] ok = "{\"data\":[]}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, ok.length);
                exchange.getResponseBody().write(ok);
                exchange.close();
                return;
            }
            requestBodies.add(new String(bodyBytes, StandardCharsets.UTF_8));
            int turnNo = calls.incrementAndGet();
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                if (turnNo == 1) {
                    writeFrame(out, "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":100}}}");
                    writeFrame(out, "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}");
                    writeFrame(out, "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"先查官方资料\"}}");
                    writeFrame(out, "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"sig-th-1\"}}");
                    writeFrame(out, "{\"type\":\"content_block_stop\",\"index\":0}");

                    writeFrame(out, "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"server_tool_use\",\"id\":\"srv_s1\",\"name\":\"deepseek_web_search\",\"input\":{\"action\":\"search\",\"queries\":[\"DeepSeek 上下文\"]},\"kind\":\"deep_search\"}}");
                    writeFrame(out, "{\"type\":\"content_block_stop\",\"index\":1}");
                    writeFrame(out, "{\"type\":\"content_block_start\",\"index\":2,\"content_block\":{\"type\":\"web_search_tool_result\",\"tool_use_id\":\"srv_s1\",\"content\":[{\"type\":\"web_search_result\",\"url\":\"https://example.com/a\",\"title\":\"官方页A\",\"site_name\":\"官方文档\",\"snippet\":\"摘要A\",\"page_age\":\"2026-12-01\",\"encrypted_content\":\"enc\"},{\"type\":\"web_search_result\",\"url\":\"https://example.com/b\",\"title\":\"官方页B\",\"site_name\":null,\"snippet\":\"摘要B\",\"page_age\":null,\"encrypted_content\":\"enc\"}]}}");
                    writeFrame(out, "{\"type\":\"content_block_stop\",\"index\":2}");

                    writeFrame(out, "{\"type\":\"content_block_start\",\"index\":3,\"content_block\":{\"type\":\"server_tool_use\",\"id\":\"srv_rl\",\"name\":\"deepseek_read_url\",\"input\":{\"action\":\"read_link\",\"url\":\"https://example.com/a\"},\"kind\":\"read_link\"}}");
                    writeFrame(out, "{\"type\":\"content_block_stop\",\"index\":3}");
                    writeFrame(out, "{\"type\":\"content_block_start\",\"index\":4,\"content_block\":{\"type\":\"web_fetch_tool_result\",\"tool_use_id\":\"srv_rl\",\"kind\":\"read_link\",\"signature\":\"FETCH_SIG_1\",\"content\":{\"type\":\"web_fetch_result\",\"url\":\"https://example.com/a\",\"published_at\":null,\"content\":{\"title\":\"官方页A\",\"content\":\"正文内容\"}}}}");
                    writeFrame(out, "{\"type\":\"content_block_stop\",\"index\":4}");

                    writeFrame(out, "{\"type\":\"content_block_start\",\"index\":5,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}");
                    writeFrame(out, "{\"type\":\"content_block_delta\",\"index\":5,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"整理结论\"}}");
                    writeFrame(out, "{\"type\":\"content_block_delta\",\"index\":5,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"sig-th-2\"}}");
                    writeFrame(out, "{\"type\":\"content_block_stop\",\"index\":5}");

                    writeFrame(out, "{\"type\":\"content_block_start\",\"index\":6,\"content_block\":{\"type\":\"text\",\"text\":\"\",\"citations\":[]}}");
                    writeFrame(out, "{\"type\":\"content_block_delta\",\"index\":6,\"delta\":{\"type\":\"text_delta\",\"text\":\"根据官方文档，上下文为 1M\"}}");
                    writeFrame(out, "{\"type\":\"content_block_delta\",\"index\":6,\"delta\":{\"type\":\"citations_delta\",\"citation\":{\"type\":\"web_search_result\",\"url\":\"https://example.com/a\",\"title\":\"官方页A\"}}}");
                    writeFrame(out, "{\"type\":\"content_block_delta\",\"index\":6,\"delta\":{\"type\":\"text_delta\",\"text\":\"。\"}}");
                    writeFrame(out, "{\"type\":\"content_block_stop\",\"index\":6}");
                    writeFrame(out, "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\",\"title\":\"上下文长度查询\"},\"usage\":{\"input_tokens\":120,\"output_tokens\":50}}");
                } else {
                    writeFrame(out, "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":200}}}");
                    writeFrame(out, "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}");
                    writeFrame(out, "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"第二轮回答\"}}");
                    writeFrame(out, "{\"type\":\"content_block_stop\",\"index\":0}");
                    writeFrame(out, "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"input_tokens\":200,\"output_tokens\":10}}");
                }
                writeFrame(out, "{\"type\":\"message_stop\"}");
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        });
        provider.start();

        DshAccount acct = new DshAccount(DshAccount.AccountKind.OFFICIAL, "deepseek", "test-ds-key",
                "http://127.0.0.1:" + provider.getAddress().getPort(), "ds-search-fake",
                "deepseek-flash", null);
        List<DshAccount> savedAccounts = new ArrayList<>(SettingsManager.settings().getAccounts());
        try (TestSupport.RunningServer running = TestSupport.start(dataDir, Map.of(),
                config -> {
                    config.auth.disabled = true;
                    config.bindHost = "127.0.0.1";
                })) {
            List<DshAccount> liveAccounts = SettingsManager.settings().getAccounts();
            liveAccounts.clear();
            liveAccounts.add(acct);

            JsonObject create = new JsonObject();
            create.addProperty("assistantId", "deepseek-official");
            create.addProperty("model", "deepseek-flash");
            JsonObject session = post(running, "/api/chat/sessions", create);
            String sessionId = session.get("id").getAsString();

            JsonObject body = new JsonObject();
            body.addProperty("text", "查一下上下文长度");
            body.addProperty("search", true);
            post(running, "/api/chat/sessions/" + sessionId + "/messages", body);

            JsonObject m1 = awaitAssistantAfterUsers(running, sessionId, 1, "done");
            String content = m1.get("content").getAsString();
            assertTrue(content.contains("根据官方文档，上下文为 1M"), content);
            assertTrue(content.contains("[citation:1]"), "正文应带引用角标: " + content);

            JsonArray parts = m1.getAsJsonArray("parts");
            List<String> toolNames = new ArrayList<>();
            int thinkingCount = 0;
            boolean hasTextWithCitation = false;
            for (var el : parts) {
                JsonObject p = el.getAsJsonObject();
                String type = p.get("type").getAsString();
                if ("thinking".equals(type)) thinkingCount++;
                if ("text".equals(type) && p.get("text").getAsString().contains("[citation:1]")) {
                    hasTextWithCitation = true;
                }
                if ("tool".equals(type)) {
                    toolNames.add(p.get("name").getAsString());
                    String status = p.get("status").getAsString();
                    assertEquals("done", status, "工具槽应原地升级完成而不是残留 running: " + p);
                    if ("search_web".equals(p.get("name").getAsString())) {
                        assertEquals(2, p.get("hits").getAsInt());
                        assertTrue(p.get("arguments").getAsString().contains("DeepSeek 上下文"));
                    }
                }
            }
            assertEquals(2, thinkingCount, "工具前后的两段思考应分开展示");
            assertTrue(hasTextWithCitation);
            assertEquals(List.of("search_web", "scrape_web"), toolNames, "search 与 read_link 工具槽各一个且顺序正确");
            assertTrue(m1.getAsJsonArray("sources").size() >= 2, "API 应返回来源列表");
            assertTrue(m1.getAsJsonArray("blocks").size() > 0, "DeepSeek blocks_json 应保留原生块");
            assertEquals("上下文长度查询", get(running, "/api/chat/sessions/" + sessionId).get("title").getAsString());

            // 排查留底：rawText 是上游原始 text_delta 拼接，不含后端追加的 [citation:1]
            String rawTraceJson = rawTraceFromDb(dataDir, m1.get("id").getAsString());
            assertNotNull(rawTraceJson);
            JsonObject trace = JsonParser.parseString(rawTraceJson).getAsJsonObject();
            assertEquals("根据官方文档，上下文为 1M。", trace.get("rawText").getAsString());
            assertEquals("deepseek-anthropic", trace.get("protocol").getAsString());
            assertFalse(m1.has("rawTrace") || m1.has("rawTraceJson"));

            assertTrue(requestBodies.get(0).contains("deepseek_web_search"), "搜索开关打开时应下发 deepseek_web_search");
            assertTrue(requestBodies.get(0).contains("\"role\":\"latest_reminder\""));

            // 第二轮：历史只回传正文与带签名 read_link，不回传思考、搜索工具块，reminder 不重复
            JsonObject follow = new JsonObject();
            follow.addProperty("text", "再确认一次");
            follow.addProperty("search", true);
            post(running, "/api/chat/sessions/" + sessionId + "/messages", follow);
            awaitAssistantAfterUsers(running, sessionId, 2, "done");

            String req2 = requestBodies.get(1);
            assertTrue(req2.contains("FETCH_SIG_1"), "带签名的 read_link 必须回传给 DeepSeek");
            assertTrue(req2.contains("srv_rl"), "read_link 工具调用块应保留");
            assertFalse(req2.contains("sig-th-1"), "历史思考签名不得回传");
            assertFalse(req2.contains("先查官方资料"), "历史思考文本不得回传");
            assertFalse(req2.contains("web_search_tool_result"), "历史搜索结果块不得回传");
            int reminderCount = req2.split("\"role\":\"latest_reminder\"", -1).length - 1;
            assertEquals(1, reminderCount, "日期快照未变化时第二轮只插一次 latest_reminder");
        } finally {
            SettingsManager.settings().getAccounts().clear();
            SettingsManager.settings().getAccounts().addAll(savedAccounts);
            provider.stop(0);
        }
    }

    private static void writeFrame(java.io.OutputStream out, String json) throws java.io.IOException {
        out.write(("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static JsonObject awaitAssistantAfterUsers(TestSupport.RunningServer running, String sessionId,
                                                       int minUsers, String status) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            JsonArray nodes = get(running, "/api/chat/sessions/" + sessionId).getAsJsonArray("nodes");
            int users = 0;
            JsonObject lastAssistant = null;
            for (var el : nodes) {
                JsonObject node = el.getAsJsonObject();
                if ("user".equals(node.get("role").getAsString())) users++;
                if ("assistant".equals(node.get("role").getAsString())) lastAssistant = node;
            }
            if (users >= minUsers && lastAssistant != null) {
                JsonArray variants = lastAssistant.getAsJsonArray("variants");
                if (variants.size() > 0) {
                    JsonObject m = variants.get(0).getAsJsonObject();
                    if (status.equals(m.get("status").getAsString())) return m;
                    if ("error".equals(m.get("status").getAsString())) fail("turn failed: " + m);
                }
            }
            Thread.sleep(80);
        }
        throw new AssertionError("等待回复超时: session=" + sessionId + " minUsers=" + minUsers);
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
