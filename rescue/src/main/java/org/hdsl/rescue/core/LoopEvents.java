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

/// The events an agent loop emits while running one turn.
///
/// The panel's SSE adapter and the TUI both subscribe through this single
/// shape, so the loop never knows which surface it is feeding.
@NotNullByDefault
public interface LoopEvents {

    /// An incremental piece of assistant text.
    void assistantText(String delta);

    /// An incremental piece of reasoning/thinking text.
    default void thinkingText(String delta) {
    }

    /// The provider reported a separate thinking-token count in usage.
    /// Some endpoints write the thinking into the answer text, so this is
    /// the only evidence that thinking happened (health observation).
    default void thinkingUsage(long tokens) {
    }

    /// A user message was injected into the running turn at a step boundary.
    default void userMessageInjected(String text, @Nullable java.util.List<String> images) {
    }

    /// The model named a tool it is about to invoke, before its arguments have
    /// finished streaming. Surfaces may show a "preparing" placeholder.
    default void toolPrepared(String name) {
    }

    /// The model asked for a tool call (before permission evaluation).
    void toolCallRequested(ToolCall call);

    /// The permission gate needs the user's decision for a call.
    void approvalRequested(Approval approval);

    /// An ASK decision was skipped because the user already approved this tool
    /// for the whole session. Surfaced so the host can audit it.
    default void approvalBypassed(ToolCall call, String reason) {
    }

    /// A tool finished (success or failure).
    void toolExecuted(String toolCallId, String name, String result, boolean isError);

    /// A call was refused by a hard block or a user rejection.
    void toolRejected(String toolCallId, String name, String reason);

    /// One model step finished and reported its billed usage (a turn can span
    /// several model calls: tool rounds). Surfaces that show a context meter
    /// use this to update the live context size and the session totals before
    /// the whole turn ends.
    ///
    /// @param inputTokens  prompt tokens of this step, when reported
    /// @param outputTokens completion tokens of this step, when reported
    /// A model request is starting with `model` (per-turn fixed model; updates on
    /// later rounds only if the host re-enters the loop with a new connection).
    default void modelStepStarted(String model) {
    }

    default void stepUsage(@Nullable Long inputTokens, @Nullable Long outputTokens) {
    }

    /// One model step finished streaming (before its tool calls run).
    /// `hadThinking` is true when this step produced any thinking text or the
    /// provider reported thinking tokens for it. Hosts sample reasoning health
    /// per step from this, so a turn that thinks once and then runs dozens of
    /// silent tool steps still shows up as misses.
    default void modelStepFinished(@Nullable String model, @Nullable String level, boolean hadThinking) {
    }

    /// The turn ended.
    ///
    /// @param inputTokens  prompt tokens, when reported
    /// @param outputTokens completion tokens, when reported
    /// @param stopReason   `stop`, `max_steps`, `cancelled`, or `error`
    void turnFinished(@Nullable Long inputTokens, @Nullable Long outputTokens, String stopReason);

    /// A transient model-stream failure is being retried. Surfaces show a
    /// notice so the user knows the turn is still alive and how long the loop
    /// will wait, not stuck.
    ///
    /// @param attempt     the retry about to happen (1-based)
    /// @param reason      the failure, abbreviated
    /// @param delayMillis how long the loop waits before retrying
    default void streamRetrying(int attempt, String reason, long delayMillis) {
    }

    /// The loop failed.
    void error(String message);
}
