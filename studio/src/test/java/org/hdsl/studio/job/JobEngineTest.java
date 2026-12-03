package org.hdsl.studio.job;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.job.JobEngine.JobView;
import org.hdsl.studio.provider.Capability;
import org.hdsl.studio.provider.GenerateRequest;
import org.hdsl.studio.provider.JobHandle;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.provider.ModelSpec;
import org.hdsl.studio.provider.ProviderRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** JobEngine contract tests (docs/studio.md §6–§8). */
class JobEngineTest {

    @TempDir
    Path dir;

    Db db;
    JobEngine engine;
    ProviderRegistry providers;
    RecordingProvider recorder;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        providers = new ProviderRegistry();
        recorder = new RecordingProvider();
        providers.register(recorder);
        // approveAbove=0: every agent job must pass the approval gate (§4.4)
        // 并发 1：取消测试可以无竞争地把后续任务留在 QUEUED
        engine = new JobEngine(db, providers, new ArtifactStore(dir),
                new JobEvents(), 1, 0, 10_000,
                new org.hdsl.studio.moderation.ModerationService(dir));
        engine.reconcile();
    }

    @AfterEach
    void tearDown() throws Exception {
        engine.stop();
        db.close();
    }

    private static JsonObject params(int n) {
        JsonObject p = new JsonObject();
        p.addProperty("prompt", "一只在雪地里跑的柴犬");
        p.addProperty("size", "1024x1024");
        p.addProperty("n", n);
        p.addProperty("seed", 42);
        return p;
    }

    private JobView submit(String actor, String clientRequestId, int n) throws Exception {
        return engine.submit(null, "u1", actor, "T2I", "placeholder", "placeholder-1",
                params(n), List.of(), clientRequestId);
    }

    private JobView awaitState(String id, JobState want, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            JobView job = engine.get(id);
            if (job.state() == want) return job;
            if (job.state().terminal() && job.state() != want) {
                fail("job " + id + " reached " + job.state() + " (" + job.errorMessage()
                        + ") while waiting for " + want);
            }
            Thread.sleep(100);
        }
        fail("timeout waiting for " + want);
        return null;
    }

    @Test
    void submitIsIdempotentByClientRequestId() throws Exception {
        JobView a = submit("user", "req-1", 1);
        JobView b = submit("user", "req-1", 1);
        assertEquals(a.id(), b.id(), "same clientRequestId must return the same job");
        // and it must not have run twice
        awaitState(a.id(), JobState.DONE, 20_000);
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT COUNT(*) FROM job WHERE client_request_id = 'req-1'");
                ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next());
            assertEquals(1, rs.getInt(1));
        }
    }

    @Test
    void userJobRunsToDoneAndProducesAssetsWithProvenance() throws Exception {
        JobView job = submit("user", "req-2", 2);
        assertTrue(job.state() == JobState.QUEUED || job.state() == JobState.RUNNING,
                "human quick-generate skips the approval gate, got " + job.state());
        JobView done = awaitState(job.id(), JobState.DONE, 20_000);
        assertEquals(1.0, done.progress());
        assertNotNull(done.costActual());

        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT COUNT(*), SUM(model IS NOT NULL AND seed IS NOT NULL"
                        + " AND params_json IS NOT NULL AND marked_ai = 1) FROM asset"
                        + " WHERE job_id = ?")) {
            ps.setString(1, job.id());
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1), "n=2 → two assets");
                assertEquals(2, rs.getInt(2), "every asset carries its full recipe (§0)");
            }
        }
    }

    @Test
    void referencesArePersistedAndPassedToProvider() throws Exception {
        List<MediaProvider.Reference> refs = List.of(
                new MediaProvider.Reference("asset-first", "first", 1.0, 0),
                new MediaProvider.Reference("asset-subject", "subject", 1.0, 1));
        JobView job = engine.submit(null, "u1", "agent", "T2I", "recorder",
                "recorder-image", params(1), refs, "refs-1");
        assertEquals(JobState.AWAITING_APPROVAL, job.state(),
                "agent 任务先过审批门");
        engine.approve(job.id(), "u1");
        JobView done = awaitState(job.id(), JobState.DONE, 20_000);

        // request_json 里要能看到 references（配方可追溯）
        assertTrue(done.requestJson().contains("\"references\""), done.requestJson());
        assertTrue(done.requestJson().contains("asset-first"), done.requestJson());
        assertTrue(done.requestJson().contains("\"role\":\"first\""), done.requestJson());

        // 供应商提交时拿到同一组 reference（首帧/主体参考真的传下去了）
        assertNotNull(recorder.lastRequest, "provider.submit 必须被调用");
        assertEquals(2, recorder.lastRequest.references().size());
        assertEquals("first", recorder.lastRequest.references().get(0).role());
        assertEquals("asset-first", recorder.lastRequest.references().get(0).assetId());
        assertEquals("subject", recorder.lastRequest.references().get(1).role());
        assertEquals("一只在雪地里跑的柴犬",
                recorder.lastRequest.params().get("prompt").getAsString());
    }

    @Test
    void imageBatchOfFourPersistsAllFourAssets() throws Exception {
        JobView job = submit("user", "req-n4", 4);
        JobView done = awaitState(job.id(), JobState.DONE, 20_000);
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT COUNT(*) FROM asset WHERE job_id = ? AND deleted_at IS NULL")) {
            ps.setString(1, done.id());
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(4, rs.getInt(1), "n=4 必须 4 张全部入库并关联同一 job");
            }
        }
    }

    @Test
    void agentJobIsHeldAtApprovalGateUntilApproved() throws Exception {
        JobView job = submit("agent", "req-3", 1);
        assertEquals(JobState.AWAITING_APPROVAL, job.state(),
                "agent spend must stop at the approval gate (§4.4)");
        Thread.sleep(1500);
        assertEquals(JobState.AWAITING_APPROVAL, engine.get(job.id()).state(),
                "unapproved agent job must not run");

        engine.approve(job.id(), "admin");
        awaitState(job.id(), JobState.DONE, 20_000);
        JobView done = engine.get(job.id());
        assertEquals("admin", doneApprover(job.id()));
    }

    private String doneApprover(String jobId) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT approved_by FROM job WHERE id = ?")) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    @Test
    void rejectedAgentJobNeverRuns() throws Exception {
        JobView job = submit("agent", "req-4", 1);
        engine.reject(job.id(), "admin");
        JobView rejected = engine.get(job.id());
        assertEquals(JobState.REJECTED, rejected.state());
        assertTrue(rejected.state().terminal());
    }

    @Test
    void sweepIsAtomicAndIdempotent() throws Exception {
        List<JobView> jobs = engine.sweep(null, "u1", "user", "T2I", "placeholder",
                "placeholder-1", params(1), 100, 4, "sweep-1");
        assertEquals(4, jobs.size());
        // 同 sweepId 重放回原批（幂等）
        List<JobView> replay = engine.sweep(null, "u1", "user", "T2I", "placeholder",
                "placeholder-1", params(1), 100, 4, "sweep-1");
        assertEquals(jobs.stream().map(JobView::id).toList(),
                replay.stream().map(JobView::id).toList());
        // seed 连续
        for (JobView j : jobs) awaitState(j.id(), JobState.DONE, 30_000);
        List<String> seeds = new ArrayList<>();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT seed FROM asset WHERE job_id IN (SELECT id FROM job"
                        + " WHERE client_request_id LIKE 'sweep-1-%') ORDER BY seed");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) seeds.add(String.valueOf(rs.getLong(1)));
        }
        assertEquals(List.of("100", "101", "102", "103"), seeds);
    }

    @Test
    void moderationBlocksBeforeEnqueueAndAudits() throws Exception {
        // 词表文件在建 engine 之前写好（§2.13：输入审核在装配前拦）
        java.nio.file.Files.writeString(dir.resolve("moderation-words.txt"), "违禁词甲\n");
        JobEngine guarded = new JobEngine(db, new ProviderRegistry(), new ArtifactStore(dir),
                new JobEvents(), 1, 0, 10_000,
                new org.hdsl.studio.moderation.ModerationService(dir));
        JsonObject bad = params(1);
        bad.addProperty("prompt", "画一个违禁词甲");
        JobView blocked = guarded.submit(null, "u1", "user", "T2I", "placeholder",
                "placeholder-1", bad, List.of(), "mod-1");
        assertEquals(JobState.BLOCKED, blocked.state(), "命中审核词即 BLOCKED，不入队");
        assertEquals("moderation_blocked", blocked.errorCode());
        Thread.sleep(500);
        assertEquals(JobState.BLOCKED, guarded.get(blocked.id()).state(),
                "BLOCKED 不可重试（§7）");

        // 一条正常提交产生「通过」的审核留痕
        guarded.submit(null, "u1", "user", "T2I", "placeholder", "placeholder-1",
                params(1), List.of(), "mod-2");

        int blocks = 0;
        int passes = 0;
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT detail_json FROM audit WHERE action = 'moderation.input'");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                if (rs.getString(1).contains("true")) blocks++;
                else passes++;
            }
        }
        assertTrue(blocks >= 1 && passes >= 1, "每次审核都落 audit（命中与通过）");
    }

    @Test
    void cancelStopsQueuedJob() throws Exception {
        // 并发上限 1：第一个任务占住坑，第二个必然在 QUEUED——取消它，无竞争。
        JobView a = submit("user", "req-5a", 4);
        JobView queued = submit("user", "req-5b", 1);
        engine.cancel(queued.id());
        assertEquals(JobState.CANCELLED, engine.get(queued.id()).state(),
                "排队中的任务取消即终态");
        awaitState(a.id(), JobState.DONE, 30_000);
    }

    // ------------------------------------------------------------ 删除/清理

    private void insertJob(String id, String state) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement("""
                INSERT INTO job(id, project_id, owner_id, actor, kind, provider, model,
                    request_json, state, progress, cost_estimate, client_request_id,
                    attempts, created_at)
                VALUES(?,NULL,'u1','user','T2I','placeholder','placeholder-1','{}',?,0,0,?,0,?)""")) {
            ps.setString(1, id);
            ps.setString(2, state);
            ps.setString(3, "req-" + id);
            ps.setLong(4, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    private void insertAsset(String id, String jobId) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement("""
                INSERT INTO asset(id, project_id, job_id, owner_id, kind, sha256, path, mime,
                    source, created_at)
                VALUES(?,NULL,?,'u1','image',?,?,?,'generated',?)""")) {
            ps.setString(1, id);
            ps.setString(2, jobId);
            ps.setString(3, "sha-" + id);
            ps.setString(4, "files/" + id + ".png");
            ps.setString(5, "image/png");
            ps.setLong(6, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    private int count(String sql, String... params) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) ps.setString(i + 1, params[i]);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getInt(1);
            }
        }
    }

    @Test
    void deleteTerminalJobKeepsItsAssets() throws Exception {
        insertJob("job-done", "DONE");
        insertAsset("asset-kept", "job-done");
        try (PreparedStatement ps = db.conn().prepareStatement("""
                INSERT INTO reference(id, job_id, asset_id, role, weight, sort)
                VALUES('ref-1','job-done','asset-kept','subject',1.0,0)""")) {
            ps.executeUpdate();
        }

        engine.delete("job-done");

        assertNull(engine.get("job-done"), "任务记录应删除");
        assertEquals(0, count("SELECT COUNT(*) FROM reference WHERE job_id = 'job-done'"));
        assertEquals(1, count("SELECT COUNT(*) FROM asset WHERE id = 'asset-kept'"),
                "产物素材必须保留");
        assertEquals(0, count("SELECT COUNT(*) FROM asset WHERE id = 'asset-kept'"
                + " AND job_id IS NOT NULL"), "只解除 job_id 关联");
    }

    @Test
    void deleteRejectsRunningAndQueuedJobs() throws Exception {
        insertJob("job-running", "RUNNING");
        JobEngine.JobException running = assertThrows(JobEngine.JobException.class,
                () -> engine.delete("job-running"));
        assertEquals("job_not_terminal", running.code());
        assertNotNull(engine.get("job-running"), "运行中的任务不能被删");

        insertJob("job-queued", "QUEUED");
        JobEngine.JobException queued = assertThrows(JobEngine.JobException.class,
                () -> engine.delete("job-queued"));
        assertEquals("job_not_terminal", queued.code());
    }

    @Test
    void purgeDeletesOnlyTerminalStates() throws Exception {
        insertJob("job-done", "DONE");
        insertJob("job-failed", "FAILED");
        insertJob("job-rejected", "REJECTED");
        insertJob("job-running", "RUNNING");
        insertJob("job-queued", "QUEUED");

        int deleted = engine.purge(null, List.of("DONE", "FAILED", "REJECTED"));
        assertEquals(3, deleted);
        assertNull(engine.get("job-done"));
        assertNull(engine.get("job-failed"));
        assertNull(engine.get("job-rejected"));
        assertNotNull(engine.get("job-running"), "清空失败/已完成不能波及运行中任务");
        assertNotNull(engine.get("job-queued"));

        JobEngine.JobException bad = assertThrows(JobEngine.JobException.class,
                () -> engine.purge(null, List.of("RUNNING")));
        assertEquals("invalid_params", bad.code());
        assertNotNull(engine.get("job-running"));
    }

    @Test
    void purgeByIdsRejectsTheWholeBatchWhenOneJobIsActive() throws Exception {
        insertJob("job-a", "DONE");
        insertJob("job-b", "RUNNING");

        JobEngine.JobException error = assertThrows(JobEngine.JobException.class,
                () -> engine.purge(List.of("job-a", "job-b"), null));
        assertEquals("job_not_terminal", error.code());
        assertNotNull(engine.get("job-a"), "整批拒绝时不能偷偷删掉已完成的那条");
        assertNotNull(engine.get("job-b"));

        int deleted = engine.purge(List.of("job-a", "missing"), null);
        assertEquals(1, deleted, "不存在的 id 跳过，只数真正删掉的");
        assertNull(engine.get("job-a"));
    }

    /** 记录提交时收到的 GenerateRequest；立即完成并产出一张假图。 */
    private static final class RecordingProvider implements MediaProvider {
        volatile GenerateRequest lastRequest;

        @Override public String id() { return "recorder"; }

        @Override public Set<Capability> capabilities() { return Set.of(Capability.T2I); }

        @Override public List<ModelSpec> models() {
            return List.of(new ModelSpec("recorder-image", "1", new JsonObject(),
                    new JsonObject(), new ModelSpec.Pricing(1, "image"), true, false, null));
        }

        @Override public long estimateCents(GenerateRequest r) { return 1; }

        @Override public JobHandle submit(GenerateRequest r) {
            lastRequest = r;
            return new JobHandle() {
                @Override public String externalId() { return "recorder-" + System.nanoTime(); }
                @Override public PollResult poll() {
                    return new PollResult(JobState.DONE, 1, null, null, null);
                }
                @Override public void cancel() {}
                @Override public List<ArtifactDraft> collect() {
                    return List.of(new ArtifactDraft(new byte[]{1, 2, 3}, "image/png",
                            "一只在雪地里跑的柴犬", 42L, r.params().deepCopy()));
                }
            };
        }
    }
}
