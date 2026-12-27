package org.jackhuang.hmcl.web.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SqliteReadOnlyExtractorTest {

    private static Path resource(String name, Path target) throws Exception {
        try (InputStream in = SqliteReadOnlyExtractorTest.class.getResourceAsStream("/chat-legacy/" + name)) {
            assertNotNull(in, "missing test fixture " + name);
            Files.copy(in, target);
        }
        return target;
    }

    @Test
    void readsOverflowPagesAndCommittedWalRows(@TempDir Path dir) throws Exception {
        Path db = resource("sample.db", dir.resolve("sample.db"));
        Path wal = resource("sample.db-wal", dir.resolve("sample.db-wal"));

        var result = SqliteReadOnlyExtractor.extract(db, wal);
        assertTrue(result.walFramesApplied() > 0, "should apply committed WAL frames");

        var table = result.tables().stream()
                .filter(t -> t.name().equals("items"))
                .findFirst().orElseThrow();
        assertEquals(List.of("id", "note", "num"), table.columns());
        assertEquals(2, table.rows().size(), "committed rows from both main db and WAL must appear");

        StringBuilder expectedBig = new StringBuilder();
        for (int i = 0; i < 6000; i++) expectedBig.append("中文段落-").append(i).append("-abcdefghij\n");
        boolean foundBig = false, foundWal = false;
        for (Object[] row : table.rows()) {
            if ("committed-row".equals(row[0])) {
                foundBig = true;
                assertEquals(expectedBig.toString(), row[1], "overflow chain text must be byte-for-byte identical");
                assertEquals(-42L, ((Number) row[2]).longValue());
            } else if ("wal-only-row".equals(row[0])) {
                foundWal = true;
                assertEquals("来自未 checkpoint 的 WAL", row[1]);
            }
        }
        assertTrue(foundBig && foundWal);
    }
}
