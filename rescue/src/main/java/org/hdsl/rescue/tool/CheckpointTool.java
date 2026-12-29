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

import com.google.gson.JsonObject;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;

import java.nio.file.Path;

/// Lists or restores the automatic pre-edit backups Write/Edit/Patch/JsonEdit
/// keep under `<workspace>/.rescue/checkpoints`. Without this tool the system
/// prompt's promise that an edit "can be rolled back" was only reachable from
/// the panel UI, not by the agent itself.
@NotNullByDefault
public final class CheckpointTool implements Tool {

    @Override
    public String name() {
        return "Checkpoint";
    }

    @Override
    public String description() {
        return "List or restore the automatic backups created before Write/Edit/Patch/JsonEdit "
                + "(stored under <workspace>/.rescue/checkpoints). Actions: list (newest first: "
                + "backupName, originalPath, size, modifiedAt), restore (needs backup_name; copies the "
                + "backup back to its original path; the current content is backed up first, so a "
                + "restore is itself undoable).";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("action", ToolSupport.prop("string", "list | restore (default list)"));
        props.add("backup_name", ToolSupport.prop("string", "For restore: the backupName returned by action=list"));
        return ToolSupport.objectSchema(props);
    }

    @Override
    public boolean mutates() {
        return true;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String action = ToolSupport.str(args, "action");
        if (action == null || action.isBlank()) {
            action = "list";
        }
        action = action.trim().toLowerCase(java.util.Locale.ROOT);
        if ("list".equals(action)) {
            var entries = Checkpoints.list(ctx.workspace());
            if (entries.isEmpty()) {
                return "没有检查点备份（尚未有 Write/Edit/Patch/JsonEdit 修改过文件）。";
            }
            StringBuilder sb = new StringBuilder();
            sb.append("检查点备份共 ").append(entries.size()).append(" 条（最新在前）：\n");
            int shown = 0;
            for (var entry : entries) {
                if (shown++ >= 100) {
                    sb.append("…（其余未显示）\n");
                    break;
                }
                sb.append(entry.backupName())
                        .append("  <- ")
                        .append(entry.originalPath() == null ? "(未知原路径)" : entry.originalPath())
                        .append("  (").append(entry.size()).append(" bytes)\n");
            }
            return ToolSupport.bound(sb.toString(), 12000);
        }
        if ("restore".equals(action)) {
            String backupName = ToolSupport.requireStr(args, "backup_name",
                    new ToolException("restore 需要 backup_name 参数（先 action=list 查看）"));
            Path restored;
            try {
                restored = Checkpoints.restore(ctx.workspace(), backupName);
            } catch (java.io.IOException e) {
                throw new ToolException("恢复检查点失败: " + e.getMessage());
            }
            ctx.afterFileWritten(restored);
            return "已从检查点 " + backupName + " 恢复: " + restored
                    + "\n（恢复前的当前内容已另存为新的检查点，可再次 restore 回退）";
        }
        throw new ToolException("action 必须是 list 或 restore，收到: " + action);
    }
}
