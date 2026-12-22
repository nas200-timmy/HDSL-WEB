package org.hdsl.studio.provider.qianwen;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.hdsl.studio.crypto.KeyVault;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.provider.Capability;
import org.hdsl.studio.provider.GenerateRequest;
import org.hdsl.studio.provider.JobHandle;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.provider.ProviderKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 千问图片同步接口：n=4 时响应里有 4 个 URL，必须全部下载成 4 个 draft。 */
class QianwenVideoProviderTest {

    @TempDir
    Path dir;

    Db db;
    ProviderKeys keys;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        keys = new ProviderKeys(db, new KeyVault(dir));
        keys.add("qianwen", "sk-test-1234", null, null);
    }

    @AfterEach
    void tearDown() throws Exception {
        db.close();
    }

    private static JsonObject params(int n) {
        JsonObject p = new JsonObject();
        p.addProperty("prompt", "一只柴犬");
        p.addProperty("size", "1024x1024");
        p.addProperty("n", n);
        return p;
    }

    @Test
    void fourImageUrlsBecomeFourDrafts() throws Exception {
        FakeTransport transport = new FakeTransport(4);
        QianwenVideoProvider provider =
                new QianwenVideoProvider(keys, null, transport, "qianwen");
        GenerateRequest request = new GenerateRequest(Capability.T2I,
                "qwen-image-3.0-pro", params(4), List.of());

        JobHandle handle = provider.submit(request);
        List<MediaProvider.ArtifactDraft> drafts = handle.collect();

        assertEquals(4, drafts.size(), "n=4 必须返回 4 个 draft");
        assertEquals(4, transport.downloads, "4 个 URL 都要下载");
        for (int i = 0; i < 4; i++) {
            assertEquals("https://img.test/" + i + ".png",
                    new String(drafts.get(i).bytes(), StandardCharsets.UTF_8));
        }
        assertEquals(4, transport.requestedN, "n 要原样传给供应商");
    }

    @Test
    void singleImageStillWorks() throws Exception {
        FakeTransport transport = new FakeTransport(1);
        QianwenVideoProvider provider =
                new QianwenVideoProvider(keys, null, transport, "qianwen");
        JobHandle handle = provider.submit(new GenerateRequest(Capability.T2I,
                "qwen-image-3.0-pro", params(1), List.of()));
        assertEquals(1, handle.collect().size());
        assertEquals(1, transport.downloads);
    }

    @Test
    void wanProviderUsesDashScopeBaseAndWanAccessKeyHint() throws Exception {
        keys.add("wan", "wan-sk.test-1234", null, null);
        QianwenVideoProvider.ApiException unauthorized =
                new QianwenVideoProvider.ApiException(401, "InvalidApiKey", "bad key");
        assertTrue(QianwenVideoProvider.messageOf("wan", unauthorized).contains("wan-sk"));
        assertEquals("https://dashscope.aliyuncs.com/api/v1",
                QianwenVideoProvider.normalizeBase(null, "wan"));

        List<String> ids = new ArrayList<>();
        for (var spec : new QianwenVideoProvider(keys, null, new FakeTransport(1), "wan").models()) {
            ids.add(spec.id());
        }
        assertTrue(ids.contains("wan3.0-video"));
        assertTrue(ids.contains("wan2.7-image"));
        assertTrue(ids.contains("wanx2.1-t2i-turbo"));
    }

    /** 回一个 output.choices[].message.content[] 里带 N 个 image 的响应。 */
    private static final class FakeTransport implements QianwenVideoProvider.Transport {
        private final int count;
        int downloads;
        int requestedN;

        FakeTransport(int count) {
            this.count = count;
        }

        @Override
        public JsonObject post(String url, String key, JsonObject body) {
            return response();
        }

        @Override
        public JsonObject postSync(String url, String key, JsonObject body) {
            requestedN = body.getAsJsonObject("parameters").get("n").getAsInt();
            return response();
        }

        @Override
        public JsonObject get(String url, String key) {
            return new JsonObject();
        }

        @Override
        public byte[] download(String url) {
            downloads++;
            return url.getBytes(StandardCharsets.UTF_8);
        }

        private JsonObject response() {
            JsonArray content = new JsonArray();
            for (int i = 0; i < count; i++) {
                JsonObject item = new JsonObject();
                item.addProperty("image", "https://img.test/" + i + ".png");
                content.add(item);
            }
            JsonObject message = new JsonObject();
            message.add("content", content);
            JsonObject choice = new JsonObject();
            choice.add("message", message);
            JsonArray choices = new JsonArray();
            choices.add(choice);
            JsonObject output = new JsonObject();
            output.add("choices", choices);
            JsonObject response = new JsonObject();
            response.add("output", output);
            return response;
        }
    }
}
