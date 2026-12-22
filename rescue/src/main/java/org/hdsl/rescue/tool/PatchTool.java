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
import org.hdsl.rescue.core.AgentAccess;
import org.hdsl.rescue.core.DiffUtil;
import org.hdsl.rescue.core.FileGuard;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/// Pure-Java unified-diff patch application with context validation.
@NotNullByDefault
public final class PatchTool implements Tool {

    private record Hunk(int oldStart, List<String> oldLines, List<String> newLines) {}

    @Override
    public String name() {
        return "Patch";
    }

    @Override
    public String description() {
        return "Apply a unified diff patch (@@ -a,b +c,d @@ hunks) to an existing file in pure Java. Validates each hunk's "
                + "context lines before touching the file — if any hunk does not match, the file is left completely unchanged "
                + "(all-or-nothing). Use this instead of Bash `patch` or `sed -i` when patching multi-hunk edits or when patch/sed "
                + "is missing (minimal busybox/Debian/Alpine). Prefer Edit for a single small replacement, or system `patch -p1` "
                + "in Bash when you are already applying a multi-file git patch with a full shell.";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("path", ToolSupport.prop("string", "Target file to patch (must already have been Read in this session)"));
        props.add("patch", ToolSupport.prop("string", "Unified diff text (either @@ hunks or full ---/+++ header + hunks)"));
        return ToolSupport.objectSchema(props, "path", "patch");
    }

    @Override
    public boolean mutates() {
        return true;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String raw = ToolSupport.requireStr(args, "path", new ToolException("path is required"));
        String patch = ToolSupport.requireStr(args, "patch", new ToolException("patch is required"));
        Path file = ctx.resolve(raw);
        if (!AgentAccess.canWrite(file)) throw new ToolException("当前 agent 身份无权写入: " + raw);
        if (!Files.isRegularFile(file)) throw new ToolException("not a regular file: " + raw);
        FileGuard.requireFresh(ctx, file, raw);

        String oldText = Files.readString(file, StandardCharsets.UTF_8);
        List<String> lines = splitLines(oldText);
        List<Hunk> hunks = parseHunks(patch);
        if (hunks.isEmpty()) throw new ToolException("补丁里没有找到 @@ -old,count +new,count @@ 块");

        // 先全量校验并构建新内容，任何 hunk 不匹配都不写文件
        List<String> result = new ArrayList<>(lines);
        int delta = 0;
        for (int i = 0; i < hunks.size(); i++) {
            Hunk h = hunks.get(i);
            int expectedIdx = Math.max(0, h.oldStart() - 1 + delta);
            int foundIdx = matchHunk(result, h.oldLines(), expectedIdx, i + 1);
            // 替换 foundIdx 起的 oldLines.size() 行为 newLines
            int count = h.oldLines().size();
            for (int k = 0; k < count; k++) result.remove(foundIdx);
            for (int k = h.newLines().size() - 1; k >= 0; k--) result.add(foundIdx, h.newLines().get(k));
            delta += h.newLines().size() - count;
            // 若发生偏移修正（expectedIdx 与 foundIdx 不同），把后续期望位置同步偏移
            if (foundIdx != expectedIdx) delta += (foundIdx - expectedIdx);
        }
        String updated = joinLines(result, oldText.endsWith("\n") && !patch.contains("\\ No newline"));
        Path backup = Checkpoints.backup(ctx.workspace(), file);
        try {
            AtomicWrites.writeString(file, updated);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new ToolException("写入被中断");
        }
        FileGuard.record(ctx, file);
        ctx.afterFileWritten(file);
        String diff = DiffUtil.unified(raw, oldText, updated);
        return "patched " + file + " (" + hunks.size() + " hunks applied)"
                + (backup != null ? "\nprevious content backed up to " + backup : "")
                + (diff.isBlank() ? "" : "\n" + diff);
    }

    private static int matchHunk(List<String> lines, List<String> expected, int expectedIdx, int hunkNo) throws ToolException {
        if (expected.isEmpty()) {
            // 纯插入块：直接插在期望位置
            return Math.min(lines.size(), Math.max(0, expectedIdx));
        }
        // 先在期望位置 ±30 行窗口内按原顺序找精确匹配，避免套错相邻重复行
        int maxStart = Math.max(0, Math.min(lines.size() - expected.size(), expectedIdx + 30));
        int minStart = Math.max(0, expectedIdx - 30);
        for (int offset = 0; offset <= 30; offset++) {
            for (int cand : new int[]{expectedIdx + offset, expectedIdx - offset}) {
                if (cand < minStart || cand > maxStart) continue;
                if (matchesAt(lines, expected, cand)) return cand;
            }
        }
        throw new ToolException("第 " + hunkNo + " 个 hunk 上下文与目标文件不匹配（期望起始行 " + (expectedIdx + 1)
                + "）。文件未做任何修改。请用 Read 重新读取最新内容后再生成补丁，或改用 Edit 精确替换。");
    }

    private static boolean matchesAt(List<String> lines, List<String> expected, int start) {
        if (start < 0 || start + expected.size() > lines.size()) return false;
        for (int i = 0; i < expected.size(); i++) {
            if (!lines.get(start + i).equals(expected.get(i))) return false;
        }
        return true;
    }

    private static List<Hunk> parseHunks(String patch) throws ToolException {
        String[] rawLines = patch.replace("\r\n", "\n").split("\n", -1);
        List<Hunk> out = new ArrayList<>();
        int i = 0;
        while (i < rawLines.length) {
            String line = rawLines[i];
            if (!line.startsWith("@@")) {
                if (!line.isBlank() && !line.startsWith("---") && !line.startsWith("+++")
                        && !line.startsWith("diff ") && !line.startsWith("index ")) {
                    throw new ToolException("无法识别的补丁行: " + line);
                }
                i++;
                continue;
            }
            // @@ -oldStart[,oldCount] +newStart[,newCount] @@
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("^@@\\s+-(\\d+)(?:,\\d+)?\\s+\\+(\\d+)(?:,\\d+)?\\s+@@.*$")
                    .matcher(line);
            if (!m.matches()) throw new ToolException("无法解析的 hunk 头: " + line);
            int oldStart = Integer.parseInt(m.group(1));
            i++;
            List<String> oldL = new ArrayList<>();
            List<String> newL = new ArrayList<>();
            while (i < rawLines.length && !rawLines[i].startsWith("@@")
                    && !rawLines[i].startsWith("--- ") && !rawLines[i].startsWith("diff ")) {
                String l = rawLines[i];
                if (l.startsWith("\\ No newline")) {
                    i++;
                    continue;
                }
                if (l.isEmpty()) {
                    // 末尾 split 产生的空串忽略，但 hunk 内真正的空上下文行应有前导空格——空字符串容错当作上下文空行
                    if (i == rawLines.length - 1) break;
                    oldL.add(""); newL.add("");
                } else if (l.charAt(0) == ' ') {
                    oldL.add(l.substring(1)); newL.add(l.substring(1));
                } else if (l.charAt(0) == '-') {
                    oldL.add(l.substring(1));
                } else if (l.charAt(0) == '+') {
                    newL.add(l.substring(1));
                } else {
                    throw new ToolException("hunk 内非法行前缀: " + l);
                }
                i++;
            }
            out.add(new Hunk(oldStart, oldL, newL));
        }
        return out;
    }

    private static List<String> splitLines(String text) {
        String t = text.endsWith("\n") ? text.substring(0, text.length() - 1) : text;
        if (t.isEmpty()) return new ArrayList<>();
        List<String> out = new ArrayList<>();
        for (String s : t.split("\n", -1)) out.add(s);
        return out;
    }

    private static String joinLines(List<String> lines, boolean trailingNewline) {
        if (lines.isEmpty()) return "";
        String s = String.join("\n", lines);
        return trailingNewline ? s + "\n" : s;
    }
}
