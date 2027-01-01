/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/// Per-turn mutable session state shared with tools: todo list, plan mode,
/// background tasks, sub-agents and structured user questions.
@NotNullByDefault
public final class SessionRuntime {

    private final JsonArray todos = new JsonArray();
    private final Map<String, FileStamp> fileStates = new ConcurrentHashMap<>();
    private volatile boolean planMode;
    private volatile String planContent = "";
    private volatile CompletableFuture<JsonObject> pendingPlan = null;
    private BackgroundTasks tasks = new BackgroundTasks();
    private volatile String subagentOwnerId;
    private volatile QuestionBroker questions = new QuestionBroker();
    private @Nullable SubagentRunner subagents;
    private volatile @Nullable Consumer<JsonObject> eventSink;
    private volatile @Nullable JsonObject pendingPlanPayload;
    /// Compacts the conversation when the model asks for it (the `CompactContext`
    /// tool). Set by the host that owns the history; null when the surface has
    /// no compaction (the tool then reports it is unavailable).
    private volatile @Nullable Consumer<CompactionRequest> contextCompactor;
    /// A pending compaction request: what the model asked to preserve and the
    /// hand-over text it wrote itself, or null when none is pending. Polled by
    /// the loop at a step boundary so the rewrite never happens in the middle
    /// of a tool round.
    private volatile @Nullable CompactionRequest pendingContextCompaction;
    /// Searches what earlier compactions dropped from the conversation (the
    /// `RecallContext` tool). Set by the host that owns the session store; null
    /// when the surface keeps no archive (the tool then reports it unavailable).
    private volatile @Nullable ContextArchive contextArchive;
    private volatile @Nullable ToolActivation toolActivation;
    /// Host-owned live sub-agent transcript lookup for TaskOutput progress.
    private volatile @Nullable java.util.function.Function<String, JsonObject> subagentProgress;
    private volatile @Nullable SubagentControl subagentControl;

    public void setSubagentControl(@Nullable SubagentControl control) {
        this.subagentControl = control;
    }

    public @Nullable SubagentControl subagentControl() {
        return subagentControl;
    }
    /// Host-provided catalog of callable sub-agent models (JSON array of
    /// `{connectionId, connectionLabel, model, default}` items). Null when the
    /// host only supports same-connection model switching.
    private volatile @Nullable java.util.function.Supplier<JsonArray> subagentModelCatalog;
    /// Host-returned session sub-agent model policy summary for tools/UI text.
    private volatile @Nullable java.util.function.Supplier<JsonObject> subagentModelPolicyInfo;

    public void setSubagentModelCatalog(@Nullable java.util.function.Supplier<JsonArray> catalog) {
        this.subagentModelCatalog = catalog;
    }

    public @Nullable JsonArray subagentModelCatalog() {
        var supplier = subagentModelCatalog;
        return supplier == null ? null : supplier.get();
    }

    public void setSubagentModelPolicyInfo(@Nullable java.util.function.Supplier<JsonObject> info) {
        this.subagentModelPolicyInfo = info;
    }

    public @Nullable JsonObject subagentModelPolicyInfo() {
        var supplier = subagentModelPolicyInfo;
        return supplier == null ? null : supplier.get();
    }

    public void setSubagentProgress(@Nullable java.util.function.Function<String, JsonObject> progress) {
        this.subagentProgress = progress;
    }

    public @Nullable JsonObject subagentProgress(String agentId) {
        var progress = subagentProgress;
        return progress == null ? null : progress.apply(agentId);
    }

    /// Enables on-demand tool loading for this session; null keeps all tools visible.
    public void setToolActivation(@Nullable ToolActivation activation) {
        this.toolActivation = activation;
    }

    public @Nullable ToolActivation toolActivation() {
        return toolActivation;
    }

    public void setEventSink(@Nullable Consumer<JsonObject> sink) {
        this.eventSink = sink;
    }

    public void emit(JsonObject event) {
        Consumer<JsonObject> sink = eventSink;
        if (sink != null) {
            sink.accept(event);
        }
    }

    public @Nullable JsonObject pendingPlanPayload() {
        return pendingPlanPayload == null ? null : pendingPlanPayload.deepCopy();
    }

    /// Registers the host's compaction routine. The consumer receives the
    /// model's request (what the summary must preserve, and the model's own
    /// verbatim hand-over text) and rewrites the conversation in place.
    public void setContextCompactor(@Nullable Consumer<CompactionRequest> compactor) {
        this.contextCompactor = compactor;
    }

    public @Nullable Consumer<CompactionRequest> contextCompactor() {
        return contextCompactor;
    }

    /// What the model asks a compaction to carry over.
    ///
    /// Two parts, because a pure summary loses what only the model knew it was
    /// doing: `keep` is an instruction to the summariser (what must not be
    /// dropped), `handover` is text the model wrote itself and which the host
    /// keeps **verbatim** next to the summary — the place to say "I was in the
    /// middle of X, the next step is Y, don't redo Z".
    ///
    /// @param keep     what the summary must preserve, or null
    /// @param handover the model's own words, inserted unchanged, or null
    public record CompactionRequest(@Nullable String keep, @Nullable String handover) {

        /// Whether the request asks for anything at all.
        public boolean isEmpty() {
            return (keep == null || keep.isBlank()) && (handover == null || handover.isBlank());
        }
    }

    /// Asks for the conversation to be compacted at the next step boundary,
    /// preserving `keep`. A second request before the boundary replaces the
    /// first (only one compaction can run per boundary anyway).
    public void requestContextCompaction(@Nullable String keep) {
        requestContextCompaction(keep, null);
    }

    /// Asks for a compaction that also carries the model's own hand-over text.
    public void requestContextCompaction(@Nullable String keep, @Nullable String handover) {
        this.pendingContextCompaction = new CompactionRequest(keep, handover);
    }

    /// The pending compaction request, consumed once, or null when none.
    public @Nullable CompactionRequest takeContextCompaction() {
        CompactionRequest pending = pendingContextCompaction;
        if (pending != null) {
            pendingContextCompaction = null;
        }
        return pending;
    }

    /// Drops a pending compaction request (a cancelled turn must not leave one
    /// behind for the next turn).
    public void clearContextCompaction() {
        pendingContextCompaction = null;
    }

    /// One message an earlier compaction dropped, with the position it keeps in
    /// the append-only archive (0-based, oldest first).
    public record ArchivedMessage(int index, Message message) {
    }

    /// One page of a search over the archive.
    ///
    /// @param size     total messages in the archive
    /// @param total    messages matching the query
    /// @param from     index of the first returned match (0-based within matches)
    /// @param messages the page itself
    public record ArchivePage(int size, int total, int from, List<ArchivedMessage> messages) {
    }

    /// Reads the conversation an earlier compaction dropped. The active history
    /// only holds a hand-over summary; this is how the model gets exact earlier
    /// wording, paths or command output back instead of guessing.
    public interface ContextArchive {
        /// Archived messages matching `query` (case-insensitive; null or blank
        /// matches everything), starting at the `from`-th match, up to `count`.
        ArchivePage search(@Nullable String query, int from, int count);

        /// Extended search with ordering/filter options. Default delegates to
        /// the 3-arg search so simple hosts/lambdas keep working.
        /// - reverse=true: scan newest-first (`from` is 0-based offset in the
        ///   reversed match list; reported indices stay the original archive ones)
        /// - role: optional lowercase filter "user" | "assistant" | "tool"
        default ArchivePage search(@Nullable String query, int from, int count,
                                   boolean reverse, @Nullable String role) {
            return search(query, from, count);
        }

        /// Returns up to `count` archive messages centred on `index` (inclusive),
        /// in original chronological order. Default returns just `index` via search.
        default java.util.List<ArchivedMessage> around(int index, int count) {
            return java.util.List.of();
        }
    }

    public void setContextArchive(@Nullable ContextArchive archive) {
        this.contextArchive = archive;
    }

    public @Nullable ContextArchive contextArchive() {
        return contextArchive;
    }

    public @Nullable SubagentRunner subagents() {
        return subagents;
    }

    public void setSubagents(@Nullable SubagentRunner runner) {
        this.subagents = runner;
    }

    public synchronized JsonArray todos() {
        return todos.deepCopy();
    }

    public synchronized void setTodos(JsonArray next) {
        while (todos.size() > 0) {
            todos.remove(0);
        }
        if (next != null) {
            todos.addAll(next);
        }
    }

    private static String fileKey(java.nio.file.Path path) {
        return path.toAbsolutePath().normalize().toString();
    }

    public void recordFileState(java.nio.file.Path path, FileStamp stamp) {
        if (path != null && stamp != null) {
            fileStates.put(fileKey(path), stamp);
        }
    }

    public @Nullable FileStamp fileState(java.nio.file.Path path) {
        return path == null ? null : fileStates.get(fileKey(path));
    }

    private final Map<String, int[]> localReadRanges = new ConcurrentHashMap<>();

    public void clearFileStates() {
        fileStates.clear();
        localReadRanges.clear();
    }

    /// A snapshot of every recorded file fingerprint, keyed by normalized
    /// absolute path ([ToolContext#fileStates]).
    public java.util.Map<String, FileStamp> fileStates() {
        return java.util.Map.copyOf(fileStates);
    }

    public boolean planMode() {
        return planMode;
    }

    public void setPlanMode(boolean value) {
        this.planMode = value;
    }

    public String planContent() {
        return planContent == null ? "" : planContent;
    }

    public void setPlanContent(String content) {
        this.planContent = content == null ? "" : content;
    }

    public BackgroundTasks tasks() {
        return tasks;
    }

    /// Lets a sub-agent runtime share its parent's task table so background
    /// shells started by sub-agents appear in TaskList and can be stopped.
    public void setTasks(BackgroundTasks shared) {
        this.tasks = shared;
    }

    /// Non-null when this runtime belongs to a sub-agent; background shell
    /// tasks started through it are tagged with this owner id.
    public @Nullable String subagentOwnerId() {
        return subagentOwnerId;
    }

    public void setSubagentOwnerId(@Nullable String ownerId) {
        this.subagentOwnerId = ownerId;
    }

    public QuestionBroker questions() {
        return questions;
    }

    /// Replaces the question broker. Sub-agents share the parent session's
    /// broker so their AskUserQuestion cards are answerable and cancellable
    /// through the parent (the broker itself is thread-safe).
    public void setQuestions(QuestionBroker broker) {
        this.questions = broker;
    }

    public synchronized void submitPlan(String plan, JsonArray options) {
        this.planContent = plan == null ? "" : plan;
        JsonObject payload = new JsonObject();
        payload.addProperty("plan", this.planContent);
        if (options != null) {
            payload.add("options", options.deepCopy());
        }
        this.pendingPlanPayload = payload.deepCopy();
        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        this.pendingPlan = future;
        // The caller blocks on the future; the panel resolves it from the UI.
        this.planDecision = future;
        JsonObject event = payload.deepCopy();
        event.addProperty("type", "plan_request");
        emit(event);
    }

    private volatile CompletableFuture<JsonObject> planDecision;

    public @Nullable CompletableFuture<JsonObject> takePlanDecision() {
        return planDecision;
    }

    public synchronized void resolvePlan(JsonObject answer) {
        CompletableFuture<JsonObject> future = planDecision;
        planDecision = null;
        pendingPlanPayload = null;
        if (future != null) {
            future.complete(answer);
        }
    }

    public synchronized void cancelPendingPlan() {
        JsonObject answer = new JsonObject();
        answer.addProperty("approved", false);
        answer.addProperty("reason", "cancelled");
        resolvePlan(answer);
    }

    /// Resolves an AskUserQuestion request from a surface.
    private static final class PendingQ {
        final CompletableFuture<JsonArray> future;
        final @Nullable String ownerAgentId;
        PendingQ(CompletableFuture<JsonArray> future, @Nullable String ownerAgentId) {
            this.future = future;
            this.ownerAgentId = ownerAgentId;
        }
    }

    public static final class QuestionBroker {
        private final Map<String, PendingQ> pending = new ConcurrentHashMap<>();
        private final Map<String, JsonObject> payloads = new ConcurrentHashMap<>();

        public CompletableFuture<JsonArray> await(String id, JsonObject payload) {
            return await(id, payload, null);
        }

        public CompletableFuture<JsonArray> await(String id, JsonObject payload, @Nullable String ownerAgentId) {
            CompletableFuture<JsonArray> f = new CompletableFuture<>();
            pending.put(id, new PendingQ(f, ownerAgentId));
            if (payload != null) {
                payloads.put(id, payload);
            }
            return f;
        }

        public boolean resolve(String id, JsonArray answers) {
            payloads.remove(id);
            PendingQ entry = pending.remove(id);
            if (entry == null) {
                return false;
            }
            entry.future.complete(answers == null ? new JsonArray() : answers);
            return true;
        }

        /// Removes one pending question without answering it: used when the
        /// waiting tool thread is interrupted (turn cancelled, sub-agent
        /// stopped) so no zombie entry survives in the broker. Completes the
        /// future empty in case another thread waits on the same id.
        public void drop(String id) {
            payloads.remove(id);
            PendingQ entry = pending.remove(id);
            if (entry != null) {
                entry.future.complete(new JsonArray());
            }
        }

        public void dropByOwner(String ownerAgentId) {
            if (ownerAgentId == null) return;
            for (Map.Entry<String, PendingQ> e : pending.entrySet()) {
                if (ownerAgentId.equals(e.getValue().ownerAgentId)) {
                    drop(e.getKey());
                }
            }
        }

        public void cancelAll() {
            for (PendingQ entry : pending.values()) {
                entry.future.complete(new JsonArray());
            }
            pending.clear();
            payloads.clear();
        }

        public @Nullable JsonObject pendingPayload() {
            return payloads.values().stream().findFirst().orElse(null);
        }

        public @Nullable String pendingId() {
            return payloads.keySet().stream().findFirst().orElse(null);
        }
    }
}
