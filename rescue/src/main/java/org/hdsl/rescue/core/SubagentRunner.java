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

/// Runs one sub-agent turn against the session's model connection.
@NotNullByDefault
public interface SubagentRunner {

    /// A new delegation or another turn of an existing sub-agent. The agent id,
    /// type and model stay stable across resumes; the host assigns a fresh task
    /// id to each run so TaskOutput and TaskStop never address the wrong turn.
    record Request(String description,
                   @Nullable String subagentType,
                   String prompt,
                   @Nullable String parentToolCallId,
                   @Nullable String resume,
                   boolean runInBackground,
                   @Nullable String model,
                   @Nullable String modelConnectionId,
                   int foregroundTimeoutSeconds) {

        public Request(String description, @Nullable String subagentType, String prompt,
                       @Nullable String parentToolCallId, @Nullable String resume,
                       boolean runInBackground, @Nullable String model) {
            this(description, subagentType, prompt, parentToolCallId, resume,
                    runInBackground, model, null, 0);
        }

        public Request(String description, @Nullable String subagentType, String prompt,
                       @Nullable String parentToolCallId, @Nullable String resume,
                       boolean runInBackground, @Nullable String model,
                       @Nullable String modelConnectionId) {
            this(description, subagentType, prompt, parentToolCallId, resume,
                    runInBackground, model, modelConnectionId, 0);
        }
    }

    /// Executes or schedules a sub-agent task and returns the model-facing
    /// status. Foreground requests return the final report; background requests
    /// return immediately with task_id and agent_id.
    String run(Request request);
}
