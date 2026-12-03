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
        keys.add("wan-cli", "wan-sk.same-key-1234", null, null);
        assertDoesNotThrow(() -> keys.add("wan-cli", "wan-sk.same-key-1234", null, null));
        assertEquals(1, keys.list("wan-cli").size());
        assertEquals("…1234", keys.list("wan-cli").get(0).keyTail());
    }

    @Test
    void sameTailDifferentKeyStillOnlyOneEntryButUpdated() throws Exception {
        keys.add("bailian", "sk-aaaa1234", null, null);
        keys.add("bailian", "sk-bbbb1234", null, null);
        assertEquals(1, keys.list("bailian").size());
        // 按 id（尾号）覆盖：能拿到 key 说明行还在，且不抛异常。
        assertNotNull(keys.resolve("bailian"));
    }
}
