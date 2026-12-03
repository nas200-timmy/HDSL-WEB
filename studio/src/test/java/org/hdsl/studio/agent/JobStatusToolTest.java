package org.hdsl.studio.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Path;
import java.util.List;
import org.hdsl.studio.Identity;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.job.JobEngine;
import org.hdsl.studio.job.JobEngine.JobView;
import org.hdsl.studio.job.JobEvents;
import org.hdsl.studio.job.JobState;
import org.hdsl.studio.moderation.ModerationService;
import org.hdsl.studio.provider.ProviderRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** job_status：按 jobId/批次 id 查真实状态、费用、错误与产物。 */
class JobStatusToolTest {

    @TempDir
    Path dir;

    Db db;
    JobEngine engine;
    JobStatusTool tool;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        engine = new JobEngine(db, new ProviderRegistry(), new ArtifactStore(dir),
                new JobEvents(), 2, 0, 10_000, new ModerationService(dir));
        engine.reconcile();
        tool = new JobStatusTool(engine, db);
    }

    @AfterEach
    void tearDown() throws Exception {
        engine.stop();
        db.close();
    }

    private Tool.ToolContext ctx() {
        return new Tool.ToolContext(new Identity("u1", "admin"), null);
    }

    private JobView submit(String actor, String clientRequestId) throws Exception {
        JsonObject params = new JsonObject();
        params.addProperty("prompt", "一只柴犬");
        params.addProperty("n", 1);
        params.addProperty("size", "1024x1024");
        return engine.submit(null, "u1", actor, "T2I", "placeholder", "placeholder-1",
                params, List.of(), clientRequestId);
    }

    private JobView awaitDone(String id) throws Exception {
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline) {
            JobView job = engine.get(id);
            if (job.state() == JobState.DONE) return job;
            if (job.state().terminal()) fail("任务提前结束：" + job.state()
                    + " " + job.errorMessage());
            Thread.sleep(100);
        }
        fail("等待任务完成超时");
        return null;
    }

    @Test
    void singleJobReportsStateProgressCostAndAssets() throws Exception {
        JobView submitted = submit("user", "status-job-1");
        JobView done = awaitDone(submitted.id());

        JsonObject result = tool.execute(ctx(), JsonParser.parseString(
                "{\"jobId\":\"" + done.id() + "\"}").getAsJsonObject());
        assertNull(result.get("error"), result.toString());
        assertEquals(done.id(), result.get("jobId").getAsString());
        assertEquals("DONE", result.get("state").getAsString());
        assertEquals(1.0, result.get("progress").getAsDouble());
        assertEquals("placeholder", result.get("resolvedProvider").getAsString());
        assertEquals("placeholder-1", result.get("resolvedModel").getAsString());
        assertEquals(done.costEstimate(), result.get("costEstimate").getAsLong());
        assertTrue(result.get("costActual").getAsLong() > 0);
        assertEquals("一只柴犬", result.get("prompt").getAsString());
        assertEquals(1, result.getAsJsonArray("assets").size());
        assertNotNull(result.get("assets").getAsJsonArray().get(0).getAsJsonObject()
                .get("assetId").getAsString());
    }

    @Test
    void batchQueryReturnsEveryJobWithTotals() throws Exception {
        JobView a = submit("agent", "batch-status-0");
        JobView b = submit("agent", "batch-status-1");
        assertEquals(JobState.AWAITING_APPROVAL, a.state());
        assertEquals(JobState.AWAITING_APPROVAL, b.state());

        JsonObject result = tool.execute(ctx(), JsonParser.parseString(
                "{\"batchId\":\"batch-status\"}").getAsJsonObject());
        assertNull(result.get("error"), result.toString());
        assertEquals("batch-status", result.get("batchId").getAsString());
        assertEquals(2, result.get("count").getAsInt());
        assertEquals(2, result.getAsJsonArray("jobs").size());
        assertEquals(a.costEstimate() + b.costEstimate(),
                result.get("totalCostEstimateCents").getAsLong());
        for (var el : result.getAsJsonArray("jobs")) {
            assertEquals("AWAITING_APPROVAL",
                    el.getAsJsonObject().get("state").getAsString());
        }
    }

    @Test
    void unknownJobIsNotFound() throws Exception {
        JsonObject result = tool.execute(ctx(), JsonParser.parseString(
                "{\"jobId\":\"nope\"}").getAsJsonObject());
        assertEquals("not_found", result.get("error").getAsString());
    }
}
