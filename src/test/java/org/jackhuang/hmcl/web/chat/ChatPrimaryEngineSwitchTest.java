package org.jackhuang.hmcl.web.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ChatPrimaryEngineSwitchTest {

    @Test
    void userCanSwitchToH2AndBackWithFullDataMergeAndCooldown(@TempDir Path dir) throws Exception {
        long t0 = 1_800_000_000_000L;
        String sessionId;
        long after;
        try (ChatStore store = new ChatStore(dir)) {
            assertEquals("sqlite", store.engine());
            ChatStore.Session s = store.createSession("default", "切库前会话", "m", "acc");
            sessionId = s.id();
            store.appendUserNode(sessionId, "来自 SQLite 主库的消息", "m", List.of());

            // 首次热切换到 H2：立即生效、数据同步进 H2，并开始 e-stop 同款 1 小时冷却
            store.switchPrimaryEngine("h2", t0);
            assertEquals("h2", store.engine());
            assertEquals("h2", store.preferredEngine());
            assertEquals(1, store.countSessions());
            assertEquals("来自 SQLite 主库的消息", store.context(sessionId).get(0).active().content());
            assertEquals(ChatStore.SWITCH_COOLDOWN, java.time.Duration.ofHours(1));
            assertEquals(3600, store.cooldownRemainingSeconds(t0));

            // 冷却内（包括 59 分 59 秒）不允许切回 SQLite
            var err = assertThrows(ChatStore.EngineSwitchCooldownException.class,
                    () -> store.switchPrimaryEngine("sqlite", t0 + 59 * 60_000L + 59_000L));
            assertTrue(err.remainingSeconds() > 0 && err.remainingSeconds() <= 61);
            assertEquals("h2", store.engine());

            // H2 主库期间产生新消息（这就是切回 SQLite 时必须并回的数据）
            store.appendUserNode(sessionId, "纯 H2 主库期间新增的聊天", "m", List.of());
            store.putSetting("h2_only_key", "h2_value");

            // 冷却满 1 小时后切回 SQLite：新消息与设置必须完整并回 chat.db
            after = t0 + ChatStore.SWITCH_COOLDOWN.toMillis() + 1_000L;
            store.switchPrimaryEngine("sqlite", after);
            assertEquals("sqlite", store.engine());
            assertEquals(2, store.context(sessionId).size());
            assertEquals("纯 H2 主库期间新增的聊天",
                    store.context(sessionId).get(1).active().content());
            assertEquals("h2_value", store.setting("h2_only_key"));
        }

        // 冷却锚点持久化：重启进程（重新构造 ChatStore）后冷却仍在，不会重置
        try (ChatStore reopened = new ChatStore(dir)) {
            assertEquals("sqlite", reopened.engine());
            assertEquals("sqlite", reopened.preferredEngine());
            // 模拟在冷却内尝试切走（刚又切过一次引擎发生在 after）
            long insideCooldown = after + 10 * 60_000L;
            var err = assertThrows(ChatStore.EngineSwitchCooldownException.class,
                    () -> reopened.switchPrimaryEngine("h2", insideCooldown));
            assertTrue(err.remainingSeconds() > 0);
            assertEquals("h2_value", reopened.setting("h2_only_key"));
        }
    }

    @Test
    void preferencePersistsAndBootsStraightIntoH2WithoutSqlite(@TempDir Path dir) throws Exception {
        long t0 = 1_800_000_000_000L;
        try (ChatStore store = new ChatStore(dir)) {
            store.switchPrimaryEngine("h2", t0);
        }
        // 重启后偏好为 h2，即使原生库正常也直接用 H2 主库
        try (ChatStore bootH2 = new ChatStore(dir)) {
            assertEquals("h2", bootH2.engine());
            assertEquals("h2", bootH2.preferredEngine());
            bootH2.putSetting("persist", "yes");
        }
        try (ChatStore again = new ChatStore(dir)) {
            assertEquals("h2", again.engine());
            assertEquals("yes", again.setting("persist"));
        }
    }

    @Test
    void switchToTargetAlreadyActiveOnlySavesPreferenceWithoutCooldown(@TempDir Path dir) throws Exception {
        try (ChatStore store = new ChatStore(dir, true)) {
            assertEquals("h2", store.engine());
            long t0 = 1_800_000_000_000L;
            store.switchPrimaryEngine("h2", t0);
            assertEquals(0, store.cooldownRemainingSeconds(t0 + 1000));
            assertEquals(0, store.countSessions());
        }
    }
}
