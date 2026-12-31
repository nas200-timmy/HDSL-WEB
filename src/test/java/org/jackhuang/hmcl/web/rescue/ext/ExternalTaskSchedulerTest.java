/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.rescue.ext;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class ExternalTaskSchedulerTest {

    @TempDir
    Path tempDir;

    /** 最小内存假会话客户端：可控制回合何时完成、是否触发护栏/预算/异常，绝不发模型请求。 */
    private static class FakeClient implements ExternalTaskScheduler.TurnClient {
        final Map<String, Boolean> busy = new ConcurrentHashMap<>();
        final Map<String, JsonObject> results = new ConcurrentHashMap<>();
        final List<String> sentTexts = new CopyOnWriteArrayList<>();
        final List<String> cancelled = new CopyOnWriteArrayList<>();
        final List<String> markedTiers = new CopyOnWriteArrayList<>();
        final AtomicBoolean holdTurns = new AtomicBoolean(false);
        final CountDownLatch firstStarted = new CountDownLatch(1);
        volatile String mode = "ok"; // ok | guard | budget | error | block
        volatile CountDownLatch releaseLatch = new CountDownLatch(1);

        @Override
        public JsonObject createSession(String title, String connectionId, String modelOverride,
                                        String permissionMode, String workspacePath, String reasoningLevel) {
            String id = "sess-" + (busy.size() + 1) + "-" + System.nanoTime();
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            return o;
        }

        @Override
        public boolean sendMessage(String sessionId, String text) {
            sentTexts.add(text);
            busy.put(sessionId, true);
            JsonObject r = new JsonObject();
            r.addProperty("answer", "");
            r.addProperty("toolCalls", 0);
            r.addProperty("failedToolCalls", 0);
            r.add("guardActions", new JsonArray());
            r.add("modifiedFiles", new JsonArray());
            r.add("trace", new JsonArray());
            r.add("thinking", new JsonArray());
            results.put(sessionId, r);
            firstStarted.countDown();
            if (!holdTurns.get()) {
                completeNow(sessionId);
            } else {
                // 后台观察 releaseLatch / mode，模拟异步回合推进
                final CountDownLatch latchAtSend = releaseLatch;
                Thread t = new Thread(() -> {
                    try {
                        latchAtSend.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                    if (!cancelled.contains(sessionId)) completeNow(sessionId);
                });
                t.setDaemon(true);
                t.start();
            }
            return true;
        }

        void completeNow(String sessionId) {
            JsonObject r = new JsonObject();
            JsonArray guards = new JsonArray();
            JsonArray trace = new JsonArray();
            switch (mode) {
                case "guard" -> {
                    JsonObject ga = new JsonObject();
                    ga.addProperty("tool", "Bash");
                    ga.addProperty("reason", "杀面板硬阻断");
                    guards.add(ga);
                    r.addProperty("answer", "部分完成（触发护栏）");
                }
                case "budget" -> {
                    r.addProperty("toolCalls", 999);
                    r.addProperty("answer", "");
                }
                case "error" -> r.addProperty("answer", "");
                default -> {
                    r.addProperty("answer", "完成回答");
                    r.addProperty("toolCalls", 2);
                    JsonArray mods = new JsonArray();
                    mods.add("a.java");
                    r.add("modifiedFiles", mods);
                    JsonObject tr = new JsonObject();
                    tr.addProperty("kind", "tool");
                    tr.addProperty("name", "Write");
                    tr.addProperty("label", "Write a.java");
                    tr.addProperty("status", "ok");
                    tr.addProperty("ms", 12);
                    trace.add(tr);
                }
            }
            r.addProperty("failedToolCalls", "guard".equals(mode) ? 1 : 0);
            r.add("guardActions", guards);
            JsonArray mods = new JsonArray();
            mods.add("a.java");
            r.add("modifiedFiles", mods);
            r.add("trace", trace);
            JsonArray th = new JsonArray();
            th.add("第一段思考");
            r.add("thinking", th);
            results.put(sessionId, r);
            busy.put(sessionId, false);
        }

        @Override
        public void cancel(String sessionId) {
            cancelled.add(sessionId);
            busy.put(sessionId, false);
        }

        @Override
        public void markExternal(String sessionId, String tier) {
            markedTiers.add(tier);
        }

        @Override
        public boolean isBusy(String sessionId) {
            return Boolean.TRUE.equals(busy.get(sessionId));
        }

        @Override
        public JsonObject turnResult(String sessionId, long sinceEpochMs) {
            return results.get(sessionId);
        }
    }

    private ExternalTokenStore.ExternalToken issueToken(String tier, Path workspace, int rate, int maxConc) {
        ExternalTokenStore store = store();
        return store.issue("tester-" + tier, tier, workspace.toString(),
                List.of(tempDir.toString()), rate, maxConc, 25, 30, true).token();
    }

    private ExternalTokenStore store;
    private ExternalTokenStore store() {
        if (store == null) store = new ExternalTokenStore(tempDir.resolve("data"));
        return store;
    }

    private String rawTokenFor(ExternalTokenStore store, String label, String tier, Path ws, int rate, int maxConc) {
        return store.issue(label, tier, ws.toString(), List.of(tempDir.toString()), rate, maxConc, 25, 30, true)
                .plainToken();
    }

    private static JsonObject body(String reqId, String rawToken, String tier) {
        JsonObject o = new JsonObject();
        o.addProperty("requestId", reqId);
        if (rawToken != null) o.addProperty("token", rawToken);
        if (tier != null) o.addProperty("tier", tier);
        o.addProperty("prompt", "请完成任务");
        return o;
    }

    private static void awaitStatus(ExternalTaskScheduler s, String taskId, String expected, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            JsonObject r = s.poll(taskId);
            if (r != null && expected.equals(r.get("status").getAsString())) return;
            Thread.sleep(30);
        }
        fail("任务 " + taskId + " 未在超时前进入状态 " + expected + "，当前=" + s.poll(taskId));
    }

    @Test
    void idempotentReplayReturnsSameTaskWithoutReexecuting() throws Exception {
        ExternalTokenStore ts = store();
        String raw = rawTokenFor(ts, "kimi", "readonly", tempDir, 20, 5);
        FakeClient client = new FakeClient();
        try (ExternalTaskScheduler s = new ExternalTaskScheduler(ts, client)) {
            JsonObject r1 = s.submit(body("req-1", raw, null));
            assertEquals("completed", r1.get("status").getAsString());
            JsonObject r2 = s.submit(body("req-1", raw, null));
            assertEquals(r1.get("taskId").getAsString(), r2.get("taskId").getAsString());
            assertEquals(1, client.sentTexts.size());
            assertEquals(200, 200);
            assertFalse(r1.has("httpStatus"));
            assertEquals("ok", r1.get("stopReason").getAsString());
            assertEquals("完成回答", r1.get("answer").getAsString());
            assertTrue(r1.get("sessionId").isJsonPrimitive());
            assertEquals("req-1", r1.get("requestId").getAsString());
            assertEquals(0, r1.getAsJsonObject("outcome").get("guardInterventions").getAsInt());
        }
    }

    @Test
    void missingRequestIdAndBadTokenRejected() {
        FakeClient client = new FakeClient();
        try (ExternalTaskScheduler s = new ExternalTaskScheduler(store(), client)) {
            JsonObject noReq = body(null, "bad", null);
            assertEquals(400, s.submit(noReq).get("httpStatus").getAsInt());
            JsonObject badTok = s.submit(body("r-x", "rescue-ext-nope.badbadbadbadbad", null));
            assertEquals(401, badTok.get("httpStatus").getAsInt());
            assertTrue(badTok.has("error"));
        }
    }

    @Test
    void rateLimitAndConcurrencyLimitsAndRelease() throws Exception {
        ExternalTokenStore ts = store();
        String rateRaw = rawTokenFor(ts, "rate", "readonly", tempDir, 1, 5);
        FakeClient client = new FakeClient();
        try (ExternalTaskScheduler s = new ExternalTaskScheduler(ts, client)) {
            assertEquals("completed", s.submit(body("rate-1", rateRaw, null)).get("status").getAsString());
            JsonObject limited = s.submit(body("rate-2", rateRaw, null));
            assertEquals(429, limited.get("httpStatus").getAsInt());
        }
        store = new ExternalTokenStore(tempDir.resolve("data2"));
        ExternalTokenStore ts2 = store();
        String concRaw = rawTokenFor(ts2, "conc", "readonly", tempDir, 20, 1);
        FakeClient blocking = new FakeClient();
        blocking.holdTurns.set(true);
        try (ExternalTaskScheduler s = new ExternalTaskScheduler(ts2, blocking)) {
            JsonObject c1body = body("c-1", concRaw, null);
            c1body.addProperty("wait", false);
            JsonObject r1 = s.submit(c1body);
            awaitStatus(s, r1.get("taskId").getAsString(), "running", 2000);
            r1 = s.poll(r1.get("taskId").getAsString());
            assertEquals("running", r1.get("status").getAsString());
            assertTrue(r1.get("poll").getAsString().contains(r1.get("taskId").getAsString()));
            JsonObject r2 = s.submit(body("c-2", concRaw, null));
            assertEquals(409, r2.get("httpStatus").getAsInt());
            assertEquals("busy", r2.get("error").getAsString());
            blocking.releaseLatch.countDown();
            awaitStatus(s, r1.get("taskId").getAsString(), "completed", 3000);
            // 并发配额释放后可再次提交（换一个未阻塞客户端）
        }
        FakeClient okClient = new FakeClient();
        try (ExternalTaskScheduler s2 = new ExternalTaskScheduler(ts2, okClient)) {
            JsonObject after = s2.submit(body("c-3", concRaw, null));
            assertEquals("completed", after.get("status").getAsString());
        }
    }

    @Test
    void workdirInsideOutsideAndSymlinkEscape() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("allowed"));
        Path outside = Files.createDirectories(tempDir.resolve("outside"));
        Path link = root.resolve("escape-link");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | IOException e) {
            return; // 平台不支持符号链接则跳过该断言
        }
        ExternalTokenStore ts = store();
        var issued = ts.issue("w", "readonly", root.toString(), List.of(root.toString()),
                20, 5, 25, 30, false);
        String raw = issued.plainToken();
        FakeClient client = new FakeClient();
        try (ExternalTaskScheduler s = new ExternalTaskScheduler(ts, client)) {
            JsonObject ok = body("w-in", raw, null);
            ok.addProperty("workdir", root.toString());
            assertEquals("completed", s.submit(ok).get("status").getAsString());

            JsonObject out = body("w-out", raw, null);
            out.addProperty("workdir", outside.toString());
            assertEquals(403, s.submit(out).get("httpStatus").getAsInt());

            JsonObject esc = body("w-link", raw, null);
            esc.addProperty("workdir", link.toString());
            assertEquals(403, s.submit(esc).get("httpStatus").getAsInt());
        }
    }

    @Test
    void tierCanOnlyDowngradeNotEscalate() {
        ExternalTokenStore ts = store();
        String ro = rawTokenFor(ts, "ro", "readonly", tempDir, 20, 5);
        String ex = rawTokenFor(ts, "ex", "execute", tempDir, 20, 5);
        FakeClient client = new FakeClient();
        try (ExternalTaskScheduler s = new ExternalTaskScheduler(ts, client)) {
            assertEquals(403, s.submit(body("t-up", ro, "execute")).get("httpStatus").getAsInt());
            JsonObject down = s.submit(body("t-down", ex, "readonly"));
            assertEquals("completed", down.get("status").getAsString());
        }
    }

    @Test
    void waitTimeoutReturnsRunningAndDoesNotCancel() throws Exception {
        ExternalTokenStore ts = store();
        String raw = rawTokenFor(ts, "slow", "readonly", tempDir, 20, 5);
        FakeClient client = new FakeClient();
        client.holdTurns.set(true);
        try (ExternalTaskScheduler s = new ExternalTaskScheduler(ts, client)) {
            JsonObject req = body("slow-1", raw, null);
            req.addProperty("wait", true);
            req.addProperty("waitSeconds", 1);
            long t0 = System.currentTimeMillis();
            JsonObject res = s.submit(req);
            assertTrue(System.currentTimeMillis() - t0 >= 900);
            assertEquals("running", res.get("status").getAsString());
            assertFalse(res.has("stopReason"));
            assertTrue(res.get("poll").getAsString().endsWith(res.get("taskId").getAsString()));
            assertTrue(client.cancelled.isEmpty());
        }
    }

    @Test
    void executeWorkdirMutexQueuesSecondTaskUntilFirstFinishes() throws Exception {
        Path work = Files.createDirectories(tempDir.resolve("shared-w"));
        ExternalTokenStore ts = store();
        String raw = rawTokenFor(ts, "exec", "execute", work, 20, 5);
        FakeClient client = new FakeClient();
        client.holdTurns.set(true);
        try (ExternalTaskScheduler s = new ExternalTaskScheduler(ts, client)) {
            JsonObject b1 = body("w1", raw, "execute");
            b1.addProperty("workdir", work.toString());
            b1.addProperty("wait", false);
            JsonObject r1 = s.submit(b1);
            awaitStatus(s, r1.get("taskId").getAsString(), "running", 2000);
            assertEquals("running", s.poll(r1.get("taskId").getAsString()).get("status").getAsString());

            JsonObject b2 = body("w2", raw, "execute");
            b2.addProperty("workdir", work.toString());
            b2.addProperty("wait", false);
            JsonObject r2 = s.submit(b2);
            String id2 = r2.get("taskId").getAsString();
            Thread.sleep(250);
            assertEquals("queued", s.poll(id2).get("status").getAsString());

            // 放行第一个任务，同时为第二个任务换一个新的门闩以观察 running 状态
            CountDownLatch oldLatch = client.releaseLatch;
            client.releaseLatch = new CountDownLatch(1);
            oldLatch.countDown();
            awaitStatus(s, r1.get("taskId").getAsString(), "completed", 4000);
            awaitStatus(s, id2, "running", 3000);
            client.releaseLatch.countDown();
            awaitStatus(s, id2, "completed", 3000);
        }
    }

    @Test
    void stopReasonBranches() {
        ExternalTokenStore ts = store();
        String raw = rawTokenFor(ts, "m", "readonly", tempDir, 50, 10);
        for (var entry : Map.of("guard", "guard_blocked", "budget", "budget_exhausted", "error", "error").entrySet()) {
            FakeClient client = new FakeClient();
            client.mode = entry.getKey();
            try (ExternalTaskScheduler s = new ExternalTaskScheduler(ts, client)) {
                JsonObject res = s.submit(body("m-" + entry.getKey(), raw, null));
                assertEquals(entry.getValue(), res.get("stopReason").getAsString(), entry.getKey());
                if ("guard".equals(entry.getKey())) {
                    assertEquals("blocked", res.get("status").getAsString());
                    assertEquals(1, res.getAsJsonObject("outcome").get("guardInterventions").getAsInt());
                }
                if ("budget".equals(entry.getKey())) {
                    assertTrue(client.cancelled.size() >= 1);
                }
            }
        }
    }

    @Test
    void sourceEnvelopePrependedAndIncludeLimitsApplied() {
        ExternalTokenStore ts = store();
        var issued = ts.issue("外部-label甲", "readonly", tempDir.toString(),
                List.of(tempDir.toString()), 20, 5, 25, 30, true);
        FakeClient client = new FakeClient();
        try (ExternalTaskScheduler s = new ExternalTaskScheduler(ts, client)) {
            JsonObject req = body("env-1", issued.plainToken(), null);
            req.addProperty("include", "trace thinking");
            JsonObject res = s.submit(req);
            String taskId = res.get("taskId").getAsString();
            assertEquals(1, client.sentTexts.size());
            String text = client.sentTexts.get(0);
            assertTrue(text.startsWith("[外部无头调用 · 不可信来源 token=外部-label甲 · task=" + taskId + "]"));
            assertTrue(text.contains("外部无头调用") && text.contains("不可信来源"));
            assertTrue(text.endsWith("请完成任务"));
            assertTrue(res.has("trace"));
            assertTrue(res.has("thinking"));
            assertFalse(res.get("thinkingTruncated").getAsBoolean());

            // 不允许 thinking 的 token 返回空数组且 thinkingTruncated=false
            var noThink = ts.issue("nt", "readonly", tempDir.toString(), List.of(tempDir.toString()),
                    20, 5, 25, 30, false);
            JsonObject req2 = body("env-2", noThink.plainToken(), null);
            req2.addProperty("include", "thinking");
            JsonObject res2 = s.submit(req2);
            assertEquals(0, res2.getAsJsonArray("thinking").size());
            assertFalse(res2.get("thinkingTruncated").getAsBoolean());

            List<JsonObject> summaries = s.listTasks();
            assertEquals(2, summaries.size());
            assertFalse(summaries.get(0).has("prompt"));
            assertTrue(s.cancel("nonexistent", "x") == false);
        }
    }

    @Test
    void proposeWaitsForApprovalAndExecutesWithExecuteTier() throws Exception {
        ExternalTokenStore ts = store();
        String raw = rawTokenFor(ts, "prop", "propose", tempDir, 20, 5);
        FakeClient client = new FakeClient();
        try (ExternalTaskScheduler s = new ExternalTaskScheduler(ts, client)) {
            JsonObject res = s.submit(body("p-1", raw, null));
            assertEquals("propose_pending", res.get("status").getAsString());
            assertEquals(0, client.sentTexts.size());
            JsonObject proposal = res.getAsJsonObject("proposal");
            assertNotNull(proposal);
            assertEquals("请完成任务", proposal.get("prompt").getAsString());
            assertTrue(proposal.has("workdir") && proposal.has("label") && proposal.has("submittedAt"));
            assertEquals("propose_pending", s.poll(res.get("taskId").getAsString()).get("status").getAsString());
            Thread.sleep(150);
            assertEquals(0, client.sentTexts.size());

            String taskId = res.get("taskId").getAsString();
            JsonObject ap = s.approveProposal(taskId);
            assertTrue(ap.get("approved").getAsBoolean());
            awaitStatus(s, taskId, "completed", 3000);
            assertEquals(1, client.sentTexts.size());
            assertEquals(List.of("execute"), client.markedTiers);
            assertEquals(409, s.approveProposal(taskId).get("httpStatus").getAsInt());
            assertEquals("not_pending", s.approveProposal(taskId).get("error").getAsString());
        }
    }

    @Test
    void rejectProposalAndCancelReleaseConcurrencyQuota() {
        ExternalTokenStore ts = store();
        String raw = rawTokenFor(ts, "prop-conc", "propose", tempDir, 50, 1);
        FakeClient client = new FakeClient();
        try (ExternalTaskScheduler s = new ExternalTaskScheduler(ts, client)) {
            JsonObject r1 = s.submit(body("pr-1", raw, null));
            assertEquals("propose_pending", r1.get("status").getAsString());
            assertEquals(409, s.submit(body("pr-2", raw, null)).get("httpStatus").getAsInt());

            JsonObject rej = s.rejectProposal(r1.get("taskId").getAsString(), "不合适");
            assertTrue(rej.get("rejected").getAsBoolean());
            JsonObject afterRej = s.poll(r1.get("taskId").getAsString());
            assertEquals("rejected", afterRej.get("status").getAsString());
            assertEquals("rejected_by_operator", afterRej.get("stopReason").getAsString());
            assertEquals(0, client.sentTexts.size());
            assertEquals(409, s.rejectProposal(r1.get("taskId").getAsString(), null).get("httpStatus").getAsInt());

            JsonObject r3 = s.submit(body("pr-3", raw, null));
            assertEquals("propose_pending", r3.get("status").getAsString());
            String id3 = r3.get("taskId").getAsString();
            assertTrue(s.cancel(id3, ts.list().stream().filter(t -> "prop-conc".equals(t.label)).findFirst().get().id));
            assertEquals("cancelled", s.poll(id3).get("status").getAsString());
            assertEquals(0, client.sentTexts.size());

            // reject 与 cancel 均释放配额，可继续提交新任务
            JsonObject r4 = s.submit(body("pr-4", raw, null));
            assertEquals("propose_pending", r4.get("status").getAsString());
        }
    }

    @Test
    void diagnoseTaskMarksSessionWithDiagnoseTier() {
        ExternalTokenStore ts = store();
        String raw = rawTokenFor(ts, "diag", "diagnose", tempDir, 20, 5);
        FakeClient client = new FakeClient();
        try (ExternalTaskScheduler s = new ExternalTaskScheduler(ts, client)) {
            JsonObject res = s.submit(body("d-1", raw, "diagnose"));
            assertEquals("completed", res.get("status").getAsString());
            assertEquals(List.of("diagnose"), client.markedTiers);
        }
    }
}
