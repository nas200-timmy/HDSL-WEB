package org.hdsl.studio.provider.preset;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import org.hdsl.studio.crypto.KeyVault;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.provider.ProviderException;
import org.hdsl.studio.provider.ProviderKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** MiniMax 视频套餐限制：默认不列模型，2068 归一成 plan_unsupported。 */
class PresetVideoProviderTest {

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
    void minimaxVideoModelsStayHiddenUntilAKeyIsConfigured() throws Exception {
        // 面板继承的 Go / 入门 Token Plan 没有视频权益，Main 只播种
        // minimax-image；此时视频预设不能列模型，否则用户选中就 2068。
        PresetVideoProvider minimax = new PresetVideoProvider(
                PresetVideoProvider.Style.MINIMAX, keys);
        assertTrue(minimax.models().isEmpty(), "没有视频 key 时不应列 MiniMax 视频模型");

        keys.add("minimax", "sk-video-test", null, "用户自己配置");
        assertFalse(minimax.models().isEmpty(), "显式配置视频 key 后模型应出现");

        // 其它预设不受影响：没有 key 也照常列模型（用户要先看到才能去配 key）。
        assertFalse(new PresetVideoProvider(PresetVideoProvider.Style.ARK, keys).models().isEmpty());
    }

    @Test
    void planUnsupportedIsDetectedAndNeverRetried() {
        assertTrue(PresetVideoProvider.planUnsupported(
                "{\"status_code\":2068,\"status_msg\":\"当前 Token Plan 套餐等级不支持该模型\"}"));
        assertTrue(PresetVideoProvider.planUnsupported(
                "当前 Token Plan 套餐等级不支持该模型"));
        assertFalse(PresetVideoProvider.planUnsupported("{\"status_code\":1004}"));
        assertFalse(PresetVideoProvider.planUnsupported((Object) null));
        assertFalse(ProviderException.retryable("plan_unsupported"),
                "套餐不支持必须直接失败，不能按 provider_unavailable 重试");
    }
}
