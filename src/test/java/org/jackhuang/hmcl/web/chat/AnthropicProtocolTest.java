package org.jackhuang.hmcl.web.chat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.net.http.HttpRequest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class AnthropicProtocolTest {

    private static ChatEndpoints.Profile profile() {
        return new ChatEndpoints.Profile("kimi-coding", ChatEndpoints.ANTHROPIC_MESSAGES,
                "https://api.kimi.com/coding", "/models", "/v1/messages",
                "bearer", java.util.Map.of(), List.of("k3.2-flash"), null, null);
    }

    @Test
    void parallelToolResultsKeepTheirOwnToolUseIdsWhenMerged() throws Exception {
        List<ChatProtocol.ChatMessage> history = new ArrayList<>();
        history.add(new ChatProtocol.ChatMessage("user", "英特尔南桥是什么", List.of()));
        // Assistant calls two parallel tools, plus some text
        List<ChatProtocol.ToolCall> calls = List.of(
                new ChatProtocol.ToolCall("call_00_abc", "search_web", "{\"query\":\"q1\"}"),
                new ChatProtocol.ToolCall("call_01_def", "search_web", "{\"query\":\"q2\"}"));
        history.add(new ChatProtocol.ChatMessage("assistant", "我先查一下", List.of(), calls, null));
        // Two consecutive tool messages (the exact shape that previously lost toolCallId)
        history.add(new ChatProtocol.ChatMessage("tool", "result-1", List.of(), List.of(), "call_00_abc"));
        history.add(new ChatProtocol.ChatMessage("tool", "result-2", List.of(), List.of(), "call_01_def"));
        // A subsequent assistant text + another user turn
        history.add(new ChatProtocol.ChatMessage("assistant", "查到了结果", List.of()));
        history.add(new ChatProtocol.ChatMessage("user", "继续解释", List.of()));

        ChatProtocol.ChatRequest req = new ChatProtocol.ChatRequest(
                "k3.2-flash", "sys", history, null, 4096, "medium", null, List.of(), false, false);
        HttpRequest http = new AnthropicProtocol().prepare(profile(), req);
        String bodyText = readBody(http);
        JsonObject body = JsonParser.parseString(bodyText).getAsJsonObject();
        JsonArray msgs = body.getAsJsonArray("messages");

        List<String> roles = new ArrayList<>();
        Set<String> seenToolUseIds = new HashSet<>();
        Set<String> matchedToolResultIds = new HashSet<>();
        for (var el : msgs) {
            JsonObject row = el.getAsJsonObject();
            String role = row.get("role").getAsString();
            roles.add(role);
            JsonArray blocks = row.getAsJsonArray("content");
            for (var bel : blocks) {
                JsonObject block = bel.getAsJsonObject();
                String type = block.get("type").getAsString();
                if ("tool_use".equals(type)) {
                    seenToolUseIds.add(block.get("id").getAsString());
                } else if ("tool_result".equals(type)) {
                    String id = block.get("tool_use_id").getAsString();
                    assertFalse(id.isEmpty(), "tool_result must never have empty tool_use_id");
                    matchedToolResultIds.add(id);
                }
            }
        }
        // Must alternate user/assistant strictly (no consecutive user roles)
        for (int i = 1; i < roles.size(); i++) {
            assertNotEquals(roles.get(i - 1), roles.get(i), "roles must strictly alternate: " + roles);
        }
        // Exactly 2 tool_use ids and they exactly equal the matched tool_result ids
        assertEquals(2, seenToolUseIds.size());
        assertEquals(Set.of("call_00_abc", "call_01_def"), seenToolUseIds);
        assertEquals(seenToolUseIds, matchedToolResultIds);
        // And the tool results must live in ONE merged user message immediately after the assistant tool_use
        assertEquals(List.of("user", "assistant", "user", "assistant", "user"), roles);
        JsonArray toolResultBlocks = msgs.get(2).getAsJsonObject().getAsJsonArray("content");
        assertEquals(2, toolResultBlocks.size());
        assertEquals("result-1", toolResultBlocks.get(0).getAsJsonObject().get("content").getAsString());
        assertEquals("result-2", toolResultBlocks.get(1).getAsJsonObject().get("content").getAsString());
    }

    private static String readBody(HttpRequest req) throws Exception {
        var bp = req.bodyPublisher().orElseThrow();
        return new String(readPublisherBytes(bp), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static byte[] readPublisherBytes(java.util.concurrent.Flow.Publisher<java.nio.ByteBuffer> pub) throws Exception {
        var future = new java.util.concurrent.CompletableFuture<byte[]>();
        var baos = new java.io.ByteArrayOutputStream();
        pub.subscribe(new java.util.concurrent.Flow.Subscriber<java.nio.ByteBuffer>() {
            @Override public void onSubscribe(java.util.concurrent.Flow.Subscription s) { s.request(Long.MAX_VALUE); }
            @Override public void onNext(java.nio.ByteBuffer item) {
                byte[] b = new byte[item.remaining()];
                item.get(b);
                baos.write(b, 0, b.length);
            }
            @Override public void onError(Throwable throwable) { future.completeExceptionally(throwable); }
            @Override public void onComplete() { future.complete(baos.toByteArray()); }
        });
        return future.get(5, java.util.concurrent.TimeUnit.SECONDS);
    }
}
