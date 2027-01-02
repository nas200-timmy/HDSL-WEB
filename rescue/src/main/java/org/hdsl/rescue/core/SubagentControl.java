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

/// Host-backed control surface over sub-agents used by [AgentControlTool]
/// (`steer` / `stop` / `handover`) and live TaskOutput rendering.
@NotNullByDefault
public interface SubagentControl {

    /// Queues a steering message into a RUNNING sub-agent (consumed at the next
    /// step boundary without killing its current tool call). Returns a JSON
    /// object string describing whether it was queued.
    String steer(String agentId, String message);

    /// Stops the current run of a sub-agent. When `wait` is true, blocks up to
    /// `waitSeconds` for the worker thread to actually exit and flush its state.
    /// Also stops background shell tasks owned by that sub-agent.
    String stop(String agentId, boolean wait, int waitSeconds, String reason);

    /// Builds a structured handover report (touched files, recent tool calls,
    /// last assistant text, task state). When `stopFirst` is true, stops a
    /// still-running sub-agent (and its background shells) and waits briefly
    /// before collecting the report.
    String handover(String agentId, boolean stopFirst);

    /// Live assistant text + recent tool summary for a running sub-agent, or
    /// null when no live record is available.
    @Nullable String liveOutput(String agentId);
}
