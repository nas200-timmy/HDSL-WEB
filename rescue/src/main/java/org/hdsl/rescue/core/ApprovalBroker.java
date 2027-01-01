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

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;

/// Bridges the agent loop's need to wait for a user's approval decision with
/// the surface (SSE handler, TUI) that collects it.
///
/// The loop calls [await] and blocks; the surface calls [resolve] when the
/// user clicks a button or types a key. A [cancelAll] completes every pending
/// approval with REJECT so a cancelled turn never leaves the loop waiting.
///
/// Thread-safe: one session's broker is shared by the main loop, every
/// sub-agent loop and every parallel tool worker, so several approvals can be
/// pending at the same time (two sub-agents each asking for a mutating call)
/// and a cancel can race with a new [await].
@NotNullByDefault
public final class ApprovalBroker {

    /// The user's answer to one approval.
    public record Answer(Approval.Choice choice, @Nullable String reason) {
        public static Answer once() {
            return new Answer(Approval.Choice.ONCE, null);
        }

        public static Answer session() {
            return new Answer(Approval.Choice.SESSION, null);
        }

        public static Answer reject(@Nullable String reason) {
            return new Answer(reason == null || reason.isBlank()
                    ? Approval.Choice.REJECT : Approval.Choice.REJECT_WITH_REASON, reason);
        }
    }

    /// Pending futures and payloads, kept in one insertion-ordered map under a
    /// single lock: `await` (is-cancelled + register) and `cancelAll` must be
    /// atomic against each other, or an approval registered between the cancel
    /// check and the put would wait forever.
    private final Map<String, CompletableFuture<Answer>> pending = new LinkedHashMap<>();
    /// The pending approval payloads, so a surface that connects (or reloads)
    /// while the loop is already waiting can replay the unanswered approval
    /// instead of leaving the turn stuck forever.
    private final Map<String, Approval> pendingApprovals = new LinkedHashMap<>();
    /// Answers pushed ahead of a call (e.g. a surface that pre-answers, or a
    /// test). The next [await] consumes one instead of blocking.
    private final java.util.Queue<Answer> preanswered = new ConcurrentLinkedQueue<>();
    private volatile boolean cancelled;

    /// Queues an answer the next [await] returns immediately. If one is
    /// already waiting, completes it now — the loop registers the pending
    /// future before broadcasting the approval card, so a synchronous surface
    /// that answers from inside the event callback lands here.
    public void preanswer(Answer answer) {
        synchronized (pending) {
            for (Map.Entry<String, CompletableFuture<Answer>> entry : pending.entrySet()) {
                pending.remove(entry.getKey());
                pendingApprovals.remove(entry.getKey());
                entry.getValue().complete(answer);
                return;
            }
        }
        preanswered.add(answer);
    }

    /// Registers a new pending approval and returns its future.
    public CompletableFuture<Answer> await(String approvalId) {
        return await(approvalId, null);
    }

    /// Registers a new pending approval (with its payload) and returns its future.
    public CompletableFuture<Answer> await(String approvalId, @Nullable Approval approval) {
        synchronized (pending) {
            if (cancelled) {
                return CompletableFuture.completedFuture(Answer.reject("cancelled"));
            }
            Answer preset = preanswered.poll();
            if (preset != null) {
                return CompletableFuture.completedFuture(preset);
            }
            CompletableFuture<Answer> future = new CompletableFuture<>();
            pending.put(approvalId, future);
            if (approval != null) {
                pendingApprovals.put(approvalId, approval);
            }
            return future;
        }
    }

    /// Resolves a pending approval. Returns false when the id is unknown
    /// (already resolved or cancelled).
    public boolean resolve(String approvalId, Answer answer) {
        CompletableFuture<Answer> future;
        synchronized (pending) {
            pendingApprovals.remove(approvalId);
            future = pending.remove(approvalId);
        }
        if (future == null) {
            return false;
        }
        future.complete(answer);
        return true;
    }

    /// Completes every pending approval with REJECT (used on cancellation).
    ///
    /// The latch stays set only for the tail of the cancelled turn, so an
    /// `await` that races with cancellation returns immediately instead of
    /// hanging. Starting the next turn calls [rearm] to clear it — without
    /// that reset, stopping the rescue instance once would make every later
    /// mutating tool auto-reject forever.
    public void cancelAll() {
        synchronized (pending) {
            cancelled = true;
            pendingApprovals.clear();
            for (CompletableFuture<Answer> future : pending.values()) {
                future.complete(Answer.reject("cancelled"));
            }
            pending.clear();
        }
    }

    /// Rejects ONLY the given pending approval ids without touching the
    /// broker's cancellation latch or other loops' approvals. Used when a
    /// sub-agent loop is cancelled while sharing the parent's broker.
    public void cancelIds(java.util.Collection<String> ids) {
        if (ids == null || ids.isEmpty()) return;
        synchronized (pending) {
            for (String id : ids) {
                CompletableFuture<Answer> future = pending.remove(id);
                pendingApprovals.remove(id);
                if (future != null) future.complete(Answer.reject("cancelled"));
            }
        }
    }

    /// Clears the cancellation latch and any leftover state for a new turn.
    ///
    /// A parallel tool batch can still have workers of the previous turn
    /// unwinding when the next turn starts: their futures are completed with
    /// REJECT rather than silently dropped, so none of them stays blocked.
    public void rearm() {
        synchronized (pending) {
            for (CompletableFuture<Answer> future : pending.values()) {
                future.complete(Answer.reject("rearmed"));
            }
            pending.clear();
            pendingApprovals.clear();
            cancelled = false;
        }
        preanswered.clear();
    }

    /// Whether any approval is still waiting.
    public boolean hasPending() {
        synchronized (pending) {
            return !pending.isEmpty();
        }
    }

    /// The currently unanswered approval, or null. With parallel workers there
    /// can be several; this returns the oldest (kept for callers that expect
    /// a single value, such as the snapshot's `pendingApproval`).
    public @Nullable Approval pendingApproval() {
        synchronized (pending) {
            if (pendingApprovals.isEmpty()) {
                return null;
            }
            return pendingApprovals.values().iterator().next();
        }
    }

    /// Every unanswered approval, oldest first. A parallel batch (e.g. two
    /// sub-agents that each need a mutating call approved) can put more than
    /// one approval in flight; surfaces render them as a queue.
    public List<Approval> pendingApprovals() {
        synchronized (pending) {
            return new ArrayList<>(pendingApprovals.values());
        }
    }

    /// The number of approvals waiting for the user.
    public int pendingCount() {
        synchronized (pending) {
            return pendingApprovals.size();
        }
    }
}
