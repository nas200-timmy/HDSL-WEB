package org.hdsl.studio.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Path;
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

/** image_generate：参数/负面词/参考素材透传，图片模型校验。 */
class ImageGenerateToolTest {

    @TempDir
    Path dir;

    Db db;
    JobEngine engine;
    ImageGenerateTool tool;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        engine = new JobEngine(db, new ProviderRegistry(), new ArtifactStore(dir),
                new JobEvents(), 1, 0, 10_000, new ModerationService(dir));
        engine.reconcile();
        tool = new ImageGenerateTool(engine);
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

    @Test
    void paramsNegativeAndReferencesReachRequestJson() throws Exception {
        JsonObject result = tool.execute(context("placeholder", "placeholder-video"), args("""
                {"prompt":"咖啡店门面","provider":"placeholder","model":"placeholder-1",
                 "n":2,"size":"1024x1024","quality":"draft","seed":5,
                 "negativePrompt":"模糊, 低清",
                 "references":[{"assetId":"asset-subject","role":"subject"}]}
                """));
        assertNull(result.get("error"), result.toString());
        assertEquals("placeholder-1", result.get("resolvedModel").getAsString());
        JobView job = engine.get(result.get("jobId").getAsString());
        assertEquals("T2I", job.kind());
        assertEquals(JobState.AWAITING_APPROVAL, job.state());
        JsonObject req = JsonParser.parseString(job.requestJson()).getAsJsonObject();
        assertEquals(2, req.get("n").getAsInt());
        assertEquals("1024x1024", req.get("size").getAsString());
        assertEquals("draft", req.get("quality").getAsString());
        assertEquals(5, req.get("seed").getAsInt());
        assertEquals("模糊, 低清", req.get("negative_prompt").getAsString());
        assertEquals("asset-subject", req.getAsJsonArray("references").get(0)
                .getAsJsonObject().get("assetId").getAsString());
    }

    @Test
    void videoModelIsRejectedWithoutCreatingAJob() throws Exception {
        JsonObject result = tool.execute(context("placeholder", "placeholder-1"), args("""
                {"prompt":"想用视频模型出图","provider":"placeholder",
                 "model":"placeholder-video"}
                """));
        assertEquals("invalid_params", result.get("error").getAsString());
        assertTrue(result.get("message").getAsString().contains("视频模型"));
        assertTrue(engine.list(null, 10).isEmpty());
    }
}
