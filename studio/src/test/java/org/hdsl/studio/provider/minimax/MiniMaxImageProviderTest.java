package org.hdsl.studio.provider.minimax;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.List;
import org.hdsl.studio.crypto.KeyVault;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.job.JobState;
import org.hdsl.studio.provider.Capability;
import org.hdsl.studio.provider.GenerateRequest;
import org.hdsl.studio.provider.ProviderException;
import org.hdsl.studio.provider.ProviderKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** MiniMax H3 Image contract tests with a scripted transport — never the real API. */
class MiniMaxImageProviderTest {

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

    private static GenerateRequest request(String size, int n) {
        JsonObject params = new JsonObject();
        params.addProperty("prompt", "一只橘猫趴在窗台上");
        params.addProperty("size", size);
        params.addProperty("n", n);
        return new GenerateRequest(Capability.T2I, "MiniMax-H3-Image", params, List.of());
    }

    @Test
    void submitPostsToGenerationsAndCollectsBytes() throws Exception {
        // 面板继承的 base 可能带 /anthropic/v1：供应商只取 origin，再拼图片路径。
        keys.add("minimax-image", "sk-cp-test-1234", "https://api.minimax.cn/anthropic/v1",
                "面板账户");
        byte[] png = new byte[]{(byte) 0x89, 'P', 'N', 'G'};
        MiniMaxImageProvider.Transport fake = new MiniMaxImageProvider.Transport() {
            @Override public String post(String url, String apiKey, JsonObject body) {
                assertEquals("https://api.minimax.cn/v1/images/generations", url);
                assertEquals("sk-cp-test-1234", apiKey);
                assertEquals("MiniMax-H3-Image", body.get("model").getAsString());
                assertEquals("1024x1024", body.get("size").getAsString());
                assertEquals(1, body.get("n").getAsInt());
                assertEquals("url", body.get("response_format").getAsString());
                assertEquals("png", body.get("output_format").getAsString());
                return "{\"data\":[{\"url\":\"https://cdn.example/1.png\","
                        + "\"size\":\"1024x1024\"}],"
                        + "\"usage\":{\"generated_images\":1}}";
            }

            @Override public byte[] download(String url) {
                assertEquals("https://cdn.example/1.png", url);
                return png;
            }
        };
        MiniMaxImageProvider provider = new MiniMaxImageProvider(keys, fake);
        var handle = provider.submit(request("1024x1024", 1));
        assertEquals(JobState.DONE, handle.poll().state());
        var drafts = handle.collect();
        assertEquals(1, drafts.size());
        assertEquals("image/png", drafts.get(0).mime());
        assertArrayEquals(png, drafts.get(0).bytes());
        assertEquals(15, provider.estimateCents(request("1024x1024", 1)));
        assertEquals(45, provider.estimateCents(request("1024x1024", 3)));
    }

    @Test
    void partialFailureKeepsSuccessfulImagesAndRejectsAllFailed() throws Exception {
        keys.add("minimax-image", "sk-cp-test-1234", null, null);
        byte[] png = new byte[]{1, 2, 3};
        MiniMaxImageProvider provider = new MiniMaxImageProvider(keys,
                new MiniMaxImageProvider.Transport() {
                    @Override public String post(String url, String apiKey, JsonObject body) {
                        return "{\"data\":[{\"error\":{\"code\":\"1027\",\"message\":\"blocked\"}},"
                                + "{\"url\":\"https://cdn.example/ok.png\"}]}";
                    }

                    @Override public byte[] download(String url) {
                        return png;
                    }
                });
        assertEquals(1, provider.submit(request("1024x1024", 2)).collect().size());

        MiniMaxImageProvider allFailed = new MiniMaxImageProvider(keys,
                new MiniMaxImageProvider.Transport() {
                    @Override public String post(String url, String apiKey, JsonObject body) {
                        return "{\"data\":[{\"error\":{\"code\":\"1027\","
                                + "\"message\":\"output image failed content safety check\"}}]}";
                    }

                    @Override public byte[] download(String url) {
                        return png;
                    }
                });
        ProviderException e = assertThrows(ProviderException.class,
                () -> allFailed.submit(request("1024x1024", 1)));
        assertEquals("provider_unavailable", e.code());
        assertTrue(e.getMessage().contains("content safety"));
    }

    @Test
    void noKeyFailsClosed() {
        MiniMaxImageProvider provider = new MiniMaxImageProvider(keys, null);
        ProviderException e = assertThrows(ProviderException.class,
                () -> provider.submit(request("1024x1024", 1)));
        assertEquals("unauthorized", e.code());
    }

    @Test
    void highspeedIsHiddenUntilExplicitlyEnabled() {
        // Go / 入门 Token Plan 只含标准 H3：默认列表里不能出现 Highspeed，
        // 否则用户选中后必然 402/2068，还留一条失败任务。
        MiniMaxImageProvider provider = new MiniMaxImageProvider(keys, null);
        assertEquals(List.of("MiniMax-H3-Image"),
                provider.models().stream().map(m -> m.id()).toList());

        MiniMaxImageProvider enabled = new MiniMaxImageProvider(keys, null, () -> true);
        assertEquals(List.of("MiniMax-H3-Image", "MiniMax-H3-Image-Highspeed"),
                enabled.models().stream().map(m -> m.id()).toList());
    }

    @Test
    void planUnsupportedErrorIsClassifiedAndNotRetried() {
        String body = """
                {"type":"error","error":{"type":"insufficient_balance_error",
                 "message":"当前 Token Plan 套餐等级不支持该模型，请升级套餐后使用。 (2068)",
                 "http_code":"402"}}
                """;
        ProviderException e = MiniMaxImageProvider.classify(402, body);
        assertEquals("plan_unsupported", e.code(), "2068 不能显示成通用供应商错误");
        assertTrue(e.getMessage().contains("套餐等级不支持"));
        assertFalse(ProviderException.retryable(e.code()),
                "套餐不支持重试也没用，失败任务不能排队重试");
    }

    @Test
    void baseResp2068FromSuccessfulHttpMapsToPlanUnsupported() throws Exception {
        keys.add("minimax-image", "sk-cp-test-1234", null, "面板账户");
        MiniMaxImageProvider provider = new MiniMaxImageProvider(keys,
                new MiniMaxImageProvider.Transport() {
                    @Override public String post(String url, String apiKey, JsonObject body) {
                        return "{\"task_id\":\"\",\"base_resp\":{\"status_code\":2068,"
                                + "\"status_msg\":\"当前 Token Plan 套餐等级不支持该模型\"}}";
                    }

                    @Override public byte[] download(String url) {
                        throw new AssertionError("must not download");
                    }
                });
        ProviderException e = assertThrows(ProviderException.class,
                () -> provider.submit(request("1024x1024", 1)));
        assertEquals("plan_unsupported", e.code());
        assertFalse(ProviderException.retryable(e.code()));
    }

    @Test
    void dataLevel2068AlsoMapsToPlanUnsupported() throws Exception {
        keys.add("minimax-image", "sk-cp-test-1234", null, "面板账户");
        MiniMaxImageProvider provider = new MiniMaxImageProvider(keys,
                new MiniMaxImageProvider.Transport() {
                    @Override public String post(String url, String apiKey, JsonObject body) {
                        return "{\"data\":[{\"error\":{\"code\":2068,"
                                + "\"message\":\"当前 Token Plan 套餐等级不支持该模型\"}}]}";
                    }

                    @Override public byte[] download(String url) {
                        throw new AssertionError("must not download");
                    }
                });
        ProviderException e = assertThrows(ProviderException.class,
                () -> provider.submit(request("1024x1024", 1)));
        assertEquals("plan_unsupported", e.code());
    }
}
