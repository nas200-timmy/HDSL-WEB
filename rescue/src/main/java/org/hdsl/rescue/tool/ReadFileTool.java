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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/// Reads a text file, with line range and a hard character budget.
@NotNullByDefault
public final class ReadFileTool implements Tool {

    private static final int MAX_CHARS = 20000;

    @Override
    public String name() {
        return "Read";
    }

    @Override
    public String description() {
        return "Read a UTF-8 text file inside the workspace (or an absolute path the agent may access). "
                + "Output is `<line-number>\\t<content>` per line; use offset (1-based line) and limit "
                + "to page large files, and continue with the returned next offset when a page is incomplete. "
                + "When you need several files, issue Read calls in parallel. Do not use Bash cat/head/tail "
                + "for a known file path; after a successful Write/Edit do not re-read solely to prove the write landed.";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("path", ToolSupport.prop("string", "File path, relative to the workspace or absolute"));
        props.add("offset", ToolSupport.prop("integer", "1-based starting line (default 1)"));
        props.add("limit", ToolSupport.prop("integer", "Maximum number of lines to return (default 400)"));
        return ToolSupport.objectSchema(props, "path");
    }

    @Override
    public boolean mutates() {
        return false;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String raw = ToolSupport.requireStr(args, "path", new ToolException("path is required"));
        Path file = ctx.resolve(raw);
        if (!org.hdsl.rescue.core.AgentAccess.canRead(file)) {
            throw new ToolException("当前 agent 身份（uid " + org.hdsl.rescue.core.AgentAccess.agentUid()
                    + "）无权读取: " + raw);
        }
        if (!Files.isRegularFile(file)) {
            throw new ToolException("not a regular file: " + raw);
        }
        if (Files.size(file) > 8L * 1024 * 1024) {
            throw new ToolException("file is too large to read directly ("
                    + Files.size(file) + " bytes); use search or read a range instead");
        }
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        int offset = Math.max(1, ToolSupport.intOr(args, "offset", 1));
        int limit = Math.max(1, Math.min(2000, ToolSupport.intOr(args, "limit", 400)));
        int from = Math.min(offset - 1, lines.size());
        int to = Math.min(from + limit, lines.size());

        StringBuilder out = new StringBuilder();
        for (int i = from; i < to; i++) {
            out.append(i + 1).append('\t').append(lines.get(i)).append('\n');
        }
        String body = out.toString();
        String note = "";
        if (to < lines.size()) {
            note = "\n… (" + (lines.size() - to) + " more lines; continue with offset=" + (to + 1) + ")";
        }
        return "path: " + file + " (lines " + (from + 1) + "-" + to + " of " + lines.size() + ")\n"
                + ToolSupport.bound(body, MAX_CHARS) + note;
    }
}
