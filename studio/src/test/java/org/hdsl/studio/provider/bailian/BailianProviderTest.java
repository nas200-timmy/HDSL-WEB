package org.hdsl.studio.provider.bailian;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.hdsl.studio.crypto.KeyVault;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.job.JobState;
import org.hdsl.studio.provider.Capability;
import org.hdsl.studio.provider.GenerateRequest;
import org.hdsl.studio.provider.JobHandle;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.provider.ProviderException;
import org.hdsl.studio.provider.ProviderKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 百炼图片接口：经典文生图走异步 task_id，新一代模型走多模态同步。 */
class BailianProviderTest {

    @TempDir
    Path dir;

    Db db;
    ProviderKeys keys;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        keys = new ProviderKeys(db, new KeyVault(dir));
        keys.add("bailian", "sk-bailian-test", null, null);
    }

    @AfterEach
    void tearDown() throws Exception {
        db.close();
    }

    private static GenerateRequest request(String model) {
        JsonObject params = new JsonObject();
        params.addProperty("prompt", "深夜咖啡店");
        params.addProperty("size", "1024x1024");
        params.addProperty("n", 2);
        params.addProperty("seed", 7);
        return new GenerateRequest(Capability.T2I, model, params, List.of());
    }

    @Test
    void submitPollsAndCollectsOverNativeAsyncApi() throws Exception {
        String[] postUrl = new String[1];
        String[] postBody = new String[1];
        BailianProvider.Transport fake = new BailianProvider.Transport() {
            @Override public JsonObject post(String url, String key, JsonObject body) {
                postUrl[0] = url;
                postBody[0] = body.toString();
                return JsonParser.parseString("""
                        {"output":{"task_id":"t1","task_status":"PENDING"}}
                        """).getAsJsonObject();
            }
            @Override public JsonObject postSync(String url, String key, JsonObject body) {
                throw new AssertionError("经典文生图不该走同步端点");
            }
            @Override public JsonObject get(String url, String key) {
                assertTrue(url.endsWith("/api/v1/tasks/t1"), url);
                return JsonParser.parseString("""
                        {"output":{"task_status":"SUCCEEDED","results":[{"url":"https://example.test/a.png"}]}}
                        """).getAsJsonObject();
            }
            @Override public byte[] download(String url) {
                assertEquals("https://example.test/a.png", url);
                return "png".getBytes(StandardCharsets.UTF_8);
            }
        };
        BailianProvider provider = new BailianProvider(keys, fake);
        JobHandle handle = provider.submit(request("wanx2.1-t2i-turbo"));

        assertTrue(postUrl[0].endsWith("/api/v1/services/aigc/text2image/image-synthesis"),
                postUrl[0]);
        assertTrue(postBody[0].contains("深夜咖啡店"));
        assertTrue(postBody[0].contains("1024*1024"), postBody[0]);
        assertEquals("t1", handle.externalId());
        assertEquals(JobState.DONE, handle.poll().state());
        List<MediaProvider.ArtifactDraft> drafts = handle.collect();
        assertEquals(1, drafts.size());
        assertEquals("image/png", drafts.get(0).mime());
    }

    @Test
    void newGenerationModelsUseMultimodalSyncEndpoint() throws Exception {
        String[] postUrl = new String[1];
        String[] postBody = new String[1];
        BailianProvider.Transport fake = new BailianProvider.Transport() {
            @Override public JsonObject post(String url, String key, JsonObject body) {
                throw new AssertionError("新一代模型不该走 text2image 端点");
            }
            @Override public JsonObject postSync(String url, String key, JsonObject body) {
                postUrl[0] = url;
                postBody[0] = body.toString();
                return JsonParser.parseString("""
                        {"output":{"choices":[{"finish_reason":"stop","message":{"content":[
                          {"image":"https://example.test/1.png"},
                          {"image":"https://example.test/2.png"}]}}]}}
                        """).getAsJsonObject();
            }
            @Override public JsonObject get(String url, String key) {
                throw new AssertionError("多模态是同步接口，不该轮询任务");
            }
            @Override public byte[] download(String url) {
                return url.getBytes(StandardCharsets.UTF_8);
            }
        };
        BailianProvider provider = new BailianProvider(keys, fake);
        JobHandle handle = provider.submit(request("wan2.7-image"));

        assertTrue(postUrl[0].endsWith(
                "/api/v1/services/aigc/multimodal-generation/generation"), postUrl[0]);
        // 多模态端点只认 input.messages，不认 input.prompt
        assertTrue(postBody[0].contains("\"messages\""), postBody[0]);
        assertFalse(postBody[0].contains("\"prompt\""), postBody[0]);
        assertTrue(postBody[0].contains("深夜咖啡店"), postBody[0]);
        assertEquals(JobState.DONE, handle.poll().state(), "同步接口包成异步：提交即完成");
        assertEquals(2, handle.collect().size(), "n=2 两张都要入库");
    }

    @Test
    void shapeMismatchFallsBackToTheOtherEndpoint() throws Exception {
        String[] postUrl = new String[1];
        BailianProvider.Transport fake = new BailianProvider.Transport() {
            @Override public JsonObject post(String url, String key, JsonObject body) {
                postUrl[0] = url;
                return JsonParser.parseString("""
                        {"output":{"task_id":"t9","task_status":"PENDING"}}
                        """).getAsJsonObject();
            }
            @Override public JsonObject postSync(String url, String key, JsonObject body) {
                // text2image 收新一代模型时的百炼原话
                throw new IllegalStateException("DashScope HTTP 400: {\"code\":\"InvalidParameter\","
                        + "\"message\":\"url error, please check url！\"}");
            }
            @Override public JsonObject get(String url, String key) {
                return JsonParser.parseString("""
                        {"output":{"task_status":"SUCCEEDED","results":[{"url":"https://example.test/a.png"}]}}
                        """).getAsJsonObject();
            }
            @Override public byte[] download(String url) {
                return "png".getBytes(StandardCharsets.UTF_8);
            }
        };
        BailianProvider provider = new BailianProvider(keys, fake);
        JobHandle handle = provider.submit(request("wan2.7-image"));

        assertTrue(postUrl[0].endsWith("/api/v1/services/aigc/text2image/image-synthesis"),
                "形态不匹配时换回 text2image：" + postUrl[0]);
        assertEquals("t9", handle.externalId());
    }

    @Test
    void nonShapeErrorIsNotRetried() {
        BailianProvider.Transport fake = new BailianProvider.Transport() {
            @Override public JsonObject post(String url, String key, JsonObject body) {
                throw new AssertionError("鉴权失败不该换形态重试");
            }
            @Override public JsonObject postSync(String url, String key, JsonObject body) {
                // wan2.7-image 先走多模态；这里模拟鉴权失败
                throw new IllegalStateException("DashScope HTTP 401: unauthorized");
            }
            @Override public JsonObject get(String url, String key) {
                return JsonParser.parseString("{}").getAsJsonObject();
            }
            @Override public byte[] download(String url) {
                return new byte[0];
            }
        };
        ProviderException e = assertThrows(ProviderException.class,
                () -> new BailianProvider(keys, fake).submit(request("wan2.7-image")));
        assertTrue(e.getMessage().contains("401"), e.getMessage());
    }

    @Test
    void endpointRoutingFollowsModelFamily() {
        assertTrue(BailianProvider.prefersMultimodal("wan2.7-image"));
        assertTrue(BailianProvider.prefersMultimodal("wan3.0-video"));
        assertTrue(BailianProvider.prefersMultimodal("qwen-image-3.0-pro"));
        assertFalse(BailianProvider.prefersMultimodal("wanx2.1-t2i-turbo"));
        assertFalse(BailianProvider.prefersMultimodal("wan2.5-t2i-preview"));
        assertFalse(BailianProvider.prefersMultimodal(null));
    }

    @Test
    void onlyShapeRelatedErrorsTriggerFallback() {
        assertTrue(BailianProvider.shapeMismatch("url error, please check url！"));
        assertTrue(BailianProvider.shapeMismatch(
                "current user api does not support asynchronous calls"));
        assertTrue(BailianProvider.shapeMismatch("Field required: input.messages"));
        assertFalse(BailianProvider.shapeMismatch("HTTP 401: unauthorized"));
        assertFalse(BailianProvider.shapeMismatch("HTTP 429: 限流"));
        assertFalse(BailianProvider.shapeMismatch(null));
    }
}
