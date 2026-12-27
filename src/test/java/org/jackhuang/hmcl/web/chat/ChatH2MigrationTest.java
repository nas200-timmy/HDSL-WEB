package org.jackhuang.hmcl.web.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ChatH2MigrationTest {

    private static Path copyResource(String name, Path target) throws Exception {
        try (InputStream in = ChatH2MigrationTest.class.getResourceAsStream("/chat-legacy/" + name)) {
            assertNotNull(in, "missing test fixture " + name);
            Files.copy(in, target);
        }
        return target;
    }

    @Test
    void freshStoreUsesPureJavaH2Only(@TempDir Path dir) throws Exception {
        try (ChatStore store = new ChatStore(dir)) {
            ChatStore.Session s = store.createSession("default", "全新会话", "m", "acc");
            store.appendUserNode(s.id(), "hello h2", "m", List.of());
            store.putSetting("theme", "paper");
        }
        Path chat = dir.resolve("chat");
        assertTrue(Files.isRegularFile(chat.resolve("chat.mv.db")));
        assertFalse(Files.exists(chat.resolve("chat.db")));
        try (ChatStore reopened = new ChatStore(dir)) {
            assertEquals(1, reopened.countSessions());
            assertEquals("paper", reopened.setting("theme"));
        }
    }

    @Test
    void legacySqliteChatDbIsMigratedWithPureJavaReader(@TempDir Path dir) throws Exception {
        Path chat = dir.resolve("chat");
        Files.createDirectories(chat);
        copyResource("legacy-chat.db", chat.resolve("chat.db"));

        try (ChatStore store = new ChatStore(dir)) {
            assertEquals(1, store.countSessions());
            var sessions = store.sessions(null);
            assertEquals("旧 SQLite 会话", sessions.get(0).title());
            assertEquals("legacy-assistant", sessions.get(0).assistantId());
            var ctx = store.context(sessions.get(0).id());
            assertEquals(1, ctx.size());
            String content = ctx.get(0).active().content();
            assertTrue(content.startsWith("旧库长消息-0-中文内容\n"));
            assertTrue(content.endsWith("旧库长消息-2499-中文内容\n"));
            assertEquals("paper", store.setting("theme"));
            assertEquals(128000, store.capability("acc", "m").maxContext());
            assertNotNull(store.profile("acc"));
            assertNotNull(store.assistant("legacy-assistant"));
            assertNotNull(store.assistant("default"), "built-in default assistant should still be seeded");
            // 迁移后的 H2 应立刻可写
            ChatStore.Session added = store.createSession("default", "迁移后新会话", "m", "acc");
            store.appendUserNode(added.id(), "new after migration", "m", List.of());
        }
        assertTrue(Files.isRegularFile(chat.resolve("chat.mv.db")));
        assertTrue(Files.isRegularFile(chat.resolve("chat.db")), "legacy chat.db should be kept as backup");
        // 第二次启动直接打开 H2，不用旧 chat.db 覆盖新数据
        try (ChatStore reopened = new ChatStore(dir)) {
            assertEquals(2, reopened.countSessions());
            assertTrue(reopened.sessions(null).stream().anyMatch(s -> s.title().equals("迁移后新会话")));
        }
    }

    @Test
    void legacyH2PrimaryIsAdopted(@TempDir Path dir) throws Exception {
        Path chat = dir.resolve("chat");
        try (ChatStore store = new ChatStore(dir)) {
            ChatStore.Session s = store.createSession("default", "旧 H2 主库会话", "m", "acc");
            store.appendUserNode(s.id(), "keep me", "m", List.of());
        }
        Files.move(chat.resolve("chat.mv.db"), chat.resolve("chat-h2-mirror.mv.db"));
        Files.writeString(chat.resolve("primary-engine.json"),
                "{\"preferredEngine\":\"h2\",\"lastSwitchAtMillis\":123}", StandardCharsets.UTF_8);

        try (ChatStore adopted = new ChatStore(dir)) {
            assertEquals(1, adopted.countSessions());
            assertEquals("旧 H2 主库会话", adopted.sessions(null).get(0).title());
        }
        assertTrue(Files.isRegularFile(chat.resolve("chat.mv.db")));
        assertFalse(Files.exists(chat.resolve("chat-h2-mirror.mv.db")));
    }

    @Test
    void corruptLegacySqliteFallsBackToLegacyH2OrFreshStore(@TempDir Path dir) throws Exception {
        Path chat = dir.resolve("chat");
        try (ChatStore store = new ChatStore(dir)) {
            ChatStore.Session s = store.createSession("default", "H2 镜备份", "m", "acc");
            store.appendUserNode(s.id(), "survives corrupt sqlite", "m", List.of());
        }
        Files.move(chat.resolve("chat.mv.db"), chat.resolve("chat-h2-mirror.mv.db"));
        Files.writeString(chat.resolve("chat.db"), "this is not a sqlite database", StandardCharsets.UTF_8);
        if (Files.exists(chat.resolve("primary-engine.json"))) Files.delete(chat.resolve("primary-engine.json"));

        try (ChatStore recovered = new ChatStore(dir)) {
            assertEquals(1, recovered.countSessions());
            assertEquals("H2 镜备份", recovered.sessions(null).get(0).title());
        }
    }

    @Test
    void corruptLegacySqliteWithoutH2StillBootsFresh(@TempDir Path dir) throws Exception {
        Path chat = dir.resolve("chat");
        Files.createDirectories(chat);
        Files.writeString(chat.resolve("chat.db"), "this is not a sqlite database", StandardCharsets.UTF_8);
        try (ChatStore store = new ChatStore(dir)) {
            ChatStore.Session s = store.createSession("default", "坏旧库照样能启动", "m", "acc");
            store.appendUserNode(s.id(), "fresh h2", "m", List.of());
            assertEquals(1, store.countMessages());
        }
    }

    @Test
    void genericUpsertsWorkRepeatedlyInH2(@TempDir Path dir) throws Exception {
        try (ChatStore h2 = new ChatStore(dir)) {
            h2.putSetting("theme", "paper");
            h2.putSetting("theme", "oled");
            assertEquals("oled", h2.setting("theme"));

            var cap1 = new ChatStore.Capability("acc", "model-x", true, false, true, false, 128000, 4096, "test", 100L, null);
            var cap2 = new ChatStore.Capability("acc", "model-x", false, true, false, true, 256000, 8192, "probe", 200L, "{\"mode\":\"x\"}");
            h2.saveCapability(cap1);
            h2.saveCapability(cap2);
            var loaded = h2.capability("acc", "model-x");
            assertNotNull(loaded);
            assertEquals(256000, loaded.maxContext());
            assertTrue(loaded.files());
        }
    }

    @Test
    void h2BackupScriptWorks(@TempDir Path dir) throws Exception {
        try (ChatStore store = new ChatStore(dir)) {
            ChatStore.Session s = store.createSession("default", "备份会话", "m", "acc");
            store.appendUserNode(s.id(), "backup me", "m", List.of());
            ChatBackupService backups = new ChatBackupService(store, dir);
            ChatSettings.Settings settings = ChatSettings.load(store, dir);
            var entry = backups.backupNow(settings);
            assertTrue(entry.complete(), "H2 SCRIPT backup should succeed: " + entry.error());
            assertTrue(Files.isRegularFile(Path.of(entry.path()).resolve("chat.sql")));
        }
    }
}
