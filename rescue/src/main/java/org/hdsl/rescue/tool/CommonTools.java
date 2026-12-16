/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.tool;

import org.hdsl.rescue.core.ToolRegistry;
import org.jetbrains.annotations.NotNullByDefault;

/// The built-in, self-contained tool set every rescue session starts with.
///
/// These are the six general tools plus git: they need no external binary and
/// no panel, so they work in the most degraded environment the panel can still
/// be alive in. Panel-specific tools (diagnosis, instance and MC management)
/// are registered on top of this set by the panel-side service.
@NotNullByDefault
public final class CommonTools {

    private CommonTools() {
    }

    /// A registry with every general tool registered.
    public static ToolRegistry registry() {
        return new ToolRegistry()
                .register(new ReadFileTool())
                .register(new WriteFileTool())
                .register(new EditFileTool())
                .register(new ListDirTool())
                .register(new SearchTool())
                .register(new RunCommandTool())
                .register(new GitTool());
    }
}
