package org.hdsl.studio.job;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.List;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.moderation.ModerationService;
import org.hdsl.studio.provider.ProviderRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Webhook → engine：失败秒级落态（§2.4 webhook 的价值是快）。 */
class WebhookEngineTest {

    @TempDir
    Path dir;

    Db db;
    JobEngine engine;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        engine = new JobEngine(db, new ProviderRegistry(), new ArtifactStore(dir),
                new JobEvents(), 1, 0, 10_000, new ModerationService(dir));
        engine.reconcile();
    }

    @AfterEach
    void tearDown() throws Exception {
        engine.stop();
        db.close();
    }

    @Test
    void errorWebhookFailsJobImmediately() throws Exception {
        // 把一个运行中的 job 塞一个 external_id，模拟供应商回调失败
        var params = new com.google.gson.JsonObject();
        params.addProperty("prompt", "x");
        params.addProperty("n", 1);
        // 用 agent 待审批单避免后台 dispatch worker 在测试手写 external_id 后又回写真实句柄 ID 覆盖竞态
        JobEngine.JobView job = engine.submit(null, "u1", "agent", "T2I", "placeholder",
                "placeholder-1", params, List.of(), "wh-1");
        try (var ps = db.conn().prepareStatement(
                "UPDATE job SET external_id = 'ext-1', state = 'RUNNING' WHERE id = ?")) {
            ps.setString(1, job.id());
            ps.executeUpdate();
        }
        var payload = new com.google.gson.JsonObject();
        payload.addProperty("error", "model exploded");
        engine.onWebhook("ext-1", "ERROR", payload);
        JobEngine.JobView failed = engine.get(job.id());
        assertEquals(JobState.FAILED, failed.state(), "供应商失败回调立即落 FAILED");
        assertTrue(failed.errorMessage().contains("model exploded"));
    }

    @Test
    void lateErrorWebhookCannotOverwriteCompletedJob() throws Exception {
        var params = new com.google.gson.JsonObject();
        params.addProperty("prompt", "x");
        params.addProperty("n", 1);
        JobEngine.JobView job = engine.submit(null, "u1", "user", "T2I", "placeholder",
                "placeholder-1", params, List.of(), "wh-late");
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            JobEngine.JobView current = engine.get(job.id());
            if (current.state() != null && current.state().terminal()) {
                try (var ps = db.conn().prepareStatement(
                        "UPDATE job SET external_id = 'ext-late' WHERE id = ?")) {
                    ps.setString(1, job.id());
                    ps.executeUpdate();
                }
                JobState terminal = current.state();
                var payload = new com.google.gson.JsonObject();
                payload.addProperty("error", "late failure");
                engine.onWebhook("ext-late", "ERROR", payload);
                assertEquals(terminal, engine.get(job.id()).state(), "终态不可被迟到 webhook 翻转");
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("placeholder job did not finish in 5s");
    }

    @Test
    void unknownExternalIdIsIgnored() {
        engine.onWebhook("nobody", "ERROR", new com.google.gson.JsonObject());
        // 不炸就行
    }
}
