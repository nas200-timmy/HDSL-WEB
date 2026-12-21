/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.jackhuang.hmcl.web.chat;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// 识图/对话测试要真的走一遍协议：假端点会说明 SSE、4xx 与「答非所问」分别该归成什么。
class ChatProbeTest {

    @Test
    void probeRunsAgainstARealOpenAiCompatibleEndpoint() throws Exception {
        AtomicReference<String> behavior = new AtomicReference<>("read");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String mode = behavior.get();
            if ("reject".equals(mode)) {
                byte[] out = ("{\"error\":{\"message\":\"model does not support image input\"}}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, out.length);
                exchange.getResponseBody().write(out);
                exchange.close();
                return;
            }
            // thinking 模式只发 reasoning_content：思考模型把很小的 max_tokens 花光时就是这样
            String delta = "thinking".equals(mode)
                    ? "{\"reasoning_content\":\"图上的数字是 7314\"}"
                    : "{\"content\":\"" + ("read".equals(mode) ? "7314" : "这是一张白纸。") + "\"}";
            String sse = "data: {\"choices\":[{\"delta\":" + delta
                    + ",\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
            byte[] out = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();

        Path data = Files.createTempDirectory("hdsl-probe");
        ChatStore store = new ChatStore(data);
        ChatProbeService probes = new ChatProbeService(store, data);
        ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                "probe-account", ChatEndpoints.OPENAI_COMPLETIONS,
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                "/models", "/chat/completions", "bearer", Map.of(),
                List.of("probe-model"), null, null);
        try {
            JsonObject chat = probes.chatTest(profile, null);
            assertTrue(chat.get("ok").getAsBoolean(), chat.toString());
            assertEquals("7314", chat.get("answer").getAsString());
            assertEquals("probe-model", chat.get("model").getAsString());

            JsonObject read = probes.visionTest(profile, "probe-model");
            assertEquals("supported", read.get("verdict").getAsString());
            assertTrue(read.get("saved").getAsBoolean());
            ChatStore.Capability saved = store.capability("probe-account", "probe-model");
            assertTrue(saved.vision());
            assertEquals("probe", saved.source());

            behavior.set("reject");
            JsonObject rejected = probes.visionTest(profile, "probe-model");
            assertEquals("unsupported", rejected.get("verdict").getAsString());
            assertFalse(store.capability("probe-account", "probe-model").vision());

            // 只有 reasoning 输出时：对话测试仍算联通，识图仍能从思考里读到数字
            behavior.set("thinking");
            JsonObject thinkingChat = probes.chatTest(profile, null);
            assertTrue(thinkingChat.get("ok").getAsBoolean(), thinkingChat.toString());
            assertFalse(thinkingChat.get("empty").getAsBoolean());
            assertTrue(thinkingChat.get("reasoningChars").getAsInt() > 0);
            JsonObject thinkingVision = probes.visionTest(profile, "probe-model");
            assertEquals("supported", thinkingVision.get("verdict").getAsString());
            assertTrue(store.capability("probe-account", "probe-model").vision());

            behavior.set("paper");
            JsonObject uncertain = probes.visionTest(profile, "probe-model");
            assertEquals("uncertain", uncertain.get("verdict").getAsString());
            assertFalse(uncertain.get("saved").getAsBoolean());
            // 存疑不改库：库里的结论仍然是上一步的「支持」
            assertTrue(store.capability("probe-account", "probe-model").vision());
        } finally {
            server.stop(0);
            store.close();
        }
    }

    @Test
    void probeImageIsWrittenNextToTheChatStore() throws Exception {
        Path data = Files.createTempDirectory("hdsl-probe-image");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            Path image = probes.probeImage();
            assertTrue(Files.size(image) > 1024);
            assertEquals(image, probes.probeImage());
        } finally {
            store.close();
        }
    }

    /// 测出百炼方言：enable_thinking + thinking_budget 有效、能关思考，结论写库。
    @Test
    void reasoningProbeDiscoversDashscopeDialect() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            JsonObject body = readJson(exchange);
            boolean hasEnable = body.has("enable_thinking");
            boolean hasBudget = body.has("thinking_budget");
            if (body.has("reasoning_effort") || body.has("thinking")) {
                writeError(exchange, 400, "unknown field");
                return;
            }
            boolean think = hasEnable && body.get("enable_thinking").getAsBoolean();
            writeSse(exchange, think ? "{\"reasoning_content\":\"鸡4兔3\"}" : "{\"content\":\"4,3\"}");
        });
        server.start();
        Path data = Files.createTempDirectory("hdsl-reasoning-probe");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "probe-account", ChatEndpoints.OPENAI_COMPLETIONS, base,
                    "/models", "/chat/completions", "bearer", Map.of(),
                    List.of("qwen4-35b-a3b"), null, null);

            JsonObject result = probes.reasoningTest(profile, "qwen4-35b-a3b");
            assertEquals("probed", result.get("verdict").getAsString(), result.toString());
            assertEquals("dashscope", result.get("dialect").getAsString());
            assertEquals("effort", result.get("kind").getAsString());
            assertTrue(result.get("canDisable").getAsBoolean());
            assertTrue(result.get("saved").getAsBoolean());

            ChatStore.Capability saved = store.capability("probe-account", "qwen4-35b-a3b");
            assertNotNull(saved);
            assertTrue(saved.reasoning());
            assertEquals("probe", saved.source());
            assertTrue(saved.reasoningModeJson().contains("\"dialect\":\"dashscope\""));

            ChatCapabilities.Capabilities caps = ChatCapabilities.resolve(
                    store, "probe-account", "qwen4-35b-a3b", ChatEndpoints.OPENAI_COMPLETIONS);
            ChatCapabilities.ReasoningMode mode = ChatCapabilities.reasoningMode(
                    caps, ChatEndpoints.OPENAI_COMPLETIONS, base, "qwen4-35b-a3b");
            assertEquals("dashscope", mode.dialect());
            assertEquals("effort", mode.kind());
            assertTrue(mode.canDisable());
        } finally {
            server.stop(0);
            store.close();
        }
    }

    /// 只认 reasoning_effort 的端点：探测给 effort 方言，不把 qwen 名字当成百炼。
    @Test
    void reasoningProbeDiscoversReasoningEffortDialect() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            JsonObject body = readJson(exchange);
            if (body.has("enable_thinking") || body.has("thinking")) {
                writeError(exchange, 400, "unsupported parameter");
                return;
            }
            if (!body.has("reasoning_effort")) {
                writeError(exchange, 400, "reasoning_effort is required");
                return;
            }
            String effort = body.get("reasoning_effort").getAsString();
            if ("max".equals(effort)) {
                writeError(exchange, 400, "invalid reasoning_effort");
                return;
            }
            if ("none".equals(effort)) {
                writeSse(exchange, "{\"content\":\"4,3\"}");
                return;
            }
            writeSse(exchange, "{\"reasoning_content\":\"思考中\"}");
        });
        server.start();
        Path data = Files.createTempDirectory("hdsl-reasoning-probe-effort");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "probe-account", ChatEndpoints.OPENAI_COMPLETIONS, base,
                    "/models", "/chat/completions", "bearer", Map.of(),
                    List.of("qwen4-35b-a3b"), null, null);

            JsonObject result = probes.reasoningTest(profile, "qwen4-35b-a3b");
            assertEquals("probed", result.get("verdict").getAsString(), result.toString());
            assertEquals("effort", result.get("dialect").getAsString());
            assertTrue(result.get("canDisable").getAsBoolean());
            var efforts = result.getAsJsonArray("efforts");
            assertEquals(3, efforts.size());
            assertTrue(result.get("saved").getAsBoolean());

            ChatCapabilities.Capabilities caps = ChatCapabilities.resolve(
                    store, "probe-account", "qwen4-35b-a3b", ChatEndpoints.OPENAI_COMPLETIONS);
            ChatCapabilities.ReasoningMode mode = ChatCapabilities.reasoningMode(
                    caps, ChatEndpoints.OPENAI_COMPLETIONS, base, "qwen4-35b-a3b");
            assertEquals("effort", mode.dialect());
            // 探测结果压过 qwen 名字的默认推断
            assertFalse(mode.efforts().contains("xhigh"));
        } finally {
            server.stop(0);
            store.close();
        }
    }

    /// 测不出任何思考：不写库，保持现有声明。
    @Test
    void reasoningProbeDoesNotSaveWhenNoThinkingIsObserved() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            readJson(exchange);
            writeSse(exchange, "{\"content\":\"4,3\"}");
        });
        server.start();
        Path data = Files.createTempDirectory("hdsl-reasoning-probe-none");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "probe-account", ChatEndpoints.OPENAI_COMPLETIONS,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    "/models", "/chat/completions", "bearer", Map.of(),
                    List.of("plain-model"), null, null);

            JsonObject result = probes.reasoningTest(profile, "plain-model");
            assertEquals("unsupported", result.get("verdict").getAsString(), result.toString());
            assertFalse(result.get("saved").getAsBoolean());
            assertEquals("", result.get("dialect").getAsString());
            assertTrue(store.capability("probe-account", "plain-model") == null);
        } finally {
            server.stop(0);
            store.close();
        }
    }

    private static JsonObject readJson(HttpExchange exchange) throws IOException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        return JsonParser.parseString(new String(raw, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static void writeError(HttpExchange exchange, int status, String message) throws IOException {
        byte[] out = ("{\"error\":{\"message\":\"" + message + "\"}}").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, out.length);
        exchange.getResponseBody().write(out);
        exchange.close();
    }

    private static void writeSse(HttpExchange exchange, String delta) throws IOException {
        String sse = "data: {\"choices\":[{\"delta\":" + delta
                + ",\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
        byte[] out = sse.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, out.length);
        exchange.getResponseBody().write(out);
        exchange.close();
    }
}