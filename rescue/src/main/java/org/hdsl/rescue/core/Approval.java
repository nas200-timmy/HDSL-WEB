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

/// An approval request raised when the permission gate answers ASK.
///
/// @param approvalId a unique id for this pending approval
/// @param call       the tool call awaiting a decision
/// @param preview    a human-readable one-line preview of what will run
/// @param risk       `edit`, `exec`, or `danger`
/// @param scope      the developer scope the tool needs, when any
/// @param sessionApprovable whether "approve for this session" is offered at
///                    all: interpreters and other high-risk programs always ask
@NotNullByDefault
public record Approval(String approvalId,
                       ToolCall call,
                       String preview,
                       String risk,
                       @Nullable String scope,
                       boolean sessionApprovable) {

    /// The pre-`sessionApprovable` form (tests and callers that do not care).
    public Approval(String approvalId, ToolCall call, String preview, String risk,
                    @Nullable String scope) {
        this(approvalId, call, preview, risk, scope, true);
    }

    /// The user's decision.
    public enum Choice {
        /// Run this call once.
        ONCE,
        /// Run this call and auto-approve the same kind of call for the rest
        /// of the session.
        SESSION,
        /// Refuse.
        REJECT,
        /// Refuse and tell the model why.
        REJECT_WITH_REASON,
        /// Approve once and persist an allow rule (when safe) for future sessions.
        ALWAYS
    }
}
