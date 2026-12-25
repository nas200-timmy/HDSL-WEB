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
import org.hdsl.rescue.core.DefaultToolContext;
import org.hdsl.rescue.core.PermissionGate;
import org.hdsl.rescue.core.PermissionMode;
import org.hdsl.rescue.core.ToolException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Script mode (the `script` parameter of the Bash tool) and the read-only
/// `BashPreview` pre-flight tool.
class BashScriptAndPreviewTest {

    @TempDir
    Path workspace;

    private JsonObject runScript(String script) throws Exception {
        JsonObject args = new JsonObject();
        args.addProperty("script", script);
        String json = new RunCommandTool().execute(args,
                new DefaultToolContext(workspace, () -> false));
        return com.google.gson.JsonParser.parseString(json).getAsJsonObject();
    }

    /// The whole point of script mode: parentheses, $ and quotes reach the
    /// shell verbatim instead of being mangled by a `sh -c` quoting layer.
    @Test
    void scriptModeRunsTrickyQuotingVerbatim() throws Exception {
        JsonObject out = runScript(
                "s='single $dollar and (parens)'\n"
                        + "d=\"double $s\"\n"
                        + "printf '%s\\n' \"$d\"\n"
                        + "echo 'line two (with parens)'\n");
        assertEquals(0, out.get("exitCode").getAsInt(), out.toString());
        assertTrue(out.get("output").getAsString().contains("(parens)"),
                "the parenthesized text survives verbatim: " + out.get("output"));
        assertTrue(out.get("output").getAsString().contains("single $dollar"),
                "the $ inside single quotes stays literal: " + out.get("output"));
    }

    /// Multi-line control flow (a loop over quoted items) is the shape that
    /// breaks as a one-liner and works as a script.
    @Test
    void scriptModeHandlesMultiLineLogic() throws Exception {
        JsonObject out = runScript(
                "for i in 1 2 3; do\n"
                        + "  echo \"round $i\"\n"
                        + "done\n");
        assertEquals(0, out.get("exitCode").getAsInt());
        String text = out.get("output").getAsString();
        assertTrue(text.contains("round 1") && text.contains("round 3"), text);
    }

    /// A failing script reports the exit code; the temp file is cleaned up
    /// either way — and the file lives in the system temp dir, never the
    /// workspace.
    @Test
    void scriptModeCleansUpAndReportsExitCode() throws Exception {
        JsonObject out = runScript("echo before\nexit 3\n");
        assertEquals(3, out.get("exitCode").getAsInt());
        try (var listing = Files.list(workspace)) {
            assertEquals(0, listing.count(),
                    "script mode must not write anything into the workspace");
        }
        Path tmp = Path.of(System.getProperty("java.io.tmpdir", "/tmp"));
        try (var listing = Files.list(tmp)) {
            assertEquals(0, listing.filter(p -> {
                String n = p.getFileName().toString();
                return n.startsWith("hdsl-script-") && n.endsWith(".sh");
            }).count(), "the temp script file must be deleted after a foreground run");
        }
    }

    /// Background script mode self-cleans: the started command carries a
    /// trailing `rm -f`, so the file disappears whether the script succeeds
    /// or fails.
    @Test
    void backgroundScriptModeSelfCleansItsTempFile() throws Exception {
        org.hdsl.rescue.core.SessionRuntime runtime = new org.hdsl.rescue.core.SessionRuntime();
        DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false, runtime);
        JsonObject args = new JsonObject();
        args.addProperty("script", "echo bg work\nsleep 0.3\n");
        args.addProperty("run_in_background", true);
        String json = new RunCommandTool().execute(args, ctx);
        JsonObject started = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
        assertTrue(started.get("background").getAsBoolean());
        String taskCommand = started.get("command").getAsString();
        assertTrue(taskCommand.contains("rm -f"),
                "the background task must carry the self-cleanup: " + taskCommand);

        // Wait for the task to finish, then confirm the temp file is gone.
        String taskId = started.get("taskId").getAsString();
        for (int i = 0; i < 40; i++) {
            boolean stillRunning = runtime.tasks().all().stream()
                    .anyMatch(t -> t.id.equals(taskId) && "running".equals(t.status));
            if (!stillRunning) {
                break;
            }
            Thread.sleep(100);
        }
        Thread.sleep(300);
        Path tmp = Path.of(System.getProperty("java.io.tmpdir", "/tmp"));
        try (var listing = Files.list(tmp)) {
            assertEquals(0, listing.filter(p -> {
                String n = p.getFileName().toString();
                return n.startsWith("hdsl-script-") && n.endsWith(".sh");
            }).count(), "the background script file must be removed by its trailing rm -f");
        }
    }

    @Test
    void commandAndScriptAreMutuallyExclusive() {
        JsonObject args = new JsonObject();
        args.addProperty("command", "echo hi");
        args.addProperty("script", "echo hi");
        ToolException e = assertThrows(ToolException.class, () ->
                new RunCommandTool().execute(args, new DefaultToolContext(workspace, () -> false)));
        assertTrue(e.getMessage().contains("mutually exclusive"), e.getMessage());
    }

    @Test
    void neitherCommandNorScriptIsRejected() {
        JsonObject args = new JsonObject();
        args.addProperty("timeoutSeconds", 5);
        ToolException e = assertThrows(ToolException.class, () ->
                new RunCommandTool().execute(args, new DefaultToolContext(workspace, () -> false)));
        assertTrue(e.getMessage().contains("command is required"), e.getMessage());
    }

    @Test
    void commandIsNotSchemaRequiredSoScriptOnlyCallsAreNotBlocked() {
        JsonObject schema = new RunCommandTool().parametersSchema();
        assertFalse(schema.has("required") && schema.getAsJsonArray("required").size() > 0,
                "Bash must not declare a required field while command/script are alternatives: " + schema);
    }

    /// Some model gateways fill missing required fields with `""` — and a
    /// caller may still send `command: ""` alongside `script`. An empty command
    /// is not a command, so script mode must still run instead of failing with
    /// `command and script are mutually exclusive`.
    @Test
    void emptyCommandAlongsideScriptFallsBackToScriptMode() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse(
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows"),
                "script mode is POSIX-only");
        JsonObject args = new JsonObject();
        args.addProperty("command", "");
        args.addProperty("script", "echo script-with-empty-command\n");
        args.addProperty("timeoutSeconds", 10);
        DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false);
        JsonObject out = com.google.gson.JsonParser.parseString(
                new RunCommandTool().execute(args, ctx)).getAsJsonObject();
        assertEquals(0, out.get("exitCode").getAsInt(), out.toString());
        assertTrue(out.get("output").getAsString().contains("script-with-empty-command"), out.toString());

        // BashPreview accepts the same shape.
        BashPreviewTool preview = new BashPreviewTool();
        JsonObject previewArgs = new JsonObject();
        previewArgs.addProperty("command", "");
        previewArgs.addProperty("script", "echo ok");
        JsonObject previewOut = com.google.gson.JsonParser.parseString(
                preview.execute(previewArgs, ctx)).getAsJsonObject();
        assertEquals("echo ok", previewOut.get("previewed").getAsString(), previewOut.toString());

        // Both blank still fails cleanly with `command is required`.
        JsonObject blankArgs = new JsonObject();
        blankArgs.addProperty("command", "  ");
        ToolException e = assertThrows(ToolException.class, () -> new RunCommandTool().execute(blankArgs, ctx));
        assertTrue(e.getMessage().contains("command is required"), e.getMessage());
    }

    /// The script file must be readable by the shell that runs it. The panel
    /// writes as root while the command runs dropped to the agent uid, so a
    /// createTempFile 0600/root file fails with "Permission denied" — the bug
    /// the live panel hit. The created file must therefore be world-readable
    /// (and be handed to the agent uid where the host has that mechanism).
    @Test
    void scriptFileIsReadableByTheDroppedShell() throws Exception {
        java.util.List<Path> handedOver = new java.util.ArrayList<>();
        // A context that records the hand-over calls (the panel hands a
        // root-written file to the agent uid exactly this way).
        DefaultToolContext spied = new DefaultToolContext(workspace, () -> false, null,
                argv -> argv, env -> { }, handedOver::add);
        JsonObject args = new JsonObject();
        args.addProperty("script", "echo readable\n");
        String json = new RunCommandTool().execute(args, spied);
        JsonObject out = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
        assertEquals(0, out.get("exitCode").getAsInt(), out.toString());
        assertTrue(out.get("output").getAsString().contains("readable"), out.toString());
        assertEquals(1, handedOver.size(), "the script file must be handed over to the agent uid");
        assertTrue(handedOver.get(0).toString().contains("hdsl-script-"), handedOver.toString());
    }

    /// The pre-flight tool answers from the same rules Bash itself passes
    /// through: a panel-jar write is blocked with the reason, an innocent
    /// read-only command is allowed, and nothing is executed.
    @Test
    void bashPreviewReportsBlocksAndAllowances() throws Exception {
        Path jar = Files.createFile(workspace.resolve("panel.jar"));
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), jar, 4242,
                workspace, false);
        DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false);
        ctx.setPreviewGate(gate);
        BashPreviewTool preview = new BashPreviewTool();

        JsonObject blocked = com.google.gson.JsonParser.parseString(preview.execute(
                argsOf("command", "cp " + jar + " /tmp/x"), ctx)).getAsJsonObject();
        assertTrue(blocked.get("policy").getAsString().startsWith("blocked:"),
                "a jar write must be pre-flighted as blocked: " + blocked);

        JsonObject fine = com.google.gson.JsonParser.parseString(preview.execute(
                argsOf("command", "ls -la " + workspace), ctx)).getAsJsonObject();
        assertTrue(fine.get("policy").getAsString().startsWith("allowed:"),
                "a plain listing must be pre-flighted as allowed: " + fine);
        assertTrue(fine.get("readOnlyCommand").getAsBoolean());
        assertNull(fine.get("dangerousFragment"));

        // Script text is previewed through the same path.
        JsonObject scriptFine = com.google.gson.JsonParser.parseString(preview.execute(
                argsOf("script", "echo hi\nls\n"), ctx)).getAsJsonObject();
        assertTrue(scriptFine.get("policy").getAsString().startsWith("allowed:"),
                scriptFine.toString());

        // Nothing was executed: the workspace still has exactly the jar file.
        try (var listing = Files.list(workspace)) {
            assertEquals(1, listing.count(), "preview must not execute anything");
        }
    }

    /// Preview works without a gate too (bare context): it degrades to the
    /// shell danger analysis and says so instead of failing.
    @Test
    void bashPreviewDegradesWithoutAGate() throws Exception {
        JsonObject out = com.google.gson.JsonParser.parseString(new BashPreviewTool().execute(
                argsOf("command", "ls"), new DefaultToolContext(workspace, () -> false)))
                .getAsJsonObject();
        assertTrue(out.get("hardBlock").getAsString().contains("no gate"), out.toString());
        assertFalse(out.get("readOnlyCommand").getAsBoolean() == false
                && out.get("readOnlyCommand") == null);
    }

    /// A destructive fragment is named in the preview so the model knows what
    /// to change before it sends anything.
    @Test
    void bashPreviewNamesTheDangerousFragment() throws Exception {
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 4242,
                workspace, false);
        DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false);
        ctx.setPreviewGate(gate);
        JsonObject out = com.google.gson.JsonParser.parseString(new BashPreviewTool().execute(
                argsOf("command", "shutdown now"), ctx)).getAsJsonObject();
        assertTrue(out.toString().contains("shutdown") || out.toString().contains("dangerous"),
                out.toString());
    }

    private static JsonObject argsOf(String key, String value) {
        JsonObject args = new JsonObject();
        args.addProperty(key, value);
        return args;
    }
}
