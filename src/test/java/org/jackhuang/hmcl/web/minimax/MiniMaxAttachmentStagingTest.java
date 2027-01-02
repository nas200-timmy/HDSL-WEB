package org.jackhuang.hmcl.web.minimax;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class MiniMaxAttachmentStagingTest {

    @TempDir
    Path tempDir;

    @Test
    void stagesBytesInsideRandomSubdirWithSanitizedNameAndReadsBackExactBytes() throws Exception {
        String content = "秘密代号 BLUE-PANDA-测试";
        byte[] raw = content.getBytes(StandardCharsets.UTF_8);
        MiniMaxAttachmentStaging.StagedAttachment st = MiniMaxAttachmentStaging.stage(
                tempDir, "../../目录/报告:最终版.txt", "text/plain",
                Base64.getEncoder().encodeToString(raw));

        Path p = Path.of(st.filePath());
        assertTrue(Files.exists(p));
        assertEquals(content, Files.readString(p, StandardCharsets.UTF_8));
        assertEquals("报告_最终版.txt", st.fileName());
        assertEquals(raw.length, st.sizeBytes());
        Path expectedRoot = tempDir.resolve("staged-attachments").toRealPath();
        assertEquals(expectedRoot, p.toRealPath().getParent().getParent());
        try {
            var perms = Files.getPosixFilePermissions(p);
            assertEquals(java.util.Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms);
        } catch (UnsupportedOperationException ignored) {
            // non-POSIX host
        }
    }

    @Test
    void rejectsInvalidNamesEmptyAndBadBase64AndOversize() {
        assertThrows(IllegalArgumentException.class, () -> MiniMaxAttachmentStaging.stage(tempDir, "..", null, "aGk="));
        assertThrows(IllegalArgumentException.class, () -> MiniMaxAttachmentStaging.stage(tempDir, "   ", null, "aGk="));
        assertThrows(IllegalArgumentException.class, () -> MiniMaxAttachmentStaging.stage(tempDir, "a.txt", null, ""));
        assertThrows(IllegalArgumentException.class, () -> MiniMaxAttachmentStaging.stage(tempDir, "a.txt", null, "!!!not-base64"));
        assertThrows(IllegalArgumentException.class, () -> MiniMaxAttachmentStaging.stage(tempDir, "a.txt", null, ""));
        assertThrows(IllegalArgumentException.class, () -> MiniMaxAttachmentStaging.stage(
                tempDir, "a.bin", null, Base64.getEncoder().encodeToString(new byte[(int) MiniMaxAttachmentStaging.MAX_FILE_BYTES + 1])));
    }

    @Test
    void staleCleanupRemovesOnlyOldRegularFilesAndSkipsSymlinks() throws Exception {
        Path root = tempDir.resolve("staged-attachments");
        Files.createDirectories(root);
        Path oldDir = Files.createDirectory(root.resolve("attachment-old"));
        Files.writeString(oldDir.resolve("file-old.txt"), "old");
        Files.setLastModifiedTime(oldDir, java.nio.file.attribute.FileTime.fromMillis(1_000));
        Path freshDir = Files.createDirectory(root.resolve("attachment-fresh"));
        Files.writeString(freshDir.resolve("file-new.txt"), "new");
        Files.setLastModifiedTime(freshDir, java.nio.file.attribute.FileTime.fromMillis(9_950_000));

        Path outside = tempDir.resolve("outside.txt");
        Files.writeString(outside, "keep me");
        Path trapDir = Files.createDirectory(root.resolve("attachment-trap"));
        Files.createSymbolicLink(trapDir.resolve("file-link"), outside);
        Files.setLastModifiedTime(trapDir, java.nio.file.attribute.FileTime.fromMillis(1_000));

        int removed = MiniMaxAttachmentStaging.cleanupStale(root, 10_000_000, 100_000);
        assertEquals(1, removed);
        assertTrue(Files.exists(trapDir), "非空目录不强删");
        assertFalse(Files.exists(oldDir));
        assertTrue(Files.exists(freshDir.resolve("file-new.txt")));
        assertTrue(Files.exists(outside), "symlink target outside must never be deleted");
    }
}
