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
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The general file/search tools against a real workspace.
class ToolsTest {

    @TempDir
    Path workspace;

    private ToolContext ctx() {
        return new DefaultToolContext(workspace, () -> false);
    }

    private static JsonObject args(String... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            o.addProperty(kv[i], kv[i + 1]);
        }
        return o;
    }

    @Test
    void writeThenReadRoundTrips() throws Exception {
        new WriteFileTool().execute(args("path", "a/b.txt", "content", "你好世界\n第二行"), ctx());
        assertTrue(Files.exists(workspace.resolve("a/b.txt")));

        String read = new ReadFileTool().execute(args("path", "a/b.txt"), ctx());
        assertTrue(read.contains("你好世界"));
        assertTrue(read.contains("第二行"));
    }

    @Test
    void writeCreatesMissingParents() throws Exception {
        new WriteFileTool().execute(args("path", "x/y/z/deep.txt", "content", "deep"), ctx());
        assertEquals("deep", Files.readString(workspace.resolve("x/y/z/deep.txt")));
    }

    @Test
    void editReplacesAUniqueString() throws Exception {
        Files.writeString(workspace.resolve("code.txt"), "int a = 1;\nint b = 2;\n");
        String result = new EditFileTool().execute(
                args("path", "code.txt", "old_string", "int b = 2;", "new_string", "int b = 42;"), ctx());
        assertTrue(result.contains("edited"));
        assertTrue(Files.readString(workspace.resolve("code.txt")).contains("int b = 42;"));
    }

    @Test
    void editRefusesANonUniqueString() throws Exception {
        Files.writeString(workspace.resolve("dup.txt"), "x = 1;\nx = 1;\n");
        ToolException e = assertThrows(ToolException.class, () ->
                new EditFileTool().execute(args("path", "dup.txt", "old_string", "x = 1;",
                        "new_string", "y = 1;"), ctx()));
        assertTrue(e.getMessage().contains("2 times") || e.getMessage().contains("unique"));
    }

    @Test
    void editRefusesAMissingString() {
        assertThrows(ToolException.class, () -> {
            Files.writeString(workspace.resolve("f.txt"), "hello");
            new EditFileTool().execute(args("path", "f.txt", "old_string", "nothere",
                    "new_string", "x"), ctx());
        });
    }

    @Test
    void searchFindsContentAndFileNames() throws Exception {
        Files.writeString(workspace.resolve("Main.java"), "class Main { void panel_status() {} }");
        Files.createDirectories(workspace.resolve("sub"));
        Files.writeString(workspace.resolve("sub/Other.java"), "class Other {}");

        String byContent = new SearchTool().execute(args("pattern", "panel_status"), ctx());
        assertTrue(byContent.contains("Main.java"));

        String byGlob = new SearchTool().execute(args("glob", "*.java"), ctx());
        assertTrue(byGlob.contains("Main.java"));
        assertTrue(byGlob.contains("Other.java"));
    }

    @Test
    void searchSkipsDependencyDirectories() throws Exception {
        Files.createDirectories(workspace.resolve("node_modules/pkg"));
        Files.writeString(workspace.resolve("node_modules/pkg/index.js"), "const x = 1;");
        Files.writeString(workspace.resolve("app.js"), "const y = 1;");

        String result = new SearchTool().execute(args("glob", "*.js"), ctx());
        assertTrue(result.contains("app.js"));
        assertFalse(result.contains("node_modules"));
    }

    @Test
    void runCommandCapturesOutput() throws Exception {
        String result = new RunCommandTool().execute(args("command", "echo rescue-test"), ctx());
        JsonObject o = com.google.gson.JsonParser.parseString(result).getAsJsonObject();
        assertEquals(0, o.get("exitCode").getAsInt());
        assertTrue(o.get("output").getAsString().contains("rescue-test"));
        assertEquals("echo rescue-test", o.get("command").getAsString());
        assertTrue(o.has("cwd"));
        assertTrue(o.has("shell"));
        assertFalse(o.get("truncated").getAsBoolean());
    }

    @Test
    void runCommandReportsExitCode() throws Exception {
        String result = new RunCommandTool().execute(args("command", "exit 3"), ctx());
        JsonObject o = com.google.gson.JsonParser.parseString(result).getAsJsonObject();
        assertEquals(3, o.get("exitCode").getAsInt());
    }

    @Test
    void pathEscapesAreRefused() throws Exception {
        ToolContext ctx = ctx();
        assertThrows(ToolException.class, () ->
                new ReadFileTool().execute(args("path", "../../etc/passwd"), ctx));
        assertThrows(ToolException.class, () ->
                new WriteFileTool().execute(args("path", "/etc/evil", "content", "x"), ctx));
    }

    @Test
    void globFindsFilesByPattern() throws Exception {
        Files.writeString(workspace.resolve("afile.txt"), "x");
        String result = new GlobTool().execute(args("pattern", "*.txt"), ctx());
        assertTrue(result.contains("afile.txt"));
    }
}
