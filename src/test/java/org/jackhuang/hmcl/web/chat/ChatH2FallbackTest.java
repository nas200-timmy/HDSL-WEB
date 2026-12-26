package org.jackhuang.hmcl.web.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ChatH2FallbackTest {

    @Test
    void sqlitePrimaryKeepsH2MirrorSynchronized(@TempDir Path dir) throws Exception {
        try (ChatStore primary = new ChatStore(dir)) {
            assertEquals("sqlite", primary.engine());
            ChatStore.Session s = primary.createSession("default", "镜像测试", "m", "acc");
            primary.appendUserNode(s.id(), "hello mirror", "m", List.of());
            primary.putSetting("k1", "v1");
        }
        // H2 mirror file created on disk next to chat.db
        assertTrue(Files.exists(dir.resolve("chat").resolve("chat-h2-mirror.mv.db")));

        // Open a second store simulating native failure -> must read mirrored data from H2
        try (ChatStore fallback = new ChatStore(dir, true)) {
            assertEquals("h2", fallback.engine());
            assertEquals(1, fallback.countSessions());
            assertEquals(1, fallback.countMessages());
            assertEquals("v1", fallback.setting("k1"));
        }
    }

    @Test
    void pureJavaRescueRecoversSqliteDbWithoutH2Mirror(@TempDir Path dir) throws Exception {
        // Build a complete real SQLite database via ChatStore, then DELETE the H2 mirror files
        // to simulate a machine that had only chat.db and loses native SQLite on next boot.
        String longText;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 5000; i++) sb.append("长消息内容-").append(i).append("\n");
        longText = sb.toString();

        try (ChatStore primary = new ChatStore(dir)) {
            assertEquals("sqlite", primary.engine());
            ChatStore.Session s = primary.createSession("default", "抢救会话", "m", "acc");
            primary.appendUserNode(s.id(), longText, "m", List.of());
        }
        Path h2Base = dir.resolve("chat").resolve("chat-h2-mirror");
        Files.deleteIfExists(h2Base.resolveSibling(h2Base.getFileName() + ".mv.db"));
        Files.deleteIfExists(h2Base.resolveSibling(h2Base.getFileName() + ".trace.db"));

        try (ChatStore rescued = new ChatStore(dir, true)) {
            assertEquals("h2", rescued.engine());
            assertNotNull(rescued.fallbackNotice());
            assertTrue(rescued.fallbackNotice().contains("rescued"), "notice should mention extractor rescue: " + rescued.fallbackNotice());
            assertEquals("s1".isEmpty() ? null : "抢救会话", rescued.session(sessionIdOf(rescued)).title());
            assertEquals(1, rescued.countMessages());
            // Verify long overflow text survived intact through pure-Java extraction into H2 CLOB/TEXT.
            String recoveredText = rescued.context(sessionIdOf(rescued)).get(0).active().content();
            assertEquals(longText, recoveredText, "rescued overflow long text must be identical");

            ChatBackupService backups = new ChatBackupService(rescued, dir);
            ChatSettings.Settings settings = ChatSettings.load(rescued, dir);
            var entry = backups.backupNow(settings);
            assertTrue(entry.complete(), "H2 SCRIPT backup should succeed: " + entry.error());
        }
    }

    private static String sessionIdOf(ChatStore store) throws Exception {
        return store.sessions(null).get(0).id();
    }

    @Test
    void genericUpsertsWorkRepeatedlyInH2Mode(@TempDir Path dir) throws Exception {
        try (ChatStore h2 = new ChatStore(dir, true)) {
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
}
