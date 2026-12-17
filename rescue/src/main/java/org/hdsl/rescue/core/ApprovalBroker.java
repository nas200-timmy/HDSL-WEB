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

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/// Bridges the agent loop's need to wait for a user's approval decision with
/// the surface (SSE handler, TUI) that collects it.
///
/// The loop calls [await] and blocks; the surface calls [resolve] when the
/// user clicks a button or types a key. A [cancel] completes every pending
/// approval with REJECT so a cancelled turn never leaves the loop waiting.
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

    private final Map<String, CompletableFuture<Answer>> pending = new ConcurrentHashMap<>();
    /// The pending approval payloads, so a surface that connects (or reloads)
    /// while the loop is already waiting can replay the unanswered approval
    /// instead of leaving the turn stuck forever.
    private final Map<String, Approval> pendingApprovals = new ConcurrentHashMap<>();
    /// Answers pushed ahead of a call (e.g. a surface that pre-answers, or a
    /// test). The next [await] consumes one instead of blocking.
    private final java.util.Queue<Answer> preanswered = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private volatile boolean cancelled;

    /// Queues an answer the next [await] returns immediately. If one is
    /// already waiting, completes it now — the loop registers the pending
    /// future before broadcasting the approval card, so a synchronous surface
    /// that answers from inside the event callback lands here.
    public void preanswer(Answer answer) {
        for (Map.Entry<String, CompletableFuture<Answer>> entry : pending.entrySet()) {
            if (pending.remove(entry.getKey(), entry.getValue())) {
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

    /// Resolves a pending approval. Returns false when the id is unknown
    /// (already resolved or cancelled).
    public boolean resolve(String approvalId, Answer answer) {
        pendingApprovals.remove(approvalId);
        CompletableFuture<Answer> future = pending.remove(approvalId);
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
        cancelled = true;
        pendingApprovals.clear();
        for (CompletableFuture<Answer> future : pending.values()) {
            future.complete(Answer.reject("cancelled"));
        }
        pending.clear();
    }

    /// Clears the cancellation latch and any leftover state for a new turn.
    public void rearm() {
        cancelled = false;
        pendingApprovals.clear();
        pending.clear();
        preanswered.clear();
    }

    /// Whether any approval is still waiting.
    public boolean hasPending() {
        return !pending.isEmpty();
    }

    /// The currently unanswered approval, or null. A turn raises at most one
    /// approval at a time.
    public @Nullable Approval pendingApproval() {
        return pendingApprovals.values().stream().findFirst().orElse(null);
    }
}
