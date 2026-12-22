/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.tool;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.hdsl.rescue.core.DefaultToolContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// `http_request`: methods, body/headers, JSON result shape, and the narrow
/// rule that the panel bearer token is attached only to the exact panel base.
class HttpRequestToolTest {

    @TempDir
    Path workspace;

    private static JsonObject args(String... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            o.addProperty(kv[i], kv[i + 1]);
        }
        return o;
    }

    @Test
    void getPostAndEchoAreReturnedAsStructuredJson() throws Exception {
        AtomicReference<String> seenAuth = new AtomicReference<>();
        AtomicReference<String> seenMethod = new AtomicReference<>();
        AtomicReference<String> seenBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/echo", exchange -> {
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            seenMethod.set(exchange.getRequestMethod());
            seenBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = "{\"ok\":true,\"method\":\"echo\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            String base = "http://127.0.0.1:" + port;
            DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false);
            ctx.setPanelApi(base, () -> "secret-panel-token-123456");
            HttpRequestTool tool = new HttpRequestTool();

            String json = tool.execute(args("method", "POST", "url", base + "/api/echo",
                    "body", "{\"hello\":\"world\"}"), ctx);
            JsonObject out = JsonParser.parseString(json).getAsJsonObject();
            assertEquals(200, out.get("status").getAsInt());
            assertEquals("POST", seenMethod.get());
            assertEquals("Bearer secret-panel-token-123456", seenAuth.get(),
                    "the panel token is attached for the exact panel base");
            assertEquals("{\"hello\":\"world\"}", seenBody.get());
            assertTrue(out.getAsJsonObject("meta").get("panelTokenAttached").getAsBoolean());
            assertTrue(out.get("body").getAsString().contains("\"ok\":true"));
            assertEquals("application/json", out.getAsJsonObject("headers").get("content-type").getAsString());

            // A different port (not the panel base) never receives the token.
            HttpServer other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            other.createContext("/x", exchange -> {
                seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            other.start();
            try {
                seenAuth.set(null);
                String otherUrl = "http://127.0.0.1:" + other.getAddress().getPort() + "/x";
                String otherJson = tool.execute(args("method", "GET", "url", otherUrl), ctx);
                JsonObject otherOut = JsonParser.parseString(otherJson).getAsJsonObject();
                assertEquals(200, otherOut.get("status").getAsInt());
                assertEquals(null, seenAuth.get(), "non-panel hosts never receive the token");
                assertFalse(otherOut.getAsJsonObject("meta").get("panelTokenAttached").getAsBoolean());
            } finally {
                other.stop(0);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void readOnlyContextWithoutPanelApiSendsNoAuthorization() throws Exception {
        AtomicReference<String> seenAuth = new AtomicReference<>("unset");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "hi".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false);
            String out = new HttpRequestTool().execute(args("method", "GET", "url", url), ctx);
            assertEquals(200, JsonParser.parseString(out).getAsJsonObject().get("status").getAsInt());
            assertEquals(null, seenAuth.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void nonHttpSchemesAndBadMethodsAreRefused() {
        DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false);
        HttpRequestTool tool = new HttpRequestTool();
        assertThrows(Exception.class, () -> tool.execute(args("method", "GET", "url", "file:///etc/hostname"), ctx));
        assertThrows(Exception.class, () -> tool.execute(args("method", "TRACE", "url", "http://127.0.0.1/"), ctx));
    }

    /// The panel's loopback certificate has no 127.0.0.1 SAN, and the JDK
    /// HttpClient always enforces hostname verification, so the trust-all path
    /// talks HTTP/1.1 over SSLSocket. A self-signed HTTPS server proves the
    /// tool works with `insecureTls` (and for a loopback panel base) while a
    /// strict request to the same server is still rejected.
    @Test
    void loopbackHttpsWorksWithTrustAllAndStrictTlsStillRejectsSelfSigned(@TempDir Path dir) throws Exception {
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        if (!Files.isExecutable(keytool)) {
            return; // no JDK keytool in this runtime: skip
        }
        Path keystore = dir.resolve("test.p12");
        Process p = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "test",
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "1",
                "-dname", "CN=localhost", "-storetype", "PKCS12",
                "-keystore", keystore.toString(), "-storepass", "changeit", "-keypass", "changeit",
                "-noprompt").redirectErrorStream(true).start();
        String ktOut = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), "keytool failed: " + ktOut);

        java.security.KeyStore ks = java.security.KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(keystore)) {
            ks.load(in, "changeit".toCharArray());
        }
        javax.net.ssl.KeyManagerFactory kmf = javax.net.ssl.KeyManagerFactory
                .getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "changeit".toCharArray());
        javax.net.ssl.SSLContext ssl = javax.net.ssl.SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), null, null);

        AtomicReference<String> seenAuth = new AtomicReference<>();
        com.sun.net.httpserver.HttpsServer server =
                com.sun.net.httpserver.HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new com.sun.net.httpserver.HttpsConfigurator(ssl));
        server.createContext("/api/ping", exchange -> {
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "{\"pong\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String url = "https://127.0.0.1:" + server.getAddress().getPort() + "/api/ping";
            // Loopback panel base: trust-all applies automatically and the token is attached.
            DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false);
            ctx.setPanelApi("https://127.0.0.1:" + server.getAddress().getPort(), () -> "panel-token-1234567890");
            JsonObject out = JsonParser.parseString(new HttpRequestTool()
                    .execute(args("method", "GET", "url", url), ctx)).getAsJsonObject();
            assertEquals(200, out.get("status").getAsInt(), out.toString());
            assertEquals("Bearer panel-token-1234567890", seenAuth.get());
            assertTrue(out.get("body").getAsString().contains("pong"));

            // Explicit insecureTls against a non-panel host also works.
            JsonObject insecureArgs = args("method", "POST", "url", url, "body", "x", "insecureTls", "true");
            DefaultToolContext bare = new DefaultToolContext(workspace, () -> false);
            JsonObject insecureOut = JsonParser.parseString(new HttpRequestTool().execute(insecureArgs, bare))
                    .getAsJsonObject();
            assertEquals(200, insecureOut.get("status").getAsInt(), insecureOut.toString());

            // Strict TLS to the self-signed server is still rejected.
            assertThrows(Exception.class, () -> new HttpRequestTool()
                    .execute(args("method", "GET", "url", url), bare));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void crossOriginRedirectNeverLeaksPanelTokenOrCallerAuthorization() throws Exception {
        AtomicReference<String> seenAuth = new AtomicReference<>("unset");
        HttpServer target = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        target.createContext("/landing", exchange -> {
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        target.start();

        HttpServer panel = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        panel.createContext("/api/start", exchange -> {
            String location = "http://127.0.0.1:" + target.getAddress().getPort() + "/landing";
            exchange.getResponseHeaders().add("Location", location);
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        panel.start();
        try {
            String base = "http://127.0.0.1:" + panel.getAddress().getPort();
            DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false);
            ctx.setPanelApi(base, () -> "panel-secret-token-abcdef");
            JsonObject out = JsonParser.parseString(new HttpRequestTool().execute(
                    args("method", "GET", "url", base + "/api/start", "followRedirects", "true"), ctx))
                    .getAsJsonObject();
            assertEquals(200, out.get("status").getAsInt());
            assertEquals(null, seenAuth.get(), "cross-origin redirect must not receive the panel token");
            assertFalse(out.getAsJsonObject("meta").get("panelTokenAttached").getAsBoolean()
                    && "Bearer panel-secret-token-abcdef".equals(seenAuth.get()));
        } finally {
            panel.stop(0);
            target.stop(0);
        }
    }

    @Test
    void panelBaseMatchingRequiresExactSchemeHostPortAndPathPrefix() {
        URI base = URI.create("https://127.0.0.1:3080/panel");
        assertTrue(HttpRequestTool.isSameOriginAndBase(URI.create("https://127.0.0.1:3080/panel/api/x"), base));
        assertTrue(HttpRequestTool.isSameOriginAndBase(URI.create("https://127.0.0.1:3080/panel"), base));
        assertFalse(HttpRequestTool.isSameOriginAndBase(URI.create("https://127.0.0.1:3080/api/x"), base));
        assertFalse(HttpRequestTool.isSameOriginAndBase(URI.create("https://127.0.0.1:3081/panel/api/x"), base));
        assertFalse(HttpRequestTool.isSameOriginAndBase(URI.create("http://127.0.0.1:3080/panel/api/x"), base));
        assertFalse(HttpRequestTool.isSameOriginAndBase(URI.create("https://127.0.0.2:3080/panel/api/x"), base));
        assertFalse(HttpRequestTool.isSameOriginAndBase(URI.create("https://evil.example/panel/api/x"), base));
    }
}
