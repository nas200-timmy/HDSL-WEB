/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.pi;

import org.jackhuang.hmcl.web.TestSupport;
import org.jackhuang.hmcl.web.config.DeveloperGuardScope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocketHandshakeException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class PiNativeGuardTest {

    @TempDir
    Path data;

    @Test
    void proxyGuardCoversNativePageRestAndWebSocket() throws Exception {
        try (TestSupport.RunningServer running = TestSupport.start(data, Map.of(), config -> {
            config.auth.disabled = true;
            config.bindHost = "127.0.0.1";
            config.developerGuard.scope = DeveloperGuardScope.PROXY;
        })) {
            HttpResponse<String> page = TestSupport.client().send(HttpRequest.newBuilder(
                    URI.create(running.baseUrl() + "/pi/test-instance")).build(),
                    HttpResponse.BodyHandlers.ofString());
            // Password not configured yet: DeveloperGuardFilter answers 409
            // developer_password_not_set before dispatching to the servlet.
            assertEquals(409, page.statusCode());
            assertTrue(page.body().contains("developer_password_not_set"), page.body());

            HttpResponse<String> command = TestSupport.client().send(HttpRequest.newBuilder(
                            URI.create(running.baseUrl() + "/api/pi-native/test-instance/command"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"type\":\"prompt\",\"message\":\"hi\"}"))
                            .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(409, command.statusCode());
            assertTrue(command.body().contains("developer_password_not_set"), command.body());

            try {
                TestSupport.client().newWebSocketBuilder()
                        .buildAsync(URI.create("ws://127.0.0.1:" + running.port()
                                + "/ws/pi-native/test-instance"), new java.net.http.WebSocket.Listener() { })
                        .get(5, TimeUnit.SECONDS);
                fail("WebSocket handshake must be refused without elevation");
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                assertInstanceOf(WebSocketHandshakeException.class, cause);
                assertEquals(403, ((WebSocketHandshakeException) cause).getResponse().statusCode());
            }
        }
    }
}
