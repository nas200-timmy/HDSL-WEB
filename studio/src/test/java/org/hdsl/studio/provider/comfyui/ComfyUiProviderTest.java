package org.hdsl.studio.provider.comfyui;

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

/** ComfyUI 契约测试：/prompt → /history → /view（录播，不打真实例）。 */
class ComfyUiProviderTest {

    @TempDir
    Path dir;

    Db db;
    ProviderKeys keys;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        keys = new ProviderKeys(db, new KeyVault(dir));
        keys.add("comfyui", "local", "http://127.0.0.1:8188", null);
    }

    @AfterEach
    void tearDown() throws Exception {
        db.close();
    }

    @Test
    void submitPollCollectOverTheApiContract() throws Exception {
        String[] submitted = new String[1];
        ComfyUiProvider.Transport fake = new ComfyUiProvider.Transport() {
            @Override
            public JsonObject post(String url, JsonObject body) {
                assertEquals("http://127.0.0.1:8188/prompt", url);
                submitted[0] = body.toString();
                return JsonParser.parseString("{\"prompt_id\":\"p-1\",\"number\":3}").getAsJsonObject();
            }

            @Override
            public JsonObject get(String url) {
                assertEquals("http://127.0.0.1:8188/history/p-1", url);
                return JsonParser.parseString("""
                        {"p-1":{"outputs":{"9":{"images":[{"filename":"a.png","subfolder":"","type":"output"}]}}}}
                        """).getAsJsonObject();
            }

            @Override
            public byte[] download(String url) {
                assertTrue(url.startsWith("http://127.0.0.1:8188/view?filename=a.png"), url);
                return "png-bytes".getBytes(StandardCharsets.UTF_8);
            }
        };
        ComfyUiProvider provider = new ComfyUiProvider(keys, fake);

        JsonObject params = new JsonObject();
        params.addProperty("prompt", "深夜咖啡店，\"胶片\"质感");
        params.addProperty("size", "1280x720");
        JobHandle handle = provider.submit(new GenerateRequest(Capability.T2I,
                "comfyui-txt2img", params, List.of()));

        assertEquals("p-1", handle.externalId());
        assertTrue(submitted[0].contains("深夜咖啡店"), "提示词进了工作流");
        assertTrue(submitted[0].contains("1280"), "尺寸进了工作流");
        assertEquals(JobState.DONE, handle.poll().state());

        List<MediaProvider.ArtifactDraft> drafts = handle.collect();
        assertEquals(1, drafts.size());
        assertEquals("image/png", drafts.get(0).mime());
        assertEquals("png-bytes", new String(drafts.get(0).bytes(), StandardCharsets.UTF_8));
    }

    @Test
    void customWorkflowTemplateIsFilled() throws Exception {
        String[] submitted = new String[1];
        ComfyUiProvider.Transport fake = new ComfyUiProvider.Transport() {
            @Override public JsonObject post(String url, JsonObject body) {
                submitted[0] = body.toString();
                return JsonParser.parseString("{\"prompt_id\":\"p-2\"}").getAsJsonObject();
            }
            @Override public JsonObject get(String url) { return new JsonObject(); }
            @Override public byte[] download(String url) { return new byte[0]; }
        };
        JsonObject params = new JsonObject();
        params.addProperty("prompt", "猫");
        params.addProperty("workflow", """
                {"1":{"class_type":"CLIPTextEncode","inputs":{"text":"{{prompt}}"}},
                 "2":{"class_type":"EmptyLatentImage","inputs":{"width":{{width}},"height":{{height}}}}}
                """);
        new ComfyUiProvider(keys, fake).submit(new GenerateRequest(Capability.T2I,
                "comfyui-txt2img", params, List.of()));
        assertTrue(submitted[0].contains("猫"));
        assertTrue(submitted[0].contains("1024"));
    }

    @Test
    void missingBaseUrlIsAReadableError() throws Exception {
        Db emptyDb = new Db(dir.resolve("empty.db"));
        try {
            ComfyUiProvider provider = new ComfyUiProvider(
                    new ProviderKeys(emptyDb, new KeyVault(dir)),
                    new ComfyUiProvider.Transport() {
                        @Override public JsonObject post(String url, JsonObject body) { return new JsonObject(); }
                        @Override public JsonObject get(String url) { return new JsonObject(); }
                        @Override public byte[] download(String url) { return new byte[0]; }
                    });
            JsonObject params = new JsonObject();
            params.addProperty("prompt", "x");
            var ex = assertThrows(ProviderException.class, () -> provider.submit(
                    new GenerateRequest(Capability.T2I, "comfyui-txt2img", params, List.of())));
            assertTrue(ex.getMessage().contains("base_url"));
        } finally {
            emptyDb.close();
        }
    }
}
