package org.hdsl.studio.provider.wan;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Path;
import java.util.ArrayList;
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

/** wan-cli 契约测试：命令拼装与 JSON 状态映射（录播，不 spawn 真 CLI）。 */
class WanCliProviderTest {

    @TempDir
    Path dir;

    Db db;
    Db emptyDb;
    ProviderKeys keys;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        keys = new ProviderKeys(db, new KeyVault(dir));
        keys.add("wan-cli", "wan-sk.test.secret", null, null);
        emptyDb = new Db(dir.resolve("empty.db"));
    }

    @AfterEach
    void tearDown() throws Exception {
        db.close();
        emptyDb.close();
    }

    @Test
    void submitBuildsText2ImageAndReadsTaskId() throws Exception {
        List<List<String>> calls = new ArrayList<>();
        WanCliProvider.Cli fake = (args, env) -> {
            calls.add(args);
            assertEquals("wan-sk.test.secret", env.get("WAN_ACCESS_KEY"));
            return JsonParser.parseString("{\"taskId\":\"t-1\",\"request\":{}}").getAsJsonObject();
        };
        WanCliProvider provider = new WanCliProvider(keys, fake);

        JsonObject params = new JsonObject();
        params.addProperty("prompt", "深夜咖啡店，胶片质感");
        params.addProperty("size", "1280x720");
        JobHandle handle = provider.submit(new GenerateRequest(Capability.T2I, "wan2.7-t2i",
                params, List.of()));

        assertEquals("t-1", handle.externalId());
        List<String> args = calls.get(0);
        assertTrue(args.contains("text2image"), args.toString());
        assertEquals("cn", args.get(args.indexOf("--site") + 1));
        assertEquals("深夜咖啡店，胶片质感", args.get(args.indexOf("--prompt") + 1));
        assertEquals("16:9", args.get(args.indexOf("--ratio") + 1));
    }

    @Test
    void pollMapsSucceededFailedAndRunning() throws Exception {
        JsonObject succeeded = JsonParser.parseString("""
                {"ok":true,"taskId":"t-1","status":0,"statusLabel":"succeeded","result":[]}
                """).getAsJsonObject();
        JsonObject failed = JsonParser.parseString("""
                {"ok":false,"taskId":"t-1","status":3,"statusLabel":"failed","errorMsg":"审核拒绝"}
                """).getAsJsonObject();
        JsonObject running = JsonParser.parseString("""
                {"ok":false,"taskId":"t-1","status":1,"statusLabel":"running"}
                """).getAsJsonObject();

        assertEquals(JobState.DONE, pollWith(succeeded).state());
        MediaProvider.PollResult failedPoll = pollWith(failed);
        assertEquals(JobState.FAILED, failedPoll.state());
        assertEquals("审核拒绝", failedPoll.errorMessage());
        assertEquals(JobState.RUNNING, pollWith(running).state());
    }

    @Test
    void missingKeyIsAReadableError() throws Exception {
        WanCliProvider provider = new WanCliProvider(new ProviderKeys(emptyDb, new KeyVault(dir)),
                (args, env) -> new JsonObject());
        JsonObject params = new JsonObject();
        params.addProperty("prompt", "x");
        var ex = assertThrows(org.hdsl.studio.provider.ProviderException.class,
                () -> provider.submit(new GenerateRequest(Capability.T2I, "wan2.7-t2i",
                        params, List.of())));
        assertTrue(ex.getMessage().contains("AccessKey"));
    }

    /** submit 回 taskId；poll（result get）回给定状态。 */
    private MediaProvider.PollResult pollWith(JsonObject pollReply) throws Exception {
        WanCliProvider.Cli fake = (args, env) ->
                "result".equals(args.get(0))
                        ? pollReply
                        : JsonParser.parseString("{\"taskId\":\"t-1\"}").getAsJsonObject();
        WanCliProvider provider = new WanCliProvider(keys, fake);
        JsonObject params = new JsonObject();
        params.addProperty("prompt", "x");
        JobHandle handle = provider.submit(new GenerateRequest(Capability.T2I, "wan2.7-t2i",
                params, List.of()));
        return handle.poll();
    }
}
