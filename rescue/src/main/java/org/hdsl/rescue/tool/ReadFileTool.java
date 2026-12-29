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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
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
        long mtime = Files.getLastModifiedTime(file).toMillis();
        byte[] bytes = Files.readAllBytes(file);
        String decoded;
        try {
            decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new ToolException("file is not valid UTF-8 text: " + raw
                    + " (binary or non-text). Use Bash (file / head -c / od) to inspect binary headers, "
                    + "or Archive for compressed files; Read only returns UTF-8 text");
        }
        long mtimeAfter = Files.getLastModifiedTime(file).toMillis();
        if (mtimeAfter != mtime || Files.size(file) != bytes.length) {
            throw new ToolException("file changed while reading; call Read again");
        }
        List<String> lines = decoded.lines().toList();
        int offset = Math.max(1, ToolSupport.intOr(args, "offset", 1));
        int limit = Math.max(1, Math.min(2000, ToolSupport.intOr(args, "limit", 400)));
        int from = Math.min(offset - 1, lines.size());
        int to = Math.min(from + limit, lines.size());
        FileGuard.record(ctx, file, bytes, mtimeAfter);

        StringBuilder body = new StringBuilder();
        int returnedTo = from; // exclusive 0-based end of lines actually returned
        for (int i = from; i < to; i++) {
            String row = (i + 1) + "\t" + lines.get(i) + "\n";
            if (body.length() + row.length() > MAX_CHARS && i > from) {
                break;
            }
            if (row.length() > MAX_CHARS) {
                row = row.substring(0, MAX_CHARS - 1) + "\n";
            }
            body.append(row);
            returnedTo = i + 1;
        }
        if (returnedTo > from) {
            ctx.recordReadRange(file, from + 1, returnedTo);
        } else {
            ctx.recordReadRange(file, null, null);
        }
        String note = "";
        if (returnedTo < lines.size()) {
            note = "\n… (" + (lines.size() - returnedTo) + " more lines; continue with offset=" + (returnedTo + 1) + ")";
        }
        String rangeLabel = returnedTo > from ? (from + 1) + "-" + returnedTo : "empty (offset past EOF)";
        return "path: " + file + " (lines " + rangeLabel + " of " + lines.size() + ")\n" + body + note;
    }
}
