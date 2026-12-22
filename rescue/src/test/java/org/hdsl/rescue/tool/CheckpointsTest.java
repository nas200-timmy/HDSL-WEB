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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Checkpoint backups record the original workspace-relative path so the
/// management page can restore them safely, and a restore is itself undoable.
class CheckpointsTest {

    @TempDir
    Path workspace;

    @Test
    void backupRecordsOriginalPathAndRestoreRewritesIt() throws Exception {
        Path file = workspace.resolve("src/App.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "before");

        Path backup = Checkpoints.backup(workspace, file);
        assertTrue(Files.isRegularFile(backup));
        Files.writeString(file, "after-edit");

        var entries = Checkpoints.list(workspace);
        assertEquals(1, entries.size());
        assertEquals("src/App.java", entries.get(0).originalPath());

        Path restored = Checkpoints.restore(workspace, backup.getFileName().toString());
        assertEquals(file, restored);
        assertEquals("before", Files.readString(file));
    }

    @Test
    void restoreRejectsPathTraversal() throws Exception {
        Files.writeString(workspace.resolve("outside.txt"), "x");
        Checkpoints.backup(workspace, workspace.resolve("outside.txt"));
        String name = Checkpoints.list(workspace).get(0).backupName();

        assertThrows(IOException.class, () -> Checkpoints.restore(workspace, "../" + name));
        assertThrows(IOException.class, () -> Checkpoints.restore(workspace, "a/b"));
        assertThrows(IOException.class, () -> Checkpoints.restore(workspace, "missing"));
    }

    @Test
    void restoreRefusesSecretTargetsSymlinkBackupsAndSymlinkParents() throws Exception {
        Path file = workspace.resolve("notes.txt");
        Files.writeString(file, "v1");
        Path first = Checkpoints.backup(workspace, file);
        String name = first.getFileName().toString();
        Path dir = workspace.resolve(".rescue/checkpoints");
        Path outside = Files.createTempDirectory("hdsl-cp-outside");

        Files.writeString(workspace.resolve(".env"), "secret=1");
        Files.writeString(dir.resolve("fake-orig.orig"), ".env");
        Files.copy(first, dir.resolve("fake-orig"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        assertThrows(IOException.class, () -> Checkpoints.restore(workspace, "fake-orig"));

        Files.createSymbolicLink(dir.resolve("linked"), outside.resolve("anything"));
        Files.writeString(dir.resolve("linked.orig"), "notes.txt");
        assertThrows(IOException.class, () -> Checkpoints.restore(workspace, "linked"));

        Path sub = workspace.resolve("sub");
        Files.createDirectories(sub);
        Files.writeString(sub.resolve("inner.txt"), "inner-v1");
        Path innerBackup = Checkpoints.backup(workspace, sub.resolve("inner.txt"));
        String innerName = innerBackup.getFileName().toString();
        Files.delete(sub.resolve("inner.txt"));
        Files.delete(sub);
        Files.createSymbolicLink(sub, outside);
        assertThrows(IOException.class, () -> Checkpoints.restore(workspace, innerName));
    }

    @Test
    void restoringBacksUpCurrentContentFirst() throws Exception {
        Path file = workspace.resolve("note.txt");
        Files.writeString(file, "v1");
        Path firstBackup = Checkpoints.backup(workspace, file);
        Files.writeString(file, "v2");

        Checkpoints.restore(workspace, firstBackup.getFileName().toString());
        assertEquals("v1", Files.readString(file));
        assertTrue(Checkpoints.list(workspace).size() >= 2, "the pre-restore backup is kept");
    }
}
