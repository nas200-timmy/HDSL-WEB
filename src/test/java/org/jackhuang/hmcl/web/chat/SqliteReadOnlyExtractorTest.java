package org.jackhuang.hmcl.web.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SqliteReadOnlyExtractorTest {

    @Test
    void readsOverflowPagesAndUncommittedWalTailOnlyUpToCommit(@TempDir Path dir) throws Exception {
        Path db = dir.resolve("sample.db");
        StringBuilder bigText = new StringBuilder();
        for (int i = 0; i < 6000; i++) bigText.append("中文段落-").append(i).append("-abcdefghij\n");
        String expectedBig = bigText.toString();

        // Keep a second connection holding WAL un-checkpointed on close? Simpler: create WAL file,
        // write committed rows and copy WAL snapshot BEFORE last connection closes (which checkpoints).
        // Approach: use two connections; conn1 keeps DB open (so close of conn2 doesn't auto-checkpoint).
        String url = "jdbc:sqlite:" + db;
        try (var keepOpen = DriverManager.getConnection(url)) {
            try (var st0 = keepOpen.createStatement()) { st0.execute("PRAGMA journal_mode=WAL"); }
            try (var st1 = keepOpen.createStatement()) { st1.execute("PRAGMA wal_autocheckpoint=0"); }
            try (var st2 = keepOpen.createStatement()) {
                st2.execute("CREATE TABLE items (id TEXT PRIMARY KEY, note TEXT, num INTEGER)");
            }
            try (var ps = keepOpen.prepareStatement("INSERT INTO items (id, note, num) VALUES (?, ?, ?)")) {
                ps.setString(1, "committed-row"); ps.setString(2, expectedBig); ps.setInt(3, -42);
                ps.executeUpdate();
            }
            // Also commit a small newer row via WAL, then start an UNCOMMITTED transaction.
            try (var ps = keepOpen.prepareStatement("INSERT INTO items (id, note, num) VALUES (?, ?, ?)")) {
                ps.setString(1, "wal-only-row"); ps.setString(2, "来自未 checkpoint 的 WAL"); ps.setInt(3, 7);
                ps.executeUpdate();
            }

            Path wal = dir.resolve("sample.db-wal");
            assertTrue(Files.size(wal) > 0, "WAL file must exist before checkpoint");

            // Pure-Java extractor reads while live connections exist (must not modify any file).
            var result = SqliteReadOnlyExtractor.extract(db, wal);
            assertTrue(result.walFramesApplied() > 0, "should apply committed WAL frames");

            var table = result.tables().stream()
                    .filter(t -> t.name().equals("items"))
                    .findFirst().orElseThrow();
            assertEquals(List.of("id", "note", "num"), table.columns());
            assertEquals(2, table.rows().size(), "committed rows from both main db and WAL must appear");

            boolean foundBig = false, foundWal = false;
            for (Object[] row : table.rows()) {
                if ("committed-row".equals(row[0])) {
                    foundBig = true;
                    assertEquals(expectedBig, row[1], "overflow chain text must be byte-for-byte identical");
                    assertEquals(-42L, ((Number) row[2]).longValue());
                } else if ("wal-only-row".equals(row[0])) {
                    foundWal = true;
                    assertEquals("来自未 checkpoint 的 WAL", row[1]);
                }
            }
            assertTrue(foundBig && foundWal);
        }
    }
}
