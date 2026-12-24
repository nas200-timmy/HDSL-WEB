/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.model;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import org.hdsl.rescue.core.Message;
import org.hdsl.rescue.core.ModelClient;
import org.hdsl.rescue.core.ModelConnection;
import org.hdsl.rescue.core.StreamHandler;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolCall;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenAiClientCompatTest {

    private record FakeTool() implements Tool {
        @Override public String name() { return "Bash"; }
        @Override public String description() { return "run shell"; }
        @Override public JsonObject parametersSchema() { return new JsonObject(); }
        @Override public boolean mutates() { return true; }
        @Override public String execute(JsonObject args, org.hdsl.rescue.core.ToolContext context) { return ""; }
    }

    private static final class Recorder implements StreamHandler {
        final List<ToolCall> calls = new ArrayList<>();
        final StringBuilder text = new StringBuilder();
        @Override public void onTextDelta(String delta) { text.append(delta); }
        @Override public void onToolCall(ToolCall call) { calls.add(call); }
        @Override public void onError(String message) { }
        @Override public void onDone(@org.jetbrains.annotations.Nullable Long in, @org.jetbrains.annotations.Nullable Long out) { }
    }

    @Test
    void omitsToolChoiceAndEchoesReasoningOnlyForSupportedModels() {
        ModelConnection step = new ModelConnection("openai", "https://dashscope.aliyuncs.com/compatible-mode",
                "k", "stepfun/step-5");
        ModelConnection other = new ModelConnection("openai", "https://api.example.com/v1", "k", "qwen-max");
        assertTrue(OpenAiClient.supportsReasoningEcho(step));
        assertTrue(OpenAiClient.supportsReasoningEcho(new ModelConnection("openai", "https://api.deepseek.com", "k", "deepseek-reasoner")));
        assertFalse(OpenAiClient.supportsReasoningEcho(other));

        List<Message> history = List.of(
                Message.assistant("reply", null, "thinking tokens", "stepfun/step-5"));
        assertEquals("thinking tokens", OpenAiClient.toMessagesJson(history, true).get(0)
                .getAsJsonObject().get("reasoning_content").getAsString());
        assertFalse(OpenAiClient.toMessagesJson(history, false).get(0)
                .getAsJsonObject().has("reasoning_content"));
    }

    @Test
    void recoversMissingToolCallsViaNonStreamingFallbackAndDropsToolChoice() throws Exception {
        AtomicInteger streamCalls = new AtomicInteger();
        AtomicInteger plainCalls = new AtomicInteger();
        List<String> bodies = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            String req = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(req);
            if (req.contains("\"stream\":false")) {
                plainCalls.incrementAndGet();
                byte[] b = ("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\","
                        + "\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\"function\":{"
                        + "\"name\":\"Bash\",\"arguments\":\"{\\\"command\\\":\\\"ls\\\"}\"}}]}}]}")
                        .getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, b.length);
                try (OutputStream out = ex.getResponseBody()) { out.write(b); }
            } else {
                streamCalls.incrementAndGet();
                byte[] sse = ("data: {\"choices\":[{\"delta\":{\"content\":\"我看一下\"}}]}\n\n"
                        + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n")
                        .getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "text/event-stream");
                ex.sendResponseHeaders(200, sse.length);
                try (OutputStream out = ex.getResponseBody()) { out.write(sse); }
            }
        });
        server.start();
        try {
            ModelClient client = new OpenAiClient();
            Recorder rec = new Recorder();
            ModelConnection conn = new ModelConnection("openai",
                    "http://127.0.0.1:" + server.getAddress().getPort(), "k", "stepfun/step-5");
            client.streamChat(conn, List.of(Message.user("list files")), List.of(new FakeTool()), rec);
            assertEquals(1, streamCalls.get(), "one streaming attempt");
            assertEquals(1, plainCalls.get(), "missing tool_calls recovered via non-stream request");
            assertFalse(bodies.get(0).contains("tool_choice"), "tool_choice must not be sent: " + bodies.get(0));
            assertEquals(1, rec.calls.size());
            assertEquals("Bash", rec.calls.get(0).name());
            assertEquals("{\"command\":\"ls\"}", rec.calls.get(0).argumentsJson());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retriesWithoutStreamOptionsWhenGatewayReturns400() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<String> bodies = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            String req = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(req);
            int n = calls.incrementAndGet();
            if (n == 1) {
                byte[] b = "{\"error\":{\"message\":\"unknown parameter stream_options\"}}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(400, b.length);
                try (OutputStream out = ex.getResponseBody()) { out.write(b); }
            } else {
                byte[] sse = ("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n")
                        .getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, sse.length);
                try (OutputStream out = ex.getResponseBody()) { out.write(sse); }
            }
        });
        server.start();
        try {
            Recorder rec = new Recorder();
            new OpenAiClient().streamChat(new ModelConnection("openai",
                    "http://127.0.0.1:" + server.getAddress().getPort(), "k", "legacy-model"),
                    List.of(Message.user("hi")), List.of(), rec);
            assertEquals(2, calls.get());
            assertTrue(bodies.get(0).contains("stream_options"));
            assertFalse(bodies.get(1).contains("stream_options"));
            assertEquals("ok", rec.text.toString());
        } finally {
            server.stop(0);
        }
    }
}
