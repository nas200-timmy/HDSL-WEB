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
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    @Test
    void qwenProbePrefersReasoningEffortOverThinkingBudget() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            JsonObject body = readJson(exchange);
            // 官方新式端点：同时支持 effort 与 budget，但按用户要求应优先探测/使用 effort
            if (body.has("thinking_budget") && body.has("reasoning_effort")) {
                writeError(exchange, 400, "cannot set both"); return;
            }
            String eff = body.has("reasoning_effort") ? body.get("reasoning_effort").getAsString() : null;
            if (eff != null && !(List.of("low", "medium", "high", "xhigh", "max", "none")).contains(eff)) {
                writeError(exchange, 400, "invalid reasoning_effort"); return;
            }
            if ("none".equals(eff) || (body.has("enable_thinking") && !body.get("enable_thinking").getAsBoolean())) {
                writeSse(exchange, "{\"content\":\"4,3\"}"); return;
            }
            writeSse(exchange, "{\"reasoning_content\":\"思考\"}");
        });
        server.start();
        Path data = Files.createTempDirectory("hdsl-qwen-eff-pref");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "probe-account", ChatEndpoints.OPENAI_COMPLETIONS, base,
                    "/models", "/chat/completions", "bearer", Map.of(),
                    List.of("qwen3.8-flash"), null, null);
            JsonObject result = probes.reasoningTest(profile, "qwen3.8-flash");
            assertEquals("effort", result.get("dialect").getAsString(), "reasoning_effort must be preferred over dashscope budget: " + result);
            assertTrue(result.get("canDisable").getAsBoolean());
        } finally {
            server.stop(0);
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
                    List.of("custom-effort-endpoint-model"), null, null);

            JsonObject result = probes.reasoningTest(profile, "custom-effort-endpoint-model");
            assertEquals("probed", result.get("verdict").getAsString(), result.toString());
            assertEquals("effort", result.get("dialect").getAsString());
            assertTrue(result.get("canDisable").getAsBoolean());
            var efforts = result.getAsJsonArray("efforts");
            assertEquals(4, efforts.size(), efforts.toString());
            assertTrue(result.get("saved").getAsBoolean());

            ChatCapabilities.Capabilities caps = ChatCapabilities.resolve(
                    store, "probe-account", "qwen4-35b-a3b", ChatEndpoints.OPENAI_COMPLETIONS);
            ChatCapabilities.ReasoningMode mode = ChatCapabilities.reasoningMode(
                    caps, ChatEndpoints.OPENAI_COMPLETIONS, base, "qwen4-35b-a3b");
            assertEquals("effort", mode.dialect());
            // 探测结果压过 qwen 名字的默认推断：端点拒绝 max，探测声明里就没有 max
            assertFalse(mode.efforts().contains("max"));
            assertTrue(mode.efforts().contains("xhigh"));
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

    /// 默认就思考的模型（DeepSeek 官方 / GLM-5.4 之类）：必须能靠「哪个字段
    /// 真的关掉了思考」判断方言，不能把「发了字段后仍有思考」误当成百炼方言。
    @Test
    void defaultThinkingModelIsClassifiedByWhatTurnsItOff() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            JsonObject body = readJson(exchange);
            // 端点只认 reasoning_effort：非法值 400（说明它被校验），合法值里
            // none 也仍然思考（强制思考模型）；未知的 enable_thinking / thinking
            // 被忽略（200）。
            String effort = body.has("reasoning_effort") ? body.get("reasoning_effort").getAsString() : null;
            if (effort != null && "__hdsl_invalid__".equals(effort)) {
                writeError(exchange, 400, "invalid reasoning_effort");
                return;
            }
            if ("none".equals(effort)) {
                writeSse(exchange, "{\"reasoning_content\":\"默认思考\"}");
                return;
            }
            writeSse(exchange, "{\"reasoning_content\":\"思考中\"}");
        });
        server.start();
        Path data = Files.createTempDirectory("hdsl-reasoning-default-thinking");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "probe-account", ChatEndpoints.OPENAI_COMPLETIONS, base,
                    "/models", "/chat/completions", "bearer", Map.of(),
                    List.of("deepseek-flash"), null, null);

            // 注意：这个假端点的 none 仍会思考（强制思考模型），所以它测出来应是
            // 强制思考（forced）而不是可关闭的 effort。
            JsonObject result = probes.reasoningTest(profile, "deepseek-flash");
            assertEquals("probed", result.get("verdict").getAsString(), result.toString());
            assertTrue(result.get("defaultThinking").getAsBoolean(), "baseline 就该产出思考");
            assertEquals("effort", result.get("dialect").getAsString(), result.toString());
            assertFalse(result.get("canDisable").getAsBoolean());
        } finally {
            server.stop(0);
            store.close();
        }
    }

    /// 默认思考、且 reasoning_effort=none 能关掉：判成 effort + canDisable。
    @Test
    void defaultThinkingButDisableableEffortIsDetected() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            JsonObject body = readJson(exchange);
            String effort = body.has("reasoning_effort") ? body.get("reasoning_effort").getAsString() : null;
            if ("none".equals(effort)) {
                writeSse(exchange, "{\"content\":\"4,3\"}");
                return;
            }
            writeSse(exchange, "{\"reasoning_content\":\"默认思考\"}");
        });
        server.start();
        Path data = Files.createTempDirectory("hdsl-reasoning-disableable");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "probe-account", ChatEndpoints.OPENAI_COMPLETIONS, base,
                    "/models", "/chat/completions", "bearer", Map.of(),
                    List.of("deepseek-v4-pro"), null, null);

            JsonObject result = probes.reasoningTest(profile, "deepseek-v4-pro");
            assertEquals("probed", result.get("verdict").getAsString(), result.toString());
            assertEquals("effort", result.get("dialect").getAsString());
            assertTrue(result.get("canDisable").getAsBoolean());
            assertTrue(result.get("saved").getAsBoolean());
        } finally {
            server.stop(0);
            store.close();
        }
    }

    /// 非聊天模型过滤：图像/语音/视频/向量不探测，普通聊天模型照常探测。
    @Test
    void looksLikeChatModelSkipsNonChatModels() {
        assertTrue(ChatProbeService.looksLikeChatModel("qwen3.8-max"));
        assertTrue(ChatProbeService.looksLikeChatModel("deepseek-v4-pro"));
        assertTrue(ChatProbeService.looksLikeChatModel("kimi-k3"));
        assertTrue(ChatProbeService.looksLikeChatModel("glm-5.4"));
        assertTrue(ChatProbeService.looksLikeChatModel("vanchin/deepseek-v4.1-flash-1017"));
        assertFalse(ChatProbeService.looksLikeChatModel("qwen-image-3.0-pro"));
        assertFalse(ChatProbeService.looksLikeChatModel("wan2.7-image"));
        assertFalse(ChatProbeService.looksLikeChatModel("qwen3-tts-flash"));
        assertFalse(ChatProbeService.looksLikeChatModel("qwen3.7-text-embedding-flash"));
        assertFalse(ChatProbeService.looksLikeChatModel("qwen-audio-3.0-asr-flash"));
        assertFalse(ChatProbeService.looksLikeChatModel("qwen3.8-livetranslate-flash-realtime"));
        assertFalse(ChatProbeService.looksLikeChatModel("qwen-vl-ocr"));
        assertFalse(ChatProbeService.looksLikeChatModel("wan3.0-video"));
        assertFalse(ChatProbeService.looksLikeChatModel(""));
    }

    /// 批量探测：跳过非聊天模型，逐个写入声明，批次状态可查。
    @Test
    void batchProbeSkipsNonChatModelsAndRecordsResults() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            JsonObject body = readJson(exchange);
            if (body.get("model").getAsString().contains("tts")) {
                writeError(exchange, 400, "not a chat model");
                return;
            }
            boolean think = body.has("enable_thinking") && body.get("enable_thinking").getAsBoolean();
            writeSse(exchange, think ? "{\"reasoning_content\":\"思考\"}" : "{\"content\":\"4,3\"}");
        });
        server.start();
        Path data = Files.createTempDirectory("hdsl-reasoning-batch");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "probe-account", ChatEndpoints.OPENAI_COMPLETIONS, base,
                    "/models", "/chat/completions", "bearer", Map.of(),
                    List.of("qwen4-35b-a3b", "qwen3-tts-flash"), null, null);

            ChatProbeService.Batch batch = probes.startBatch(
                    profile, List.of("qwen4-35b-a3b", "qwen3-tts-flash"));
            long deadline = System.currentTimeMillis() + 10_000;
            while (!batch.finished() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertTrue(batch.finished());
            assertEquals(1, batch.total(), "tts 模型应被跳过");
            JsonObject state = batch.toJson();
            assertEquals(1, state.get("done").getAsInt());
            assertEquals("qwen4-35b-a3b",
                    state.getAsJsonArray("results").get(0).getAsJsonObject().get("model").getAsString());
            assertEquals("probed",
                    state.getAsJsonArray("results").get(0).getAsJsonObject().get("verdict").getAsString());
            assertNotNull(store.capability("probe-account", "qwen4-35b-a3b"));
        } finally {
            server.stop(0);
            store.close();
        }
    }

    @Test
    void fixedThinkingProtocolIsSkippedWithoutBreakingResultShape() throws Exception {
        Path data = Files.createTempDirectory("hdsl-reasoning-fixed-protocol");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            // Anthropic Messages 现在可探测（MiniMax/Claude）；固定协议的 DeepSeek
            // 扩展模式（thinking.type 开关）仍是 skipped。
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "fixed-account", ChatEndpoints.DEEPSEEK_ANTHROPIC, "http://127.0.0.1:1",
                    "/models", "/messages", "bearer", Map.of(),
                    List.of("fixed-model"), null, null);

            JsonObject result = probes.reasoningTest(profile, "fixed-model");
            assertEquals("skipped", result.get("verdict").getAsString());
            assertFalse(result.get("saved").getAsBoolean());
            assertEquals(0, result.getAsJsonArray("efforts").size());
            assertEquals(0, result.getAsJsonArray("trials").size());
            assertTrue(store.capability("fixed-account", "fixed-model") == null);
        } finally {
            store.close();
        }
    }

    @Test
    void baselineFailureIsAnErrorAndStopsTheProbe() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            readJson(exchange);
            calls.incrementAndGet();
            writeError(exchange, 401, "invalid api key");
        });
        server.start();
        Path data = Files.createTempDirectory("hdsl-reasoning-baseline-error");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "error-account", ChatEndpoints.OPENAI_COMPLETIONS,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    "/models", "/chat/completions", "bearer", Map.of(),
                    List.of("error-model"), null, null);

            JsonObject result = probes.reasoningTest(profile, "error-model");
            assertEquals("error", result.get("verdict").getAsString());
            assertTrue(result.get("error").getAsString().contains("invalid api key"));
            assertEquals(1, calls.get());
            assertEquals(1, result.getAsJsonArray("trials").size());
        } finally {
            server.stop(0);
            store.close();
        }
    }

    @Test
    void allRejectedRequestsAreReportedAsErrorInsteadOfUnsupported() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            readJson(exchange);
            writeError(exchange, 400, "reasoning_effort is required");
        });
        server.start();
        Path data = Files.createTempDirectory("hdsl-reasoning-all-rejected");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "rejected-account", ChatEndpoints.OPENAI_COMPLETIONS,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    "/models", "/chat/completions", "bearer", Map.of(),
                    List.of("rejected-model"), null, null);

            JsonObject result = probes.reasoningTest(profile, "rejected-model");
            assertEquals("error", result.get("verdict").getAsString(), result.toString());
            assertTrue(result.get("error").getAsString().contains("reasoning_effort"));
            assertFalse(result.get("saved").getAsBoolean());
            assertTrue(store.capability("rejected-account", "rejected-model") == null);
        } finally {
            server.stop(0);
            store.close();
        }
    }

    @Test
    void batchRejectsConcurrentStartsAndCancelsActiveRequests() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            readJson(exchange);
            entered.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            writeSse(exchange, "{\"content\":\"4,3\"}");
        });
        server.start();
        Path data = Files.createTempDirectory("hdsl-reasoning-batch-cancel");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "cancel-account", ChatEndpoints.OPENAI_COMPLETIONS,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    "/models", "/chat/completions", "bearer", Map.of(),
                    List.of("cancel-model"), null, null);

            ChatProbeService.Batch batch = probes.startBatch(profile, List.of("cancel-model"));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            ChatException conflict = assertThrows(ChatException.class,
                    () -> probes.startBatch(profile, List.of("cancel-model")));
            assertEquals(409, conflict.status());
            assertTrue(batch == probes.batch("cancel-account"));

            batch.cancel();
            long deadline = System.currentTimeMillis() + 5_000;
            while (!batch.finished() && System.currentTimeMillis() < deadline) {
                Thread.sleep(25);
            }
            assertTrue(batch.finished(), "取消不应等待正在进行的 HTTP 请求超时");
            assertTrue(batch.cancelled());
            assertEquals(0, batch.done());
        } finally {
            release.countDown();
            server.stop(0);
            store.close();
        }
    }

    /// 批量思考探测允许同时跑 10 个模型（应对百炼等多模型大规模实测），且不超过该上限。
    @Test
    void batchProbesUpToTenModelsConcurrently() throws Exception {
        java.util.concurrent.atomic.AtomicInteger active = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger peak = new java.util.concurrent.atomic.AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        java.util.concurrent.ExecutorService httpPool = java.util.concurrent.Executors.newFixedThreadPool(32);
        server.setExecutor(httpPool);
        server.createContext("/v1/chat/completions", exchange -> {
            readJson(exchange);
            int now = active.incrementAndGet();
            peak.accumulateAndGet(now, Math::max);
            try {
                Thread.sleep(150);
                writeSse(exchange, "{\"content\":\"3,4\"}");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                active.decrementAndGet();
            }
        });
        server.start();
        Path data = Files.createTempDirectory("hdsl-reasoning-batch-concurrency");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            List<String> models = new java.util.ArrayList<>();
            for (int i = 0; i < 25; i++) models.add("chat-model-" + i);
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "conc-account", ChatEndpoints.OPENAI_COMPLETIONS,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    "/models", "/chat/completions", "bearer", Map.of(),
                    models, null, null);

            ChatProbeService.Batch batch = probes.startBatch(profile, models);
            long deadline = System.currentTimeMillis() + 60_000;
            while (!batch.finished() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertTrue(batch.finished(), "批量探测应在超时前完成");
            assertEquals(models.size(), batch.done());
            assertEquals(10, ChatProbeService.BATCH_CONCURRENCY);
            assertTrue(peak.get() >= 5, "并发探测峰值应明显高于原来的 3，实测=" + peak.get());
            assertTrue(peak.get() <= 10, "并发探测峰值不应超过 10，实测=" + peak.get());
        } finally {
            server.stop(0);
            httpPool.shutdownNow();
            store.close();
        }
    }

    /// 运行时健康：要求思考却 0 字连续 2 次 → stale；一次有思考就归零。
    @Test
    void reasoningHealthTracksConsecutiveMissesAndClearsOnSuccess() throws Exception {
        Path data = Files.createTempDirectory("hdsl-reasoning-health");
        ChatStore store = new ChatStore(data);
        try {
            store.recordReasoningSample("acc", "m1", "high", false);
            ChatStore.ReasoningHealth one = store.reasoningHealth("acc", "m1");
            assertNotNull(one);
            assertEquals(1, one.misses());
            assertEquals(1, one.samples());
            assertFalse(one.stale(), "一次 miss 还不够标红");

            store.recordReasoningSample("acc", "m1", "high", false);
            store.recordReasoningSample("acc", "m1", "high", false);
            ChatStore.ReasoningHealth stale = store.reasoningHealth("acc", "m1");
            assertNotNull(stale);
            assertEquals(3, stale.misses());
            assertTrue(stale.stale(), "连续 2 次以上应标记 stale");

            // 一次有思考就把连续 miss 归零
            store.recordReasoningSample("acc", "m1", "high", true);
            ChatStore.ReasoningHealth ok = store.reasoningHealth("acc", "m1");
            assertEquals(0, ok.misses());
            assertEquals(4, ok.samples());
            assertFalse(ok.stale());

            // 清掉记录
            store.clearReasoningHealth("acc", "m1");
            assertNull(store.reasoningHealth("acc", "m1"));
        } finally {
            store.close();
        }
    }

    /// 模型 JSON 暴露 reasoningHealth（仅当有样本时），并在 stale 时给出真值。
    @Test
    void modelJsonExposesReasoningHealth() throws Exception {
        Path data = Files.createTempDirectory("hdsl-reasoning-health-json");
        ChatStore store = new ChatStore(data);
        try {
            JsonObject noHealth = ChatService.modelJson(store, "acc", "m1",
                    ChatEndpoints.OPENAI_COMPLETIONS, "http://127.0.0.1:1/v1");
            assertFalse(noHealth.getAsJsonObject("capabilities").has("reasoningHealth"));

            store.recordReasoningSample("acc", "m1", "medium", false);
            store.recordReasoningSample("acc", "m1", "medium", false);
            JsonObject withHealth = ChatService.modelJson(store, "acc", "m1",
                    ChatEndpoints.OPENAI_COMPLETIONS, "http://127.0.0.1:1/v1");
            JsonObject health = withHealth.getAsJsonObject("capabilities")
                    .getAsJsonObject("reasoningHealth");
            assertNotNull(health);
            assertTrue(health.get("stale").getAsBoolean());
            assertEquals(2, health.get("misses").getAsInt());
            assertEquals(2, health.get("samples").getAsInt());
        } finally {
            store.close();
        }
    }

    /// 探测成功会清掉该模型的健康记录（声明刷新后旧的 stale 作废）。
    @Test
    void successfulProbeClearsReasoningHealth() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            JsonObject body = readJson(exchange);
            boolean think = body.has("enable_thinking") && body.get("enable_thinking").getAsBoolean();
            writeSse(exchange, think ? "{\"reasoning_content\":\"思考\"}" : "{\"content\":\"4,3\"}");
        });
        server.start();
        Path data = Files.createTempDirectory("hdsl-reasoning-probe-clears-health");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "probe-account", ChatEndpoints.OPENAI_COMPLETIONS, base,
                    "/models", "/chat/completions", "bearer", Map.of(),
                    List.of("qwen4-35b-a3b"), null, null);
            store.recordReasoningSample("probe-account", "qwen4-35b-a3b", "medium", false);
            store.recordReasoningSample("probe-account", "qwen4-35b-a3b", "medium", false);
            assertTrue(store.reasoningHealth("probe-account", "qwen4-35b-a3b").stale());

            JsonObject result = probes.reasoningTest(profile, "qwen4-35b-a3b");
            assertEquals("probed", result.get("verdict").getAsString(), result.toString());
            assertNull(store.reasoningHealth("probe-account", "qwen4-35b-a3b"));
        } finally {
            server.stop(0);
            store.close();
        }
    }

    /// 强制思考的 effort 模型探测：五个档位都要探到（含 xhigh，以前漏了）；
    /// 且 thinking 方言不会给非智谱模型乱加 reasoning_effort 档位。
    @Test
    void deepSeekProbeCollapsesSilentlyMappedEffortAliases() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            JsonObject body = readJson(exchange);
            // DeepSeek official behavior: medium->high, xhigh->high all return HTTP 200 with thinking.
            String effort = body.has("reasoning_effort") ? body.get("reasoning_effort").getAsString() : null;
            if ("__hdsl_invalid__".equals(effort)) {
                // 模拟官方宽松端点：连非法值都可能映射或忽略（或 400），这里返回 400 仅校验枚举提及
                writeError(exchange, 400, "invalid reasoning_effort: must be low/high/max");
                return;
            }
            if ("none".equals(effort)) {
                writeSse(exchange, "{\"content\":\"答\"}");
                return;
            }
            writeSse(exchange, "{\"reasoning_content\":\"思考过程\"}");
        });
        server.start();
        Path data = Files.createTempDirectory("hdsl-ds-effort-map");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "probe-account", ChatEndpoints.OPENAI_COMPLETIONS, base,
                    "/models", "/chat/completions", "bearer", Map.of(),
                    List.of("deepseek-flash"), null, null);
            JsonObject result = probes.reasoningTest(profile, "deepseek-flash");
            var arr = result.getAsJsonArray("efforts");
            List<String> list = new java.util.ArrayList<>();
            arr.forEach(e -> list.add(e.getAsString()));
            assertEquals(List.of("low", "high", "max"), list, "DeepSeek must not expose medium/xhigh mapping aliases: " + result);
        } finally {
            server.stop(0);
            store.close();
        }
    }

    @Test
    void forcedEffortProbeCoversXhighAndThinkingDialectDoesNotAddEffort() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            JsonObject body = readJson(exchange);
            // 默认思考；只有 reasoning_effort=none 时拒绝（强制思考），五个档位都接受。
            String effort = body.has("reasoning_effort") ? body.get("reasoning_effort").getAsString() : null;
            if ("none".equals(effort)) {
                writeError(exchange, 400, "reasoning_effort none not supported");
                return;
            }
            if (body.has("thinking")) {
                writeSse(exchange, "{\"reasoning_content\":\"思考\"}");
                return;
            }
            writeSse(exchange, "{\"reasoning_content\":\"思考\"}");
        });
        server.start();
        Path data = Files.createTempDirectory("hdsl-reasoning-xhigh");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "probe-account", ChatEndpoints.OPENAI_COMPLETIONS, base,
                    "/models", "/chat/completions", "bearer", Map.of(),
                    List.of("MiniMax-M4"), null, null);

            JsonObject result = probes.reasoningTest(profile, "MiniMax-M4");
            assertEquals("probed", result.get("verdict").getAsString(), result.toString());
            assertEquals("effort", result.get("dialect").getAsString());
            assertFalse(result.get("canDisable").getAsBoolean());
            var efforts = result.getAsJsonArray("efforts");
            assertEquals(5, efforts.size(), efforts.toString());
            assertEquals("xhigh", efforts.get(3).getAsString());
        } finally {
            server.stop(0);
            store.close();
        }
    }

    /// Anthropic 协议也能探测：MiniMax M4 走 output_config.effort（五档）。
    @Test
    void anthropicProtocolProbeDiscoversOutputConfigEffort() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            JsonObject body = readJson(exchange);
            boolean hasOutput = body.has("output_config");
            boolean hasThinking = body.has("thinking");
            // M4 强制思考：基线（都不带）也会输出 thinking 块；thinking.type=disabled 400。
            if (hasThinking && "disabled".equals(body.getAsJsonObject("thinking").get("type").getAsString())) {
                String err = "{\"error\":{\"message\":\"requires adaptive thinking\"}}";
                byte[] out = err.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, out.length);
                exchange.getResponseBody().write(out);
                exchange.close();
                return;
            }
            String sse;
            if (hasOutput) {
                String effort = body.getAsJsonObject("output_config").get("effort").getAsString();
                if ("__hdsl_invalid__".equals(effort)) {
                    writeError(exchange, 400, "invalid output_config.effort");
                    return;
                }
                sse = "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"思考\"}}\n\n"
                        + "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
            } else {
                sse = "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"默认思考\"}}\n\n"
                        + "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
            }
            byte[] out = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        Path data = Files.createTempDirectory("hdsl-reasoning-anthropic-probe");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "probe-account", ChatEndpoints.ANTHROPIC_MESSAGES, base,
                    "/models", "/messages", "anthropic", Map.of(),
                    List.of("MiniMax-M4"), null, null);

            JsonObject result = probes.reasoningTest(profile, "MiniMax-M4");
            assertEquals("probed", result.get("verdict").getAsString(), result.toString());
            assertEquals("output-config-effort", result.get("dialect").getAsString());
            assertEquals("effort", result.get("kind").getAsString());
            assertFalse(result.get("canDisable").getAsBoolean());
            assertEquals(5, result.getAsJsonArray("efforts").size());
            assertTrue(result.get("saved").getAsBoolean());

            ChatCapabilities.Capabilities caps = ChatCapabilities.resolve(
                    store, "probe-account", "MiniMax-M4", ChatEndpoints.ANTHROPIC_MESSAGES);
            ChatCapabilities.ReasoningMode mode = ChatCapabilities.reasoningMode(
                    caps, ChatEndpoints.ANTHROPIC_MESSAGES, base, "MiniMax-M4");
            assertEquals("output-config-effort", mode.dialect());
            assertEquals(List.of("low", "medium", "high", "xhigh", "max"), mode.efforts());
        } finally {
            server.stop(0);
            store.close();
        }
    }

    /// MiniMax coding-plan 的 M3：reasoning_content 恒空、思考写进正文，
    /// 只有 usage 的 reasoning_tokens 能证明思考。thinking.type=disabled 真关掉
    /// （tokens=0）→ 应判成 adaptive-thinking toggle；reasoning_effort=none 被
    /// 接受但 tokens>0（没关掉）→ 不能误判成可关闭的 effort。
    @Test
    void minimaxInlineThinkingIsDetectedViaUsageTokens() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            JsonObject body = readJson(exchange);
            boolean disabled = body.has("thinking")
                    && "disabled".equals(body.getAsJsonObject("thinking").get("type").getAsString());
            // 思考写进正文（<think>…），reasoning_content 恒空；usage 报 tokens。
            int tokens = disabled ? 0 : 25;
            String content = disabled ? "4,3" : "<think>算一下</think>\\n\\n4,3";
            String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"" + content
                    + "\"},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":40,"
                    + "\"completion_tokens_details\":{\"reasoning_tokens\":" + tokens + "}}}\n\n"
                    + "data: [DONE]\n\n";
            byte[] out = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        Path data = Files.createTempDirectory("hdsl-reasoning-inline-thinking");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "probe-account", ChatEndpoints.OPENAI_COMPLETIONS, base,
                    "/models", "/chat/completions", "bearer", Map.of(),
                    List.of("MiniMax-M3"), null, null);

            JsonObject result = probes.reasoningTest(profile, "MiniMax-M3");
            assertEquals("probed", result.get("verdict").getAsString(), result.toString());
            assertTrue(result.get("defaultThinking").getAsBoolean(),
                    "usage tokens 也是思考证据：" + result);
            assertEquals("adaptive-thinking", result.get("dialect").getAsString(), result.toString());
            assertEquals("toggle", result.get("kind").getAsString());
            assertTrue(result.get("canDisable").getAsBoolean());
        } finally {
            server.stop(0);
            store.close();
        }
    }

    /// Kimi Code 的 Anthropic 口（k3.2-flash）：thinking.type=disabled 返回 400，
    /// 但 output_config.effort=none 返回 200 且 0 思考。探测应判 canDisable=true，
    /// 而不是像 MiniMax 那样判成不可关。
    @Test
    void anthropicProbeChecksOutputConfigNoneForKimiStyleEndpoints() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            JsonObject body = readJson(exchange);
            String oc = body.has("output_config")
                    ? body.getAsJsonObject("output_config").get("effort").getAsString() : null;
            if (body.has("thinking")
                    && "disabled".equals(body.getAsJsonObject("thinking").get("type").getAsString())) {
                writeError(exchange, 400, "does not support disabled thinking mode");
                return;
            }
            String sse = "none".equals(oc)
                    ? "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"4,3\"}}\n\nevent: message_stop\ndata: {\"type\":\"message_stop\"}\n\n"
                    : "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"思考\"}}\n\nevent: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
            byte[] out = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        Path data = Files.createTempDirectory("hdsl-reasoning-anthropic-kimi");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "probe-account", ChatEndpoints.ANTHROPIC_MESSAGES, base,
                    "/models", "/messages", "anthropic", Map.of(),
                    List.of("kimi-custom-x"), null, null);
            JsonObject result = probes.reasoningTest(profile, "kimi-custom-x");
            assertEquals("probed", result.get("verdict").getAsString(), result.toString());
            assertEquals("output-config-effort", result.get("dialect").getAsString());
            assertTrue(result.get("canDisable").getAsBoolean(), result.toString());
            assertEquals(5, result.getAsJsonArray("efforts").size());
        } finally {
            server.stop(0);
            store.close();
        }
    }

    /// 回归测试：字面模型 id 为 `k3.2-flash` 时，探针实测 output_config.effort=none 能 0 思考关闭，
    /// 结果与写进数据库的声明都必须保留 canDisable=true，不能被内置/硬编码再次覆盖成 false。
    @Test
    void kimiK32FlashAnthropicProbePersistsRealCanDisableResult() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            JsonObject body = readJson(exchange);
            String oc = body.has("output_config")
                    ? body.getAsJsonObject("output_config").get("effort").getAsString() : null;
            if (body.has("thinking")
                    && "disabled".equals(body.getAsJsonObject("thinking").get("type").getAsString())) {
                writeError(exchange, 400, "does not support disabled thinking mode");
                return;
            }
            String sse = "none".equals(oc)
                    ? "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"4,3\"}}\n\nevent: message_stop\ndata: {\"type\":\"message_stop\"}\n\n"
                    : "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"思考\"}}\n\nevent: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
            byte[] out = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        Path data = Files.createTempDirectory("hdsl-k32-persist");
        ChatStore store = new ChatStore(data);
        try {
            ChatProbeService probes = new ChatProbeService(store, data);
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "kimi-coding", ChatEndpoints.ANTHROPIC_MESSAGES, base,
                    "/models", "/messages", "anthropic", Map.of(),
                    List.of("k3.2-flash"), null, null);
            JsonObject result = probes.reasoningTest(profile, "k3.2-flash");
            assertTrue(result.get("canDisable").getAsBoolean(), result.toString());
            assertTrue(result.get("saved").getAsBoolean());

            ChatStore.Capability saved = store.capability("kimi-coding", "k3.2-flash");
            assertNotNull(saved);
            ChatCapabilities.ReasoningMode mode = ChatCapabilities.ReasoningMode.fromJson(saved.reasoningModeJson());
            assertNotNull(mode);
            assertTrue(mode.canDisable(), "DB persisted canDisable must stay true: " + mode);

            // 发送侧验证：探测结果模式在 off 时发送 output_config.effort=none，且不被模型名硬编码抢走
            ChatProtocol.ChatRequest req = new ChatProtocol.ChatRequest("k3.2-flash", null,
                    List.of(new ChatProtocol.ChatMessage("user", "hi", List.of())), null, 4096, "off", mode, List.of(), false, false);
            HttpRequest httpReq = new AnthropicProtocol().prepare(profile, req);
            String bodyStr = readPublisherBody(httpReq);
            assertTrue(bodyStr.contains("\"effort\":\"none\""), "off must send effort=none: " + bodyStr);
        } finally {
            server.stop(0);
            store.close();
        }
    }

    /// 回归测试：Kimi 老 K3 在 Anthropic 口是 enabled/disabled 纯开关；即便旧库误存了 adaptive-thinking
    /// 标签，发送侧对非 MiniMax 模型也要发 enabled/disabled，而不是发 adaptive。
    @Test
    void kimiLegacyK3ToggleSendsEnabledDisabledNotAdaptive() throws Exception {
        String base = "http://127.0.0.1:1/v1";
        ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                "kimi-coding", ChatEndpoints.ANTHROPIC_MESSAGES, base,
                "/models", "/messages", "anthropic", Map.of(), List.of("k3"), null, null);
        for (String dialect : List.of(ChatCapabilities.ReasoningMode.DIALECT_THINKING,
                ChatCapabilities.ReasoningMode.DIALECT_ADAPTIVE_THINKING)) {
            ChatCapabilities.ReasoningMode mode = new ChatCapabilities.ReasoningMode(
                    "toggle", true, List.of(), 0, 0, "probe", dialect);
            ChatProtocol.ChatRequest onReq = new ChatProtocol.ChatRequest("k3", null,
                    List.of(new ChatProtocol.ChatMessage("user", "hi", List.of())), null, 4096, "on", mode, List.of(), false, false);
            String onBody = readPublisherBody(new AnthropicProtocol().prepare(profile, onReq));
            assertTrue(onBody.contains("\"type\":\"enabled\""), "on must send thinking.type=enabled: " + onBody);
            assertFalse(onBody.contains("adaptive"), "must not send adaptive for Kimi K3: " + onBody);
            assertFalse(onBody.contains("budget_tokens"), "toggle must not send budget_tokens: " + onBody);

            ChatProtocol.ChatRequest offReq = new ChatProtocol.ChatRequest("k3", null,
                    List.of(new ChatProtocol.ChatMessage("user", "hi", List.of())), null, 4096, "off", mode, List.of(), false, false);
            String offBody = readPublisherBody(new AnthropicProtocol().prepare(profile, offReq));
            assertTrue(offBody.contains("\"type\":\"disabled\""), "off must send thinking.type=disabled: " + offBody);
        }
    }

    private static String readPublisherBody(HttpRequest req) throws Exception {
        var future = new java.util.concurrent.CompletableFuture<byte[]>();
        var baos = new java.io.ByteArrayOutputStream();
        req.bodyPublisher().orElseThrow().subscribe(new java.util.concurrent.Flow.Subscriber<java.nio.ByteBuffer>() {
            @Override public void onSubscribe(java.util.concurrent.Flow.Subscription s) { s.request(Long.MAX_VALUE); }
            @Override public void onNext(java.nio.ByteBuffer item) {
                byte[] b = new byte[item.remaining()];
                item.get(b);
                baos.write(b, 0, b.length);
            }
            @Override public void onError(Throwable throwable) { future.completeExceptionally(throwable); }
            @Override public void onComplete() { future.complete(baos.toByteArray()); }
        });
        return new String(future.get(5, java.util.concurrent.TimeUnit.SECONDS), StandardCharsets.UTF_8);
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