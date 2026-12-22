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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.hdsl.rescue.core.Message;
import org.hdsl.rescue.core.ModelClient;
import org.hdsl.rescue.core.ModelConnection;
import org.hdsl.rescue.core.StreamHandler;
import org.hdsl.rescue.core.ToolCall;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelStreamCancelTest {

    @Test
    void openAiStreamCanBeCancelledAndClientReused() throws Exception {
        verifyCancelAndReuse(false);
    }

    @Test
    void anthropicStreamCanBeCancelledAndClientReused() throws Exception {
        verifyCancelAndReuse(true);
    }

    private static void verifyCancelAndReuse(boolean anthropic) throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch firstSent = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService httpPool = Executors.newCachedThreadPool();
        server.setExecutor(httpPool);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int call = calls.incrementAndGet();
            if (call == 1) {
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                String event = anthropic
                        ? "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"半句\"}}\n\n"
                        : "data: {\"choices\":[{\"delta\":{\"content\":\"半句\"}}]}\n\n";
                try {
                    exchange.getResponseBody().write(event.getBytes(StandardCharsets.UTF_8));
                    exchange.getResponseBody().flush();
                    firstSent.countDown();
                    release.await(20, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                } finally {
                    try { exchange.close(); } catch (Exception ignored) { }
                }
            } else {
                String body = anthropic
                        ? "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"完整回答\"}}\n\ndata: [DONE]\n\n"
                        : "data: {\"choices\":[{\"delta\":{\"content\":\"完整回答\"}}]}\n\ndata: [DONE]\n\n";
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            }
        });
        server.start();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + (anthropic ? "" : "/v1");
            ModelConnection connection = new ModelConnection(
                    anthropic ? ModelConnection.PROTOCOL_ANTHROPIC : ModelConnection.PROTOCOL_OPENAI,
                    base, null, "m");
            ModelClient client = anthropic ? new AnthropicClient() : new OpenAiClient();
            StringBuilder firstText = new StringBuilder();
            AtomicReference<Throwable> outcome = new AtomicReference<>();
            Future<?> running = pool.submit(() -> {
                try {
                    client.streamChat(connection, List.of(Message.user("q")), List.of(),
                            new Sink(firstText));
                    outcome.set(new AssertionError("stream unexpectedly completed"));
                } catch (Throwable t) {
                    outcome.set(t);
                }
            });
            assertTrue(firstSent.await(3, TimeUnit.SECONDS));
            long deadline = System.currentTimeMillis() + 2000;
            while (firstText.length() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10);
            assertEquals("半句", firstText.toString());

            long start = System.nanoTime();
            client.cancelCurrent();
            running.get(2, TimeUnit.SECONDS);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertInstanceOf(InterruptedException.class, outcome.get(), outcome.get() == null ? "" : outcome.get().toString());
            assertTrue(elapsedMs < 1500, "cancel took " + elapsedMs + "ms");

            StringBuilder secondText = new StringBuilder();
            client.streamChat(connection, List.of(Message.user("q2")), List.of(), new Sink(secondText));
            assertEquals("完整回答", secondText.toString());
        } finally {
            release.countDown();
            pool.shutdownNow();
            server.stop(0);
            httpPool.shutdownNow();
        }
    }

    private static final class Sink implements StreamHandler {
        private final StringBuilder text;
        Sink(StringBuilder text) { this.text = text; }
        @Override public void onTextDelta(String value) { text.append(value); }
        @Override public void onToolCall(ToolCall call) { }
        @Override public void onDone(@Nullable Long inputTokens, @Nullable Long outputTokens) { }
        @Override public void onError(String message) { }
    }
}
