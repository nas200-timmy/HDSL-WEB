package org.jackhuang.hmcl.web.rescue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.hdsl.rescue.core.ToolException;
import org.jackhuang.hmcl.web.chat.ChatStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class InspectDatabaseToolTest {

    private static JsonObject args(String action, String... kv) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        for (int i = 0; i + 1 < kv.length; i += 2) {
            o.addProperty(kv[i], kv[i + 1]);
        }
        return o;
    }

    @Test
    void requiresDeveloperAuthorizationBeforeDoingAnything(@TempDir Path dir) throws Exception {
        try (ChatStore store = new ChatStore(dir)) {
            InspectDatabaseTool tool = new InspectDatabaseTool(dir, store, () -> false);
            ToolException err = assertThrows(ToolException.class,
                    () -> tool.execute(args("snapshot"), null));
            assertTrue(err.getMessage().contains("developer_elevation_required"), err.getMessage());
            assertFalse(Files.exists(dir.resolve("rescue").resolve("db-inspection")),
                    "unauthorized call must not create any snapshot files");
        }
    }

    @Test
    void snapshotIsolatesFromFormalBackupsAndQueriesRunOnPointInTimeCopy(@TempDir Path dir) throws Exception {
        Path formalBackupRoot = dir.resolve("backup");
        Files.createDirectories(formalBackupRoot.resolve("chat-backup-20260101-030000"));
        // Seed a fake manifest in formal backup so prune could target it if quota were shared
        Files.writeString(formalBackupRoot.resolve("chat-backup-20260101-030000").resolve("manifest.json"),
                "{\"createdAt\":\"2026-01-01T03:00:00Z\",\"complete\":true}");

        try (ChatStore store = new ChatStore(dir)) {
            var s1 = store.createSession("default", "原始会话", "m", "acc");
            store.appendUserNode(s1.id(), "第一条测试内容 DROP TABLE; --", "m", List.of());

            InspectDatabaseTool tool = new InspectDatabaseTool(dir, store, () -> true);
            JsonObject snap = JsonParser.parseString(tool.execute(args("snapshot"), null)).getAsJsonObject();
            String snapshotId = snap.get("snapshotId").getAsString();
            Path sqlPath = Path.of(snap.get("sqlPath").getAsString());
            assertTrue(Files.isRegularFile(sqlPath), "sqlPath must exist for external Python analysis");
            assertTrue(Files.isRegularFile(Path.of(snap.get("snapshotDir").getAsString()).resolve("manifest.json")));
            assertFalse(sqlPath.toString().startsWith(formalBackupRoot.toString()),
                    "inspection snapshot must NOT go into formal /backup directory");

            // Schema action lists real chat tables with counts
            JsonObject schema = JsonParser.parseString(
                    tool.execute(args("schema", "snapshotId", snapshotId), null)).getAsJsonObject();
            assertEquals(snapshotId, schema.get("snapshotId").getAsString());
            boolean sawSessionTable = false;
            for (var t : schema.getAsJsonArray("tables")) {
                if ("chat_session".equals(t.getAsJsonObject().get("table").getAsString())) {
                    sawSessionTable = true;
                    assertEquals(1, t.getAsJsonObject().get("rowCount").getAsInt());
                }
            }
            assertTrue(sawSessionTable);

            // Write a new message into production AFTER the snapshot was taken
            store.appendUserNode(s1.id(), "备份之后新加的生产消息", "m", List.of());

            // Query with string literal '...' (must not be stripped from executed SQL) + reuse snapshotId
            JsonObject q = JsonParser.parseString(tool.execute(args("query", "snapshotId", snapshotId,
                    "sql", "SELECT content FROM chat_message WHERE content LIKE '%DROP TABLE%'"), null)).getAsJsonObject();
            assertEquals(snapshotId, q.get("snapshotId").getAsString(), "reuses the exact snapshotId");
            assertEquals(1, q.get("rowCount").getAsInt());
            assertEquals("第一条测试内容 DROP TABLE; --",
                    q.getAsJsonArray("rows").get(0).getAsJsonArray().get(0).getAsString());
            assertEquals(sqlPath.toString(), q.get("sqlPath").getAsString());

            // Same copy still sees 2 rows (1 user node produced? check user+assistant) vs fresh snapshot sees more
            JsonObject oldTotal = JsonParser.parseString(tool.execute(args("query", "snapshotId", snapshotId,
                    "sql", "SELECT COUNT(*) AS c FROM chat_message"), null)).getAsJsonObject();
            JsonObject newTotal = JsonParser.parseString(tool.execute(args("query",
                    "sql", "SELECT COUNT(*) AS c FROM chat_message"), null)).getAsJsonObject();
            long oldCount = oldTotal.getAsJsonArray("rows").get(0).getAsJsonArray().get(0).getAsInt();
            long newCount = newTotal.getAsJsonArray("rows").get(0).getAsJsonArray().get(0).getAsInt();
            assertTrue(newCount > oldCount, "old snapshot must be frozen while fresh backup sees newer rows: old="
                    + oldCount + " new=" + newCount);

            // Formal backup directory must be completely untouched by snapshot/query operations
            assertTrue(Files.isDirectory(formalBackupRoot.resolve("chat-backup-20260101-030000")));
            assertEquals(1, Files.list(formalBackupRoot).count());

            // Production DB is completely unaffected and still writable/readable
            assertTrue(store.countMessages() > newCount || store.countMessages() == newCount);
        }
    }

    @Test
    void readOnlySqlValidatorRejectsWritesScriptsAndMultiStatements() throws Exception {
        assertThrows(ToolException.class, () ->
                InspectDatabaseTool.validateReadOnlySql("UPDATE chat_setting SET value='x'"));
        assertThrows(ToolException.class, () ->
                InspectDatabaseTool.validateReadOnlySql("SELECT * FROM chat_message; DROP TABLE chat_session"));
    }

    @Test
    void readOnlyValidatorFineDetails() throws Exception {
        // Multi-statement outside strings IS rejected
        assertThrows(ToolException.class, () ->
                InspectDatabaseTool.validateReadOnlySql("SELECT 1; DELETE FROM chat_message"));
        // Dangerous H2 functions, keywords and lock clauses rejected
        String[] bad = {
                "RUNSCRIPT FROM '/etc/passwd'",
                "SELECT CSVREAD('/etc/passwd')",
                "SELECT CSVWRITE('/tmp/out.csv', 'SELECT * FROM chat_message')",
                "CALL DELETE FROM chat_message",
                "SELECT * FROM chat_message FOR UPDATE",
                "SET SESSION READ_ONLY = FALSE",
                "BACKUP TO '/tmp/x.zip'",
                "WITH x AS (SELECT 1) DELETE FROM chat_message",
                "SELECT FILE_READ('/data/auth/users.json')",
                "SELECT file_read('/etc/passwd')",
                "SELECT \"FILE_READ\"('/data/server.yaml')",
                "SELECT \"file_read\"('/data/server.yaml')",
                "SELECT * FROM chat_message INTO stolen_backup"
        };
        for (String s : bad) {
            assertThrows(ToolException.class, () -> InspectDatabaseTool.validateReadOnlySql(s),
                    "should reject: " + s);
        }
        // 单引号字符串字面量里提到函数名或写关键词只是数据，必须照常放行
        assertEquals("SELECT 'FILE_READ' AS label",
                InspectDatabaseTool.validateReadOnlySql("SELECT 'FILE_READ' AS label"));
        // Legal read-only queries with tricky strings / WITH / trailing semicolon pass
        assertEquals("SELECT 'DROP TABLE chat_message; --' AS note",
                InspectDatabaseTool.validateReadOnlySql("SELECT 'DROP TABLE chat_message; --' AS note;"));
        assertEquals("WITH t AS (SELECT title FROM chat_session WHERE title LIKE '%update%') SELECT * FROM t",
                InspectDatabaseTool.validateReadOnlySql("WITH t AS (SELECT title FROM chat_session WHERE title LIKE '%update%') SELECT * FROM t"));
        assertEquals("SELECT 1 -- comment with DROP TABLE",
                InspectDatabaseTool.validateReadOnlySql("SELECT 1 -- comment with DROP TABLE").trim());
    }
}
