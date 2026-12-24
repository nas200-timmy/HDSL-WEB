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

import com.google.gson.JsonParser;
import org.jackhuang.hmcl.web.TestSupport;
import org.jackhuang.hmcl.web.brand.Brand;
import org.jackhuang.hmcl.web.brand.BrandInstance;
import org.jackhuang.hmcl.web.brand.BrandInstanceManager;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PiAgegrProxyE2ETest {
    @Test
    void startsAgegrHostAndProxiesRestThroughJetty(@TempDir Path data) throws Exception {
        Path agegrModules = Path.of(System.getProperty("user.dir")).resolve("brands/pi-agegr/node_modules");
        Assumptions.assumeTrue(Files.isDirectory(agegrModules.resolve("@earendil-works/pi-coding-agent")),
                "brands/pi-agegr/node_modules not installed; skipping live agegr host check");

        Path release = data.resolve("brands/pi-web/releases/9.9.9");
        Files.createDirectories(release.resolve("node_modules"));
        // Link every package from the agegr host dev install so externalized deps resolve.
        try (var stream = Files.list(agegrModules)) {
            for (Path target : stream.toList()) {
                if (target.getFileName().toString().startsWith(".")) continue;
                Files.createSymbolicLink(release.resolve("node_modules").resolve(target.getFileName()), target);
            }
        }
        Path sdk = release.resolve("node_modules/@earendil-works/pi-coding-agent");
        Files.createDirectories(sdk.resolve("dist/bundle"));
        Files.writeString(sdk.resolve("dist/bundle/cli.js"), "");

        BrandInstance instance = new BrandInstanceManager(Brand.PI_WEB,
                data.resolve("brands/pi-web/instances")).create("agegr e2e", "9.9.9");

        try (TestSupport.RunningServer running = TestSupport.start(data, Map.of(), config -> {
            config.auth.disabled = true;
            config.bindHost = "127.0.0.1";
        })) {
            var client = TestSupport.client();
            String base = running.baseUrl();
            var infoRes = client.send(HttpRequest.newBuilder(URI.create(base + "/api/pi-native/" + instance.id() + "/info")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, infoRes.statusCode(), infoRes.body());
            assertEquals("agegr", JsonParser.parseString(infoRes.body()).getAsJsonObject().get("frontend").getAsString());

            var sessions = client.send(HttpRequest.newBuilder(
                            URI.create(base + "/api/pi-native/" + instance.id() + "/agegr/api/sessions")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, sessions.statusCode(), sessions.body());
            assertTrue(sessions.body().contains("\"sessions\""), sessions.body());

            // Regression: the host runs with cwd = instance home, while its node_modules lives in
            // <home>/.hdsl-pi/agegr-host/. SDK lookups must resolve from the host bundle location
            // (import.meta.url), not cwd, or these two features silently disappear.
            var providers = client.send(HttpRequest.newBuilder(
                            URI.create(base + "/api/pi-native/" + instance.id() + "/agegr/api/auth/providers")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, providers.statusCode(), providers.body());
            var providerNames = JsonParser.parseString(providers.body()).getAsJsonObject()
                    .getAsJsonObject("providerNames");
            assertTrue(providerNames.has("llama.cpp"), providers.body());

            var mcp = client.send(HttpRequest.newBuilder(
                            URI.create(base + "/api/pi-native/" + instance.id() + "/agegr/api/mcp")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, mcp.statusCode(), mcp.body());
            var mcpBody = JsonParser.parseString(mcp.body()).getAsJsonObject().getAsJsonObject("mcp");
            assertTrue(mcpBody.get("available").getAsBoolean(), mcp.body());
            assertFalse(mcpBody.has("detail"), mcp.body());

            var disabled = client.send(HttpRequest.newBuilder(
                            URI.create(base + "/api/pi-native/" + instance.id() + "/agegr/api/terminal")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, disabled.statusCode());
        }
    }
}
