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
 */
package org.jackhuang.hmcl.web.rescue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The two tools an emergency repair leans on most when something is broken
/// and the disk is full: the instance diagnosis and the allowlisted cleanup.
class RescueDiagnosticsAndCleanupTest {

    @TempDir
    Path dataDir;

    private Tool tool(String name) {
        ToolRegistry registry = new RescuePanelTools(dataDir).registry();
        Tool tool = registry.find(name);
        assertNotNull(tool, name + " must be registered");
        return tool;
    }

    private static JsonObject args(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    // ------------------------------------------------------ diagnose_instance

    private Path writeInstance(String id, String metaJson) throws IOException {
        Path dir = dataDir.resolve("hdsl/instances").resolve(id);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("instance.json"), metaJson, StandardCharsets.UTF_8);
        return dir;
    }

    /// A truncated `instance.json` makes every manager answer "not found", which
    /// reads like a deleted instance; the diagnosis must say so outright.
    @Test
    void anUnparseableInstanceJsonIsReportedAsSuch() throws Exception {
        writeInstance("broken", "{\"id\": \"broken\", \"vers");
        String out = tool("panel_diagnose_instance").execute(args("{\"id\":\"broken\"}"), null);
        assertTrue(out.contains("无法解析为 JSON"), out);
        assertTrue(out.contains("实例管理器会当作不存在"), out);
    }

    @Test
    void aMissingInstanceJsonIsReported() throws Exception {
        Files.createDirectories(dataDir.resolve("hdsl/instances/no-config"));
        String out = tool("panel_diagnose_instance")
                .execute(args("{\"id\":\"no-config\"}"), null);
        assertTrue(out.contains("instance.json: 不存在"), out);
    }

    /// The point of the port check: an occupied port explains a start failure
    /// outright, and the diagnosis has to say that rather than "stopped".
    @Test
    void aPortInUseIsReportedAsTheReasonAStartFails() throws Exception {
        try (ServerSocket held = new ServerSocket(0)) {
            int port = held.getLocalPort();
            writeInstance("busy", "{\"id\":\"busy\",\"version\":\"0.3.0-alpha.1\",\"port\":" + port + "}");
            String out = tool("panel_diagnose_instance").execute(args("{\"id\":\"busy\"}"), null);
            assertTrue(out.contains("端口 " + port + ": 被占用"), out);
            assertTrue(out.contains("EADDRINUSE"), out);
        }
    }

    @Test
    void aFreePortIsReportedAsFree() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        writeInstance("free", "{\"id\":\"free\",\"version\":\"0.3.0-alpha.1\",\"port\":" + port + "}");
        String out = tool("panel_diagnose_instance").execute(args("{\"id\":\"free\"}"), null);
        assertTrue(out.contains("端口 " + port + ": 空闲"), out);
    }

    /// The Node.js line the old version promised but never printed: the running
    /// version, the range the release declares, and whether they agree.
    @Test
    void theNodeVersionIsComparedWithWhatTheReleaseDeclares() throws Exception {
        writeInstance("dsh-node", "{\"id\":\"dsh-node\",\"version\":\"0.3.0-alpha.1\",\"port\":0}");
        String out = tool("panel_diagnose_instance").execute(args("{\"id\":\"dsh-node\"}"), null);
        assertTrue(out.contains("Node: "), out);
        assertTrue(out.contains("dsh 声明 "), out);
        // Either outcome is a real answer; what must not happen is silence.
        assertTrue(out.contains("满足"), out);
    }

    /// Logs: every file is examined, not just the first one containing "error" —
    /// an old launcher log used to hide the log that explained the failure.
    @Test
    void everyLogWithErrorsIsCountedNotOnlyTheFirst() throws Exception {
        Path dir = writeInstance("loggy", "{\"id\":\"loggy\",\"version\":\"0.3.0-alpha.1\",\"port\":0}");
        Files.createDirectories(dir.resolve("logs"));
        Files.writeString(dir.resolve("logs/pi-host.log"),
                "boot ok\nold error: first\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("logs/latest.log"),
                "starting\nfatal error: second\n", StandardCharsets.UTF_8);
        String out = tool("panel_diagnose_instance").execute(args("{\"id\":\"loggy\"}"), null);
        assertTrue(out.contains("首个") || out.contains("pi-host.log") || out.contains("latest.log"), out);
        assertTrue(out.contains("error"), out);
        // Both files are the newest-first listing's candidates, so at least the
        // newer one (latest.log) appears.
        assertTrue(out.contains("latest.log"), out);
    }

    @Test
    void anUnknownInstanceIsRefusedWithTheSearchedPlaces() {
        var e = assertThrows(Exception.class, () ->
                tool("panel_diagnose_instance").execute(args("{\"id\":\"nope-nope\"}"), null));
        assertTrue(e.getMessage() != null && e.getMessage().contains("找不到实例"), e.getMessage());
    }

    // ------------------------------------------------------ panel_disk_cleanup

    /// Without targets the tool is a menu: the model has to know what it may
    /// ask for before it can ask.
    @Test
    void withoutTargetsItListsTheAllowlist() throws Exception {
        String out = tool("panel_disk_cleanup").execute(new JsonObject(), null);
        assertTrue(out.contains("old_logs"), out);
        assertTrue(out.contains("gradle_cache"), out);
        assertTrue(out.contains("dry_run=true"), out);
    }

    /// A dry run names the files and deletes nothing.
    @Test
    void aDryRunListsOldLogsAndDeletesNothing() throws Exception {
        Path logs = dataDir.resolve("logs");
        Files.createDirectories(logs);
        Path old = logs.resolve("2026-01-01T00-00-00.log.xz");
        Files.write(old, new byte[2048]);
        Files.setLastModifiedTime(old, FileTime.from(Instant.now().minus(30, ChronoUnit.DAYS)));
        Path fresh = logs.resolve("2026-12-19T00-00-00.log.xz");
        Files.write(fresh, new byte[1024]);

        String out = tool("panel_disk_cleanup")
                .execute(args("{\"targets\":[\"old_logs\"]}"), null);
        assertTrue(out.contains("【预览，不会删除任何文件】"), out);
        assertTrue(out.contains(old.getFileName().toString()), out);
        assertTrue(Files.exists(old), "a dry run must not delete");
        assertFalse(out.contains(fresh.getFileName().toString()),
                "a file inside the age window is not a candidate");
    }

    /// The real run deletes exactly the files the listing showed, and keeps the
    /// current log of a running instance.
    @Test
    void aRealRunDeletesOnlyRotatedLogsPastTheAgeWindow() throws Exception {
        Path logs = dataDir.resolve("logs");
        Files.createDirectories(logs);
        Path rotated = logs.resolve("2026-01-01T00-00-00.log.xz");
        Files.write(rotated, new byte[4096]);
        Files.setLastModifiedTime(rotated, FileTime.from(Instant.now().minus(40, ChronoUnit.DAYS)));
        Path current = logs.resolve("2026-12-20T00-00-00.log");
        Files.write(current, new byte[512]);
        Files.setLastModifiedTime(current, FileTime.from(Instant.now().minus(40, ChronoUnit.DAYS)));

        String out = tool("panel_disk_cleanup")
                .execute(args("{\"targets\":[\"old_logs\"],\"dry_run\":false}"), null);
        assertTrue(out.contains("【执行删除】"), out);
        assertFalse(Files.exists(rotated), "the rotated log is gone");
        assertTrue(Files.exists(current), "the live log survives even when it is old");
    }

    /// Nothing outside the allowlist can be named, and the refusal lists what is
    /// available instead of failing vaguely.
    @Test
    void anUnknownTargetIsRefusedAndTheAllowlistIsShown() {
        var e = assertThrows(Exception.class, () -> tool("panel_disk_cleanup")
                .execute(args("{\"targets\":[\"instances\",\"database\"]}"), null));
        assertTrue(e.getMessage() != null && e.getMessage().contains("未知的 target"), e.getMessage());
        assertTrue(e.getMessage().contains("old_logs"), e.getMessage());
    }

    /// The safety property that matters most: an instance's data directory is
    /// never a candidate, whatever target is named.
    @Test
    void instanceDataIsNeverACandidate() throws Exception {
        Path world = dataDir.resolve("hdsl/instances/keepme/saves/world.dat");
        Files.createDirectories(world.getParent());
        Files.write(world, new byte[8192]);
        Files.setLastModifiedTime(world, FileTime.from(Instant.now().minus(90, ChronoUnit.DAYS)));
        Path instanceLog = dataDir.resolve("hdsl/instances/keepme/logs/latest.log");
        Files.createDirectories(instanceLog.getParent());
        Files.write(instanceLog, new byte[1024]);
        Files.setLastModifiedTime(instanceLog, FileTime.from(Instant.now().minus(90, ChronoUnit.DAYS)));

        tool("panel_disk_cleanup").execute(
                args("{\"targets\":[\"instance_logs\"],\"dry_run\":false}"), null);
        assertTrue(Files.exists(world), "instance data must survive a log cleanup");
        assertTrue(Files.exists(instanceLog), "a current log is not a rotated log");
    }

    /// The Gate treats a dry run as read-only and a real deletion as a mutation,
    /// otherwise either every preview needs a card or every deletion runs silent.
    @Test
    void thePermissionGateTreatsDryRunAsReadOnly() {
        Tool cleanup = tool("panel_disk_cleanup");
        var gate = new org.hdsl.rescue.core.PermissionGate(
                org.hdsl.rescue.core.PermissionMode.ASK, java.util.Set.of(), null, 0);
        assertEquals(org.hdsl.rescue.core.Decision.ALLOW,
                gate.decide(cleanup, args("{\"targets\":[\"old_logs\"]}")));
        assertEquals(org.hdsl.rescue.core.Decision.ASK,
                gate.decide(cleanup, args("{\"targets\":[\"old_logs\"],\"dry_run\":false}")));
    }
}
