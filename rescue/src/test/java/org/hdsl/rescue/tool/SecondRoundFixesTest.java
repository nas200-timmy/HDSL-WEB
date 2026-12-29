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

import static org.junit.jupiter.api.Assertions.*;

/// Regression tests for the second-round fixes (file tool ergonomics, checkpoints).
class SecondRoundFixesTest {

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
    void grepAcceptsASingleFileAndContext() throws Exception {
        Files.writeString(workspace.resolve("one.txt"),
                "alpha\nbeta\ngamma\nMATCH\ndelta\nepsilon\n");
        SearchTool tool = new SearchTool();
        ToolContext c = ctx();
        String out = tool.execute(args("pattern", "MATCH", "path", "one.txt"), c);
        assertTrue(out.contains("one.txt:4: MATCH"), "single-file grep: " + out);

        String withContext = tool.execute(args("pattern", "MATCH", "path", "one.txt", "context", "1"), c);
        assertTrue(withContext.contains("one.txt:3: gamma"), "context line before: " + withContext);
        assertTrue(withContext.contains("one.txt:4: MATCH"));
        assertTrue(withContext.contains("one.txt:5: delta"), "context line after: " + withContext);
    }

    @Test
    void jsonEditAppendsToArrayWithPlusAndSizeIndex() throws Exception {
        Files.writeString(workspace.resolve("conf.json"),
                "{\"items\":[1,2]}");
        JsonEditTool tool = new JsonEditTool();
        ToolContext c = ctx();
        // JsonEdit shares Edit's freshness rule: the file must be Read first.
        new ReadFileTool().execute(args("path", "conf.json"), c);

        tool.execute(args("path", "conf.json", "action", "set", "key", "items[+]", "value", "3"), c);
        assertTrue(Files.readString(workspace.resolve("conf.json")).contains("[1, 2, 3]")
                || Files.readString(workspace.resolve("conf.json")).contains("\"items\":[1,2,3]")
                || Files.readString(workspace.resolve("conf.json")).matches("(?s).*1,\\s*2,\\s*3.*"));

        tool.execute(args("path", "conf.json", "action", "set", "key", "items[3]", "value", "4"), c);
        String text = Files.readString(workspace.resolve("conf.json"));
        assertTrue(text.matches("(?s).*1,\\s*2,\\s*3,\\s*4.*"), "index == size appends: " + text);

        ToolException tooFar = assertThrows(ToolException.class, () ->
                tool.execute(args("path", "conf.json", "action", "set", "key", "items[99]", "value", "5"), c));
        assertTrue(tooFar.getMessage().contains("list[+]"), "guidance on out-of-range: " + tooFar.getMessage());
    }

    @Test
    void editOnMissingFilePointsToWrite() {
        ToolException e = assertThrows(ToolException.class, () ->
                new EditFileTool().execute(args("path", "missing.txt",
                        "old_string", "a", "new_string", "b"), ctx()));
        assertTrue(e.getMessage().contains("use Write"), e.getMessage());
    }

    @Test
    void readBinaryExplainsWhatToDoNext() throws Exception {
        Files.write(workspace.resolve("data.bin"), new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x00, (byte) 0xFF});
        ToolException e = assertThrows(ToolException.class, () ->
                new ReadFileTool().execute(args("path", "data.bin"), ctx()));
        assertTrue(e.getMessage().contains("binary"), e.getMessage());
        assertTrue(e.getMessage().contains("file"), e.getMessage());
    }

    @Test
    void headTailMarkerNamesTheOmittedLineRange() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 400; i++) {
            sb.append("line-").append(i).append("-padding-padding-padding\n");
        }
        String bounded = ToolSupport.boundHeadTail(sb.toString(), 2000);
        assertTrue(bounded.length() <= 2000);
        assertTrue(bounded.contains("middle omitted: lines "), bounded);
        assertTrue(bounded.contains("Read offset="), bounded);
    }

    @Test
    void checkpointToolListsAndRestoresBackup() throws Exception {
        Path file = workspace.resolve("note.txt");
        Files.writeString(file, "original");
        Path backup = Checkpoints.backup(workspace, file);
        assertNotNull(backup);
        Files.writeString(file, "changed");
        CheckpointTool tool = new CheckpointTool();
        ToolContext c = ctx();

        String list = tool.execute(args("action", "list"), c);
        assertTrue(list.contains(backup.getFileName().toString()), list);
        assertTrue(list.contains("note.txt"), list);

        tool.execute(args("action", "restore", "backup_name", backup.getFileName().toString()), c);
        assertEquals("original", Files.readString(file));
    }
}
