package org.hdsl.studio.db;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 迁移必须幂等：早期版本把 v4 写在 v3 前面，库可能停在 3 且已有 token 列。 */
class DbMigrationTest {

    @TempDir
    Path dir;

    @Test
    void reopeningADatabaseThatAlreadyHasTheTokenColumnDoesNotThrow() throws Exception {
        Path file = dir.resolve("studio.db");
        try (Db db = new Db(file)) {
            // 模拟旧版本：版本号退回 3，但 token 列已经加过。
            Db.setUserVersion(db.conn(), 3);
        }
        // 再开一次就是升级路径：v4 必须发现列已存在并跳过 ALTER。
        try (Db db = new Db(file)) {
            assertEquals(13, Db.readUserVersion(db.conn()));
            assertTrue(Db.hasColumn(db.conn(), "conversation", "web_search"), "v11 必须补上会话级联网搜索开关");
            assertTrue(Db.hasColumn(db.conn(), "message", "tool_history_json"), "v12 必须补上工具轮次历史列");
            assertTrue(Db.hasColumn(db.conn(), "message", "row_seq"), "v13 必须补上自增行序列");
        }
    }

    @Test
    void builtinStylePresetsAreSeededOnceAndSurviveReopen() throws Exception {
        Path file = dir.resolve("presets.db");
        int firstCount;
        try (Db db = new Db(file)) {
            firstCount = countStyleProfiles(db);
            assertEquals(4, firstCount);
            try (Statement st = db.conn().createStatement()) {
                st.executeUpdate("UPDATE style_profile SET enabled = 0, name = '改过的名字'"
                        + " WHERE id = 'preset-chibi'");
            }
        }
        // 重开只跑迁移的补齐逻辑：不能再插一份，也不能覆盖用户停用/改名。
        try (Db db = new Db(file)) {
            assertEquals(4, countStyleProfiles(db));
            try (Statement st = db.conn().createStatement();
                    var rs = st.executeQuery("SELECT enabled, name, builtin FROM style_profile"
                            + " WHERE id = 'preset-chibi'")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt("enabled"));
                assertEquals("改过的名字", rs.getString("name"));
                assertEquals(1, rs.getInt("builtin"));
            }
        }
    }

    @Test
    void migratesLegacySqliteDatabaseAndUncommittedCheckpointWalIntoH2() throws Exception {
        Path legacyDb = dir.resolve("studio.db");
        Path legacyWal = dir.resolve("studio.db-wal");
        try (InputStream in = getClass().getResourceAsStream("/legacy-studio/studio.db")) {
            assertNotNull(in, "missing test fixture legacy-studio/studio.db");
            Files.copy(in, legacyDb);
        }
        try (InputStream in = getClass().getResourceAsStream("/legacy-studio/studio.db-wal")) {
            assertNotNull(in, "missing test fixture legacy-studio/studio.db-wal");
            Files.copy(in, legacyWal);
        }
        String beforeSha = sha256(legacyDb);

        try (Db db = new Db(legacyDb)) {
            assertTrue(Files.isRegularFile(dir.resolve("studio.mv.db")), "应生成 H2 的 studio.mv.db");
            assertEquals(13, Db.readUserVersion(db.conn()));
            try (Statement st = db.conn().createStatement()) {
                assertEquals("alice", singleString(st, "SELECT username FROM user WHERE id='u1'"));
                assertEquals("默认项目", singleString(st, "SELECT name FROM project WHERE id='p1'"));
                assertEquals("来自 SQLite 主文件",
                        singleString(st, "SELECT content FROM message WHERE id='m1'"));
                // 这条只在未 checkpoint 的 WAL 里，必须在纯 Java WAL 回放后读出来
                assertEquals("只在 WAL 里的最新回复",
                        singleString(st, "SELECT content FROM message WHERE id='m2-wal'"));
                assertEquals("旧会话", singleString(st, "SELECT title FROM conversation WHERE id='c1'"));
                // 旧表缺少的新增列由 H2 DEFAULT 补齐
                assertEquals(0, singleInt(st, "SELECT web_search FROM conversation WHERE id='c1'"));
                assertEquals(0, singleInt(st, "SELECT favorite FROM asset WHERE id='a1'"));

                // 用户改过的内置预设不能被播种覆盖
                assertEquals("用户改过的预设名",
                        singleString(st, "SELECT name FROM style_profile WHERE id='preset-chibi'"));
                assertEquals(0, singleInt(st, "SELECT enabled FROM style_profile WHERE id='preset-chibi'"));
                assertEquals(1, countStyleProfiles(db), "legacy v12 已是最高预设版本，不应重跑 v10 播种覆盖/补插");

                // row_seq 保持 SQLite 原始插入顺序（同毫秒/批量导入顺序稳定）
                long seqA1 = singleLong(st, "SELECT row_seq FROM asset WHERE id='a1'");
                long seqA2 = singleLong(st, "SELECT row_seq FROM asset WHERE id='a2-wal'");
                assertTrue(seqA1 < seqA2, "旧数据插入顺序必须保留: " + seqA1 + " vs " + seqA2);
                assertTrue(seqA1 > 0);
            }

            // 新写入的 H2 数据落库并可追加在序列末尾
            try (Statement st = db.conn().createStatement()) {
                st.execute("INSERT INTO message(id, conversation_id, role, content, created_at)"
                        + " VALUES('m3-h2','c1','user','迁移后新增',1600)");
            }
            long seqA2 = singleLong(db.conn().createStatement(), "SELECT row_seq FROM asset WHERE id='a2-wal'");
            long seqM3 = singleLong(db.conn().createStatement(), "SELECT row_seq FROM message WHERE id='m3-h2'");
            assertTrue(seqM3 > 0 && seqM3 > seqA2);
        }

        // 原 SQLite 文件一个字节未动；重开直接走 H2，不重复迁移
        assertEquals(beforeSha, sha256(legacyDb));
        assertTrue(Files.exists(legacyWal));
        try (Db db = new Db(legacyDb)) {
            assertEquals("迁移后新增", singleString(db.conn().createStatement(),
                    "SELECT content FROM message WHERE id='m3-h2'"));
            assertEquals(13, Db.readUserVersion(db.conn()));
        }
    }

    private static String singleString(Statement st, String sql) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next(), "no row for: " + sql);
            return rs.getString(1);
        }
    }

    private static int singleInt(Statement st, String sql) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next(), "no row for: " + sql);
            return rs.getInt(1);
        }
    }

    private static long singleLong(Statement st, String sql) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next(), "no row for: " + sql);
            return rs.getLong(1);
        }
    }

    private static String sha256(Path f) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(f)));
    }

    private int countStyleProfiles(Db db) throws Exception {
        try (Statement st = db.conn().createStatement();
                var rs = st.executeQuery("SELECT COUNT(*) FROM style_profile")) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
