package org.hdsl.studio.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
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

class VideoGenerateToolTest {

    @TempDir
    Path dir;

    Db db;
    JobEngine engine;
    VideoGenerateTool tool;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        engine = new JobEngine(db, new ProviderRegistry(), new ArtifactStore(dir),
                new JobEvents(), 2, 0, 10_000, new ModerationService(dir));
        engine.reconcile();
        tool = new VideoGenerateTool(engine);
    }

    @AfterEach
    void tearDown() throws Exception {
        engine.stop();
        db.close();
    }

    private Tool.ToolContext context(String provider, String model) {
        return new Tool.ToolContext(new Identity("u1", "admin"), null, null, provider, model);
    }

    private static JsonObject args(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    private static JsonObject request(JobView job) {
        return JsonParser.parseString(job.requestJson()).getAsJsonObject();
    }

    @Test
    void singleVideoCarriesExplicitParametersReferencesAndSeed() throws Exception {
        JsonObject result = tool.execute(context("placeholder", "placeholder-1"), args("""
                {"prompt":"雨夜奔跑的柴犬","provider":"placeholder","model":"placeholder-video",
                 "durationSeconds":7,"size":"720x1280","quality":"draft",
                 "negativePrompt":"模糊, 多腿","seed":123,
                 "references":[{"assetId":"asset-first","role":"first"},
                                {"assetId":"asset-subject","role":"subject"}]}
                """));
        assertNull(result.get("error"), result.toString());
        String jobId = result.get("jobId").getAsString();
        assertEquals("T2V", result.get("kind").getAsString());
        assertEquals("placeholder", result.get("resolvedProvider").getAsString());
        assertEquals("placeholder-video", result.get("resolvedModel").getAsString());
        assertEquals(7, result.get("duration").getAsInt());
        assertEquals(7, result.get("durationSeconds").getAsInt());
        assertEquals(2, result.get("references").getAsInt());

        JobView job = engine.get(jobId);
        assertNotNull(job);
        assertEquals("T2V", job.kind());
        assertEquals("placeholder", job.provider());
        assertEquals("placeholder-video", job.model());
        assertEquals(JobState.AWAITING_APPROVAL, job.state());
        assertEquals(1, engine.list(null, 10).size(), "video_generate 只建一个任务");

        JsonObject req = request(job);
        assertEquals("雨夜奔跑的柴犬", req.get("prompt").getAsString());
        assertEquals(7, req.get("duration").getAsInt());
        assertEquals(7, req.get("seconds").getAsInt());
        assertEquals("720x1280", req.get("size").getAsString());
        assertEquals("draft", req.get("quality").getAsString());
        assertEquals(123, req.get("seed").getAsInt());
        assertEquals("模糊, 多腿", req.get("negative_prompt").getAsString());
        var refs = req.getAsJsonArray("references");
        assertEquals(2, refs.size());
        assertEquals("first", refs.get(0).getAsJsonObject().get("role").getAsString());

        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT asset_id, role FROM reference WHERE job_id = ? ORDER BY sort")) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("asset-first", rs.getString(1));
                assertEquals("first", rs.getString(2));
                assertTrue(rs.next());
                assertEquals("asset-subject", rs.getString(1));
                assertEquals("subject", rs.getString(2));
            }
        }
    }

    @Test
    void defaultsComeFromSessionMediaModel() throws Exception {
        JsonObject result = tool.execute(context("placeholder", "placeholder-video"), args("""
                {"prompt":"默认模型出视频"}
                """));
        assertNull(result.get("error"), result.toString());
        JobView job = engine.get(result.get("jobId").getAsString());
        assertEquals("placeholder", job.provider());
        assertEquals("placeholder-video", job.model());
        JsonObject req = request(job);
        assertEquals(5, req.get("duration").getAsInt(), "默认 5 秒");
        assertEquals("1280x720", req.get("size").getAsString());
        assertEquals("final", req.get("quality").getAsString());
    }

    @Test
    void imageModelIsRejectedWithoutCreatingAJob() throws Exception {
        JsonObject result = tool.execute(context("placeholder", "placeholder-1"), args("""
                {"prompt":"想用图片模型出视频"}
                """));
        assertEquals("invalid_params", result.get("error").getAsString());
        assertTrue(result.get("message").getAsString().contains("图片模型"));
        assertTrue(engine.list(null, 10).isEmpty(), "类型不匹配不能创建任务");
    }

    @Test
    void missingSessionModelIsAReadableError() throws Exception {
        JsonObject result = tool.execute(context(null, null), args("""
                {"prompt":"没有选模型"}
                """));
        assertEquals("media_model_required", result.get("error").getAsString());
        assertTrue(engine.list(null, 10).isEmpty());
    }
}
