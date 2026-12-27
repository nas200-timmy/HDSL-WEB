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
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    /// "必要时询问" matches kimi code's Ask When Needed: ordinary commands and
    /// edits run freely; only the statically dangerous commands still ask
    /// (sudo apt update / git reset / git push / chmod / kill are NOT dangerous).
    @Test
    void askWhenNeededOnlyStopsCriticalCommands() {
        PermissionGate gate = new PermissionGate(PermissionMode.AUTO_EDIT, Set.of(), null, 0, workspace);
        assertEquals(Decision.ALLOW, gate.decide(commandTool(), args("command", "ls")));
        assertEquals(Decision.ALLOW, gate.decide(writeTool(), args("path", "a.txt")));
        assertEquals(Decision.ASK, gate.decide(commandTool(), args("command", "rm -rf build")));
        assertEquals(Decision.ASK, gate.decide(commandTool(), args("command", "sudo rm -rf build")));
        assertEquals(Decision.ASK, gate.decide(commandTool(), args("command", "systemctl poweroff")));
        assertEquals(Decision.ALLOW, gate.decide(commandTool(), args("command", "dd if=/dev/zero of=/tmp/disk.img")));
        // Writing to a raw block device (dd of=/dev/sda) is a hard block in every mode now.
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "dd of=/dev/sda")));
        // Our own life-line hard blocks still win over the guard (kimi code would ask).
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "shutdown -h now")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "rm -rf /data")));
        assertEquals(Decision.ALLOW, gate.decide(commandTool(), args("command", "sudo apt update")));
        assertEquals(Decision.ALLOW, gate.decide(commandTool(), args("command", "git reset --hard")));
        assertEquals(Decision.ALLOW, gate.decide(commandTool(), args("command", "git push origin main")));
        assertEquals(Decision.ALLOW, gate.decide(commandTool(), args("command", "chmod +x build.sh")));
        assertEquals(Decision.ALLOW, gate.decide(commandTool(), args("command", "kill 1234")));
        assertEquals(Decision.ALLOW, gate.decide(commandTool(), args("command", "rm -rf /tmp/build")));
        assertEquals(Decision.DENY, gate.decide(commandTool(), args("command", "cat /data/auth/users.json")));
    }

    /// The git-control-path guard: a file tool whose path names `.git` still
    /// asks in Always Ask and Ask When Needed; Never Ask approves it.
    @Test
    void gitControlPathAccessStillAsksUnlessNeverAsk() {
        for (PermissionMode mode : new PermissionMode[]{PermissionMode.ASK, PermissionMode.AUTO_EDIT}) {
            PermissionGate gate = new PermissionGate(mode, Set.of(), null, 0, workspace);
            assertEquals(Decision.ASK, gate.decide(writeTool(), args("path", ".git/config")), mode.name());
            assertEquals(Decision.ASK, gate.decide(readTool(), args("path", "repo/.git/HEAD")), mode.name());
            assertEquals(Decision.ASK, gate.decide(writeTool(), args("path", ".git")), mode.name());
        }
        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0, workspace);
        assertEquals(Decision.ALLOW, yolo.decide(writeTool(), args("path", ".git/config")));
        // A path that merely contains ".git" as a substring is not a control path.
        PermissionGate gate = new PermissionGate(PermissionMode.AUTO_EDIT, Set.of(), null, 0, workspace);
        assertEquals(Decision.ALLOW, gate.decide(writeTool(), args("path", "src/.github/x.yml")));
        assertEquals(Decision.ALLOW, gate.decide(writeTool(), args("path", "docs/git-notes.md")));
    }

    /// kimi code's git-cwd-write-approve: in Always Ask, Write/Edit whose
    /// target is inside the workspace runs without a card when the workspace
    /// is a git working tree — the edit is reversible with git.
    @Test
    void gitWorkTreeWriteApprovedInAlwaysAsk() throws Exception {
        PermissionGate plain = new PermissionGate(PermissionMode.ASK, Set.of(), null, 0, workspace);
        assertEquals(Decision.ASK, plain.decide(writeTool(), args("path", "src/a.ts")));

        Files.createDirectories(workspace.resolve(".git"));
        PermissionGate inGit = new PermissionGate(PermissionMode.ASK, Set.of(), null, 0, workspace);
        assertEquals(Decision.ALLOW, inGit.decide(writeTool(), args("path", "src/a.ts")));
        assertEquals(Decision.ALLOW, inGit.decide(stub("Edit", true), args("path", "src/a.ts")));
        // git control files still ask, and a path outside the workspace asks.
        assertEquals(Decision.ASK, inGit.decide(writeTool(), args("path", ".git/config")));
        assertEquals(Decision.ASK, inGit.decide(writeTool(), args("path", "/tmp/other/a.ts")));
        // Bash inside a git cwd still asks in Always Ask (kimi code: same).
        assertEquals(Decision.ASK, inGit.decide(commandTool(), args("command", "touch x")));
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
    /// mutating ones ask only in ASK mode, and in "ask when needed" every git
    /// action runs freely — kimi code's Ask When Needed only asks about the
    /// dangerous-command list, which has no git entries.
    @Test
    void gitToolMutatesPerAction() {
        Tool git = stub("Git", true);
        PermissionGate ask = new PermissionGate(PermissionMode.ASK, Set.of(), null, 0, workspace);
        assertEquals(Decision.ALLOW, ask.decide(git, args("action", "status")));
        assertEquals(Decision.ALLOW, ask.decide(git, args("action", "diff")));
        assertEquals(Decision.ALLOW, ask.decide(git, args("action", "log")));
        assertEquals(Decision.ALLOW, ask.decide(git, args("action", "show")));
        assertEquals(Decision.ALLOW, ask.decide(git, args("action", "ls-files")));
        assertEquals(Decision.ALLOW, ask.decide(git, args("action", "rev-parse")));
        assertEquals(Decision.ALLOW, ask.decide(git, args("action", "tag")));
        assertEquals(Decision.ALLOW, ask.decide(git, args("action", "remote")));
        assertEquals(Decision.ALLOW, ask.decide(git, args("action", "branch")));
        assertEquals(Decision.ALLOW, ask.decide(git, args("action", "stash", "op", "list")));
        assertEquals(Decision.ASK, ask.decide(git, args("action", "stash")));
        assertEquals(Decision.ASK, ask.decide(git, args("action", "stash", "op", "push")));
        assertEquals(Decision.ASK, ask.decide(git, args("action", "merge", "ref", "feature")));
        assertEquals(Decision.ASK, ask.decide(git, args("action", "rebase", "ref", "main")));
        assertEquals(Decision.ASK, ask.decide(git, args("action", "fetch")));
        assertEquals(Decision.ASK, ask.decide(git, args("action", "clone", "url", "https://example.com/r.git")));
        assertEquals(Decision.ASK, ask.decide(git, args("action", "pull")));
        assertEquals(Decision.ASK, ask.decide(git, args("action", "cherry-pick", "ref", "abc")));
        assertEquals(Decision.ASK, ask.decide(git, args("action", "rm", "path", "a.txt")));
        assertEquals(Decision.ASK, ask.decide(git, args("action", "mv", "from", "a.txt", "to", "b.txt")));
        assertEquals(Decision.ASK, ask.decide(git, args("action", "commit")));
        assertEquals(Decision.ASK, ask.decide(git, args("action", "add")));
        assertEquals(Decision.ASK, ask.decide(git, args("action", "branch", "name", "feature")));

        PermissionGate autoEdit = new PermissionGate(PermissionMode.AUTO_EDIT, Set.of(), null, 0, workspace);
        assertEquals(Decision.ALLOW, autoEdit.decide(git, args("action", "commit")));
        assertEquals(Decision.ALLOW, autoEdit.decide(git, args("action", "add")));
        assertEquals(Decision.ALLOW, autoEdit.decide(git, args("action", "reset", "ref", "HEAD~1")));
        assertEquals(Decision.ALLOW, autoEdit.decide(git, args("action", "push")));
        assertEquals(Decision.ALLOW, autoEdit.decide(git, args("action", "checkout", "ref", "main")));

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
        // rm/mv naming a secret path are blocked too (from/to are scanned).
        assertEquals(Decision.DENY, yolo.decide(git, args("action", "rm", "path", "server.yaml")));
        assertEquals(Decision.DENY, yolo.decide(git, args("action", "mv", "from", "server.yaml", "to", "x.yaml")));
        assertEquals(Decision.DENY, yolo.decide(git, args("action", "mv", "from", "a.txt", "to", "auth/users.json")));
        // Commit itself is not a path read.
        assertEquals(Decision.DENY, yolo.decide(git, args("action", "commit", "message_file", ".env")));
        assertEquals(Decision.DENY, yolo.decide(git, args("action", "commit", "message_file", "auth/users.json")));
        assertEquals(Decision.ALLOW, yolo.decide(git, args("action", "commit", "message_file", "COMMIT_MSG.txt")));
        assertEquals(Decision.ALLOW, yolo.decide(git, args("action", "commit")));
        assertEquals(Decision.ALLOW, yolo.decide(git, args("action", "which")));
    }

    /// `pkg` and `root_file` gate only their mutating actions: detection and
    /// reading are diagnostics (allowed even in always-ask), while installing,
    /// removing, updating, switching mirrors and writing files need the
    /// `root:system` scope and approval.
    @Test
    void rootToolsGateOnlyTheirMutatingActions() {
        Tool pkg = stub("pkg", true);
        Tool rootFile = stub("root_file", true);

        PermissionGate ask = new PermissionGate(PermissionMode.ASK, Set.of(), null, 0, workspace);
        for (String readAction : new String[]{"detect", "search", "info", "status", "verify", "sources_list"}) {
            assertEquals(Decision.ALLOW, ask.decide(pkg, args("action", readAction)),
                    "read-only pkg action should be free: " + readAction);
        }
        for (String readAction : new String[]{"read", "stat", "list_backups"}) {
            assertEquals(Decision.ALLOW, ask.decide(rootFile, args("action", readAction, "path", "/etc/hostname")),
                    "read-only root_file action should be free: " + readAction);
        }

        // Mutating without the scope is refused in every mode, even YOLO.
        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0, workspace);
        assertEquals(Decision.DENY, yolo.decide(pkg, args("action", "install")));
        assertEquals(Decision.DENY, yolo.decide(pkg, args("action", "update")));
        assertEquals(Decision.DENY, yolo.decide(pkg, args("action", "sources_set_mirror", "mirror", "x.example")));
        assertEquals(Decision.DENY, yolo.decide(rootFile, args("action", "write", "path", "/etc/hostname")));
        assertEquals(Decision.DENY, yolo.decide(rootFile, args("action", "restore")));
        assertNotNull(yolo.refusalReason(pkg, args("action", "install")));
        assertTrue(yolo.refusalReason(pkg, args("action", "install")).contains("root:system"));
        // Unknown actions err closed.
        assertEquals(Decision.DENY, yolo.decide(pkg, args("action", "whatever")));
    }

    @Test
    void elevatedRootScopeAsksInAskAndAutoEditButRunsFreeInYolo() {
        Set<String> scope = Set.of(RootPolicy.ROOT_SCOPE);
        Tool pkg = stub("pkg", true);
        Tool rootFile = stub("root_file", true);

        PermissionGate ask = new PermissionGate(PermissionMode.ASK, scope, null, 0, workspace);
        assertEquals(Decision.ASK, ask.decide(pkg, args("action", "install")));
        assertEquals(Decision.ASK, ask.decide(rootFile, args("action", "write", "path", "/etc/hostname")));

        // auto_edit still asks for root mutations: system changes cannot be
        // rolled back with git.
        PermissionGate autoEdit = new PermissionGate(PermissionMode.AUTO_EDIT, scope, null, 0, workspace);
        assertEquals(Decision.ASK, autoEdit.decide(pkg, args("action", "install")));
        assertEquals(Decision.ASK, autoEdit.decide(pkg, args("action", "sources_set_mirror")));
        assertEquals(Decision.ASK, autoEdit.decide(rootFile, args("action", "write", "path", "/etc/hostname")));
        // ...while read-only actions stay free.
        assertEquals(Decision.ALLOW, autoEdit.decide(pkg, args("action", "detect")));
        assertEquals(Decision.ALLOW, autoEdit.decide(rootFile, args("action", "read", "path", "/etc/hostname")));

        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, scope, null, 0, workspace);
        assertEquals(Decision.ALLOW, yolo.decide(pkg, args("action", "install")));
        assertEquals(Decision.ALLOW, yolo.decide(rootFile, args("action", "write", "path", "/etc/hostname")));
    }

    @Test
    void rootFileHardBlocksSurviveElevationAndYolo() {
        Set<String> scope = Set.of(RootPolicy.ROOT_SCOPE);
        Tool rootFile = stub("root_file", true);
        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, scope, null, 0, workspace);

        assertEquals(Decision.DENY, yolo.decide(rootFile, args("action", "write", "path", "/auth/users.json")));
        assertEquals(Decision.DENY, yolo.decide(rootFile, args("action", "read", "path", "/etc/shadow")));
        assertEquals(Decision.DENY, yolo.decide(rootFile, args("action", "read", "path", "/etc/gshadow")));
        assertEquals(Decision.DENY, yolo.decide(rootFile, args("action", "read", "path", "/data/server.yaml")));
        assertEquals(Decision.DENY, yolo.decide(rootFile, args("action", "write", "path", "/certs/panel.key")));
        assertEquals(Decision.DENY, yolo.decide(rootFile, args("action", "write", "path", "/proc/sysrq-trigger")));
        assertEquals(Decision.DENY, yolo.decide(rootFile, args("action", "read", "path", "/proc/self/environ")));
        assertEquals(Decision.DENY, yolo.decide(rootFile, args("action", "write", "path", "/sys/kernel/x")));
        assertEquals(Decision.DENY, yolo.decide(rootFile, args("action", "write", "path", "/dev/sda")));
        assertEquals(Decision.DENY, yolo.decide(rootFile, args("action", "write", "path", "relative/path")));
        // An ordinary system file is fine once elevated.
        assertEquals(Decision.ALLOW, yolo.decide(rootFile, args("action", "write", "path", "/etc/hostname")));
    }

    @Test
    void rootFilePathGuardAlsoBlocksThePanelJar(@TempDir Path dir) throws Exception {
        Path jar = Files.writeString(dir.resolve("hdsl-web.jar"), "jar");
        Tool rootFile = stub("root_file", true);
        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, Set.of(RootPolicy.ROOT_SCOPE), jar, 0, workspace);
        assertEquals(Decision.DENY, yolo.decide(rootFile, args("action", "write", "path", jar.toString())));
        // Writing elsewhere is still allowed.
        assertEquals(Decision.ALLOW, yolo.decide(rootFile, args("action", "write", "path", dir.resolve("other.conf").toString())));
    }

    @Test
    void httpRequestIsReadOnlyForGetHeadOptionsAndMutatingForWrites() {
        Tool http = stub("http_request", true);
        PermissionGate ask = new PermissionGate(PermissionMode.ASK, Set.of(), null, 0, workspace);
        assertEquals(Decision.ALLOW, ask.decide(http, args("method", "GET", "url", "http://127.0.0.1:3080/api/health")));
        assertEquals(Decision.ALLOW, ask.decide(http, args("method", "HEAD", "url", "http://127.0.0.1:3080/api/health")));
        assertEquals(Decision.ALLOW, ask.decide(http, args("method", "OPTIONS", "url", "http://127.0.0.1:3080/api/health")));
        assertEquals(Decision.ASK, ask.decide(http, args("method", "POST", "url", "http://127.0.0.1:3080/api/instances/x/stop")));
        assertEquals(Decision.ASK, ask.decide(http, args("method", "DELETE", "url", "http://127.0.0.1:3080/api/x")));
        // No developer scope is required for http_request itself: the panel's
        // own scope filter still checks the bearer token server-side.
        assertEquals(Decision.ALLOW, new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0, workspace)
                .decide(http, args("method", "POST", "url", "https://example.com/api")));
    }

    @Test
    void instanceStatusIsReadOnlyWithoutScopeButOtherActionsNeedInstancesManage() {
        Tool action = stub("panel_instance_action", true);
        PermissionGate ask = new PermissionGate(PermissionMode.ASK, Set.of(), null, 0, workspace);
        assertEquals(Decision.ALLOW, ask.decide(action, args("action", "status", "id", "abc")));
        // start/stop are refused without the instances:manage scope in every mode.
        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0, workspace);
        assertEquals(Decision.DENY, yolo.decide(action, args("action", "start", "id", "abc")));
        assertEquals(Decision.DENY, yolo.decide(action, args("action", "stop", "id", "abc")));
        PermissionGate elevated = new PermissionGate(PermissionMode.ASK, Set.of("instances:manage"), null, 0, workspace);
        assertEquals(Decision.ASK, elevated.decide(action, args("action", "start", "id", "abc")));
        assertEquals(Decision.ASK, elevated.decide(action, args("action", "stop", "id", "abc")));
    }

    /// Scopes are read live on every decision: revoking or letting the window
    /// expire mid-turn makes the very next call refuse, instead of the turn
    /// keeping the snapshot it was constructed with.
    @Test
    void scopesAreReadLiveSoRevocationAppliesMidTurn() {
        Tool action = stub("panel_instance_action", true);
        java.util.concurrent.atomic.AtomicReference<Set<String>> live =
                new java.util.concurrent.atomic.AtomicReference<>(Set.of("instances:manage"));
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, live::get,
                null, 0, workspace, false);
        assertEquals(Decision.ALLOW, gate.decide(action, args("action", "start", "id", "abc")));
        live.set(Set.of());
        assertEquals(Decision.DENY, gate.decide(action, args("action", "start", "id", "abc")));
        assertNotNull(gate.refusalReason(action, args("action", "start", "id", "abc")));
        assertEquals(Decision.ALLOW, gate.decide(action, args("action", "status", "id", "abc")),
                "status is read-only and needs no scope");
    }

    /// When the panel is root in a container but no usable setpriv exists, the
    /// uid split is gone: mutating tools and the root-only tools fail closed
    /// (refused outright), while read-only tools keep working.
    @Test
    void brokenUidIsolationFailsClosedForMutatingAndRootTools() {
        Tool bash = stub("Bash", true);
        Tool read = readTool();
        Tool pkg = stub("pkg", true);
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of("root:system"),
                null, 0, workspace, true);
        assertEquals(Decision.DENY, gate.decide(bash, args("command", "touch x")));
        assertEquals(Decision.DENY, gate.decide(writeTool(), args("path", "a.txt")));
        assertEquals(Decision.DENY, gate.decide(pkg, args("action", "search", "query", "x")));
        assertEquals(Decision.ALLOW, gate.decide(read, args("path", "a.txt")));
        assertEquals(Decision.ALLOW, gate.decide(bash, args("command", "ls")));
        assertNotNull(gate.refusalReason(bash, args("command", "touch x")));
        // With isolation working the ordinary policy applies again.
        PermissionGate healthy = new PermissionGate(PermissionMode.YOLO, Set.of("root:system"),
                null, 0, workspace, false);
        assertEquals(Decision.ALLOW, healthy.decide(bash, args("command", "touch x")));
    }

    /// Instance credentials (`home/.credentials.yaml`, `*.credentials`) are
    /// owned by the agent uid, so the kernel lets the agent read them — the
    /// hard block is what keeps them out of the model's context. Quoting the
    /// path (`au"th"`) must not bypass the check either.
    @Test
    void instanceCredentialsAndQuotedSecretPathsAreHardBlocked() {
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0, workspace);
        assertEquals(Decision.DENY, gate.decide(readTool(),
                args("path", "/data/hdsl/instances/x/home/.credentials.yaml")));
        assertEquals(Decision.DENY, gate.decide(readTool(),
                args("path", "/data/hdsl/instances/x/home/foo.credentials")));
        assertEquals(Decision.DENY, gate.decide(commandTool(),
                args("command", "cat /data/hdsl/instances/x/home/.credentials.yaml")));
        assertEquals(Decision.DENY, gate.decide(commandTool(),
                args("command", "cat /data/au\"th\"/users.json")));
        assertEquals(Decision.DENY, gate.decide(commandTool(),
                args("command", "cat /data/hdsl/instances/x/home/.cre\"dentials\".yaml")));
    }

    /// Interpreters and other high-risk programs never get "approve for this
    /// session": one approval of `python3` would allow every later `python3 -c`.
    @Test
    void interpretersAreNotSessionApprovable() {
        assertFalse(ShellPolicy.sessionApprovalAllowed("Bash",
                args("command", "python3 -c 'print(1)'")));
        assertFalse(ShellPolicy.sessionApprovalAllowed("Bash",
                args("command", "bash scripts/fix.sh")));
        assertFalse(ShellPolicy.sessionApprovalAllowed("Bash",
                args("command", "ssh host uptime")));
        assertTrue(ShellPolicy.sessionApprovalAllowed("Bash",
                args("command", "touch a.txt")));
        assertTrue(ShellPolicy.sessionApprovalAllowed("Bash",
                args("command", "cd /data && grep -rn x .")));
        assertTrue(ShellPolicy.sessionApprovalAllowed("Write", args("path", "a.txt")));
    }

    @Test
    void windowsBackslashPathsHitTheSameSecretMarkers() {
        String[] blocked = {
            "C:\\panel\\data\\auth\\", "C:\\panel\\data\\auth",
            "C:\\Users\\Admin\\.ssh", "D:\\data\\certs\\server",
            "C:\\data\\certs", "C:\\data\\certs\\"
        };
        for (String p : blocked) {
            assertNotNull(org.hdsl.rescue.core.PermissionGate.secretMarker(p),
                    "Windows backslash path must be blocked: " + p);
        }
        assertNull(org.hdsl.rescue.core.PermissionGate.secretMarker("C:\\Users\\dev\\src\\main.java"));
    }

    @Test
    void runtimeManageReadsAreFreeAndMutationsFollowScopeAndMode() {
        Tool tool = stub("panel_runtime_manage", true);
        JsonObject list = args("action", "list");
        JsonObject del = args("action", "uninstall", "version", "22.0.0", "declaration", "cleanup");

        // 查询动作在所有模式、无 scope 下直接放行
        for (PermissionMode m : PermissionMode.values()) {
            PermissionGate gate = new PermissionGate(m, Set.of(), null, 1L, workspace, false);
            assertEquals(Decision.ALLOW, gate.decide(tool, list));
            // 无 root:system scope 时变更一律拒绝
            assertEquals(Decision.DENY, gate.decide(tool, del));
        }

        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, Set.of("root:system"), null, 1L, workspace, false);
        assertEquals(Decision.ALLOW, yolo.decide(tool, del));

        for (PermissionMode m : List.of(PermissionMode.ASK, PermissionMode.AUTO_EDIT)) {
            PermissionGate askGate = new PermissionGate(m, Set.of("root:system"), null, 1L, workspace, false);
            assertEquals(Decision.ASK, askGate.decide(tool, del), "uninstall must ask in " + m);
            assertEquals(Decision.ASK, askGate.decide(tool, args("action", "install", "version", "24.24.0")), "install must ask in " + m);
            assertFalse(RuntimePolicy.sessionApprovalAllowed(del), "uninstall cannot be session-approved");
            assertTrue(RuntimePolicy.sessionApprovalAllowed(args("action", "install", "version", "24.24.0")));
        }
    }

    // ------------------------------------------------ structured command checks

    @Test
    void keywordsInSearchPatternsAreNotCommandNames() {
        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 4321, workspace, false);
        // Searching for a word or a path-like string is a read, not an action on it.
        for (String cmd : List.of(
                "grep -rn " + "pass" + "wd src/",
                "grep -rn 'auth/' src/main/java",
                "grep mkfs README.md",
                "git grep -n users.json",
                "git log --grep=" + "pass" + "wd",
                "echo checking auth/ users.json server.yaml",
                "printf '%s' 'mkfs /dev/sda'")) {
            assertEquals(Decision.ALLOW, yolo.decide(commandTool(), args("command", cmd)), cmd);
        }
        // Source directories whose package segment happens to be named `auth` or `certs`.
        assertEquals(Decision.ALLOW, yolo.decide(commandTool(),
                args("command", "ls src/main/java/org/jackhuang/hmcl/web/auth/")));
    }

    @Test
    void accountAndDestructiveProgramsStillBlockWhenActuallyInvoked() {
        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 4321, workspace, false);
        for (String cmd : List.of(
                "pass" + "wd root",
                "sudo usermod -p x root",
                "env chpasswd",
                "busybox " + "pass" + "wd",
                "sh -c 'useradd hacker'",
                "mkfs.ext4 /dev/sda1",
                "/sbin/mkfs.vfat /dev/sdb",
                "echo hi > /etc/sh" + "adow",
                "cat /data/" + "au" + "th/users.json")) {
            assertEquals(Decision.DENY, yolo.decide(commandTool(), args("command", cmd)), cmd);
        }
    }

    @Test
    void protectedCredentialPathsStillBlockThroughShellRedirectionAndLinks() throws Exception {
        Path secretDir = workspace.resolve("auth");
        Files.createDirectories(secretDir);
        Files.writeString(secretDir.resolve("users.json"), "{}");
        Files.createSymbolicLink(workspace.resolve("alias.json"), secretDir.resolve("users.json"));

        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0, workspace, false);
        assertEquals(Decision.DENY, yolo.decide(commandTool(),
                args("command", "cat auth/users.json")));
        assertEquals(Decision.DENY, yolo.decide(commandTool(),
                args("command", "cat ./auth/../auth/users.json")));
        assertEquals(Decision.DENY, yolo.decide(commandTool(),
                args("command", "cp /etc/sh" + "adow /tmp/copy.txt")));
        assertEquals(Decision.DENY, yolo.decide(commandTool(),
                args("command", "echo '{}' > auth/users.json")));
        assertEquals(Decision.DENY, yolo.decide(commandTool(),
                args("command", "cat alias.json")));
        assertEquals(Decision.DENY, yolo.decide(commandTool(),
                args("command", "grep -r . -e pass auth/users.json")));
    }

    @Test
    void extractedCommandsSeparateProgramFromPattern() {
        List<ShellDanger.ShellCommand> cmds = ShellDanger.extractCommands(
                "sudo grep -rn -e " + "pass" + "wd src/auth/ | head");
        assertTrue(cmds.stream().anyMatch(c -> c.program().equals("grep")
                && c.fileOperands().equals(List.of("src/auth/"))), cmds.toString());
        assertTrue(cmds.stream().anyMatch(c -> c.program().equals("head")));

        // Wrapper with redirection to a protected file keeps the target.
        List<ShellDanger.ShellCommand> redir = ShellDanger.extractCommands("echo x > out.txt");
        assertEquals(List.of("out.txt"), redir.get(0).redirects());
    }

    @Test
    void credentialDirectoryWritesAndAttachedGrepOptionsAreHardBlocked() throws Exception {
        Path nestedAuth = workspace.resolve("instance/home/auth");
        Files.createDirectories(nestedAuth);
        Files.writeString(nestedAuth.resolve("users.json"), "{}");
        Path secretOutside = workspace.resolve("elsewhere/credentials.yaml");
        Files.createDirectories(secretOutside.getParent());
        Files.writeString(secretOutside, "token-value");
        Files.createSymbolicLink(workspace.resolve("link-to-secret.txt"), secretOutside);
        Path storeToken = nestedAuth.resolve("non-protected-name.txt");
        Files.writeString(storeToken, "abc");
        Files.createSymbolicLink(workspace.resolve("link-into-store"), storeToken);

        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0, workspace, false);
        for (String cmd : List.of(
                "echo x > instance/home/auth/new-token",
                "touch instance/home/auth/extra",
                "cat /etc/pass" + "wd",
                "dd if=/dev/sda of=/tmp/raw-copy bs=1M",
                "grep --regexp=x instance/home/auth/users.json",
                "grep -epat instance/home/auth/users.json",
                "grep -rn --regexp=x instance/home/auth/users.json",
                "cat link-to-secret.txt",
                "cat link-into-store")) {
            assertEquals(Decision.DENY, yolo.decide(commandTool(), args("command", cmd)), cmd);
        }
        assertEquals(Decision.ALLOW, yolo.decide(commandTool(),
                args("command", "cat docs/shadow")));
    }

    @Test
    void transcodeWaitIsReadOnlyButStillScopedAndPlanAware() {
        Tool waitTool = stub("transcode_manage", true);
        JsonObject wait = args("action", "ffmpeg_wait", "jobId", "j1");
        PermissionGate noScope = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0, workspace, true);
        assertEquals(Decision.DENY, noScope.decide(waitTool, wait), "ffmpeg_wait still requires transcode scope");
        PermissionGate brokenUid = new PermissionGate(PermissionMode.ASK, Set.of("transcode"), null, 0, workspace, true);
        assertEquals(Decision.ALLOW, brokenUid.decide(waitTool, wait), "ffmpeg_wait is read-only");

        assertFalse(RuntimePolicy.isMutating(args()));
    }


    @Test
    void secretMarkerAllowsSourceAuthPackageButBlocksRealStores() {
        assertNull(PermissionGate.secretMarker("src/main/java/org/jackhuang/hmcl/web/auth/AuthService.java"));
        assertNull(PermissionGate.secretMarker("/data/HDSL-WEB/src/main/java/org/jackhuang/hmcl/web/certs/CertUtil.java"));
        assertNull(PermissionGate.secretMarker("src/main/resources/.env.example"));
        assertNotNull(PermissionGate.secretMarker("/data/auth/token.txt"));
        assertNotNull(PermissionGate.secretMarker("C:\\panel\\data\\auth\\users.json"));
        assertNotNull(PermissionGate.secretMarker("/root/.ssh/config"));
        assertNotNull(PermissionGate.secretMarker("/etc/server.yaml"));
        assertNotNull(PermissionGate.secretMarker("/etc/passwd"));
        assertNotNull(PermissionGate.secretMarker("passwd"));
        assertNotNull(PermissionGate.secretMarker("auth/passwd"));
        assertNull(PermissionGate.secretMarker("docs/passwd"));
        assertNull(PermissionGate.secretMarker("src/main/java/example/passwd"));
        assertNotNull(PermissionGate.secretMarker("/x/.env.local"));
    }

    @Test
    void commandSubstitutionsAndVariablesCannotHideSecretPaths() {
        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 7L, workspace, false);
        assertTrue(yolo.isHardBlocked(commandTool(),
                args("command", "cat $(echo /data/secret-store/.credentials.yaml)")));
        assertTrue(yolo.isHardBlocked(commandTool(),
                args("command", "f=/data/secret-store/.credentials.yaml; cat \"$f\"")));
        assertTrue(yolo.isHardBlocked(commandTool(),
                args("command", "f=/data/secret-store/.credentials.yaml; cat $f")));
        assertFalse(yolo.isHardBlocked(commandTool(), args("command", "ls $HOME")));
        assertFalse(yolo.isHardBlocked(commandTool(),
                args("command", "f=/tmp/rescue-notes.txt; cat \"$f\"")));
        assertFalse(yolo.isHardBlocked(commandTool(), args("command", "grep auth src/main/")));
    }

    @Test
    void gitShowRefRevPathIsHardBlockedInEveryMode() {
        Tool git = stub("Git", false);
        JsonObject revSecret = args("action", "show", "ref", "HEAD:auth/users.json");
        JsonObject revOk = args("action", "show", "ref", "HEAD:README.md");
        for (PermissionMode mode : PermissionMode.values()) {
            PermissionGate gate = new PermissionGate(mode, Set.of(), null, 7L, workspace, false);
            assertTrue(gate.isHardBlocked(git, revSecret), mode + " must hard-block REV:secret path");
            assertEquals(Decision.DENY, gate.decide(git, revSecret));
            assertTrue(gate.preview(git, revSecret).startsWith("blocked:"));
            assertFalse(gate.isHardBlocked(git, revOk));
        }
    }

    @Test
    void ddOutputDeviceAndDollarPpidAreHardBlocked() {
        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 7L, workspace, false);
        assertTrue(yolo.isHardBlocked(commandTool(), args("command", "dd if=/dev/zero of=/dev/sda")));
        assertTrue(yolo.isHardBlocked(commandTool(), args("command", "dd of=/dev/nvme0n1p1")));
        assertTrue(yolo.isHardBlocked(commandTool(), args("command", "dd if=/dev/zero of=/dev/vda")));
        assertFalse(yolo.isHardBlocked(commandTool(),
                args("command", "dd if=/dev/zero of=/dev/null bs=1M count=1")));
        assertTrue(yolo.isHardBlocked(commandTool(), args("command", "kill -9 $PPID")));
        assertTrue(yolo.isHardBlocked(commandTool(), args("command", "kill -9 ${PPID}")));
        assertFalse(yolo.isHardBlocked(commandTool(), args("command", "kill -9 99999")));
    }

    @Test
    void secretBackupsAreBlockedLikeTheOriginalFile() {
        assertNotNull(PermissionGate.secretMarker("/tmp/key.pem.bak"));
        assertNotNull(PermissionGate.secretMarker("/tmp/server.yaml.old"));
        assertNotNull(PermissionGate.secretMarker("/tmp/.env.bak"));
        assertNull(PermissionGate.secretMarker("/tmp/Foo.java.bak"));
        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 7L, workspace, false);
        assertTrue(yolo.isHardBlocked(commandTool(), args("command", "cat /tmp/key.pem.bak")));
        assertTrue(yolo.isHardBlocked(commandTool(), args("command", "cat /tmp/server.yaml.old")));
    }
}