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

import com.sun.net.httpserver.HttpServer;
import org.hdsl.rescue.core.Message;
import org.hdsl.rescue.core.ModelConnection;
import org.hdsl.rescue.core.StreamHandler;
import org.hdsl.rescue.core.ToolCall;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Usage reported by the two rescue model clients: the context meter is only
/// accurate if the prompt side includes the cached prefix, and if the OpenAI
/// route actually asks the provider to send usage at all.
class UsageTokensTest {

    private static final class Recorder implements StreamHandler {
        Long input;
        Long output;

        @Override
        public void onTextDelta(String text) {
        }

        @Override
        public void onToolCall(ToolCall call) {
        }

        @Override
        public void onDone(Long in, Long out) {
            this.input = in;
            this.output = out;
        }

        @Override
        public void onError(String message) {
            throw new AssertionError(message);
        }
    }

    private static HttpServer serve(String contentType, String body, AtomicReference<String> captured)
            throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if (captured != null) {
                captured.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
    }

    /// Anthropic's `input_tokens` is the uncached part of the prompt only: the
    /// cached prefix lives in `cache_read_input_tokens` /
    /// `cache_creation_input_tokens` and must be added, or a long cached
    /// conversation looks empty in the meter.
    @Test
    void anthropicPromptTokensIncludeCacheReadAndWrite() throws Exception {
        String sse = "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":"
                + "{\"input_tokens\":120,\"cache_read_input_tokens\":4800,"
                + "\"cache_creation_input_tokens\":300,\"output_tokens\":1}}}\n\n"
                + "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,"
                + "\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n"
                + "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
                + "\"usage\":{\"output_tokens\":42}}\n\n"
                + "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
        HttpServer server = serve("text/event-stream", sse, null);
        try {
            ModelConnection connection = new ModelConnection(ModelConnection.PROTOCOL_ANTHROPIC,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "k", "claude-test");
            Recorder rec = new Recorder();
            new AnthropicClient().streamChat(connection, List.of(Message.user("q")), List.of(), rec);
            assertEquals(5220L, rec.input, "120 + 4800 cache read + 300 cache write");
            assertEquals(42L, rec.output);
        } finally {
            server.stop(0);
        }
    }

    /// OpenAI's `prompt_tokens` already contains cached input (the
    /// `cached_tokens` detail is a subset), so it is used as is and never
    /// double-counted; the request asks for usage explicitly.
    @Test
    void openAiRequestsUsageAndUsesPromptTokensAsIs() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":5000,\"completion_tokens\":70,"
                + "\"prompt_tokens_details\":{\"cached_tokens\":4200}}}\n\n"
                + "data: [DONE]\n\n";
        AtomicReference<String> request = new AtomicReference<>();
        HttpServer server = serve("text/event-stream", sse, request);
        try {
            ModelConnection connection = new ModelConnection(ModelConnection.PROTOCOL_OPENAI,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "k", "gpt-test");
            Recorder rec = new Recorder();
            new OpenAiClient().streamChat(connection, List.of(Message.user("q")), List.of(), rec);
            assertEquals(5000L, rec.input, "prompt_tokens already includes cached tokens");
            assertEquals(70L, rec.output);
            assertTrue(request.get().contains("\"include_usage\":true"),
                    "stream_options.include_usage must be requested: " + request.get());
        } finally {
            server.stop(0);
        }
    }

    /// Gateways that speak the Anthropic usage shape under the OpenAI route
    /// report `input_tokens` without the cached prefix: those fields are added
    /// only when `prompt_tokens` is absent.
    @Test
    void openAiAnthropicShapedUsageAddsCacheOnlyWithoutPromptTokens() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"input_tokens\":100,"
                + "\"cache_read_input_tokens\":900,\"output_tokens\":20}}\n\n"
                + "data: [DONE]\n\n";
        HttpServer server = serve("text/event-stream", sse, null);
        try {
            ModelConnection connection = new ModelConnection(ModelConnection.PROTOCOL_OPENAI,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "k", "m");
            Recorder rec = new Recorder();
            new OpenAiClient().streamChat(connection, List.of(Message.user("q")), List.of(), rec);
            assertEquals(1000L, rec.input);
            assertEquals(20L, rec.output);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void promptTokensHelpersHandleMissingAndZeroFields() {
        com.google.gson.JsonObject empty = new com.google.gson.JsonObject();
        assertNull(AnthropicClient.promptTokens(empty));
        assertNull(OpenAiClient.promptTokens(empty));
        com.google.gson.JsonObject zero = new com.google.gson.JsonObject();
        zero.addProperty("prompt_tokens", 0);
        zero.addProperty("input_tokens", 10);
        assertEquals(10L, OpenAiClient.promptTokens(zero), "a zero prompt_tokens falls back to the Anthropic shape");
    }
}
