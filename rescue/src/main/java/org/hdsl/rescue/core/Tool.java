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

import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNullByDefault;

/// One tool the agent may call.
///
/// A tool is deliberately tiny: a name, a one-paragraph description the model
/// reads, a JSON Schema for its arguments, and an executor that returns plain
/// text (or a small JSON document serialized as text). Keeping the surface
/// this small is what makes the rescue agent behave the same whether it runs
/// inside the panel or in a standalone terminal.
@NotNullByDefault
public interface Tool {

    /// The stable call name, e.g. `read_file`.
    String name();

    /// The description the model sees. One short paragraph, written to help it
    /// decide when to use the tool and when not to.
    String description();

    /// The JSON Schema for the arguments object.
    JsonObject parametersSchema();

    /// Whether a call of this tool mutates state (files, processes, instances).
    /// Read-only tools run without approval in every permission mode; mutating
    /// tools go through the permission gate.
    boolean mutates();

    /// Executes the call.
    ///
    /// @param args the parsed arguments
    /// @param ctx  the execution context (workspace, cancellation, approvals)
    /// @return the result text handed back to the model
    /// @throws ToolException with a model-actionable message on any failure
    String execute(JsonObject args, ToolContext ctx) throws Exception;

    /// An optional human-friendly summary for the approval card of this call.
    ///
    /// Tools that manage shared resources (such as panel runtimes) override
    /// this so the card can show — in full, not truncated to one raw JSON line —
    /// which consumers currently use the runtime and what the model declared.
    default @org.jetbrains.annotations.Nullable String approvalPreview(JsonObject args) {
        return null;
    }
}
