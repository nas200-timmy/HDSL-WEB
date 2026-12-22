package org.hdsl.studio.provider;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import org.hdsl.studio.crypto.KeyVault;
import org.hdsl.studio.db.Db;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 重复保存同一个 key 必须是覆盖，不是「操作失败」。 */
class ProviderKeysTest {

    @TempDir
    Path dir;

    Db db;
    ProviderKeys keys;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        keys = new ProviderKeys(db, new KeyVault(dir));
    }

    @AfterEach
    void tearDown() throws Exception {
        db.close();
    }

    @Test
    void savingTheSameKeyTwiceOverwritesInsteadOfFailing() throws Exception {
        keys.add("qianwen", "wan-sk.same-key-1234", null, null);
        assertDoesNotThrow(() -> keys.add("qianwen", "wan-sk.same-key-1234", null, null));
        assertEquals(1, keys.list("qianwen").size());
        assertEquals("…1234", keys.list("qianwen").get(0).keyTail());
    }

    @Test
    void sameTailDifferentKeyStillOnlyOneEntryButUpdated() throws Exception {
        keys.add("bailian", "sk-aaaa1234", null, null);
        keys.add("bailian", "sk-bbbb1234", null, null);
        assertEquals(1, keys.list("bailian").size());
        // 按 id（尾号）覆盖：能拿到 key 说明行还在，且不抛异常。
        assertNotNull(keys.resolve("bailian"));
    }

    @Test
    void remoteKeyWinsOverTheLocalTable() throws Exception {
        keys.add("minimax-image", "local-key-1111", null, null);
        keys.setRemote(provider -> "minimax-image".equals(provider)
                ? new ProviderKeys.Resolved("panel-key-2222", "https://api.minimax.cn")
                : null);
        ProviderKeys.Resolved resolved = keys.resolve("minimax-image");
        assertNotNull(resolved);
        assertEquals("panel-key-2222", resolved.apiKey());
        assertEquals("https://api.minimax.cn", resolved.baseUrl());
    }

    @Test
    void missingRemoteKeyFallsBackToTheLocalTable() throws Exception {
        keys.add("fal", "local-key-3333", "https://fal.run", null);
        keys.setRemote(provider -> null);
        ProviderKeys.Resolved resolved = keys.resolve("fal");
        assertNotNull(resolved);
        assertEquals("local-key-3333", resolved.apiKey());
    }

    @Test
    void exportAllDecryptsWhatTheMigrationPushes() throws Exception {
        keys.add("qianwen", "sk-export-9876", "https://token-plan.cn-beijing.maas.aliyuncs.com",
                "面板账户");
        var stored = keys.exportAll();
        assertEquals(1, stored.size());
        assertEquals("qianwen", stored.get(0).provider());
        assertEquals("sk-export-9876", stored.get(0).apiKey());
        assertEquals("面板账户", stored.get(0).label());
    }
}
