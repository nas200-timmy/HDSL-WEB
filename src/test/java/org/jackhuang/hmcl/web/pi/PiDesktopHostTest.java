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
package org.jackhuang.hmcl.web.pi;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jackhuang.hmcl.web.brand.Brand;
import org.jackhuang.hmcl.web.brand.BrandInstance;
import org.jackhuang.hmcl.web.brand.BrandInstanceManager;
import org.jackhuang.hmcl.web.brand.BrandPolicy;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PiDesktopHostTest {

    private static BrandInstance instance(Path data) throws Exception {
        Path sdk = data.resolve("brands/pi-web/releases/2.202611.8/node_modules")
                .resolve(Brand.PI_SDK_PACKAGE);
        Files.createDirectories(sdk.resolve("dist/bundle"));
        Files.writeString(sdk.resolve("package.json"), "{\"version\":\"1.10.0\"}");
        Files.writeString(sdk.resolve("dist/bundle/cli.js"), "");
        return new BrandInstanceManager(Brand.PI_WEB,
                data.resolve("brands/pi-web/instances")).create("desktop host test", "2.202611.8");
    }

    @Test
    void infoSwitchesFrontendsWithoutSpawningAndLegacyRefusesHost(@TempDir Path data) throws Exception {
        BrandInstance instance = instance(data);
        try (PiNativeManager manager = new PiNativeManager(data)) {
            JsonObject initial = manager.info(instance.id());
            assertEquals("agegr", initial.get("frontend").getAsString());
            assertEquals("agegr", manager.bootstrap(instance.id()).get("frontend").getAsString());
            assertEquals("/ws/pi-native/" + instance.id(), initial.get("wsUrl").getAsString());
            

            new BrandPolicy(data).set(Brand.PI_WEB,
                    new BrandPolicy.Entry(false, null, false, false, null, "legacy"));
            assertEquals("legacy", manager.info(instance.id()).get("frontend").getAsString());
            assertThrows(PiNativeManager.PiNativeException.class,
                    () -> manager.attachHost(instance.id()));
        }
    }

    @Test
    void hostUnpacksLinksSdkAndAnswersPingOverStdio(@TempDir Path data) throws Exception {
        Path repo = Path.of(System.getProperty("user.dir"));
        Path sdkModules = repo.resolve("brands/pi-web/node_modules");
        Assumptions.assumeTrue(Files.isDirectory(sdkModules.resolve("@earendil-works/pi-coding-agent")),
                "brands/pi-web/node_modules not installed; skipping live Node host check");

        Path home = data.resolve("instance/home");
        Path workspace = data.resolve("instance/workspace");
        Files.createDirectories(home);
        Files.createDirectories(workspace);
        Path release = data.resolve("release");
        Files.createDirectories(release);
        Files.createSymbolicLink(release.resolve("node_modules"), sdkModules);

        Path entry = PiHostRuntime.materialize(data, home, release);
        assertTrue(Files.isRegularFile(entry));
        assertTrue(Files.isDirectory(entry.getParent().resolve("node_modules/@earendil-works/pi-coding-agent")));

        Path agentDir = home.resolve(".pi/agent");
        Files.createDirectories(agentDir);
        Map<String, String> env = new java.util.HashMap<>(System.getenv());
        env.put("HOME", home.toString());
        env.put("PI_CODING_AGENT_DIR", agentDir.toString());
        env.put("PI_DESKTOP_USER_DATA", agentDir.resolve("desktop").toString());

        Path node = org.jackhuang.hmcl.dsh.DshNodeRuntime.detectSupported()
                .or(org.jackhuang.hmcl.dsh.DshNodeRuntime::detectManaged)
                .map(runtime -> runtime.node())
                .orElseGet(() -> org.jackhuang.hmcl.util.platform.Executables.resolve("node").orElse(null));
        Assumptions.assumeTrue(node != null, "node is not available");

        Path log = data.resolve("pi-host.log");
        try (PiHostProcess process = PiHostProcess.start(
                List.of(node.toString(), entry.toString(), "--cwd", workspace.toString()),
                workspace, env, log)) {
            try {
                process.awaitReady(20_000);
            } catch (Exception e) {
                Thread.sleep(200);
                throw new AssertionError("host failed: " + (Files.exists(log) ? Files.readString(log) : "no log"), e);
            }
            PiHostProcess.Viewer viewer = new PiHostProcess.Viewer();
            process.attach(viewer);
            process.send("{\"kind\":\"request\",\"id\":\"p1\",\"method\":\"host.ping\",\"params\":{}}");

            String line = viewer.queue.poll(10, TimeUnit.SECONDS);
            assertEquals(true, line != null && PiHostProcess.isJsonObject(line));
            JsonObject response = JsonParser.parseString(line).getAsJsonObject();
            assertEquals("response", response.get("kind").getAsString());
            assertEquals("p1", response.get("id").getAsString());
            assertTrue(response.get("ok").getAsBoolean(), line);
            process.detach(viewer);
        }
        assertFalse(Files.readString(log, StandardCharsets.UTF_8).contains("uncaughtException"));
    }

    @Test
    void pnpmLayoutLinksSiblingsAndOldReleaseUsesSharedSdk(@TempDir Path data) throws Exception {
        Path repo = Path.of(System.getProperty("user.dir"));
        Path sdkModules = repo.resolve("brands/pi-web/node_modules");
        Assumptions.assumeTrue(Files.isDirectory(sdkModules.resolve("@earendil-works/pi-coding-agent")),
                "brands/pi-web/node_modules not installed");

        // 1) pnpm isolated layout: only pi-coding-agent at the top level; siblings in .pnpm/node_modules.
        Path pnpmRelease = data.resolve("release-pnpm");
        Path topScope = pnpmRelease.resolve("node_modules/@earendil-works");
        Path hiddenScope = pnpmRelease.resolve("node_modules/.pnpm/node_modules/@earendil-works");
        Files.createDirectories(topScope);
        Files.createDirectories(hiddenScope);
        Path realAgent = Files.createDirectories(pnpmRelease.resolve("agent-pkg"));
        Files.writeString(realAgent.resolve("package.json"), "{\"name\":\"@earendil-works/pi-coding-agent\",\"version\":\"1.10.0\"}");
        Files.createSymbolicLink(topScope.resolve("pi-coding-agent"), realAgent);
        for (String sibling : List.of("pi-ai", "pi-mcp", "pi-tui", "pi-telemetry")) {
            Path real = sdkModules.resolve("@earendil-works").resolve(sibling);
            if (Files.isDirectory(real)) {
                Files.createSymbolicLink(hiddenScope.resolve(sibling), real);
            }
        }
        Path pnpmHome = data.resolve("home-pnpm");
        Files.createDirectories(pnpmHome);
        PiHostRuntime.materialize(data, pnpmHome, pnpmRelease);
        Path pnpmModules = pnpmHome.resolve(".hdsl-pi/host/node_modules");
        assertFalse(Files.isSymbolicLink(pnpmModules), "node_modules must be a real directory for pnpm releases");
        assertTrue(Files.isRegularFile(pnpmModules.resolve("@earendil-works/pi-ai/package.json")));
        assertTrue(Files.isRegularFile(pnpmModules.resolve("@earendil-works/pi-mcp/package.json")));

        // 2) Old release (1.4.0): resolves against the shared pinned SDK cache instead of the old tree.
        Path sharedCache = data.resolve("brands/pi-web/host-sdk/1.10.0");
        Files.createDirectories(sharedCache);
        Files.createSymbolicLink(sharedCache.resolve("node_modules"), sdkModules);
        Path oldRelease = data.resolve("release-old");
        Files.createDirectories(oldRelease.resolve("node_modules/@earendil-works/pi-coding-agent"));
        Files.writeString(oldRelease.resolve("node_modules/@earendil-works/pi-coding-agent/package.json"),
                "{\"name\":\"@earendil-works/pi-coding-agent\",\"version\":\"1.4.0\"}");
        Path oldHome = data.resolve("home-old");
        Files.createDirectories(oldHome);
        PiHostRuntime.materialize(data, oldHome, oldRelease);
        Path oldModules = oldHome.resolve(".hdsl-pi/host/node_modules");
        assertTrue(Files.isRegularFile(oldModules.resolve("@earendil-works/pi-mcp/package.json")));
        assertTrue(Files.isSymbolicLink(oldModules.resolve("@earendil-works/pi-coding-agent")));
        assertEquals(sdkModules.resolve("@earendil-works/pi-coding-agent").toRealPath(),
                oldModules.resolve("@earendil-works/pi-coding-agent").toRealPath());
    }

    @Test
    void servesPageAndPumpsWebSocketFramesThroughJetty(@TempDir Path data) throws Exception {
        Path repo = Path.of(System.getProperty("user.dir"));
        Path sdkModules = repo.resolve("brands/pi-web/node_modules");
        Assumptions.assumeTrue(Files.isDirectory(sdkModules.resolve("@earendil-works/pi-coding-agent")),
                "brands/pi-web/node_modules not installed; skipping live WebSocket check");

        Path release = data.resolve("brands/pi-web/releases/2.202611.8");
        Files.createDirectories(release.resolve("node_modules/@earendil-works"));
        try (var stream = Files.list(sdkModules.resolve("@earendil-works"))) {
            for (Path target : stream.toList()) {
                Files.createSymbolicLink(
                        release.resolve("node_modules/@earendil-works").resolve(target.getFileName()), target);
            }
        }
        BrandInstance instance = new BrandInstanceManager(Brand.PI_WEB,
                data.resolve("brands/pi-web/instances")).create("ws e2e", "2.202611.8");
        new BrandPolicy(data).set(Brand.PI_WEB,
                new BrandPolicy.Entry(false, null, false, false, null, "desktop"));

        try (org.jackhuang.hmcl.web.TestSupport.RunningServer running =
                     org.jackhuang.hmcl.web.TestSupport.start(data, Map.of(), config -> {
                         config.auth.disabled = true;
                         config.bindHost = "127.0.0.1";
                     })) {
            var client = org.jackhuang.hmcl.web.TestSupport.client();
            var infoResponse = client.send(java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create(running.baseUrl() + "/api/pi-native/" + instance.id() + "/info"))
                    .build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, infoResponse.statusCode(), infoResponse.body());
            JsonObject info = JsonParser.parseString(infoResponse.body()).getAsJsonObject();
            assertEquals("desktop", info.get("frontend").getAsString());

            var page = client.send(java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create(running.baseUrl() + "/pi/" + instance.id()))
                    .build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, page.statusCode());
            assertTrue(page.body().contains("/assets/pi-"), page.body());

            var incoming = new LinkedBlockingQueue<String>();
            var socket = client.newWebSocketBuilder().buildAsync(
                    java.net.URI.create("ws://127.0.0.1:" + running.port() + "/ws/pi-native/" + instance.id()),
                    new java.net.http.WebSocket.Listener() {
                        private final StringBuilder buffer = new StringBuilder();

                        @Override
                        public java.util.concurrent.CompletionStage<?> onText(
                                java.net.http.WebSocket webSocket, CharSequence data, boolean last) {
                            buffer.append(data);
                            if (last) {
                                incoming.offer(buffer.toString());
                                buffer.setLength(0);
                            }
                            return java.net.http.WebSocket.Listener.super.onText(webSocket, data, last);
                        }
                    }).get(10, TimeUnit.SECONDS);

            try {
                socket.sendText("{\"kind\":\"request\",\"id\":\"ws1\",\"method\":\"host.ping\",\"params\":{}}", true)
                        .get(5, TimeUnit.SECONDS);
                String pong = awaitResponse(incoming, "ws1");
                assertTrue(JsonParser.parseString(pong).getAsJsonObject().get("ok").getAsBoolean(), pong);

                socket.sendText("{\"kind\":\"request\",\"id\":\"ws2\",\"method\":\"host.uiState.set\",\"params\":{\"language\":\"zh-CN\"}}", true)
                        .get(5, TimeUnit.SECONDS);
                awaitResponse(incoming, "ws2");

                socket.sendText("{\"kind\":\"request\",\"id\":\"ws3\",\"method\":\"host.uiState.get\"}", true)
                        .get(5, TimeUnit.SECONDS);
                String state = awaitResponse(incoming, "ws3");
                assertEquals("zh-CN", JsonParser.parseString(state).getAsJsonObject()
                        .getAsJsonObject("result").get("language").getAsString(), state);

                socket.sendText("{\"kind\":\"request\",\"id\":\"ws4\",\"method\":\"system.defaultCwd\"}", true)
                        .get(5, TimeUnit.SECONDS);
                String defaultCwd = awaitResponse(incoming, "ws4");
                Path instanceHome = data.resolve("brands/pi-web/instances/" + instance.id() + "/home");
                assertEquals(instanceHome.toRealPath().toString(), JsonParser.parseString(defaultCwd)
                        .getAsJsonObject().getAsJsonObject("result").get("cwd").getAsString(), defaultCwd);
            } finally {
                socket.sendClose(java.net.http.WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
            }
        }
    }

    private static String awaitResponse(LinkedBlockingQueue<String> incoming, String id) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            String frame = incoming.poll(1, TimeUnit.SECONDS);
            if (frame != null && frame.contains("\"id\":\"" + id + "\"")) {
                return frame;
            }
        }
        throw new AssertionError("timed out waiting for WS response " + id);
    }
}
