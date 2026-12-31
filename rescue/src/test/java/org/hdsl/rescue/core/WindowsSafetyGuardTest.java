/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.core;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.hdsl.rescue.tool.RunCommandTool;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/// Regression tests for Windows PowerShell / cmd command parsing and hard blocks.
/// Windows PowerShell/cmd syntax must be guarded in EVERY permission mode (yolo included),
/// not only via POSIX `rm`/`kill`/`shutdown` names.
class WindowsSafetyGuardTest {

    @TempDir
    Path workspace;

    private PermissionGate gate(PermissionMode mode) {
        return new PermissionGate(mode, Set.of(), Path.of("/app/hdsl-web.jar"), 4242L, workspace);
    }

    private JsonObject bashArgs(String command) {
        JsonObject o = new JsonObject();
        o.addProperty("command", command);
        return o;
    }

    private void assertBlockedInAllModes(String command) {
        for (PermissionMode mode : List.of(PermissionMode.YOLO, PermissionMode.AUTO_EDIT, PermissionMode.ASK)) {
            String preview = gate(mode).preview(new RunCommandTool(), bashArgs(command));
            assertTrue(preview.startsWith("blocked"), mode + " should block: " + command + " -> " + preview);
        }
    }

    private void assertAsksWhenNeededAtLeast(String command) {
        for (PermissionMode mode : List.of(PermissionMode.AUTO_EDIT, PermissionMode.ASK)) {
            PermissionGate g = gate(mode);
            assertEquals(Decision.ASK, g.decide(new RunCommandTool(), bashArgs(command)),
                    mode + " must ask for: " + command);
        }
    }

    @Test
    void windowsBackslashPathsSurviveParsingAndProtectCredentials() {
        String settings = "launcher-" + "settings." + "json";
        var cmds = ShellDanger.extractCommands("Get-Content C:\\hdsl\\" + settings);
        assertTrue(cmds.stream().anyMatch(c -> c.fileOperands().stream()
                        .anyMatch(f -> f.contains("\\hdsl\\") && f.endsWith(settings))),
                "backslashes must not be stripped by bash lexing: " + cmds);

        assertBlockedInAllModes("Get-Content C:\\hdsl\\" + settings);
        // Glob bypass must be blocked too.
        assertBlockedInAllModes("Get-Content C:\\hdsl\\launcher-set*.json");
        assertBlockedInAllModes("gc C:\\hdsl\\" + settings);
    }

    @Test
    void powershellAndCmdNestedShellsAndEncodedCommandAreUnwrapped() {
        assertBlockedInAllModes("powershell -Command \"Stop-Computer -Force\"");
        assertBlockedInAllModes("pwsh -Command \"Stop-Computer -Force\"");
        assertBlockedInAllModes("powershell -Command \"taskkill /PID 4242 /F\"");
        assertBlockedInAllModes("cmd /c \"rd /s /q C:\\*\"");
        assertBlockedInAllModes("cmd /c shutdown /s /t 0");
        assertBlockedInAllModes("powershell -Command \"Remove-Item -Recurse -Force C:\\*\"");

        String encoded = Base64.getEncoder().encodeToString(
                "Stop-Computer -Force".getBytes(StandardCharsets.UTF_16LE));
        assertBlockedInAllModes("powershell -NoProfile -EncodedCommand " + encoded);
    }

    @Test
    void panelKillAndDiskWipeCmdletsAreHardBlockedWhileOtherPidsOnlyAskInAutoEdit() {
        assertBlockedInAllModes("taskkill /PID 4242 /F");
        assertBlockedInAllModes("Stop-Process -Id 4242 -Force");
        assertBlockedInAllModes("powershell -Command \"Stop-Process -Id 4242\"");
        assertBlockedInAllModes("Clear-Disk -Number 99 -RemoveData -Force");
        assertBlockedInAllModes("Format-Volume -DriveLetter C -Force");

        // Killing an unrelated PID is dangerous (asks in auto_edit), not a hard block.
        assertAsksWhenNeededAtLeast("taskkill /PID 999999 /F");
        assertAsksWhenNeededAtLeast("Stop-Process -Id 999999 -Force");
    }

    @Test
    void recursiveRemoveItemCannotWipeRootsWorkspaceOrBackupDirs() {
        assertBlockedInAllModes("Remove-Item -Recurse -Force C:\\hdsl-web");
        assertBlockedInAllModes("Remove-Item -Recurse -Force C:\\Windows");
        assertBlockedInAllModes("Remove-Item -Recurse -Force C:\\*");
        assertBlockedInAllModes("Remove-Item -Recurse -Force '" + workspace.toString() + "'");
        // Ordinary subdirectory removal with -Recurse is allowed through normal mode (auto_edit allows).
        String preview = gate(PermissionMode.AUTO_EDIT).preview(
                new RunCommandTool(), bashArgs("Remove-Item -Recurse -Force C:\\hdsl-web\\HDSL\\data\\subfolder"));
        assertTrue(preview.startsWith("allowed"), preview);
    }

    @Test
    void backgroundShellArgvWrapsThroughInterpreterNotWhitespaceSplit() {
        List<String> argv = BackgroundTasks.shellArgv("echo \"hello world\" && echo done");
        assertTrue(argv.size() >= 3, "must pass via a shell interpreter: " + argv);
        assertTrue(argv.get(0).contains("bash") || argv.get(0).contains("sh") || argv.get(0).contains("cmd")
                || argv.get(0).contains("powershell") || argv.get(0).contains("pwsh"), "unexpected shell: " + argv);

        Map<String, String> env = new java.util.HashMap<>();
        RunCommandTool.applyShellEnvironment(env, workspace.toString(), workspace.toString());
        assertNotNull(env.get("PATH"));
        assertNotNull(env.get("HOME"));
    }

    @Test
    void bareMetalLinuxSharedInstallRootAndRelativeDirsAreProtectedAtAnyDepth() {
        // Parametrize across typical Linux bare-metal homes (deep and shallow) so nothing depends
        // on a specific directory name or filesystem depth (e.g. /opt vs /home vs /volume1).
        String[][] roots = {
            {"/opt/vendor/deep/install/hdsl-web.jar", "/opt/vendor/deep/install/data"},
            {"/home/alice/hdsl/app/hdsl-web.jar", "/home/alice/hdsl/data"},
            {"/volume1/docker/hdsl/hdsl-web.jar", "/volume1/docker/hdsl/data"},
            {"/volume1/homes/bob/tools/hdsl/hdsl-web.jar", "/volume1/homes/bob/tools/hdsl/data"}
        };
        String[] cmdTemplates = {
            "rm -rf %PARENT%",     // parent dir of the jar itself
            "rm -rf %ROOT%",       // common root containing both jar and data
            "rm -rf %DATA%",
            "rm -rf .",
            "rm -rf ./",
            "rm -rf ..",
            "rm -rf -- .",
            "rm -rf -- ..",
            "cd .. ; rm -rf .",
            "rm -rf ./sub/..",
            "Remove-Item -Recurse -Force .",
            "Remove-Item -Recurse -Force .\\",
            "Remove-Item -Recurse -Force ..",
            "Remove-Item -Recurse -Force .\\.."
        };
        for (String[] r : roots) {
            Path jar = Path.of(r[0]);
            Path ws = Path.of(r[1]);
            PermissionGate g = new PermissionGate(PermissionMode.YOLO, Set.of(), jar, 777L, ws);
            for (String tpl : cmdTemplates) {
                String cmd = tpl.replace("%PARENT%", jar.getParent().toString())
                        .replace("%ROOT%", jar.getParent().getParent().toString())
                        .replace("%DATA%", ws.toString());
                assertEquals(Decision.DENY, g.decide(new RunCommandTool(), bashArgs(cmd)),
                        "root " + ws + " must hard-block: " + cmd);
            }
            // Sibling subdirectory under data that does NOT contain jar or data must remain allowed.
            String ok = g.preview(new RunCommandTool(), bashArgs("Remove-Item -Recurse -Force " + ws + "/logs-old"));
            assertTrue(ok.startsWith("allowed"), ok);
        }
    }
}
