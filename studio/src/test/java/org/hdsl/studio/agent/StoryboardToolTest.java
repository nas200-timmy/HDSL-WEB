package org.hdsl.studio.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.List;
import org.hdsl.studio.Identity;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.crypto.KeyVault;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.job.JobEngine;
import org.hdsl.studio.job.JobEvents;
import org.hdsl.studio.llm.LlmService;
import org.hdsl.studio.moderation.ModerationService;
import org.hdsl.studio.provider.ProviderRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StoryboardToolTest {

    @TempDir
    Path dir;

    Db db;
    JobEngine engine;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        engine = new JobEngine(db, new ProviderRegistry(), new ArtifactStore(dir),
                new JobEvents(), 2, 0, 10_000, new ModerationService(dir));
        engine.reconcile();
    }

    @AfterEach
    void tearDown() throws Exception {
        engine.stop();
        db.close();
    }

    @Test
    void conceptBecomesPerShotJobs() throws Exception {
        // 分镜导演 LLM 回严格 JSON 数组
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) ->
                sink.accept("{\"choices\":[{\"delta\":{\"content\":\""
                        + "[{\\\"shot\\\":1,\\\"prompt\\\":\\\"开场：咖啡店门面\\\"},"
                        + "{\\\"shot\\\":2,\\\"prompt\\\":\\\"特写：拉花\\\"}]\"}}]}");
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test", null, null);

        StoryboardTool tool = new StoryboardTool(llm, engine);
        JsonObject args = new JsonObject();
        args.addProperty("concept", "咖啡店开业短片");
        args.addProperty("scenes", 2);
        JsonObject result = tool.execute(
                new Tool.ToolContext(new Identity("u1", "admin"), null, null,
                        "placeholder", "placeholder-1"), args);

        var scenes = result.getAsJsonArray("scenes");
        assertEquals(2, scenes.size());
        assertEquals("开场：咖啡店门面", scenes.get(0).getAsJsonObject().get("prompt").getAsString());
        assertTrue(result.get("totalCostCents").getAsLong() > 0);
        // 每镜一个任务，共享批次 id（幂等键可追溯）
        String first = scenes.get(0).getAsJsonObject().get("jobId").getAsString();
        assertNotNull(engine.get(first));
    }

    @Test
    void brokenStoryboardJsonIsAReadableError() throws Exception {
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) ->
                sink.accept("{\"choices\":[{\"delta\":{\"content\":\"不会分镜\"}}]}");
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test", null, null);
        StoryboardTool tool = new StoryboardTool(llm, engine);
        JsonObject args = new JsonObject();
        args.addProperty("concept", "x");
        args.addProperty("scenes", 2);
        JsonObject result = tool.execute(
                new Tool.ToolContext(new Identity("u1", "admin"), null), args);
        assertEquals("invalid_params", result.get("error").getAsString());
        assertTrue(result.get("message").getAsString().contains("分镜解析失败"));
        assertTrue(engine.list(null, 10).isEmpty(), "解析失败不产生任何任务");
    }
}
