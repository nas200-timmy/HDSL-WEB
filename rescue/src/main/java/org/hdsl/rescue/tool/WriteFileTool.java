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
import org.hdsl.rescue.core.FileGuard;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/// Writes a file (overwrite or append), backing up the previous content so an
/// edit can be undone.
@NotNullByDefault
public final class WriteFileTool implements Tool {

    @Override
    public String name() {
        return "Write";
    }

    @Override
    public String description() {
        return "Create, append to, or replace a file entirely inside the workspace (creates missing parent "
                + "directories). Writing to an existing file (overwrite or append) requires a prior Read of that file "
                + "in this session and is rejected if the file changed on disk since that read — Read it again first; "
                + "creating a new file is exempt. mode=overwrite (default) replaces the content; mode=append adds to the end. "
                + "For content too large for one call, overwrite with the first chunk then append the rest; never chunk to "
                + "modify an existing file. The content is written literally (no line-number prefixes). The previous content is backed up automatically.";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("path", ToolSupport.prop("string", "Target file path"));
        props.add("content", ToolSupport.prop("string", "The text to write"));
        props.add("mode", ToolSupport.prop("string", "overwrite (default) or append"));
        return ToolSupport.objectSchema(props, "path", "content");
    }

    @Override
    public boolean mutates() {
        return true;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String raw = ToolSupport.requireStr(args, "path", new ToolException("path is required"));
        String content = ToolSupport.str(args, "content");
        if (content == null) {
            throw new ToolException("content is required");
        }
        String mode = ToolSupport.str(args, "mode");
        boolean append = "append".equalsIgnoreCase(mode);
        boolean allowDiff = true;
        Path file = ctx.resolve(raw);
        if (!org.hdsl.rescue.core.AgentAccess.canWrite(file)) {
            throw new ToolException("当前 agent 身份（uid " + org.hdsl.rescue.core.AgentAccess.agentUid()
                    + "）无权写入: " + raw);
        }

        boolean existed = Files.exists(file);
        if (existed) {
            if (!Files.isRegularFile(file)) {
                throw new ToolException("not a regular file: " + raw);
            }
            FileGuard.requireFresh(ctx, file, raw);
        }

        String backupNote = "";
        String oldText = "";
        if (existed) {
            try { oldText = Files.readString(file, StandardCharsets.UTF_8); } catch (Exception ignored) {}
        }
        if (existed && !append) {
            Path backup = Checkpoints.backup(ctx.workspace(), file);
            backupNote = backup == null ? "" : "\nprevious content backed up to " + backup;
        }
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        if (append) {
            Files.writeString(file, content, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } else {
            try {
                AtomicWrites.writeString(file, content);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new ToolException("写入被中断: " + raw);
            } catch (java.io.IOException io) {
                throw new ToolException("写入失败: " + io.getMessage());
            }
        }
        FileGuard.record(ctx, file);
        ctx.afterFileWritten(file);
        if (!existed) {
            // Brand-new file: its whole content is the change, so echoing it
            // back as a diff would just repeat what the model already wrote.
            return "created " + Files.size(file) + " bytes at " + file;
        }
        String newText = append ? oldText + content : content;
        String diff = allowDiff ? org.hdsl.rescue.core.DiffUtil.unified(raw, oldText, newText) : "";
        return "wrote " + Files.size(file) + " bytes to " + file + backupNote
                + (diff.isBlank() ? "" : "\n" + diff);
    }
}
