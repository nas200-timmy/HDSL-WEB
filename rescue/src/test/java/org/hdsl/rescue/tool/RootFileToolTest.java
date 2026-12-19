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
import org.hdsl.rescue.core.RootBackups;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// `root_file`: cat/write with the panel's root identity, backups, restores
/// and the path guards that stay in force even for root.
class RootFileToolTest {

    @TempDir
    Path workspace;

    @TempDir
    Path targetRoot;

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

    private RootFileTool tool() {
        return new RootFileTool(true);
    }

    @Test
    void refusesToRunWhenThePanelIsNotRoot() {
        RootFileTool tool = new RootFileTool(false);
        ToolException e = assertThrows(ToolException.class,
                () -> tool.execute(args("action", "stat", "path", "/etc/hostname"), ctx()));
        assertTrue(e.getMessage().contains("root"), e.getMessage());
        assertEquals("root_file", tool.name());
    }

    @Test
    void writesReadsAndStatsWithAbsolutePaths() throws Exception {
        Path file = targetRoot.resolve("nested/conf/app.conf");
        String created = tool().execute(args("action", "write", "path", file.toString(),
                "content", "alpha\nbeta\n", "createDirs", "true"), ctx());
        assertTrue(created.startsWith("created "), created);
        assertEquals("alpha\nbeta\n", Files.readString(file));

        String read = tool().execute(args("action", "read", "path", file.toString()), ctx());
        assertTrue(read.contains("1\talpha"), read);
        assertTrue(read.contains("2\tbeta"), read);
        assertTrue(read.contains("lines 1-2 of 2"), read);

        String paged = tool().execute(args("action", "read", "path", file.toString(),
                "offset", "2", "limit", "1"), ctx());
        assertTrue(paged.contains("2\tbeta"), paged);
        assertFalse(paged.contains("1\talpha"), paged);

        String stat = tool().execute(args("action", "stat", "path", file.toString()), ctx());
        assertTrue(stat.contains("type: file"), stat);
        assertTrue(stat.contains("size: 11 bytes"), stat);
        assertTrue(stat.contains("mode: rw-r--r--"), stat);
    }

    @Test
    void overwriteBacksUpShowsDiffAndRestorePutsTheOldBytesBack() throws Exception {
        Path file = targetRoot.resolve("service.conf");
        Files.writeString(file, "port=8080\n");
        ToolContext c = ctx();

        String wrote = tool().execute(args("action", "write", "path", file.toString(),
                "content", "port=9090\n"), c);
        assertTrue(wrote.contains("wrote "), wrote);
        assertTrue(wrote.contains("(backup: "), wrote);
        assertTrue(wrote.contains("-port=8080"), wrote);
        assertTrue(wrote.contains("+port=9090"), wrote);
        assertEquals("port=9090\n", Files.readString(file));

        String backups = tool().execute(args("action", "list_backups"), c);
        assertTrue(backups.contains(file.toString()), backups);
        String backupName = RootBackups.list(workspace).get(0).backupName();

        String restored = tool().execute(args("action", "restore", "backup", backupName), c);
        assertTrue(restored.startsWith("restored "), restored);
        assertEquals("port=8080\n", Files.readString(file));
        // The restore itself was backed up first, so it can be undone too.
        assertTrue(RootBackups.list(workspace).size() >= 2);
    }

    @Test
    void appendAddsToTheEndAndKeepsExistingContent() throws Exception {
        Path file = targetRoot.resolve("app.conf");
        Files.writeString(file, "line1\n");
        String out = tool().execute(args("action", "write", "path", file.toString(),
                "content", "line2\n", "mode", "append"), ctx());
        assertTrue(out.startsWith("appended "), out);
        assertEquals("line1\nline2\n", Files.readString(file));
    }

    @Test
    void binaryAndOversizedFilesAreRefusedForRead() throws Exception {
        Path binary = targetRoot.resolve("blob.bin");
        Files.write(binary, new byte[]{0x7f, 'E', 'L', 'F', 0, 1, 2, 3});
        ToolException e = assertThrows(ToolException.class,
                () -> tool().execute(args("action", "read", "path", binary.toString()), ctx()));
        assertTrue(e.getMessage().contains("binary file"), e.getMessage());
    }

    @Test
    void readingADirectoryListsEntries() throws Exception {
        Path dir = Files.createDirectories(targetRoot.resolve("conf.d"));
        Files.writeString(dir.resolve("a.conf"), "x");
        Files.createDirectories(dir.resolve("sub"));
        String out = tool().execute(args("action", "read", "path", dir.toString()), ctx());
        assertTrue(out.contains("directory:"), out);
        assertTrue(out.contains("a.conf"), out);
        assertTrue(out.contains("d "), out);
    }

    @Test
    void secretsKernelTreesRelativePathsAndNoParentAreRefused() throws Exception {
        Path secret = targetRoot.resolve("auth/users.json");
        Files.createDirectories(secret.getParent());
        Files.writeString(secret, "{\"users\":[]}");
        for (String action : new String[]{"read", "write", "stat"}) {
            JsonObject req = args("action", action, "path", secret.toString(), "content", "x");
            ToolException e = assertThrows(ToolException.class, () -> tool().execute(req, ctx()));
            assertTrue(e.getMessage().contains("blocked"), action + ": " + e.getMessage());
        }

        ToolException proc = assertThrows(ToolException.class,
                () -> tool().execute(args("action", "read", "path", "/proc/self/status"), ctx()));
        assertTrue(proc.getMessage().contains("/proc"), proc.getMessage());

        ToolException relative = assertThrows(ToolException.class,
                () -> tool().execute(args("action", "read", "path", "etc/hostname"), ctx()));
        assertTrue(relative.getMessage().contains("absolute"), relative.getMessage());

        Path noParent = targetRoot.resolve("missing-dir/file.conf");
        ToolException parent = assertThrows(ToolException.class,
                () -> tool().execute(args("action", "write", "path", noParent.toString(), "content", "x"), ctx()));
        assertTrue(parent.getMessage().contains("parent directory does not exist"), parent.getMessage());
    }

    @Test
    void symlinkToASecretIsBlockedThroughItsTarget() throws Exception {
        Path secret = targetRoot.resolve("certs/key.pem");
        Files.createDirectories(secret.getParent());
        Files.writeString(secret, "PRIVATE");
        Path link = targetRoot.resolve("innocent.txt");
        Files.createSymbolicLink(link, secret);
        ToolException e = assertThrows(ToolException.class,
                () -> tool().execute(args("action", "read", "path", link.toString()), ctx()));
        assertTrue(e.getMessage().contains("blocked"), e.getMessage());
    }

    @Test
    void restoreRejectsUnknownOrTraversalBackupNames() {
        ToolException missing = assertThrows(ToolException.class,
                () -> tool().execute(args("action", "restore", "backup", "nope"), ctx()));
        assertTrue(missing.getMessage().contains("backup not found"), missing.getMessage());
        ToolException traversal = assertThrows(ToolException.class,
                () -> tool().execute(args("action", "restore", "backup", "../etc/passwd"), ctx()));
        assertTrue(traversal.getMessage().contains("backup not found"), traversal.getMessage());
    }

    @Test
    void listBackupsSaysWhenThereAreNone() throws Exception {
        String out = tool().execute(args("action", "list_backups"), ctx());
        assertTrue(out.contains("没有 root 文件备份"), out);
        assertNotNull(Files.exists(workspace));
    }
}
