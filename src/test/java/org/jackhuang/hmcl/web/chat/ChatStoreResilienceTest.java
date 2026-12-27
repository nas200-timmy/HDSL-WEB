package org.jackhuang.hmcl.web.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ChatStoreResilienceTest {

    @Test
    void jdbcDriverWorksEvenWhenDriverManagerServiceRegistrationIsCleared(@TempDir Path dir) throws Exception {
        // 模拟 fat jar 的 META-INF/services/java.sql.Driver 损坏、没有任何驱动自动注册的场景；
        // ChatStore 必须显式注册 H2 驱动并正常打开。
        var registered = new java.util.ArrayList<java.sql.Driver>();
        var it = DriverManager.getDrivers();
        while (it.hasMoreElements()) {
            registered.add(it.nextElement());
        }
        for (java.sql.Driver d : registered) {
            try { DriverManager.deregisterDriver(d); } catch (Exception ignored) {}
        }
        try {
            try (ChatStore store = new ChatStore(dir)) {
                ChatStore.Session s = store.createSession("default", "驱动显式注册", "m", "acc");
                store.appendUserNode(s.id(), "没有 service 文件也能用", "m", List.of());
                assertEquals(1, store.countSessions());
                assertEquals(1, store.countMessages());
            }
            assertTrue(Files.isRegularFile(dir.resolve("chat").resolve("chat.mv.db")));
        } finally {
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
