/*
 * HDSL Rescue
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
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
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

    @Test
    void archiveAndCopyRefuseTreesContainingProtectedEntries() throws Exception {
        Path workspace = root.resolve("ws");
        Files.createDirectories(workspace.resolve("plain/sub"));
        Files.writeString(workspace.resolve("plain/a.txt"), "a");
        Files.writeString(workspace.resolve("plain/sub/b.txt"), "b");

        DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false);
        ArchiveTool archive = new ArchiveTool();
        JsonObject okZip = new JsonObject();
        okZip.addProperty("action", "create");
        okZip.addProperty("sources", "plain");
        okZip.addProperty("archive", "ok.zip");
        archive.execute(okZip, ctx);
        assertTrue(Files.isRegularFile(workspace.resolve("ok.zip")));

        JsonObject okCopy = new JsonObject();
        okCopy.addProperty("source", "plain");
        okCopy.addProperty("dest", "plain-copy");
        new CopyDirTool().execute(okCopy, ctx);
        assertTrue(Files.isRegularFile(workspace.resolve("plain-copy/sub/b.txt")));

        Path mixed = workspace.resolve("mixed");
        Files.createDirectories(mixed.resolve("nested"));
        Files.writeString(mixed.resolve("normal.txt"), "ok");
        Files.writeString(mixed.resolve("nested/server.yaml.old"), "token: secret");

        JsonObject badZip = new JsonObject();
        badZip.addProperty("action", "create");
        badZip.addProperty("sources", "mixed");
        badZip.addProperty("archive", "bad.zip");
        assertThrows(ToolException.class, () -> archive.execute(badZip, ctx));
        assertFalse(Files.exists(workspace.resolve("bad.zip")), "预检在写归档前失败，不留半包");

        JsonObject badCopy = new JsonObject();
        badCopy.addProperty("source", "mixed");
        badCopy.addProperty("dest", "mixed-copy");
        assertThrows(ToolException.class, () -> new CopyDirTool().execute(badCopy, ctx));
        assertFalse(Files.exists(workspace.resolve("mixed-copy")), "预检在复制前失败，不留半目录");
    }

    @Test
    void archiveAndCopyRefuseUnreadableSourceEntries() throws Exception {
        Path workspace = root.resolve("ws-unreadable");
        Path locked = workspace.resolve("locked");
        Files.createDirectories(locked);
        Path secretModeFile = locked.resolve("locked.txt");
        Files.writeString(secretModeFile, "unreadable");
        Files.setPosixFilePermissions(secretModeFile, java.nio.file.attribute.PosixFilePermissions.fromString("---------"));
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(
                    org.hdsl.rescue.core.AgentAccess.canRead(secretModeFile), "root 身份忽略 POSIX 权限位时跳过");
            DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false);
            JsonObject copy = new JsonObject();
            copy.addProperty("source", "locked");
            copy.addProperty("dest", "locked-copy");
            assertThrows(ToolException.class, () -> new CopyDirTool().execute(copy, ctx));
            assertFalse(Files.exists(workspace.resolve("locked-copy")));
        } finally {
            Files.setPosixFilePermissions(secretModeFile, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
        }
    }
}
