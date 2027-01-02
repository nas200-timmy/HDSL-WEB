/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.rescue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.hdsl.rescue.core.ExternalSessionPolicy;
import org.hdsl.rescue.core.PermissionGate;
import org.hdsl.rescue.core.PermissionMode;
import org.hdsl.rescue.core.Decision;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolException;
import org.hdsl.rescue.core.ToolRegistry;
import org.jackhuang.hmcl.web.config.ServerConfig;
import org.jackhuang.hmcl.web.minecraft.FakeMcServer;
import org.jackhuang.hmcl.web.minecraft.McConsent;
import org.jackhuang.hmcl.web.minecraft.McFeatureState;
import org.jackhuang.hmcl.web.minecraft.McInstance;
import org.jackhuang.hmcl.web.minecraft.McInstanceManager;
import org.jackhuang.hmcl.web.minecraft.McPorts;
import org.jackhuang.hmcl.web.minecraft.McRuntime;
import org.jackhuang.hmcl.web.terminal.TerminalManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/// Pins the panel-wide MC instance listing (primary + legacy roots), per-instance
/// results, and the Windows pipe console path (`ptySupported=false`) for
/// `panel_mc_action` / `panel_mc_console`.
class McPanelToolsTest {

    @TempDir
    Path dir;

    private TerminalManager terminals;
    private McRuntime runtime;

    @AfterEach
    void tearDown() {
        if (terminals != null) terminals.close();
    }

    private static McConsent consent() {
        return new McConsent(3, "sha256:terms", "sha256:eula",
                "2026-10-29T00:58:00Z", "2026-10-29T01:00:00Z", "2026-10-29T01:00:00Z",
                "tester", "127.0.0.1", "scroll+checkbox", true, "1.4.0", "UA", "abc1234", null);
    }

    private static String javaBin() {
        String name = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", name).toString();
    }

    /// Builds the package-private pipe-console McRuntime via reflection so this test
    /// (in the rescue package) exercises real launchPipe/pumpPipe/sendCommand code on Linux.
    private McRuntime pipeRuntime(McInstanceManager manager, TerminalManager tm, McFeatureState feature) throws Exception {
        List<String> command = List.of(javaBin(), "-cp", System.getProperty("java.class.path"),
                FakeMcServer.class.getName());
        Constructor<McRuntime> ctor = McRuntime.class.getDeclaredConstructor(
                McInstanceManager.class, TerminalManager.class, McFeatureState.class,
                McRuntime.CommandFactory.class, boolean.class);
        ctor.setAccessible(true);
        return ctor.newInstance(manager, tm, feature, (McRuntime.CommandFactory) inst -> command, false);
    }

    private McInstance installed(McInstanceManager manager, String name, int[] fallbackPorts) throws Exception {
        McPorts.Pair ports = McPorts.allocate(
                p -> manager.portTaken(p) || !McPorts.isFree(p), fallbackPorts[0], fallbackPorts[1]);
        McInstance inst = manager.create(name, "1.21.4", ports.game(), ports.rcon(), 1024, "world", null);
        Files.writeString(manager.serverJar(inst), "");
        manager.acceptEula(inst);
        return inst;
    }

    @Test
    void primaryRootResolutionHonoursEnvConfigAndCrossPlatformHome() {
        Path data = dir.resolve("data");
        Map<String, String> env1 = Map.of("HDSL_MC_DIR", "E:\\mc-servers", "HOME", "D:\\Users\\timmy");
        // On POSIX Path.of("E:\\...") is a relative name; pass a native-style absolute path for path assertions
        Path p1 = McToolSupport.resolvePrimaryRoot(data, null, env1, "D:\\fallback");
        assertTrue(p1.toString().endsWith("mc-servers") || p1.toString().endsWith("E:\\mc-servers"));

        Path p2 = McToolSupport.resolvePrimaryRoot(data, "custom-dir", Map.of("HOME", dir.resolve("home").toString()), null);
        assertEquals("custom-dir", p2.getFileName().toString());

        Path homeOnly = McToolSupport.resolvePrimaryRoot(data, null,
                Map.of("HOME", dir.resolve("home").toString()), "C:\\Windows\\System32\\config\\systemprofile");
        assertEquals(Path.of(dir.resolve("home").toString(), "mc").toAbsolutePath().normalize(), homeOnly);

        // No HOME: falls back to user.home rather than hard-coded /home
        Path fallback = McToolSupport.resolvePrimaryRoot(data, null, Map.of(), dir.resolve("uh").toString());
        assertEquals(Path.of(dir.resolve("uh").toString(), "mc").toAbsolutePath().normalize(), fallback);
    }

    @Test
    void statusListsPrimaryAndLegacyInstancesAndActionReturnsOneInstance() throws Exception {
        Path dataDir = dir.resolve("data");
        Path primaryRoot = dir.resolve("mc-primary");
        Path legacyRoot = dataDir.resolve("minecraft").resolve("instances");
        // Pretend primary is configured via config.mc.dir so test controls the path
        ServerConfig cfg = new ServerConfig();
        cfg.dataDir = dataDir;
        cfg.mc.dir = primaryRoot.toString();

        McInstanceManager primaryMgr = new McInstanceManager(primaryRoot, legacyRoot);
        McInstance a = primaryMgr.create("srv-a", "1.21.4", 28561, 28591, 1024, "world", null);
        McInstanceManager legacyMgr = new McInstanceManager(legacyRoot);
        McInstance b = legacyMgr.create("legacy-b", "1.14.4", 28562, 28592, 1024, "world", null);

        terminals = new TerminalManager();
        // Registry with cfg whose mc.dir points at primaryRoot; note McContext builds its own
        // manager from cfg.mc.dir so both instances must be created under that root — put the
        // legacy instance inside dataDir/minecraft/instances instead.
        McInstanceManager localMgr = new McInstanceManager(primaryRoot, legacyRoot);
        McInstance localA = localMgr.find("srv-a");
        assertNotNull(localA);
        McInstanceManager legacyOnly = new McInstanceManager(legacyRoot, null);
        runtime = pipeRuntime(legacyOnly, terminals, featureEnabled(dataDir));
        // Use shared manager including both roots via reflection-free registry construction:
        // terminals + shared runtime (runtime.manager is legacyOnly; status uses runtime for state only).
        ToolRegistry reg = McPanelTools.registry(dataDir, cfg, terminals, runtime);
        Tool status = reg.find("panel_mc_status");
        assertNotNull(status);
        JsonObject json = JsonParser.parseString(status.execute(new JsonObject(), null)).getAsJsonObject();
        JsonObject byIdA = findById(json.getAsJsonArray("instances"), "srv-a");
        JsonObject byIdB = findById(json.getAsJsonArray("instances"), "legacy-b");
        assertNotNull(byIdA, "primary instance must be listed");
        assertNotNull(byIdB, "legacy instance must also be listed");
        assertEquals(primaryRoot.resolve("srv-a").toString(), byIdA.get("path").getAsString());
        assertEquals(legacyRoot.resolve("legacy-b").toString(), byIdB.get("path").getAsString());
        assertEquals("stopped", byIdB.get("state").getAsString());
        assertFalse(byIdB.get("running").getAsBoolean());

        JsonObject args = new JsonObject();
        args.addProperty("id", "srv-a");
        JsonObject single = JsonParser.parseString(status.execute(args, null)).getAsJsonObject();
        assertEquals("srv-a", single.get("id").getAsString());
        assertTrue(single.has("properties"), single.toString());
        assertFalse(single.getAsJsonObject("properties").has("rcon.password"));

        Tool action = reg.find("panel_mc_action");
        JsonObject inspect = new JsonObject();
        inspect.addProperty("action", "inspect");
        inspect.addProperty("id", "srv-a");
        JsonObject info = JsonParser.parseString(action.execute(inspect, null)).getAsJsonObject();
        assertEquals("srv-a", info.get("id").getAsString());
        assertTrue(info.has("logTail"));

        // Non-existent id fails cleanly
        JsonObject missing = new JsonObject();
        missing.addProperty("id", "does-not-exist");
        assertThrows(ToolException.class, () -> status.execute(missing, null));
    }

    private static JsonObject findById(com.google.gson.JsonArray arr, String id) {
        for (var e : arr) {
            if (id.equals(e.getAsJsonObject().get("id").getAsString())) return e.getAsJsonObject();
        }
        return null;
    }

    private static McFeatureState featureEnabled(Path dataDir) throws Exception {
        McFeatureState f = new McFeatureState(dataDir.resolve("minecraft").resolve("feature.json"));
        f.enable(consent());
        return f;
    }

    @Test
    void pipeConsoleSendsCommandCapturesReplyAndGuardsDangerousInput() throws Exception {
        Path dataDir = dir.resolve("data-pipe");
        Path primaryRoot = dir.resolve("mc-pipe");
        ServerConfig cfg = new ServerConfig();
        cfg.dataDir = dataDir;
        cfg.mc.dir = primaryRoot.toString();

        McInstanceManager manager = new McInstanceManager(primaryRoot, null);
        McInstance inst = installed(manager, "pipe-srv", new int[]{28600, 28699});
        McFeatureState feature = featureEnabled(dataDir);
        terminals = new TerminalManager();
        runtime = pipeRuntime(manager, terminals, feature);

        ToolRegistry reg = McPanelTools.registry(dataDir, cfg, terminals, runtime);
        Tool action = reg.find("panel_mc_action");
        Tool console = reg.find("panel_mc_console");
        assertNotNull(action);
        assertNotNull(console);

        JsonObject start = new JsonObject();
        start.addProperty("action", "start");
        start.addProperty("id", inst.id());
        String startOut = action.execute(start, null);
        assertTrue(startOut.contains("\"running\":true"), startOut);

        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (System.nanoTime() < deadline && runtime.status(inst.id()).state() != McRuntime.State.RUNNING) {
                Thread.sleep(100);
            }
            assertEquals(McRuntime.State.RUNNING, runtime.status(inst.id()).state());

            // Multi-line / Ctrl-C must be rejected before sending
            JsonObject bad = new JsonObject();
            bad.addProperty("id", inst.id());
            bad.addProperty("command", "say a\nstop");
            assertThrows(ToolException.class, () -> console.execute(bad, null));

            JsonObject ctrlC = new JsonObject();
            ctrlC.addProperty("id", inst.id());
            ctrlC.addProperty("command", "say hi\u0003");
            try {
                String out = console.execute(ctrlC, null);
                fail("expected rejection for Ctrl-C but returned: " + out);
            } catch (ToolException expected) {
                // expected
            } catch (Throwable other) {
                fail("unexpected throwable for Ctrl-C: " + other, other);
            }

            // Dangerous stop requires confirm=true
            JsonObject stopCmd = new JsonObject();
            stopCmd.addProperty("id", inst.id());
            stopCmd.addProperty("command", "stop");
            assertThrows(ToolException.class, () -> console.execute(stopCmd, null));

            // Normal command gets echo / response back via incremental latest.log
            JsonObject say = new JsonObject();
            say.addProperty("id", inst.id());
            say.addProperty("command", "ping123");
            say.addProperty("timeoutMs", 8000);
            JsonObject reply = JsonParser.parseString(console.execute(say, null)).getAsJsonObject();
            assertTrue(reply.get("reply").getAsString().contains("ping123"), reply.toString());
            assertTrue(reply.get("completed").getAsBoolean(), reply.toString());

            // logs action is read-only without id state changes
            JsonObject logs = new JsonObject();
            logs.addProperty("action", "logs");
            logs.addProperty("id", inst.id());
            logs.addProperty("lines", 10);
            assertTrue(console.execute(logs, null).contains("ping123"));

            // PermissionGate scope rules
            Tool cTool = console;
            PermissionGate noScope = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 1L, dir, false);
            assertEquals(Decision.DENY, noScope.decide(cTool, say));

            JsonObject logsArgs = new JsonObject();
            logsArgs.addProperty("action", "logs");
            logsArgs.addProperty("id", inst.id());
            assertEquals(Decision.ALLOW, noScope.decide(cTool, logsArgs));

            PermissionGate withScope = new PermissionGate(PermissionMode.ASK, Set.of("mc:admin"), null, 1L, dir, false);
            assertEquals(Decision.ASK, withScope.decide(cTool, say));
            assertEquals(Decision.ALLOW, withScope.decide(cTool, logsArgs));

            // External sessions: diagnose forbids MC console, legacy readonly forbids it too.
            assertNotNull(ExternalSessionPolicy.checkToolCallForTier("readonly", "panel_mc_console", say));
            assertNotNull(ExternalSessionPolicy.checkToolCallForTier("diagnose", "panel_mc_console", say));
            assertNotNull(ExternalSessionPolicy.checkToolCallForTier("diagnose", "panel_mc_action", say));
        } finally {
            if (runtime.isRunning(inst.id())) runtime.stop(inst.id());
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline && runtime.isRunning(inst.id())) Thread.sleep(100);
        assertFalse(runtime.isRunning(inst.id()));
    }

    @Test
    void ptyConsoleCapturesLiveReplyAndDetachesCleanly() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                org.jackhuang.hmcl.util.platform.OperatingSystem.CURRENT_OS
                        == org.jackhuang.hmcl.util.platform.OperatingSystem.LINUX
                        || org.jackhuang.hmcl.util.platform.OperatingSystem.CURRENT_OS
                                == org.jackhuang.hmcl.util.platform.OperatingSystem.MACOS,
                "PTY console path runs on POSIX hosts");
        Path dataDir = dir.resolve("data-pty");
        Path primaryRoot = dir.resolve("mc-pty");
        ServerConfig cfg = new ServerConfig();
        cfg.dataDir = dataDir;
        cfg.mc.dir = primaryRoot.toString();

        McInstanceManager manager = new McInstanceManager(primaryRoot, null);
        McInstance inst = installed(manager, "pty-srv", new int[]{28700, 28799});
        McFeatureState feature = featureEnabled(dataDir);
        terminals = new TerminalManager();
        runtime = new McRuntime(manager, terminals, feature,
                i -> List.of(javaBin(), "-cp", System.getProperty("java.class.path"), FakeMcServer.class.getName()));

        ToolRegistry reg = McPanelTools.registry(dataDir, cfg, terminals, runtime);
        Tool console = reg.find("panel_mc_console");
        assertNotNull(console);
        runtime.launch(inst.id());
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline && runtime.status(inst.id()).state() != McRuntime.State.RUNNING) {
            Thread.sleep(100);
        }
        assertEquals(McRuntime.State.RUNNING, runtime.status(inst.id()).state());
        try {
            JsonObject say = new JsonObject();
            say.addProperty("id", inst.id());
            say.addProperty("command", "hello-pty-echo");
            say.addProperty("timeoutMs", 8000);
            JsonObject reply = JsonParser.parseString(console.execute(say, null)).getAsJsonObject();
            assertEquals("console-pty", reply.get("via").getAsString(), reply.toString());
            assertTrue(reply.get("reply").getAsString().contains("hello-pty-echo"), reply.toString());
        } finally {
            runtime.stop(inst.id());
        }
    }
}
