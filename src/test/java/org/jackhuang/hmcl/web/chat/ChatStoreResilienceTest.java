package org.jackhuang.hmcl.web.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回归测试：线上曾因 fat jar 的 META-INF/services/java.sql.Driver 只有 org.sqlite.JDBC
 * （Gradle 9 默认 duplicatesStrategy=EXCLUDE 在 mergeServiceFiles 之前删掉了 H2 条目），
 * 同时 openH2 与 openSqlite 在同一个 catch(Throwable) 里，导致 H2 备库报
 * "No suitable driver found" 时把健康的 SQLite 主库也关掉，最终聊天模块启动失败 404。
 */
class ChatStoreResilienceTest {

    @Test
    void brokenH2MirrorNeverKillsHealthySqlitePrimary(@TempDir Path dir) throws Exception {
        Path chatDir = dir.resolve("chat");
        Files.createDirectories(chatDir);
        // 用同名目录占住 H2 的 .mv.db 路径，使 H2 打开必然失败（纯文件系统故障，不碰 SQLite native）。
        Files.createDirectory(chatDir.resolve("chat-h2-mirror.mv.db"));

        try (ChatStore store = new ChatStore(dir)) {
            assertEquals("sqlite", store.engine(), "H2 mirror failure must NOT switch away from healthy SQLite");
            assertNotNull(store.fallbackNotice());
            assertTrue(store.fallbackNotice().contains("H2 备库暂不可用"));
            ChatStore.Session s = store.createSession("default", "主库健康", "m", "acc");
            store.appendUserNode(s.id(), "备库挂了照样能聊", "m", List.of());
            assertEquals(1, store.countSessions());
            assertEquals(1, store.countMessages());
        }
    }

    @Test
    void jdbcDriversWorkEvenWhenDriverManagerServiceRegistrationIsCleared(@TempDir Path dir) throws Exception {
        // 把 DriverManager 已加载的驱动全部 deregister，模拟 fat jar 的 service 文件损坏、
        // 没有任何驱动自动注册的场景；随后构造 ChatStore 必须显式注册驱动并正常打开双库。
        var registered = new java.util.ArrayList<java.sql.Driver>();
        var it = DriverManager.getDrivers();
        while (it.hasMoreElements()) {
            java.sql.Driver d = it.nextElement();
            registered.add(d);
        }
        for (java.sql.Driver d : registered) {
            try { DriverManager.deregisterDriver(d); } catch (Exception ignored) {}
        }
        try {
            // 此时 DriverManager 里已无任何驱动，模拟线上 ServiceLoader 找不到驱动的初始状态
            try (ChatStore store = new ChatStore(dir)) {
                assertEquals("sqlite", store.engine());
                assertNull(store.fallbackNotice(), "explicit driver registration should restore healthy mirroring");
                ChatStore.Session s = store.createSession("default", "驱动显式注册", "m", "acc");
                store.appendUserNode(s.id(), "没有 service 文件也能用", "m", List.of());
            }
            // 强制 H2 兜底打开同样成功（不依赖 DriverManager 的自动发现）
            try (ChatStore h2 = new ChatStore(dir, true)) {
                assertEquals("h2", h2.engine());
                assertEquals(1, h2.countSessions());
            }
        } finally {
            // 恢复 JVM 原驱动列表供后续测试使用（ChatStore 内部也会自行幂等注册）
            for (java.sql.Driver d : registered) {
                boolean present = false;
                var cur = DriverManager.getDrivers();
                while (cur.hasMoreElements()) {
                    if (cur.nextElement().getClass() == d.getClass()) { present = true; break; }
                }
                if (!present) try { DriverManager.registerDriver(d); } catch (Exception ignored) {}
            }
        }
    }
}
