package org.hdsl.studio.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Path;
import org.hdsl.studio.Identity;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.job.JobEngine;
import org.hdsl.studio.job.JobEvents;
import org.hdsl.studio.moderation.ModerationService;
import org.hdsl.studio.provider.ProviderRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** estimate：dry-run 估价，不建任务、不扣费。 */
class EstimateToolTest {

    @TempDir
    Path dir;

    Db db;
    JobEngine engine;
    EstimateTool tool;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        engine = new JobEngine(db, new ProviderRegistry(), new ArtifactStore(dir),
                new JobEvents(), 1, 0, 10_000, new ModerationService(dir));
        engine.reconcile();
        tool = new EstimateTool(engine);
    }

    @AfterEach
    void tearDown() throws Exception {
        engine.stop();
        db.close();
    }

    private Tool.ToolContext ctx() {
        return new Tool.ToolContext(new Identity("u1", "admin"), null, null,
                "placeholder", "placeholder-1");
    }

    private static JsonObject args(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    @Test
    void imageEstimateReturnsTotalsWithoutCreatingAJob() throws Exception {
        JsonObject result = tool.execute(ctx(), args("""
                {"provider":"placeholder","model":"placeholder-1",
                 "prompt":"柴犬","size":"1024x1024","quality":"final","n":2,"count":3}
                """));
        assertNull(result.get("error"), result.toString());
        assertTrue(result.get("dryRun").getAsBoolean());
        assertTrue(result.get("noTaskCreated").getAsBoolean());
        assertEquals("T2I", result.get("kind").getAsString());
        assertEquals(2, result.get("n").getAsInt());
        assertEquals(3, result.get("count").getAsInt());
        assertEquals(4, result.get("perTaskCents").getAsLong(), "2 分/张 × 2 张");
        assertEquals(12, result.get("totalCents").getAsLong());
        assertTrue(result.get("approvalRequired").getAsBoolean(),
                "单条估价超过 agent 审批阈值");
        assertTrue(engine.list(null, 10).isEmpty(), "估价绝不建任务");
    }

    @Test
    void videoEstimateUsesSecondsAndTaskCount() throws Exception {
        JsonObject result = tool.execute(ctx(), args("""
                {"provider":"placeholder","model":"placeholder-video",
                 "prompt":"雨夜","durationSeconds":4,"count":2}
                """));
        assertNull(result.get("error"), result.toString());
        assertEquals("T2V", result.get("kind").getAsString());
        assertEquals(4, result.get("durationSeconds").getAsInt());
        assertEquals(40, result.get("perTaskCents").getAsLong(), "10 分/秒 × 4 秒");
        assertEquals(80, result.get("totalCents").getAsLong());
        assertEquals(8, result.get("totalDuration").getAsLong());
        assertTrue(engine.list(null, 10).isEmpty());
    }

    @Test
    void nonMediaModelIsRejected() throws Exception {
        JsonObject result = tool.execute(ctx(), args("""
                {"provider":"placeholder","model":"placeholder-tts","count":1}
                """));
        assertEquals("invalid_params", result.get("error").getAsString());
        assertTrue(engine.list(null, 10).isEmpty());
    }
}
