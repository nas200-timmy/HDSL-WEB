package org.hdsl.studio.provider.siliconflow;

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

/** SiliconFlow contract tests with a scripted transport — never the real API. */
class SiliconFlowProviderTest {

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

    private static GenerateRequest request() {
        JsonObject params = new JsonObject();
        params.addProperty("prompt", "一只柴犬");
        params.addProperty("size", "1024x1024");
        params.addProperty("n", 2);
        params.addProperty("seed", 7);
        return new GenerateRequest(Capability.T2I, "Kwai-Kolors/Kolors", params, List.of());
    }

    @Test
    void submitParsesImagesAndWrapsAsync() throws Exception {
        keys.add("siliconflow", "sk-test-1234", null, null);
        byte[] png = new byte[]{(byte) 0x89, 'P', 'N', 'G'};
        SiliconFlowProvider.Transport fake = new SiliconFlowProvider.Transport() {
            @Override public String post(String url, String apiKey, JsonObject body) {
                assertEquals("https://api.siliconflow.cn/v1/images/generations", url);
                assertEquals("sk-test-1234", apiKey);
                assertEquals("一只柴犬", body.get("prompt").getAsString());
                assertEquals(2, body.get("batch_size").getAsInt());
                return "{\"images\":[{\"url\":\"https://cdn.example/1.png\"},"
                        + "{\"url\":\"https://cdn.example/2.png\"}]}";
            }

            @Override public byte[] download(String url) {
                return png;
            }

            @Override public String get(String url, String apiKey) {
                return "{}";
            }
        };
        SiliconFlowProvider provider = new SiliconFlowProvider(keys, fake);
        var handle = provider.submit(request());
        assertEquals(JobState.DONE, handle.poll().state(), "同步供应商包成异步：submit 即完成");
        assertEquals(2, handle.collect().size());
        assertEquals(20, provider.estimateCents(request()), "Kolors 10 分/张 × 2");
    }

    @Test
    void errorClassificationMatchesContract() throws Exception {
        keys.add("siliconflow", "sk-test-1234", null, null);
        for (int status : new int[]{401, 429, 400, 500}) {
            SiliconFlowProvider.Transport fake = new SiliconFlowProvider.Transport() {
                @Override public String post(String url, String apiKey, JsonObject body)
                        throws Exception {
                    throw SiliconFlowProvider.classify(status, "{}");
                }

                @Override public byte[] download(String url) {
                    return new byte[0];
                }

                @Override public String get(String url, String apiKey) {
                    return "{}";
                }
            };
            ProviderException e = assertThrows(ProviderException.class,
                    () -> new SiliconFlowProvider(keys, fake).submit(request()));
            String want = switch (status) {
                case 401 -> "unauthorized";
                case 429 -> "rate_limited";
                case 400 -> "invalid_params";
                default -> "provider_unavailable";
            };
            assertEquals(want, e.code(), "HTTP " + status);
            // 只有 rate_limited / provider_unavailable 可重试（§8）
            assertEquals(ProviderException.retryable(e.code()),
                    status == 429 || status == 500);
        }
    }

    @Test
    void noKeyFailsClosed() {
        SiliconFlowProvider provider = new SiliconFlowProvider(keys, null);
        ProviderException e = assertThrows(ProviderException.class,
                () -> provider.submit(request()));
        assertEquals("unauthorized", e.code());
    }
}
