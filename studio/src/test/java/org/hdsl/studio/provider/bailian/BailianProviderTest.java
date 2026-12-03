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
import org.hdsl.studio.provider.ProviderKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 百炼原生异步图片接口：提交拿 task_id → 轮询 → 下载 results[].url。 */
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
        JsonObject params = new JsonObject();
        params.addProperty("prompt", "深夜咖啡店");
        params.addProperty("size", "1024x1024");
        params.addProperty("n", 2);
        JobHandle handle = provider.submit(new GenerateRequest(Capability.T2I,
                "wanx2.1-t2i-turbo", params, List.of()));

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
}
