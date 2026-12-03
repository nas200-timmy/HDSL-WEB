package org.hdsl.studio.job;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.job.JobEngine.JobView;
import org.hdsl.studio.provider.MediaProvider;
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

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        // approveAbove=0: every agent job must pass the approval gate (§4.4)
        // 并发 1：取消测试可以无竞争地把后续任务留在 QUEUED
        engine = new JobEngine(db, new ProviderRegistry(), new ArtifactStore(dir),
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
}
