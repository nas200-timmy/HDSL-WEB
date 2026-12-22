/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 */
package org.hdsl.rescue.tool;

import com.google.gson.JsonObject;
import org.hdsl.rescue.core.Decision;
import org.hdsl.rescue.core.DefaultToolContext;
import org.hdsl.rescue.core.PermissionGate;
import org.hdsl.rescue.core.PermissionMode;
import org.hdsl.rescue.core.ToolException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PathAndArchiveSafetyTest {

    @TempDir
    Path root;

    @Test
    void newWriteCannotEscapeThroughSymlinkedParentOrDanglingLink() throws Exception {
        Path workspace = root.resolve("ws");
        Path outside = root.resolve("outside");
        Files.createDirectories(workspace.resolve("inner"));
        Files.createDirectories(outside);
        Files.createSymbolicLink(workspace.resolve("link"), outside);
        Files.createSymbolicLink(workspace.resolve("dangling"), outside.resolve("missing-subdir"));
        Files.createSymbolicLink(workspace.resolve("inside"), workspace.resolve("inner"));

        DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false);
        assertThrows(ToolException.class, () -> ctx.resolve("link/new.txt"));
        assertThrows(ToolException.class, () -> ctx.resolve("dangling/new.txt"));
        Path insideResolved = ctx.resolve("inside/ok.txt");
        assertEquals(workspace.resolve("inside/ok.txt").normalize(), insideResolved);
        Files.writeString(insideResolved, "ok");
        assertEquals("ok", Files.readString(workspace.resolve("inner/ok.txt")));
        assertFalse(Files.exists(outside.resolve("new.txt")));
    }

    @Test
    void archiveExtractionRefusesPreexistingSymlinkParentAndListIsReadOnly() throws Exception {
        Path workspace = root.resolve("ws");
        Path outside = root.resolve("outside");
        Path dest = workspace.resolve("out");
        Files.createDirectories(dest.resolve("sub"));
        Files.createDirectories(outside);
        Files.delete(dest.resolve("sub"));
        Files.createSymbolicLink(dest.resolve("sub"), outside);

        Path zip = workspace.resolve("evil.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zip))) {
            zos.putNextEntry(new ZipEntry("sub/pwn.txt"));
            zos.write("owned".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        ArchiveTool tool = new ArchiveTool();
        JsonObject extract = new JsonObject();
        extract.addProperty("action", "extract");
        extract.addProperty("archive", "evil.zip");
        extract.addProperty("dest", "out");
        DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false);
        assertThrows(Exception.class, () -> tool.execute(extract, ctx));
        assertFalse(Files.exists(outside.resolve("pwn.txt")));

        JsonObject list = new JsonObject();
        list.addProperty("action", "list");
        list.addProperty("archive", "evil.zip");
        PermissionGate gate = new PermissionGate(PermissionMode.ASK, Set.of(), null, 12345L, workspace, true);
        assertEquals(Decision.ALLOW, gate.decide(tool, list));
        assertEquals(Decision.DENY, gate.decide(tool, extract));
        assertTrue(tool.execute(list, ctx).contains("pwn.txt"));
    }
}
