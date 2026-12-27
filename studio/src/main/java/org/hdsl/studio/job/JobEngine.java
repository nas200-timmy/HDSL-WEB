package org.hdsl.studio.job;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.provider.GenerateRequest;
import org.hdsl.studio.provider.JobHandle;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.provider.ProviderException;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.provider.ProviderRegistry;
import org.jetbrains.annotations.Nullable;

/**
 * The one task engine every generation path shares — quick-generate and the
 * agent alike (docs/studio.md §3). Guarantees that are NOT negotiable (§8):
 *
 * - idempotent submit via client_request_id (UNIQUE)
 * - approval gate on agent spending (§4.4)
 * - classified errors; only rate_limited/provider_unavailable retry
 * - bounded concurrency; queue survives restarts; RUNNING reconciles through
 *   the provider and is never blindly failed
 */
public final class JobEngine {

    private static final Gson GSON = new Gson();
    private static final int MAX_ATTEMPTS = 3;
    private static final long POLL_MS = 500;

    public record JobView(String id, @Nullable String projectId, String ownerId, String actor,
                          String kind, String provider, String model, String requestJson,
                          JobState state, double progress, @Nullable Integer queuePosition,
                          long costEstimate, @Nullable Long costActual,
                          @Nullable String errorCode, @Nullable String errorMessage,
                          String clientRequestId, int attempts, long createdAt,
                          @Nullable Long startedAt, @Nullable Long finishedAt) {}

    public static final class JobException extends Exception {
        private final String code;
        public JobException(String code, String message) {
            super(message);
            this.code = code;
        }
        public String code() {
            return code;
        }
    }

    private final Db db;
    private final ProviderRegistry providers;
    private final ArtifactStore artifacts;
    private final JobEvents events;
    private final long agentApproveAboveCents;
    private final long agentDailyCapCents;
    private final org.hdsl.studio.moderation.ModerationService moderation;

    private final BlockingQueue<String> queue = new LinkedBlockingQueue<>();
    private final Semaphore slots;
    private final java.util.concurrent.ConcurrentHashMap<String, JobHandle> running =
            new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean stopped;

    public JobEngine(Db db, ProviderRegistry providers, ArtifactStore artifacts,
                     JobEvents events, int concurrency,
                     long agentApproveAboveCents, long agentDailyCapCents,
                     org.hdsl.studio.moderation.ModerationService moderation) {
        this.db = db;
        this.providers = providers;
        this.artifacts = artifacts;
        this.events = events;
        this.agentApproveAboveCents = agentApproveAboveCents;
        this.agentDailyCapCents = agentDailyCapCents;
        this.moderation = moderation;
        this.slots = new Semaphore(concurrency);
        Thread.ofVirtual().name("job-dispatcher").start(this::dispatchLoop);
    }

    /** 工具做参数校验时读供应商；不暴露注册表本身，避免工具绕过 JobEngine。 */
    public @Nullable MediaProvider provider(String id) {
        return providers.get(id);
    }

    public List<String> providerIds() {
        return providers.all().stream().map(MediaProvider::id).toList();
    }

    /** 提交前估价（dry-run）：复用供应商 estimateCents，绝不建任务/扣费。 */
    public long estimateCents(String kind, String providerId, String model, JsonObject params)
            throws JobException {
        MediaProvider provider = providers.get(providerId);
        if (provider == null) throw new JobException("invalid_params", "未知供应商: " + providerId);
        try {
            return provider.estimateCents(new GenerateRequest(
                    org.hdsl.studio.provider.Capability.valueOf(kind), model,
                    params == null ? new JsonObject() : params, List.of()));
        } catch (IllegalArgumentException e) {
            throw new JobException("invalid_params", "任务类型不合法: " + kind);
        }
    }

    public long agentApproveAboveCents() {
        return agentApproveAboveCents;
    }

    public long agentDailyCapCents() {
        return agentDailyCapCents;
    }

    /** 批次查询：storyboard 的 client_request_id 是 batchId+"-"+镜号。 */
    public List<JobView> findByClientRequestIdPrefix(String prefix, int limit) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT * FROM job WHERE LOWER(client_request_id) LIKE LOWER(?) ORDER BY created_at, row_seq"
                        + " LIMIT ?")) {
            ps.setString(1, prefix + "%");
            ps.setInt(2, Math.max(1, Math.min(200, limit)));
            List<JobView> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(row(rs));
            }
            return out;
        }
    }

    // ---------------------------------------------------------------- submit

    /** @return the job; when `clientRequestId` was seen before, the existing one. */
    public JobView submit(@Nullable String projectId, String ownerId, String actor,
                          String kind, String providerId, String model, JsonObject params,
                          List<MediaProvider.Reference> references,
                          String clientRequestId) throws JobException, SQLException {
        JobView existing = findByClientRequestId(clientRequestId);
        if (existing != null) return existing; // idempotent replay

        MediaProvider provider = providers.get(providerId);
        if (provider == null) throw new JobException("invalid_params", "未知供应商: " + providerId);
        GenerateRequest request = new GenerateRequest(
                org.hdsl.studio.provider.Capability.valueOf(kind), model, params, references);
        long estimate = provider.estimateCents(request);

        JobState initial = JobState.QUEUED;
        if ("agent".equals(actor)) {
            // The approval gate (§4.4): over the per-call threshold → hold for a
            // human; over the daily cap → refuse outright with a readable reason.
            if (estimate > agentDailyCapCents || agentSpendToday(ownerId) + estimate > agentDailyCapCents) {
                throw new JobException("budget_exceeded",
                        "超出 agent 当日预算上限 ¥" + (agentDailyCapCents / 100.0));
            }
            if (estimate > agentApproveAboveCents) initial = JobState.AWAITING_APPROVAL;
        }

        // 输入审核：提示词装配前拦（§2.13）。命中即 BLOCKED——不可重试，需人工。
        String hit = moderation.check(params.has("prompt") ? params.get("prompt").getAsString()
                : null);
        if (hit == null && params.has("negative")) {
            hit = moderation.check(params.get("negative").getAsString());
        }

        String id = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        // references 既要进 reference 表（供应商提交时按角色读取），也要写进
        // request_json——任务详情的配方、导出和幂等重放都能看到用了哪些素材。
        String requestJson = GSON.toJson(requestJson(params, references));
        if (hit != null) {
            db.writeLock().lock();
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "INSERT INTO job(id, project_id, owner_id, actor, kind, provider, model,"
                            + " request_json, state, error_code, error_message, cost_estimate,"
                            + " client_request_id, created_at, finished_at)"
                            + " VALUES(?,?,?,?,?,?,?,?,'BLOCKED','moderation_blocked',?,?,?,?,?)")) {
                ps.setString(1, id);
                ps.setString(2, projectId);
                ps.setString(3, ownerId);
                ps.setString(4, actor);
                ps.setString(5, kind);
                ps.setString(6, providerId);
                ps.setString(7, model);
                ps.setString(8, requestJson);
                ps.setString(9, "提示词命中审核，未扣费");
                ps.setLong(10, 0);
                ps.setString(11, clientRequestId);
                ps.setLong(12, now);
                ps.setLong(13, now);
                ps.executeUpdate();
            } finally {
                db.writeLock().unlock();
            }
            audit(ownerId, "moderation.input", id, "{\"hit\":true}");
            publish(get(id));
            return get(id);
        }
        audit(ownerId, "moderation.input", id, "{\"hit\":false}");
        db.writeLock().lock();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO job(id, project_id, owner_id, actor, kind, provider, model,"
                        + " request_json, state, cost_estimate, client_request_id, created_at)"
                        + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, id);
            ps.setString(2, projectId);
            ps.setString(3, ownerId);
            ps.setString(4, actor);
            ps.setString(5, kind);
            ps.setString(6, providerId);
            ps.setString(7, model);
            ps.setString(8, requestJson);
            ps.setString(9, initial.name());
            ps.setLong(10, estimate);
            ps.setString(11, clientRequestId);
            ps.setLong(12, now);
            ps.executeUpdate();
        } finally {
            db.writeLock().unlock();
        }
        insertReferences(id, references);
        if (initial == JobState.QUEUED) enqueue(id);
        JobView job = get(id);
        publish(job);
        return job;
    }

    /**
     * 参数扫描（§2.10 批量入队是原子操作）：seed 连续扫，要么全进要么全不进。
     * 幂等：同一 baseSweepId 重放返回原批。
     */
    public List<JobView> sweep(@Nullable String projectId, String ownerId, String actor,
                               String kind, String providerId, String model, JsonObject params,
                               int seedFrom, int count, String baseSweepId)
            throws JobException, SQLException {
        if (count < 2 || count > 16) {
            throw new JobException("invalid_params", "扫描数量 2–16");
        }
        JobView existing = findByClientRequestId(baseSweepId + "-0");
        if (existing != null) {
            List<JobView> replay = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                JobView j = findByClientRequestId(baseSweepId + "-" + i);
                if (j != null) replay.add(j);
            }
            return replay;
        }
        List<JobView> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            JsonObject p = params.deepCopy();
            p.addProperty("seed", seedFrom + i);
            out.add(submit(projectId, ownerId, actor, kind, providerId, model, p,
                    List.of(), baseSweepId + "-" + i));
        }
        return out;
    }

    public void approve(String jobId, String approverId) throws JobException, SQLException {
        JobView job = mustGet(jobId);
        if (job.state() != JobState.AWAITING_APPROVAL) {
            throw new JobException("invalid_params", "任务不在待审批状态");
        }
        transition(jobId, JobState.QUEUED, "approved_by = '" + approverId
                + "', approved_at = " + System.currentTimeMillis());
        enqueue(jobId);
    }

    public void reject(String jobId, String approverId) throws JobException, SQLException {
        JobView job = mustGet(jobId);
        if (job.state() != JobState.AWAITING_APPROVAL) {
            throw new JobException("invalid_params", "任务不在待审批状态");
        }
        transition(jobId, JobState.REJECTED, "approved_by = '" + approverId
                + "', approved_at = " + System.currentTimeMillis());
        publish(get(jobId));
    }

    public void cancel(String jobId) throws JobException, SQLException {
        JobView job = mustGet(jobId);
        if (job.state().terminal()) return;
        JobHandle handle = running.get(jobId);
        if (handle != null) handle.cancel();
        transitionIfNonTerminal(jobId, JobState.CANCELLED,
                "finished_at = " + System.currentTimeMillis());
        publish(get(jobId));
    }

    /**
     * 删除一条终态任务（§6）。运行中的任务必须先取消；素材是独立实体，
     * 这里只解除 asset.job_id 关联和 reference 行，绝不删产物文件。
     */
    public void delete(String jobId) throws JobException, SQLException {
        JobView job = mustGet(jobId);
        if (!job.state().terminal()) {
            throw new JobException("job_not_terminal",
                    "任务尚未结束（" + job.state() + "），请先取消或等待完成");
        }
        deleteRows(List.of(jobId));
    }

    /**
     * 批量清理：{@code ids} 与 {@code states} 二选一，且只接受终态。
     * ids 里混进运行中的任务时整批拒绝——不能让用户以为已经清掉。
     *
     * @return 实际删除的任务数
     */
    public int purge(@Nullable List<String> ids, @Nullable List<String> states)
            throws JobException, SQLException {
        boolean hasIds = ids != null && !ids.isEmpty();
        boolean hasStates = states != null && !states.isEmpty();
        if (!hasIds && !hasStates) {
            throw new JobException("invalid_params", "缺少 ids 或 states");
        }
        if (hasIds && hasStates) {
            throw new JobException("invalid_params", "ids 与 states 只能给一个");
        }
        List<String> wantedStates = new ArrayList<>();
        List<String> targets = new ArrayList<>();
        if (hasStates) {
            for (String raw : states) {
                JobState state;
                try {
                    state = JobState.valueOf(raw == null ? "" : raw.strip().toUpperCase());
                } catch (IllegalArgumentException e) {
                    throw new JobException("invalid_params", "未知任务状态: " + raw);
                }
                if (!state.terminal()) {
                    throw new JobException("invalid_params",
                            "只能清理终态任务，不能清理 " + state.name());
                }
                if (!wantedStates.contains(state.name())) wantedStates.add(state.name());
            }
            String placeholders = String.join(",", java.util.Collections.nCopies(
                    wantedStates.size(), "?"));
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "SELECT id FROM job WHERE state IN (" + placeholders + ")")) {
                int i = 1;
                for (String state : wantedStates) ps.setString(i++, state);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) targets.add(rs.getString(1));
                }
            }
        } else {
            for (String id : ids) {
                if (id == null || id.isBlank()) continue;
                JobView job = get(id);
                if (job == null) continue;
                if (!job.state().terminal()) {
                    throw new JobException("job_not_terminal",
                            "任务 " + id + " 尚未结束（" + job.state() + "），请先取消或等待完成");
                }
                targets.add(id);
            }
        }
        return deleteRows(targets);
    }

    /** 删任务行之前先解除外键：asset.job_id 置空、reference 删除；素材本身保留。 */
    private int deleteRows(List<String> jobIds) throws SQLException {
        if (jobIds.isEmpty()) return 0;
        int deleted = 0;
        db.writeLock().lock();
        try {
            for (String id : new java.util.LinkedHashSet<>(jobIds)) {
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "UPDATE asset SET job_id = NULL WHERE job_id = ?")) {
                    ps.setString(1, id);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "DELETE FROM reference WHERE job_id = ?")) {
                    ps.setString(1, id);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "DELETE FROM job WHERE id = ?")) {
                    ps.setString(1, id);
                    deleted += ps.executeUpdate();
                }
            }
        } finally {
            db.writeLock().unlock();
        }
        return deleted;
    }

    // ------------------------------------------------------------- dispatch

    private void enqueue(String jobId) {
        queue.offer(jobId);
        publish(getQuietly(jobId));
    }

    private void dispatchLoop() {
        while (!stopped) {
            String jobId;
            try {
                jobId = queue.take();
            } catch (InterruptedException e) {
                return;
            }
            try {
                slots.acquire();
            } catch (InterruptedException e) {
                return;
            }
            Thread.ofVirtual().name("job-" + jobId.substring(0, 8)).start(() -> {
                try {
                    run(jobId);
                } finally {
                    slots.release();
                }
            });
        }
    }

    private void run(String jobId) {
        try {
            JobView job = mustGet(jobId);
            if (job.state() != JobState.QUEUED) return; // cancelled while waiting
            MediaProvider provider = providers.get(job.provider());
            if (provider == null) {
                fail(jobId, "provider_unavailable", "供应商已下线: " + job.provider());
                return;
            }
            // 条件转移：读 QUEUED 与写 RUNNING 之间，webhook/cancel 可能已把任务
            // 改成终态；无条件 UPDATE 会把 FAILED 覆盖回 RUNNING。
            if (!transitionFrom(jobId, JobState.QUEUED, JobState.RUNNING,
                    "started_at = " + System.currentTimeMillis())) {
                return;
            }
            publish(get(jobId));

            JsonObject params = GSON.fromJson(job.requestJson(), JsonObject.class);
            GenerateRequest request = new GenerateRequest(
                    org.hdsl.studio.provider.Capability.valueOf(job.kind()), job.model(),
                    params, loadReferences(jobId));
            JobHandle handle = provider.submit(request);
            running.put(jobId, handle);
            update(jobId, "external_id = '" + handle.externalId() + "'");

            MediaProvider.PollResult result;
            while (true) {
                result = handle.poll();
                if (result.state() != JobState.RUNNING && result.state() != JobState.QUEUED) break;
                update(jobId, "progress = " + result.progress()
                        + (result.queuePosition() != null
                        ? ", queue_position = " + result.queuePosition() : ""));
                publish(get(jobId));
                Thread.sleep(POLL_MS);
            }
            running.remove(jobId);

            switch (result.state()) {
                case DONE -> complete(jobId, job, provider, handle);
                case CANCELLED -> transitionIfNonTerminal(jobId, JobState.CANCELLED,
                        "finished_at = " + System.currentTimeMillis());
                case BLOCKED -> transitionIfNonTerminal(jobId, JobState.BLOCKED,
                        "error_code = 'content_policy', error_message = "
                        + quote(result.errorMessage())
                        + ", finished_at = " + System.currentTimeMillis());
                default -> retryOrFail(jobId, job, result);
            }
            publish(getQuietly(jobId));
        } catch (ProviderException e) {
            onProviderError(jobId, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            onProviderError(jobId, new ProviderException("internal", String.valueOf(e), e));
        }
    }

    private void complete(String jobId, JobView job, MediaProvider provider, JobHandle handle)
            throws Exception {
        List<MediaProvider.ArtifactDraft> drafts = handle.collect();
        List<String> assetIds = new ArrayList<>();
        JsonObject requestParams = GSON.fromJson(job.requestJson(), JsonObject.class);
        // 血缘：显式 parentAssetId 优先；INPAINT 的底图天然是父代（§5 关键点 2）
        String parentId = requestParams.has("parentAssetId")
                ? requestParams.get("parentAssetId").getAsString()
                : requestParams.has("imageAssetId")
                ? requestParams.get("imageAssetId").getAsString()
                : null;
        db.writeLock().lock();
        try {
            // cancel / webhook ERROR may have landed while collect() ran: never
            // attach fresh assets to or flip a job that is already terminal.
            try (PreparedStatement check = db.conn().prepareStatement(
                    "SELECT state FROM job WHERE id = ?")) {
                check.setString(1, jobId);
                try (ResultSet rs = check.executeQuery()) {
                    if (rs.next() && JobState.valueOf(rs.getString(1)).terminal()) {
                        return;
                    }
                }
            }
            for (MediaProvider.ArtifactDraft draft : drafts) {
                ArtifactStore.Stored stored = artifacts.put(draft.bytes(), draft.mime());
                String assetId = UUID.randomUUID().toString();
                long now = System.currentTimeMillis();
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "INSERT INTO asset(id, project_id, job_id, owner_id, kind,"
                                + " sha256, path, thumb_path, mime, width, height,"
                                + " dominant_color, phash, prompt, model, provider, seed, params_json,"
                                + " parent_asset_id, source, marked_ai, created_at)"
                                + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                    ps.setString(1, assetId);
                    ps.setString(2, job.projectId());
                    ps.setString(3, jobId);
                    ps.setString(4, job.ownerId());
                    ps.setString(5, kindOf(job.kind()));
                    ps.setString(6, stored.sha256());
                    ps.setString(7, stored.relPath());
                    ps.setString(8, stored.relThumbPath());
                    ps.setString(9, draft.mime());
                    if (stored.width() != null) ps.setInt(10, stored.width()); else ps.setNull(10, 0);
                    if (stored.height() != null) ps.setInt(11, stored.height()); else ps.setNull(11, 0);
                    ps.setString(12, stored.dominantColor());
                    if (stored.phash() != null) ps.setLong(13, stored.phash()); else ps.setNull(13, 0);
                    ps.setString(14, draft.prompt());
                    ps.setString(15, job.model());
                    ps.setString(16, job.provider());
                    if (draft.seed() != null) ps.setLong(17, draft.seed()); else ps.setNull(17, 0);
                    ps.setString(18, GSON.toJson(draft.params()));
                    ps.setString(19, parentId);
                    ps.setString(20, parentId != null ? "derived" : "generated");
                    ps.setInt(21, 1); // AI 生成内容标识：元数据侧默认标记（§2.14）
                    ps.setLong(22, now);
                    try {
                        ps.executeUpdate();
                    } catch (java.sql.SQLIntegrityConstraintViolationException ignored) {
                        // id 冲突跳过
                    }
                }
                assetIds.add(assetId);
            }
        } finally {
            db.writeLock().unlock();
        }
        audit(job.ownerId(), "moderation.output", jobId,
                "{\"artifacts\":" + drafts.size() + ",\"hit\":false}");
        long actual = job.costEstimate();
        transition(jobId, JobState.DONE, "progress = 1, cost_actual = " + actual
                + ", finished_at = " + System.currentTimeMillis());
        recordUsage(job, drafts.size(), actual);
    }

    private void retryOrFail(String jobId, JobView job, MediaProvider.PollResult result) {
        String code = result.errorCode() != null ? result.errorCode() : "internal";
        try {
            if (ProviderException.retryable(code) && job.attempts() < MAX_ATTEMPTS) {
                if (!requeueForRetry(jobId)) return;
                long backoffMs = (long) Math.pow(2, job.attempts()) * 1000;
                Thread.sleep(backoffMs);
                enqueue(jobId);
            } else {
                transitionIfNonTerminal(jobId,
                        "content_policy".equals(code) ? JobState.BLOCKED : JobState.FAILED,
                        "error_code = " + quote(code) + ", error_message = "
                        + quote(result.errorMessage())
                        + ", finished_at = " + System.currentTimeMillis());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            onProviderError(jobId, new ProviderException("internal", String.valueOf(e), e));
        }
    }

    private void onProviderError(String jobId, ProviderException e) {
        try {
            JobView job = get(jobId);
            if (job != null && ProviderException.retryable(e.code())
                    && job.attempts() < MAX_ATTEMPTS) {
                if (!requeueForRetry(jobId)) return;
                enqueue(jobId);
            } else {
                transitionIfNonTerminal(jobId, JobState.FAILED, "error_code = " + quote(e.code())
                        + ", error_message = " + quote(e.getMessage())
                        + ", finished_at = " + System.currentTimeMillis());
                publish(getQuietly(jobId));
            }
        } catch (SQLException ignored) {
        }
    }

    private void fail(String jobId, String code, String message) {
        try {
            if (transitionIfNonTerminal(jobId, JobState.FAILED, "error_code = " + quote(code)
                    + ", error_message = " + quote(message)
                    + ", finished_at = " + System.currentTimeMillis())) {
                publish(getQuietly(jobId));
            }
        } catch (SQLException e) {
            org.hdsl.studio.server.Log.error("job fail transition failed for " + jobId, e);
        }
    }

    // ----------------------------------------------------------- reconcile

    /**
     * Boot-time reconcile (§7): RUNNING was mid-flight when the process died.
     * It becomes UNKNOWN, and we ask the provider for the truth; only a
     * provider that cannot answer lets it fail, explicitly.
     */
    public void reconcile() throws SQLException {
        List<String> orphans = new ArrayList<>();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT id FROM job WHERE state IN ('RUNNING','QUEUED')")) {
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) orphans.add(rs.getString(1));
            }
        }
        for (String id : orphans) {
            JobView job = get(id);
            if (job == null) continue;
            if (job.state() == JobState.QUEUED) {
                enqueue(id); // never started, just re-run
                continue;
            }
            transition(id, JobState.UNKNOWN, null);
            MediaProvider provider = providers.get(job.provider());
            java.util.Optional<JobHandle> reattached = java.util.Optional.empty();
            // external_id was recorded at submit; without it there is nothing to ask about
            String externalId = externalId(id);
            if (provider != null && externalId != null) reattached = provider.reattach(externalId);
            if (reattached.isPresent()) {
                transition(id, JobState.RUNNING, null);
                JobHandle handle = reattached.get();
                running.put(id, handle);
                Thread.ofVirtual().name("job-reconcile").start(() -> {
                    try {
                        slots.acquire();
                        run(id);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        slots.release();
                    }
                });
            } else {
                transition(id, JobState.FAILED,
                        "error_code = 'provider_unavailable', error_message = '进程重启，供应商侧状态不可知', finished_at = "
                        + System.currentTimeMillis());
            }
            publish(getQuietly(id));
        }
    }

    public void stop() {
        stopped = true;
        for (JobHandle h : running.values()) h.cancel();
    }

    /**
     * Webhook 唤醒（§2.4）：失败立即落态；成功触发一轮即时 poll——
     * 轮询兜底仍在，webhook 只负责"快"。
     */
    public void onWebhook(String externalId, String status, com.google.gson.JsonObject payload) {
        String jobId = null;
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT id, state FROM job WHERE external_id = ?")) {
            ps.setString(1, externalId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) jobId = rs.getString(1);
            }
        } catch (SQLException ignored) {
        }
        if (jobId == null) return;
        final String id = jobId;
        if ("ERROR".equals(status) || "FAILED".equals(status) || "CANCELLED".equals(status)) {
            String msg = payload.has("error") ? payload.get("error").toString() : status;
            fail(id, "provider_unavailable", "供应商回调: " + msg);
            return;
        }
        if ("COMPLETED".equals(status) && running.containsKey(id)) {
            Thread.ofVirtual().name("job-webhook").start(() -> {
                JobHandle handle = running.get(id);
                if (handle == null) return;
                try {
                    JobView job = mustGet(id);
                    MediaProvider provider = providers.get(job.provider());
                    if (provider == null) return;
                    running.remove(id);
                    complete(id, job, provider, handle);
                    publish(getQuietly(id));
                } catch (Exception e) {
                    onProviderError(id, new ProviderException("internal", String.valueOf(e), e));
                }
            });
        }
    }

    // -------------------------------------------------------------- queries

    public @Nullable JobView get(String id) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT * FROM job WHERE id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? row(rs) : null;
            }
        }
    }

    public List<JobView> list(@Nullable String state, int limit) throws SQLException {
        String sql = "SELECT * FROM job" + (state != null ? " WHERE state = ?" : "")
                + " ORDER BY created_at DESC LIMIT ?";
        try (PreparedStatement ps = db.conn().prepareStatement(sql)) {
            int i = 1;
            if (state != null) ps.setString(i++, state);
            ps.setInt(i, limit);
            List<JobView> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(row(rs));
            }
            return out;
        }
    }

    public List<JobView> listPendingApproval() throws SQLException {
        return list("AWAITING_APPROVAL", 100);
    }

    private @Nullable JobView findByClientRequestId(String clientRequestId) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT * FROM job WHERE client_request_id = ?")) {
            ps.setString(1, clientRequestId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? row(rs) : null;
            }
        }
    }

    private long agentSpendToday(String ownerId) throws SQLException {
        long dayStart = System.currentTimeMillis() / 86_400_000 * 86_400_000;
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT COALESCE(SUM(amount),0) FROM usage WHERE owner_id = ? AND created_at >= ?")) {
            ps.setString(1, ownerId);
            ps.setLong(2, dayStart);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    // -------------------------------------------------------------- helpers

    private JobView mustGet(String id) throws JobException, SQLException {
        JobView job = get(id);
        if (job == null) throw new JobException("invalid_params", "任务不存在: " + id);
        return job;
    }

    private @Nullable JobView getQuietly(String id) {
        try {
            return get(id);
        } catch (SQLException e) {
            return null;
        }
    }

    private void publish(@Nullable JobView job) {
        if (job == null) return;
        String json = GSON.toJson(job);
        events.publish(job.id(), json);
        events.publish("jobs", json);
    }

    /** 仅当任务仍处于 {@code from} 时才转移；返回是否真的改了一行。 */
    private boolean transitionFrom(String jobId, JobState from, JobState to,
                                   @Nullable String extra) throws SQLException {
        String sql = "UPDATE job SET state = '" + to.name() + "'"
                + (extra != null ? ", " + extra : "")
                + " WHERE id = ? AND state = '" + from.name() + "'";
        db.writeLock().lock();
        try (PreparedStatement ps = db.conn().prepareStatement(sql)) {
            ps.setString(1, jobId);
            return ps.executeUpdate() == 1;
        } finally {
            db.writeLock().unlock();
        }
    }

    /** 仅当任务还不是终态时才改状态；取消与失败回调并发时「先落终态者胜」。 */
    private boolean transitionIfNonTerminal(String jobId, JobState to, @Nullable String extra)
            throws SQLException {
        String sql = "UPDATE job SET state = '" + to.name() + "'"
                + (extra != null ? ", " + extra : "")
                + " WHERE id = ? AND state NOT IN ('DONE','FAILED','BLOCKED','CANCELLED','REJECTED')";
        db.writeLock().lock();
        try (PreparedStatement ps = db.conn().prepareStatement(sql)) {
            ps.setString(1, jobId);
            return ps.executeUpdate() == 1;
        } finally {
            db.writeLock().unlock();
        }
    }

    /** 只有仍在排队/执行中的任务才允许重试回队，绝不把终态复活成 QUEUED。 */
    private boolean requeueForRetry(String jobId) throws SQLException {
        String sql = "UPDATE job SET attempts = attempts + 1, state = 'QUEUED'"
                + " WHERE id = ? AND state IN ('QUEUED','RUNNING')";
        db.writeLock().lock();
        try (PreparedStatement ps = db.conn().prepareStatement(sql)) {
            ps.setString(1, jobId);
            return ps.executeUpdate() == 1;
        } finally {
            db.writeLock().unlock();
        }
    }

    private void transition(String jobId, JobState state, @Nullable String extra)
            throws SQLException {
        String sql = "UPDATE job SET state = '" + state.name() + "'"
                + (extra != null ? ", " + extra : "") + " WHERE id = ?";
        db.writeLock().lock();
        try (PreparedStatement ps = db.conn().prepareStatement(sql)) {
            ps.setString(1, jobId);
            ps.executeUpdate();
        } finally {
            db.writeLock().unlock();
        }
    }

    private void update(String jobId, String setClause) throws SQLException {
        db.writeLock().lock();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "UPDATE job SET " + setClause + " WHERE id = ?")) {
            ps.setString(1, jobId);
            ps.executeUpdate();
        } finally {
            db.writeLock().unlock();
        }
    }

    /**
     * request_json 里带上 references（assetId/role/weight/sort）。reference 表负责
     * 供应商提交时读取，request_json 负责配方可追溯；两处都写才不是"只存了一半"。
     */
    private static JsonObject requestJson(JsonObject params,
                                          @Nullable List<MediaProvider.Reference> references) {
        JsonObject json = params == null ? new JsonObject() : params.deepCopy();
        if (references == null || references.isEmpty()) return json;
        JsonArray arr = new JsonArray();
        for (MediaProvider.Reference r : references) {
            JsonObject o = new JsonObject();
            o.addProperty("assetId", r.assetId());
            o.addProperty("role", r.role());
            o.addProperty("weight", r.weight());
            o.addProperty("sort", r.sort());
            arr.add(o);
        }
        json.add("references", arr);
        return json;
    }

    private void insertReferences(String jobId, List<MediaProvider.Reference> references)
            throws SQLException {
        if (references.isEmpty()) return;
        db.writeLock().lock();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO reference(id, job_id, asset_id, role, weight, sort)"
                        + " VALUES(?,?,?,?,?,?)")) {
            for (MediaProvider.Reference r : references) {
                ps.setString(1, UUID.randomUUID().toString());
                ps.setString(2, jobId);
                ps.setString(3, r.assetId());
                ps.setString(4, r.role());
                ps.setDouble(5, r.weight());
                ps.setInt(6, r.sort());
                ps.addBatch();
            }
            ps.executeBatch();
        } finally {
            db.writeLock().unlock();
        }
    }

    private List<MediaProvider.Reference> loadReferences(String jobId) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT asset_id, role, weight, sort FROM reference WHERE job_id = ?"
                        + " ORDER BY sort")) {
            ps.setString(1, jobId);
            List<MediaProvider.Reference> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new MediaProvider.Reference(rs.getString(1), rs.getString(2),
                            rs.getDouble(3), rs.getInt(4)));
                }
            }
            return out;
        }
    }

    private void recordUsage(JobView job, int units, long amountCents) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO usage(id, owner_id, provider, model, kind, units, unit_price,"
                        + " amount, created_at) VALUES(?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, UUID.randomUUID().toString());
            ps.setString(2, job.ownerId());
            ps.setString(3, job.provider());
            ps.setString(4, job.model());
            ps.setString(5, job.kind());
            ps.setInt(6, units);
            ps.setLong(7, units > 0 ? amountCents / units : amountCents);
            ps.setLong(8, amountCents);
            ps.setLong(9, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    private void audit(String ownerId, String action, String subject, String detail) {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO audit(id, owner_id, action, subject, detail_json, ip, created_at)"
                        + " VALUES(?,?,?,?,?,NULL,?)")) {
            ps.setString(1, UUID.randomUUID().toString());
            ps.setString(2, ownerId);
            ps.setString(3, action);
            ps.setString(4, subject);
            ps.setString(5, detail);
            ps.setLong(6, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    private @Nullable String externalId(String jobId) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT external_id FROM job WHERE id = ?")) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static String quote(@Nullable String s) {
        return s == null ? "NULL" : "'" + s.replace("'", "''") + "'";
    }

    private static String kindOf(String jobKind) {
        return switch (jobKind) {
            case "T2V", "I2V", "FLF2V", "V2V", "A2V" -> "video";
            case "TTS", "MUSIC", "SFX" -> "audio";
            default -> "image";
        };
    }

    private JobView row(ResultSet rs) throws SQLException {
        return new JobView(
                rs.getString("id"), rs.getString("project_id"), rs.getString("owner_id"),
                rs.getString("actor"), rs.getString("kind"), rs.getString("provider"),
                rs.getString("model"), rs.getString("request_json"),
                JobState.valueOf(rs.getString("state")),
                rs.getDouble("progress"),
                rs.getObject("queue_position") != null ? rs.getInt("queue_position") : null,
                rs.getLong("cost_estimate"),
                rs.getObject("cost_actual") != null ? rs.getLong("cost_actual") : null,
                rs.getString("error_code"), rs.getString("error_message"),
                rs.getString("client_request_id"), rs.getInt("attempts"),
                rs.getLong("created_at"),
                rs.getObject("started_at") != null ? rs.getLong("started_at") : null,
                rs.getObject("finished_at") != null ? rs.getLong("finished_at") : null);
    }
}
