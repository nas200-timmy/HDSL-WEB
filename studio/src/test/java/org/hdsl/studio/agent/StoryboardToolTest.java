package org.hdsl.studio.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import org.hdsl.studio.Identity;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.crypto.KeyVault;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.job.JobEngine;
import org.hdsl.studio.job.JobEngine.JobView;
import org.hdsl.studio.job.JobEvents;
import org.hdsl.studio.job.JobState;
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

    private LlmService llm(CountingTransport transport) throws Exception {
        LlmService llm = new LlmService(db, new KeyVault(dir), transport);
        llm.addKey("deepseek", "sk-test", null, null);
        return llm;
    }

    private Tool.ToolContext context(String provider, String model) {
        return new Tool.ToolContext(new Identity("u1", "admin"), null, null, provider, model);
    }

    private static JsonObject request(JobView job) {
        return JsonParser.parseString(job.requestJson()).getAsJsonObject();
    }

    private static JsonObject args(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    private List<MediaProviderReference> references(String jobId) throws Exception {
        List<MediaProviderReference> out = new ArrayList<>();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT asset_id, role, sort FROM reference WHERE job_id = ? ORDER BY sort")) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new MediaProviderReference(rs.getString(1), rs.getString(2),
                            rs.getInt(3)));
                }
            }
        }
        return out;
    }

    private record MediaProviderReference(String assetId, String role, int sort) {}

    @Test
    void conceptBecomesPerShotJobs() throws Exception {
        // 分镜导演 LLM 回严格 JSON 数组
        CountingTransport fake = new CountingTransport("""
                {"choices":[{"delta":{"content":"[{\\"shot\\":1,\\"prompt\\":\\"开场：咖啡店门面\\"},{\\"shot\\":2,\\"prompt\\":\\"特写：拉花\\"}]"}}]}
                """);
        StoryboardTool tool = new StoryboardTool(llm(fake), engine);
        JsonObject args = new JsonObject();
        args.addProperty("concept", "咖啡店开业短片");
        args.addProperty("scenes", 2);
        JsonObject result = tool.execute(context("placeholder", "placeholder-1"), args);

        var scenes = result.getAsJsonArray("scenes");
        assertNotNull(scenes, result.toString());
        assertEquals(2, scenes.size());
        assertEquals("开场：咖啡店门面", scenes.get(0).getAsJsonObject().get("prompt").getAsString());
        assertTrue(result.get("totalCostCents").getAsLong() > 0);
        // 每镜一个任务，共享批次 id（幂等键可追溯）
        String first = scenes.get(0).getAsJsonObject().get("jobId").getAsString();
        assertNotNull(engine.get(first));
        assertEquals(1, fake.calls, "没有逐镜脚本时才自动拆 concept");
    }

    @Test
    void explicitParametersReachEveryShotAndRequestJson() throws Exception {
        CountingTransport fake = new CountingTransport("""
                {"choices":[{"delta":{"content":"[{\\"shot\\":1,\\"prompt\\":\\"镜头一\\"},{\\"shot\\":2,\\"prompt\\":\\"镜头二\\"}]"}}]}
                """);
        StoryboardTool tool = new StoryboardTool(llm(fake), engine);
        JsonObject args = args("""
                {"concept":"雨夜追逐","scenes":2,
                 "provider":"placeholder","model":"placeholder-video",
                 "duration":6,"size":"1280x720","quality":"draft",
                 "negativePrompt":"模糊, 低清","seed":42,
                 "references":[{"assetId":"asset-first","role":"first"},
                                {"assetId":"asset-subject","role":"subject"}]}
                """);
        // 会话默认是图片模型：显式 provider/model 必须覆盖它。
        JsonObject result = tool.execute(context("placeholder", "placeholder-1"), args);

        assertEquals("T2V", result.get("kind").getAsString());
        assertEquals("placeholder", result.get("resolvedProvider").getAsString());
        assertEquals("placeholder-video", result.get("resolvedModel").getAsString());
        assertEquals(12, result.get("totalDuration").getAsInt());
        assertEquals(2, result.get("references").getAsInt());
        JsonArray scenes = result.getAsJsonArray("scenes");
        assertEquals(2, scenes.size());

        for (var el : scenes) {
            JsonObject scene = el.getAsJsonObject();
            assertEquals(6, scene.get("durationSeconds").getAsInt());
            assertEquals("placeholder-video", scene.get("resolvedModel").getAsString());
            JobView job = engine.get(scene.get("jobId").getAsString());
            assertEquals("T2V", job.kind());
            assertEquals("placeholder", job.provider());
            assertEquals("placeholder-video", job.model());
            assertEquals(JobState.AWAITING_APPROVAL, job.state());

            JsonObject req = request(job);
            assertEquals(6, req.get("duration").getAsInt());
            assertEquals(6, req.get("seconds").getAsInt());
            assertEquals("1280x720", req.get("size").getAsString());
            assertEquals("draft", req.get("quality").getAsString());
            assertEquals(42, req.get("seed").getAsInt());
            assertEquals("模糊, 低清", req.get("negative_prompt").getAsString());
            assertEquals("模糊, 低清", req.get("negative").getAsString());
            JsonArray refs = req.getAsJsonArray("references");
            assertEquals(2, refs.size());
            assertEquals("asset-first", refs.get(0).getAsJsonObject().get("assetId").getAsString());
            assertEquals("first", refs.get(0).getAsJsonObject().get("role").getAsString());
            assertEquals("subject", refs.get(1).getAsJsonObject().get("role").getAsString());
            // reference 表也要有：供应商提交时按 role 读取首帧/参考。
            assertEquals(List.of(new MediaProviderReference("asset-first", "first", 0),
                            new MediaProviderReference("asset-subject", "subject", 1)),
                    references(job.id()));
        }
    }

    @Test
    void explicitScenesBypassLlmAndCarryPerShotOverrides() throws Exception {
        CountingTransport fake = new CountingTransport("整段不该被调用");
        StoryboardTool tool = new StoryboardTool(llm(fake), engine);
        JsonObject args = args("""
                {"scenes":["第一镜：推门而入",
                           {"prompt":"第二镜：雨中回望","durationSeconds":7,
                            "negativePrompt":"雨伞","seed":99}],
                 "provider":"placeholder","model":"placeholder-video",
                 "durationSeconds":3,"size":"720x1280","quality":"final",
                 "references":["asset-string"]}
                """);
        JsonObject result = tool.execute(context(null, null), args);

        assertEquals(0, fake.calls, "给了 scenes 就不再让 LLM 拆 concept");
        JsonArray scenes = result.getAsJsonArray("scenes");
        assertEquals(2, scenes.size());
        assertEquals("第一镜：推门而入",
                scenes.get(0).getAsJsonObject().get("prompt").getAsString());
        assertEquals("第二镜：雨中回望",
                scenes.get(1).getAsJsonObject().get("prompt").getAsString());
        assertEquals(3, scenes.get(0).getAsJsonObject().get("durationSeconds").getAsInt());
        assertEquals(7, scenes.get(1).getAsJsonObject().get("durationSeconds").getAsInt());
        assertEquals(10, result.get("totalDuration").getAsInt());

        JsonObject first = request(engine.get(
                scenes.get(0).getAsJsonObject().get("jobId").getAsString()));
        assertEquals("asset-string",
                first.getAsJsonArray("references").get(0).getAsJsonObject()
                        .get("assetId").getAsString());
        assertEquals("subject",
                first.getAsJsonArray("references").get(0).getAsJsonObject()
                        .get("role").getAsString());

        JobView secondJob = engine.get(
                scenes.get(1).getAsJsonObject().get("jobId").getAsString());
        JsonObject second = request(secondJob);
        assertEquals(7, second.get("duration").getAsInt());
        assertEquals(99, second.get("seed").getAsInt());
        assertEquals("雨伞", second.get("negative_prompt").getAsString());
    }

    @Test
    void totalDurationIsDistributedAndActualValueReported() throws Exception {
        CountingTransport fake = new CountingTransport("");
        StoryboardTool tool = new StoryboardTool(llm(fake), engine);
        JsonObject args = args("""
                {"scenes":["一","二","三"],
                 "provider":"placeholder","model":"placeholder-video",
                 "totalDuration":10,"size":"1280x720","quality":"draft"}
                """);
        JsonObject result = tool.execute(context(null, null), args);
        JsonArray scenes = result.getAsJsonArray("scenes");
        assertEquals(4, scenes.get(0).getAsJsonObject().get("durationSeconds").getAsInt());
        assertEquals(3, scenes.get(1).getAsJsonObject().get("durationSeconds").getAsInt());
        assertEquals(3, scenes.get(2).getAsJsonObject().get("durationSeconds").getAsInt());
        assertEquals(10, result.get("totalDuration").getAsInt());
        assertEquals(10, result.get("requestedTotalDuration").getAsInt());
    }

    @Test
    void modelTypeMismatchIsRejectedBeforeAnyJobIsCreated() throws Exception {
        CountingTransport fake = new CountingTransport("");
        StoryboardTool tool = new StoryboardTool(llm(fake), engine);
        JsonObject args = args("""
                {"concept":"测试","scenes":2,
                 "provider":"placeholder","model":"placeholder-tts"}
                """);
        JsonObject result = tool.execute(context("placeholder", "placeholder-1"), args);
        assertEquals("invalid_params", result.get("error").getAsString());
        assertTrue(result.get("message").getAsString().contains("不是图片或视频模型"));
        assertTrue(engine.list(null, 10).isEmpty(), "类型不匹配不能创建任何任务");
        assertEquals(0, fake.calls, "参数校验失败时不应调用 LLM");
    }

    @Test
    void brokenStoryboardJsonIsAReadableError() throws Exception {
        CountingTransport fake = new CountingTransport("不会分镜");
        StoryboardTool tool = new StoryboardTool(llm(fake), engine);
        JsonObject args = new JsonObject();
        args.addProperty("concept", "x");
        args.addProperty("scenes", 2);
        JsonObject result = tool.execute(context("placeholder", "placeholder-1"), args);
        assertEquals("invalid_params", result.get("error").getAsString());
        assertTrue(result.get("message").getAsString().contains("分镜解析失败"));
        assertTrue(engine.list(null, 10).isEmpty(), "解析失败不产生任何任务");
    }

    /** 记录调用次数；content 是 SSE 里 delta.content 的原文。 */
    private static final class CountingTransport implements LlmService.Transport {
        private final String content;
        int calls;

        CountingTransport(String content) {
            this.content = content;
        }

        @Override
        public void stream(String baseUrl, String apiKey, JsonObject body,
                           java.util.function.Consumer<String> sink) {
            calls++;
            // 测试里直接给 SSE data 的原始 JSON（与真实 transport 的 sink 一致）。
            sink.accept(content);
        }
    }
}
