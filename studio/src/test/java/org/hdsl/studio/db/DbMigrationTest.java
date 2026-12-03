package org.hdsl.studio.db;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.sql.Statement;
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
            try (Statement st = db.conn().createStatement()) {
                st.execute("PRAGMA user_version=3");
            }
        }
        // 再开一次就是升级路径：v4 必须发现列已存在并跳过 ALTER。
        try (Db db = new Db(file)) {
            int version;
            try (Statement st = db.conn().createStatement();
                    var rs = st.executeQuery("PRAGMA user_version")) {
                version = rs.next() ? rs.getInt(1) : 0;
            }
            assertEquals(12, version);
            try (Statement st = db.conn().createStatement();
                    var rs = st.executeQuery("PRAGMA table_info(conversation)")) {
                boolean hasWebSearch = false;
                while (rs.next()) {
                    if ("web_search".equalsIgnoreCase(rs.getString("name"))) {
                        hasWebSearch = true;
                    }
                }
                assertTrue(hasWebSearch, "v11 必须补上会话级联网搜索开关");
            }
            try (Statement st = db.conn().createStatement();
                    var rs = st.executeQuery("PRAGMA table_info(message)")) {
                boolean hasToolHistory = false;
                while (rs.next()) {
                    if ("tool_history_json".equalsIgnoreCase(rs.getString("name"))) {
                        hasToolHistory = true;
                    }
                }
                assertTrue(hasToolHistory, "v12 必须补上工具轮次历史列");
            }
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

    private static int countStyleProfiles(Db db) throws Exception {
        try (Statement st = db.conn().createStatement();
                var rs = st.executeQuery("SELECT count(*) FROM style_profile")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }
}
