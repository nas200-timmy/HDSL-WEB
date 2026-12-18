/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.core;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/// The permission gate: hard blocks win over every mode, scopes gate panel
/// tools, and the mode decides the rest.
class PermissionGateTest {

    @TempDir
    Path workspace;

    private Tool readTool() {
        return stub("Read", false);
    }

    private Tool writeTool() {
        return stub("Write", true);
    }

    private Tool commandTool() {
        return stub("Bash", true);
    }

    private Tool instanceTool() {
        return stub("panel_instance_action", true);
    }

    private static Tool stub(String name, boolean mutates) {
        return new Tool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return name;
            }

            @Override
            public JsonObject parametersSchema() {
                return new JsonObject();
            }

            @Override
            public boolean mutates() {
                return mutates;
            }

            @Override
            public String execute(JsonObject args, ToolContext ctx) {
                return "ok";
            }
        };
    }

    private static JsonObject args(String... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            o.addProperty(kv[i], kv[i + 1]);
        }
        return o;
    }

    @Test
    void readOnlyAlwaysAllowsInEveryMode() {
        for (PermissionMode mode : PermissionMode.values()) {
            PermissionGate gate = new PermissionGate(mode, Set.of(), null, 0);
            assertEquals(Decision.ALLOW, gate.decide(readTool(), args("path", "a.txt")));
        }
    }

    @Test
    void secretFilesAreHardBlockedEvenInYolo() {
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0);
        assertEquals(Decision.DENY, gate.decide(readTool(), args("path", "/data/.env")));
        assertEquals(Decision.DENY, gate.decide(readTool(), args("path", "/root/.ssh/id_rsa")));
        assertEquals(Decision.DENY, gate.decide(writeTool(), args("path", "/data/server.yaml")));
        assertNotNull(gate.refusalReason(readTool(), args("path", "/data/.env")));
    }

    @Test
    void destructiveCommandsAreHardBlockedEvenInYolo() {
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0);
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "rm -rf /")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "shutdown -h now")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "sudo poweroff")));
    }

    @Test
    void recursiveRmIsBlockedOnlyForWholeTreeTargets() {
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0);
        // A subdirectory under /data is an ordinary mutation, not a self-destruct.
        assertEquals(Decision.ALLOW, gate.decide(commandTool(), args("command", "rm -rf /data/kimi-code")));
        assertEquals(Decision.ALLOW, gate.decide(commandTool(), args("command", "rm -rf build")));
        // Whole-tree targets stay blocked in every mode.
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "rm -rf /")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "rm -rf /*")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "rm -rf ~")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "rm -rf /data")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "rm -rf /data/")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "rm -rf /data/*")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "cd / && rm -rf /app")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "rm -r -f /etc")));
    }

    @Test
    void readingTheRunningJarIsAllowedButWritingItIsBlocked() {
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(),
                Path.of("/app/hdsl-web.jar"), 0);
        assertEquals(Decision.ALLOW, gate.decide(commandTool(),
                args("command", "stat -c '%y %s' /app/hdsl-web.jar 2>&1 | head")));
        assertEquals(Decision.ALLOW, gate.decide(commandTool(),
                args("command", "unzip -l /app/hdsl-web.jar 2>/dev/null | grep -i rescue")));
        assertEquals(Decision.ALLOW, gate.decide(commandTool(),
                args("command", "sha256sum /app/hdsl-web.jar")));
        assertEquals(Decision.DENY, gate.decide(commandTool(),
                args("command", "echo bad > /app/hdsl-web.jar")));
        assertEquals(Decision.DENY, gate.decide(commandTool(),
                args("command", "rm -f /app/hdsl-web.jar")));
        assertEquals(Decision.DENY, gate.decide(commandTool(),
                args("command", "cp /tmp/x.jar /app/hdsl-web.jar")));
        assertEquals(Decision.DENY, gate.decide(commandTool(),
                args("command", "mv /tmp/x.jar /app/hdsl-web.jar")));
    }

    @Test
    void mentioningShutdownInAnArgumentIsNotABlock() {
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0);
        assertEquals(Decision.ALLOW, gate.decide(commandTool(), args("command", "grep -rn shutdown src")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "shutdown -h now")));
    }

    @Test
    void killingThePanelProcessIsHardBlocked() {
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 4321);
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "kill -9 4321")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "kill 4321")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "pkill -f hdsl-web.jar")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "pkill java")));
    }

    @Test
    void secretsAndPanelJarCannotBeReachedThroughAShell() {
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), Path.of("/app/hdsl-web.jar"), 4321);
        assertEquals(Decision.DENY, gate.decide(commandTool(),
                args("command", "cat /data/hdsl/launcher-settings.json")));
        assertEquals(Decision.DENY, gate.decide(commandTool(),
                args("command", "cat /data/server.yaml")));
        assertEquals(Decision.DENY, gate.decide(commandTool(),
                args("command", "echo bad > /app/hdsl-web.jar")));
        assertEquals(Decision.DENY, gate.decide(commandTool(),
                args("command", "rm -rf /data")));
    }

    @Test
    void secretReachedThroughASymlinkIsHardBlocked() throws Exception {
        Path link = workspace.resolve("notes.txt");
        Files.createSymbolicLink(link, workspace.resolve("launcher-settings.json"));
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0, workspace);
        assertEquals(Decision.DENY, gate.decide(readTool(), args("path", "notes.txt")));
    }

    @Test
    void killingSomethingElseIsFineInYolo() {
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 4321);
        assertEquals(Decision.ALLOW, gate.decide(commandTool(), args("command", "kill -9 9999")));
    }

    @Test
    void thePanelJarIsHardBlocked() {
        Path jar = workspace.resolve("hdsl-web.jar");
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), jar, 0);
        assertEquals(Decision.DENY, gate.decide(writeTool(), args("path", jar.toString())));
    }

    @Test
    void askWhenNeededOnlyStopsCriticalCommands() {
        PermissionGate gate = new PermissionGate(PermissionMode.AUTO_EDIT, Set.of(), null, 0);
        assertEquals(Decision.ALLOW, gate.decide(commandTool(), args("command", "ls")));
        assertEquals(Decision.ALLOW, gate.decide(writeTool(), args("path", "a.txt")));
        assertEquals(Decision.ASK, gate.decide(commandTool(), args("command", "rm -rf build")));
        assertEquals(Decision.ASK, gate.decide(commandTool(), args("command", "sudo apt update")));
        assertEquals(Decision.ASK, gate.decide(commandTool(), args("command", "git reset --hard")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "cat /data/auth/users.json")));
    }

    @Test
    void yoloNeverAsksForMutatingTools() {
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0);
        assertEquals(Decision.ALLOW, gate.decide(commandTool(), args("command", "rm -rf build")));
        assertEquals(Decision.ALLOW, gate.decide(writeTool(), args("path", "a.txt")));
        // hard blocks still hold even in YOLO
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "rm -rf /")));
    }

    @Test
    void passwordHashFilesAreHardBlocked() {
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0);
        assertEquals(Decision.DENY, gate.decide(readTool(), args("path", "/data/auth/users.json")));
        assertEquals(Decision.DENY, gate.decide(writeTool(), args("path", "/data/auth/developer.json")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "cat /data/auth/users.json")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "echo x > /etc/shadow")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "usermod -p x root")));
    }

    @Test
    void modeDecidesMutation() {
        PermissionGate ask = new PermissionGate(PermissionMode.ASK, Set.of(), null, 0);
        assertEquals(Decision.ASK, ask.decide(writeTool(), args("path", "a.txt")));
        assertEquals(Decision.ALLOW, ask.decide(commandTool(), args("command", "ls")));
        assertEquals(Decision.ASK, ask.decide(commandTool(), args("command", "touch a.txt")));

        PermissionGate autoEdit = new PermissionGate(PermissionMode.AUTO_EDIT, Set.of(), null, 0);
        assertEquals(Decision.ALLOW, autoEdit.decide(writeTool(), args("path", "a.txt")));
        assertEquals(Decision.ALLOW, autoEdit.decide(commandTool(), args("command", "ls")));

        assertEquals(Decision.ALLOW, ask.decide(commandTool(), args("command", "git status")));
        assertEquals(Decision.ASK, ask.decide(commandTool(), args("command", "git push origin main")));

        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0);
        assertEquals(Decision.ALLOW, yolo.decide(commandTool(), args("command", "ls")));
    }

    @Test
    void instanceActionNeedsTheScopeUntilElevated() {
        PermissionGate plain = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0);
        assertEquals(Decision.DENY, plain.decide(instanceTool(), args("action", "stop")));
        assertNotNull(plain.refusalReason(instanceTool(), args("action", "stop")));

        PermissionGate elevated = new PermissionGate(PermissionMode.YOLO, Set.of("instances:manage"), null, 0);
        assertEquals(Decision.ALLOW, elevated.decide(instanceTool(), args("action", "stop")));
    }

    @Test
    void noReasonWhenAllowed() {
        PermissionGate gate = new PermissionGate(PermissionMode.ASK, Set.of(), null, 0);
        assertNull(gate.refusalReason(readTool(), args("path", "a.txt")));
    }

    /// The `Git` tool is one call name with many actions: the gate must read
    /// the action, not the static `mutates()` flag. Read-only actions run free,
    /// commit asks only in ASK mode, and reset/checkout/push still ask in
    /// "ask when needed" — the same split the shell policy applies to git.
    @Test
    void gitToolMutatesPerAction() {
        Tool git = stub("Git", true);
        PermissionGate ask = new PermissionGate(PermissionMode.ASK, Set.of(), null, 0, workspace);
        assertEquals(Decision.ALLOW, ask.decide(git, args("action", "status")));
        assertEquals(Decision.ALLOW, ask.decide(git, args("action", "diff")));
        assertEquals(Decision.ALLOW, ask.decide(git, args("action", "log")));
        assertEquals(Decision.ALLOW, ask.decide(git, args("action", "branch")));
        assertEquals(Decision.ASK, ask.decide(git, args("action", "commit")));
        assertEquals(Decision.ASK, ask.decide(git, args("action", "add")));
        assertEquals(Decision.ASK, ask.decide(git, args("action", "branch", "name", "feature")));

        PermissionGate autoEdit = new PermissionGate(PermissionMode.AUTO_EDIT, Set.of(), null, 0, workspace);
        assertEquals(Decision.ALLOW, autoEdit.decide(git, args("action", "commit")));
        assertEquals(Decision.ALLOW, autoEdit.decide(git, args("action", "add")));
        assertEquals(Decision.ASK, autoEdit.decide(git, args("action", "reset", "ref", "HEAD~1")));
        assertEquals(Decision.ASK, autoEdit.decide(git, args("action", "push")));
        assertEquals(Decision.ASK, autoEdit.decide(git, args("action", "checkout", "ref", "main")));

        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0, workspace);
        assertEquals(Decision.ALLOW, yolo.decide(git, args("action", "reset", "ref", "HEAD~1")));
    }

    @Test
    void gitAddOfASecretPathIsHardBlockedInEveryMode() {
        Tool git = stub("Git", true);
        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0, workspace);
        assertEquals(Decision.DENY, yolo.decide(git, args("action", "add", "path", "server.yaml")));
        assertEquals(Decision.DENY, yolo.decide(git, args("action", "add", "path", "auth/users.json")));
        assertNotNull(yolo.refusalReason(git, args("action", "add", "path", "server.yaml")));
        // diff/log on a secret path would read its content, so they are blocked
        // by the same rule as Read and `cat` — not only `add`.
        assertEquals(Decision.DENY, yolo.decide(git, args("action", "diff", "path", "server.yaml")));
        assertEquals(Decision.DENY, yolo.decide(git, args("action", "log", "path", "config/.env")));
        // Staging the whole repository names no path, so it stays allowed.
        assertEquals(Decision.ALLOW, yolo.decide(git, args("action", "add")));
        // Commit itself is not a path read.
        assertEquals(Decision.ALLOW, yolo.decide(git, args("action", "commit")));
        assertEquals(Decision.ALLOW, yolo.decide(git, args("action", "which")));
    }
}
