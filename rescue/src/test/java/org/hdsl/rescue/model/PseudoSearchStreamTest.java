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
import org.hdsl.rescue.core.ToolContext;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// End-to-end through the model clients' SSE streaming path: the
/// `<search><query>…</query></search>` pseudo call is recovered as a real
/// `WebSearch` tool call without its markup leaking into the reply, and a
/// reply that merely mentions `<search>` streams through intact — the two
/// panel-chat lessons (0.6.102 truncation; marker leak) pinned at the protocol
/// boundary.
class PseudoSearchStreamTest {

    private static final Tool WEB_SEARCH = new Tool() {
        @Override
        public String name() {
            return "WebSearch";
        }

        @Override
        public String description() {
            return "search";
        }

        @Override
        public JsonObject parametersSchema() {
            return new JsonObject();
        }

        @Override
        public boolean mutates() {
            return false;
        }

        @Override
        public String execute(JsonObject args, ToolContext ctx) {
            return "";
        }
    };

    private static final class Recorder implements StreamHandler {
        final StringBuilder text = new StringBuilder();
        final List<ToolCall> calls = new ArrayList<>();

        @Override
        public void onTextDelta(String chunk) {
            text.append(chunk);
        }

        @Override
        public void onToolCall(ToolCall call) {
            calls.add(call);
        }

        @Override
        public void onDone(Long in, Long out) {
        }

        @Override
        public void onError(String message) {
            throw new AssertionError(message);
        }
    }

    private interface Handler {
        void handle(com.sun.net.httpserver.HttpExchange exchange) throws java.io.IOException;
    }

    private static HttpServer server(Handler handler) throws java.io.IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                handler.handle(exchange);
            } catch (RuntimeException e) {
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    private static void sendSse(com.sun.net.httpserver.HttpExchange exchange, List<String> deltas)
            throws java.io.IOException {
        String body = openAiSse(deltas);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static String openAiSse(List<String> deltas) {
        StringBuilder sb = new StringBuilder();
        for (String delta : deltas) {
            sb.append("data: {\"choices\":[{\"delta\":{\"content\":")
                    .append(jsonString(delta)).append("}}]}\n\n");
        }
        sb.append("data: [DONE]\n\n");
        return sb.toString();
    }

    /// Escapes non-ASCII and control characters as \\uXXXX so a lone surrogate
    /// survives the UTF-8 HTTP body (a raw lone surrogate would become '?').
    private static String jsonString(String text) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20 || c > 0x7E) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    private static ModelConnection openAi(HttpServer server) {
        return new ModelConnection(ModelConnection.PROTOCOL_OPENAI,
                "http://127.0.0.1:" + server.getAddress().getPort(), "k", "test-model");
    }

    private static ModelConnection anthropic(HttpServer server) {
        return new ModelConnection(ModelConnection.PROTOCOL_ANTHROPIC,
                "http://127.0.0.1:" + server.getAddress().getPort(), "k", "test-model");
    }

    @Test
    void aSearchMarkupStreamBecomesAWebSearchCallWithoutLeaking() throws Exception {
        List<String> deltas = List.of(
                "先查一下。\n<sea", "rch>\n<query>deepseek v4</query>\n</sea", "rch>\n然后回答。");
        HttpServer server = server(exchange -> sendSse(exchange, deltas));
        try {
            ModelClient client = new OpenAiClient();
            Recorder rec = new Recorder();
            client.streamChat(openAi(server), List.of(Message.user("q")), List.of(WEB_SEARCH), rec);

            assertFalse(rec.text.toString().contains("<sea"), "markup leaked: " + rec.text);
            assertFalse(rec.text.toString().contains("<query"), "markup leaked: " + rec.text);
            assertTrue(rec.text.toString().contains("先查一下。"), rec.text.toString());
            assertTrue(rec.text.toString().contains("然后回答。"), rec.text.toString());
            assertEquals(1, rec.calls.size(), "expected one recovered call");
            assertEquals("WebSearch", rec.calls.get(0).name());
            assertTrue(rec.calls.get(0).argumentsJson().contains("deepseek v4"),
                    rec.calls.get(0).argumentsJson());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aProseMentionStreamsThroughIntact() throws Exception {
        List<String> deltas = List.of(
                "正文里提到 `<sea", "rch>` 标签，但没有 query，不该当成调用。\n",
                "后面还有一整段回答，绝不能在这里被截断。");
        HttpServer server = server(exchange -> sendSse(exchange, deltas));
        try {
            ModelClient client = new OpenAiClient();
            Recorder rec = new Recorder();
            client.streamChat(openAi(server), List.of(Message.user("q")), List.of(WEB_SEARCH), rec);

            String expected = "正文里提到 `<search>` 标签，但没有 query，不该当成调用。\n"
                    + "后面还有一整段回答，绝不能在这里被截断。";
            assertEquals(expected, rec.text.toString());
            assertTrue(rec.calls.isEmpty(), "prose must not become a call: " + rec.calls);
        } finally {
            server.stop(0);
        }
    }

    /// Deltas that split a surrogate pair, a CRLF, or carry control characters
    /// come out as clean text: no replacement characters, no doubled newline,
    /// no ESC/bidi/NUL.
    @Test
    void splitCharactersAndControlCharactersAreCleanedWithoutCorruptingText() throws Exception {
        List<String> deltas = List.of(
                "hi \uD83D", "\uDE00 there\u0000\u001B[31m\u202E", "\u200B", " line\r", "\nnext");
        HttpServer server = server(exchange -> sendSse(exchange, deltas));
        try {
            Recorder rec = new Recorder();
            new OpenAiClient().streamChat(openAi(server), List.of(Message.user("q")),
                    List.of(WEB_SEARCH), rec);
            String text = rec.text.toString();
            assertEquals("hi \uD83D\uDE00 there line\nnext", text);
            assertFalse(text.contains("\uFFFD"), "no replacement characters: " + text);
            assertFalse(text.contains("\u0000"));
            assertFalse(text.contains("\u001B"));
            assertFalse(text.contains("\u202E"));
            assertFalse(text.contains("\u200B"));
            assertFalse(text.contains("\n\n"), "CRLF must not double: " + text);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void theAnthropicStreamBehavesTheSame() throws Exception {
        String full = "查一下：\n<search><query>node 24 lts</query></search>\n就这些。";
        String body = anthropicSse(List.of(full.substring(0, 12), full.substring(12)));
        HttpServer server = server(exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        try {
            ModelClient client = new AnthropicClient();
            Recorder rec = new Recorder();
            client.streamChat(anthropic(server), List.of(Message.user("q")), List.of(WEB_SEARCH), rec);

            assertFalse(rec.text.toString().contains("<search"), rec.text.toString());
            assertTrue(rec.text.toString().contains("查一下："), rec.text.toString());
            assertTrue(rec.text.toString().contains("就这些。"), rec.text.toString());
            assertEquals(1, rec.calls.size());
            assertEquals("WebSearch", rec.calls.get(0).name());
            assertTrue(rec.calls.get(0).argumentsJson().contains("node 24 lts"));
        } finally {
            server.stop(0);
        }
    }

    private static String anthropicSse(List<String> deltas) {
        StringBuilder sb = new StringBuilder();
        for (String delta : deltas) {
            sb.append("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,"
                    + "\"delta\":{\"type\":\"text_delta\",\"text\":")
                    .append(jsonString(delta)).append("}}\n\n");
        }
        sb.append("event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n");
        return sb.toString();
    }
}
