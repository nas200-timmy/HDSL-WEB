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

import org.hdsl.rescue.core.PackageManager;
import org.hdsl.rescue.core.RootAccess;
import org.hdsl.rescue.core.ToolRegistry;
import org.jetbrains.annotations.NotNullByDefault;

/// The built-in, self-contained tool set every rescue session starts with.
///
/// `pkg` and `root_file` act with the panel's own identity, so they exist only
/// when the panel runs as root (and `HDSL_RESCUE_ROOT_TOOL` is not `0`). A
/// bare deployment never sees them.
@NotNullByDefault
public final class CommonTools {

    private CommonTools() {
    }

    public static ToolRegistry registry() {
        ToolRegistry registry = new ToolRegistry()
                .register(new ReadFileTool())
                .register(new WriteFileTool())
                .register(new EditFileTool())
                .register(new GlobTool())
                .register(new SearchTool())
                .register(new RunCommandTool())
                .register(new BashPreviewTool())
                .register(new RuntimeTools.TodoListTool())
                .register(new RuntimeTools.AskUserQuestionTool())
                .register(new RuntimeTools.ExitPlanModeTool())
                .register(new RuntimeTools.AgentTool())
                .register(new RuntimeTools.AgentControlTool())
                .register(new RuntimeTools.SubagentModelsTool())
                .register(new RuntimeTools.TaskListTool())
                .register(new RuntimeTools.TaskOutputTool())
                .register(new RuntimeTools.TaskStopTool())
                .register(new RuntimeTools.TaskInputTool())
                .register(new RuntimeTools.WaitForTool())
                .register(new RuntimeTools.FetchUrlTool())
                .register(new RuntimeTools.CompactContextTool())
                .register(new RuntimeTools.RecallContextTool())
                .register(new GitTool())
                .register(new HttpRequestTool())
                .register(new JsonEditTool())
                .register(new ArchiveTool())
                .register(new NetInfoTool())
                .register(new PatchTool())
                .register(new CopyDirTool())
                .register(new CheckpointTool())
                .register(new JvmDiagTool())
                .register(new NetProbeTool())
                .register(new DownloadTool());
        if (RootAccess.rootToolsEnabled() || PackageManager.allowWithoutPanelRoot()) {
            registry.register(new PackageTool());
        }
        if (RootAccess.rootToolsEnabled()) {
            registry.register(new RootFileTool());
        }
        return registry;
    }
}
