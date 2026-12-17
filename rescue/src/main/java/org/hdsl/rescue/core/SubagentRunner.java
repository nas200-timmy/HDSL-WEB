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

/// Runs one sub-agent turn against the session's model connection.
@NotNullByDefault
public interface SubagentRunner {
    /// Executes a sub-agent task and returns its final text.
    /// @param description short label shown in the UI
    /// @param subagentType profile name (`coder`, `explore`, `plan`)
    /// @param prompt      complete task description
    /// @param parentToolCallId id of the parent Agent call
    String run(String description, String subagentType, String prompt, String parentToolCallId);
}
