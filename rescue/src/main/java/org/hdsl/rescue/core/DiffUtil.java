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
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/// Small line-based unified diff for tool results and the change viewer.
///
/// Output is `diff -u` shaped: `--- a/<path>` / `+++ b/<path>` headers, then one
/// `@@ -oldStart,oldCount +newStart,newCount @@` hunk per changed region, each
/// with a few lines of context and nearby changes merged. The workbench colours
/// `+` lines green and `-` lines red; the model only receives the changed
/// regions instead of the whole file on every edit.
///
/// Large files: we strip the common prefix AND suffix first and only run the
/// LCS table over the differing middle window. Never truncate the file to its
/// first N lines before diffing — that used to turn an unchanged tail beyond
/// line 1200 into phantom `-deleted` hunks at the bottom of the preview.
@NotNullByDefault
public final class DiffUtil {

    /// Lines of unchanged context kept on each side of a change.
    private static final int CONTEXT = 3;
    /// Maximum size of the differing middle window fed to the LCS table.
    /// Normal edits are a handful of lines; keeping this bounded caps the
    /// O(n*m) table at ~400x400 (~1.3 MB) even on multi-megabyte files.
    private static final int MAX_DIFF_WINDOW = 400;
    private static final int MAX_CHARS = 16000;

    private DiffUtil() {
    }

    /// Unified diff of `oldText` → `newText`, or an empty string when they are
    /// identical.
    public static String unified(String path, String oldText, String newText) {
        List<String> a = lines(oldText);
        List<String> b = lines(newText);
        if (a.equals(b)) {
            return "";
        }
        // Common prefix/suffix (line-exact) so unchanged file tails never show up as deletions.
        int limit = Math.min(a.size(), b.size());
        int prefix = 0;
        while (prefix < limit && a.get(prefix).equals(b.get(prefix))) {
            prefix++;
        }
        int suffix = 0;
        while (suffix < limit - prefix
                && a.get(a.size() - 1 - suffix).equals(b.get(b.size() - 1 - suffix))) {
            suffix++;
        }
        // 保留公共区边界各 CONTEXT 行，保证单个改动的 hunk 仍带上下文（且 hunk 头行号准确）。
        int contextPrefix = Math.min(prefix, CONTEXT);
        int contextSuffix = Math.min(suffix, CONTEXT);
        int startIndex = prefix - contextPrefix;
        List<String> aMid = new ArrayList<>(a.subList(startIndex, a.size() - suffix + contextSuffix));
        List<String> bMid = new ArrayList<>(b.subList(startIndex, b.size() - suffix + contextSuffix));
        boolean windowTruncated = aMid.size() > MAX_DIFF_WINDOW || bMid.size() > MAX_DIFF_WINDOW;
        if (aMid.size() > MAX_DIFF_WINDOW) {
            aMid = new ArrayList<>(aMid.subList(0, MAX_DIFF_WINDOW));
        }
        if (bMid.size() > MAX_DIFF_WINDOW) {
            bMid = new ArrayList<>(bMid.subList(0, MAX_DIFF_WINDOW));
        }

        List<Op> ops = ops(aMid, bMid);
        StringBuilder out = new StringBuilder();
        out.append("--- a/").append(path).append('\n');
        out.append("+++ b/").append(path).append('\n');
        int oldBefore = startIndex;
        int newBefore = startIndex;
        int cursor = 0;
        for (int[] hunk : hunks(ops)) {
            while (cursor < hunk[0]) {
                Op skipped = ops.get(cursor++);
                if (skipped.kind != '+') {
                    oldBefore++;
                }
                if (skipped.kind != '-') {
                    newBefore++;
                }
            }
            int oldCount = 0;
            int newCount = 0;
            for (int i = hunk[0]; i < hunk[1]; i++) {
                Op op = ops.get(i);
                if (op.kind != '+') {
                    oldCount++;
                }
                if (op.kind != '-') {
                    newCount++;
                }
            }
            int oldStart = oldCount == 0 ? oldBefore : oldBefore + 1;
            int newStart = newCount == 0 ? newBefore : newBefore + 1;
            out.append("@@ -").append(oldStart).append(',').append(oldCount)
                    .append(" +").append(newStart).append(',').append(newCount).append(" @@\n");
            for (int i = hunk[0]; i < hunk[1]; i++) {
                Op op = ops.get(i);
                out.append(op.kind).append(op.text).append('\n');
            }
            oldBefore += oldCount;
            newBefore += newCount;
            cursor = hunk[1];
        }

        String text = out.toString();
        if (windowTruncated) {
            text += "… (diff preview truncated: large changed region — only the first part is shown; "
                    + "the file was written in full)\n";
        }
        if (text.length() > MAX_CHARS) {
            int cut = text.lastIndexOf('\n', MAX_CHARS);
            if (cut < 0) {
                cut = MAX_CHARS;
            }
            text = text.substring(0, cut)
                    + "\n… (diff preview truncated by size: remaining hunks omitted, file was written in full)\n";
        }
        return text;
    }

    /// Splits text into lines the way an editor counts them: no phantom empty
    /// line for a trailing newline, and empty text has no lines at all.
    private static List<String> lines(@Nullable String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return out;
        }
        String t = text;
        if (t.endsWith("\n")) {
            t = t.substring(0, t.length() - 1);
        }
        if (t.isEmpty()) {
            out.add("");
            return out;
        }
        for (String line : t.split("\n", -1)) {
            out.add(line);
        }
        return out;
    }

    private static final class Op {
        final char kind;
        final String text;

        Op(char kind, String text) {
            this.kind = kind;
            this.text = text;
        }
    }

    /// Line operations turning `a` into `b` via a longest-common-subsequence
    /// table. Deletions come before insertions at a change so a replaced line
    /// reads `-old` then `+new`.
    private static List<Op> ops(List<String> a, List<String> b) {
        int n = a.size();
        int m = b.size();
        int[][] dp = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                dp[i][j] = a.get(i).equals(b.get(j)) ? dp[i + 1][j + 1] + 1
                        : Math.max(dp[i + 1][j], dp[i][j + 1]);
            }
        }
        List<Op> out = new ArrayList<>();
        int i = 0;
        int j = 0;
        while (i < n && j < m) {
            if (a.get(i).equals(b.get(j))) {
                out.add(new Op(' ', a.get(i)));
                i++;
                j++;
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                out.add(new Op('-', a.get(i++)));
            } else {
                out.add(new Op('+', b.get(j++)));
            }
        }
        while (i < n) {
            out.add(new Op('-', a.get(i++)));
        }
        while (j < m) {
            out.add(new Op('+', b.get(j++)));
        }
        return out;
    }

    /// Groups changed operations into hunks `[start, end)` with [CONTEXT] lines
    /// of context around each change; changes closer than twice the context are
    /// merged into one hunk.
    private static List<int[]> hunks(List<Op> ops) {
        List<int[]> out = new ArrayList<>();
        int start = -1;
        int lastChange = -1;
        for (int i = 0; i < ops.size(); i++) {
            if (ops.get(i).kind == ' ') {
                continue;
            }
            if (start < 0) {
                start = Math.max(0, i - CONTEXT);
            } else if (i - lastChange > 2 * CONTEXT + 1) {
                out.add(new int[]{start, Math.min(ops.size(), lastChange + 1 + CONTEXT)});
                start = Math.max(0, i - CONTEXT);
            }
            lastChange = i;
        }
        if (start >= 0) {
            out.add(new int[]{start, Math.min(ops.size(), lastChange + 1 + CONTEXT)});
        }
        return out;
    }
}
