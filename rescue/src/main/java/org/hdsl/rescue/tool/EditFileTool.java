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

/// Replaces an exact string in a file, with a uniqueness check and an undo
/// backup.
@NotNullByDefault
public final class EditFileTool implements Tool {

    @Override
    public String name() {
        return "Edit";
    }

    @Override
    public String description() {
        return "Perform an exact replacement in an existing file. The target must have been read with Read in this "
                + "session and is rejected if the file changed on disk since that read — Read it again first. "
                + "Drop line-number prefixes and tabs from Read output; match only file content. old_string and new_string "
                + "must differ; old_string must match exactly once (add surrounding context if ambiguous) or pass "
                + "replace_all=true to replace every occurrence. The file is backed up before editing.";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("path", ToolSupport.prop("string", "Target file path"));
        props.add("old_string", ToolSupport.prop("string", "The exact text to replace"));
        props.add("new_string", ToolSupport.prop("string", "The replacement text"));
        props.add("replace_all", ToolSupport.prop("boolean", "Replace every occurrence (default false)"));
        return ToolSupport.objectSchema(props, "path", "old_string", "new_string");
    }

    @Override
    public boolean mutates() {
        return true;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String raw = ToolSupport.requireStr(args, "path", new ToolException("path is required"));
        String oldStr = ToolSupport.requireStr(args, "old_string", new ToolException("old_string is required"));
        String newStr = ToolSupport.requireStr(args, "new_string", new ToolException("new_string is required"));
        boolean replaceAll = ToolSupport.boolOr(args, "replace_all", false);
        if (oldStr.equals(newStr)) {
            throw new ToolException("old_string and new_string are identical; no changes to make");
        }
        Path file = ctx.resolve(raw);
        if (!org.hdsl.rescue.core.AgentAccess.canWrite(file)) {
            throw new ToolException("当前 agent 身份（uid " + org.hdsl.rescue.core.AgentAccess.agentUid()
                    + "）无权写入: " + raw);
        }
        if (!Files.isRegularFile(file)) {
            throw new ToolException("not a regular file: " + raw);
        }
        FileGuard.requireFresh(ctx, file, raw);
        String text = Files.readString(file, StandardCharsets.UTF_8);

        int occurrences = countOccurrences(text, oldStr);
        if (occurrences == 0) {
            throw new ToolException("old_string was not found in " + raw);
        }
        if (!replaceAll && occurrences > 1) {
            throw new ToolException("old_string matched " + occurrences
                    + " times; add surrounding context to make it unique, or set replace_all=true");
        }

        Checkpoints.backup(ctx.workspace(), file);
        String updated = replaceAll
                ? text.replace(oldStr, newStr)
                : text.replaceFirst(java.util.regex.Pattern.quote(oldStr),
                        java.util.regex.Matcher.quoteReplacement(newStr));
        Files.writeString(file, updated, StandardCharsets.UTF_8);
        FileGuard.record(ctx, file);
        String diff = org.hdsl.rescue.core.DiffUtil.unified(raw, text, updated);
        return "edited " + file + " (replaced " + (replaceAll ? occurrences : 1)
                + " occurrence" + (replaceAll && occurrences > 1 ? "s" : "") + ")"
                + (diff.isBlank() ? "" : "\n" + diff);
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int index = 0;
        while ((index = haystack.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }
}
