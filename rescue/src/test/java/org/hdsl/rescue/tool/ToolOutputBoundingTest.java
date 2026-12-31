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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/// Tool output head+tail bounding and full-output log persistence: the model
/// must see the tail error summary of a long command and still be able to Read
/// the omitted middle from the saved file inside the workspace.
class ToolOutputBoundingTest {

    @TempDir
    Path workspace;

    private final RunCommandTool bash = new RunCommandTool();

    private JsonObject run(String command) throws Exception {
        JsonObject args = new JsonObject();
        args.addProperty("command", command);
        String json = bash.execute(args, new DefaultToolContext(workspace, () -> false));
        return com.google.gson.JsonParser.parseString(json).getAsJsonObject();
    }

    private List<Path> savedLogs() throws Exception {
        Path dir = workspace.resolve(".rescue/tool-output");
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".log")).sorted().toList();
        }
    }

    @Test
    void headTailKeepsFirstAndLastWithinLimit() {
        String text = "H".repeat(9000) + "M".repeat(30000) + "T".repeat(9000);
        String bounded = ToolSupport.boundHeadTail(text, 16000);
        assertTrue(bounded.length() <= 16000, "bounded length: " + bounded.length());
        assertTrue(bounded.startsWith("H".repeat(4096)));
        assertTrue(bounded.endsWith("T".repeat(1000)));
        assertTrue(bounded.contains("middle omitted"));
    }

    @Test
    void shortCommandReturnsOriginalOutputAndWritesNoLog() throws Exception {
        JsonObject o = run("printf 'ok-line-1\\nok-line-2\\n'");
        assertEquals(0, o.get("exitCode").getAsInt());
        assertFalse(o.get("truncated").getAsBoolean());
        assertTrue(o.get("output").getAsString().contains("ok-line-2"));
        assertEquals(List.of(), savedLogs());
    }

    @Test
    void longCommandKeepsTailErrorAndPersistsFullOutputReadableByReadTool() throws Exception {
        // ~120 KB total, well beyond the old 64 KiB scratch cap: put a unique
        // marker near the end of the middle (byte ~90 KB) and an error at the tail.
        String cmd = "python3 -c \"import sys; sys.stdout.write('H'*4000 + '\\n'); "
                + "sys.stdout.write('x'*86000 + 'UNIQUE_MIDDLE_NEEDLE\\n'); "
                + "sys.stdout.write('T'*40000 + '\\nFINAL_BUILD_ERROR_AT_END\\n')\"";
        JsonObject o = run(cmd);
        assertEquals(0, o.get("exitCode").getAsInt());
        assertTrue(o.get("truncated").getAsBoolean());
        String preview = o.get("output").getAsString();
        assertTrue(preview.startsWith("HHHH"));
        assertTrue(preview.contains("FINAL_BUILD_ERROR_AT_END"), "tail error must survive");
        assertFalse(preview.contains("UNIQUE_MIDDLE_NEEDLE"), "needle should be in omitted middle");

        List<Path> logs = savedLogs();
        assertEquals(1, logs.size());
        String full = Files.readString(logs.get(0));
        assertTrue(full.contains("UNIQUE_MIDDLE_NEEDLE"), "full log must contain middle");
        assertTrue(full.contains("FINAL_BUILD_ERROR_AT_END"));
        assertTrue(full.length() > 110_000, "full log must not be capped at 64 KiB: " + full.length());

        // Read tool resolves workspace paths so the model can open the saved log directly.
        JsonObject readArgs = new JsonObject();
        readArgs.addProperty("path", logs.get(0).toAbsolutePath().toString());
        String viaRead = new ReadFileTool().execute(readArgs, new DefaultToolContext(workspace, () -> false));
        assertTrue(viaRead.contains("HHHH"));
    }

    @Test
    void noLeftoverTmpScratchFilesAfterCommand() throws Exception {
        run("echo hello");
        Path dir = workspace.resolve(".rescue/tool-output");
        if (Files.isDirectory(dir)) {
            try (Stream<Path> s = Files.list(dir)) {
                assertEquals(0L, s.count(), "no .tmp or .log leftovers for short commands");
            }
        }
    }

    @Test
    void slicedUtf8BytesInCommandOutputDoNotFailTheCall() throws Exception {
        // Emit 40 'a's + the first 2 bytes of '中' (0xE4 0xB8) via POSIX octal escapes:
        // byte-exact on every locale and coreutils/busybox version. (`cut -c` is
        // byte-based on older coreutils but character-based on multibyte builds,
        // which made `cut -c1-42` slice cleanly at a char boundary on CI runners.)
        // Previously Files.readString(REPORT) threw MalformedInputException
        // ("Input length = 2") and discarded the entire tool result.
        JsonObject o = run("printf 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\\344\\270'");
        assertEquals(0, o.get("exitCode").getAsInt());
        assertFalse(o.get("truncated").getAsBoolean());
        assertTrue(o.get("output").getAsString().contains("\uFFFD"), "sliced char replaced by U+FFFD");
        assertTrue(o.get("output").getAsString().startsWith("aaaaaaaa"));
    }

    @Test
    void readOutputLogDecodesLenientlyWithoutThrowing() throws Exception {
        Path log = workspace.resolve("output.log");
        Files.write(log, new byte[] {'a', 'b', (byte) 0xE4, (byte) 0xB8});
        assertTrue(ToolSupport.readOutputLog(log).startsWith("ab"));
    }
}
