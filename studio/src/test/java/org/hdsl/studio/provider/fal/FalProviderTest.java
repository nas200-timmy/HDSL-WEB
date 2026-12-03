package org.hdsl.studio.provider.fal;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.List;
import org.hdsl.studio.crypto.KeyVault;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.job.JobState;
import org.hdsl.studio.provider.Capability;
import org.hdsl.studio.provider.GenerateRequest;
import org.hdsl.studio.provider.JobHandle;
import org.hdsl.studio.provider.ProviderException;
import org.hdsl.studio.provider.ProviderKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** fal Queue 契约测试（§2.4）：录播回放，不打真 API。 */
class FalProviderTest {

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

    private static GenerateRequest videoRequest() {
        JsonObject params = new JsonObject();
        params.addProperty("prompt", "一只柴犬在雪地里跑");
        params.addProperty("seconds", 5);
        return new GenerateRequest(Capability.T2V,
                "fal-ai/kling-video/v2.1/master/text-to-video", params, List.of());
    }

    /** 脚本化队列：submit → IN_QUEUE → IN_PROGRESS → COMPLETED → result。 */
    private static final class ScriptedQueue implements FalProvider.Transport {
        int statusCalls;
        String lastSubmitBody;

        @Override
        public int[] post(String url, String apiKey, JsonObject body, StringBuilder out) {
            lastSubmitBody = body.toString();
            out.append("{\"request_id\":\"req-42\",\"status\":\"IN_QUEUE\"}");
            return new int[]{202};
        }

        @Override
        public int[] get(String url, String apiKey, StringBuilder out) {
            if (url.endsWith("/status")) {
                statusCalls++;
                String state = statusCalls == 1 ? "IN_QUEUE"
                        : statusCalls == 2 ? "IN_PROGRESS" : "COMPLETED";
                String pos = statusCalls == 1 ? ",\"queue_position\":3" : "";
                out.append("{\"status\":\"" + state + "\"" + pos + "}");
            } else {
                out.append("{\"video\":{\"url\":\"https://cdn.example/v.mp4\"}}");
            }
            return new int[]{200};
        }

        @Override
        public int[] put(String url, String apiKey, StringBuilder out) {
            out.append("{}");
            return new int[]{200};
        }

        @Override
        public byte[] download(String url) {
            return new byte[]{1, 2, 3};
        }
    }

    @Test
    void queueLifecycleSubmitPollCollect() throws Exception {
        keys.add("fal", "fal-key-test", null, null);
        ScriptedQueue queue = new ScriptedQueue();
        FalProvider fal = new FalProvider(keys, queue);

        JobHandle handle = fal.submit(videoRequest());
        assertEquals("req-42", handle.externalId(), "提交即回 request_id（§2.4）");
        assertTrue(queue.lastSubmitBody.contains("柴犬"), "prompt 进了 input");

        var first = handle.poll();
        assertEquals(JobState.QUEUED, first.state());
        assertEquals(3, first.queuePosition(), "队列位置来自供应商，不瞎算");
        assertEquals(JobState.RUNNING, handle.poll().state());
        assertEquals(JobState.DONE, handle.poll().state());

        var drafts = handle.collect();
        assertEquals(1, drafts.size());
        assertEquals("video/mp4", drafts.get(0).mime());
        assertEquals("一只柴犬在雪地里跑", drafts.get(0).prompt());

        // 估价：50 分/秒 × 5 秒
        assertEquals(250, fal.estimateCents(videoRequest()));
    }

    @Test
    void reattachAfterRestart() throws Exception {
        keys.add("fal", "fal-key-test", null, null);
        FalProvider fal = new FalProvider(keys, new ScriptedQueue());
        assertTrue(fal.reattach("req-42").isPresent(), "重启后按 request_id 重连");
        assertEquals(JobState.QUEUED, fal.reattach("req-42").get().poll().state());
    }

    @Test
    void insufficientBalanceIsNotRetryable() throws Exception {
        keys.add("fal", "fal-key-test", null, null);
        FalProvider fal = new FalProvider(keys, new FalProvider.Transport() {
            @Override public int[] post(String u, String k, JsonObject b, StringBuilder out) {
                out.append("{\"detail\":\"Exhausted balance\"}");
                return new int[]{402};
            }

            @Override public int[] get(String u, String k, StringBuilder out) {
                return new int[]{200};
            }

            @Override public int[] put(String u, String k, StringBuilder out) {
                return new int[]{200};
            }

            @Override public byte[] download(String u) {
                return new byte[0];
            }
        });
        ProviderException e = assertThrows(ProviderException.class,
                () -> fal.submit(videoRequest()));
        assertEquals("insufficient_balance", e.code());
        assertFalse(ProviderException.retryable(e.code()), "余额不足重试无意义（§8）");
    }
}
