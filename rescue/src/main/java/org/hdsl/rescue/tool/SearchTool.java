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
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/// Searches file names and contents inside the workspace, in pure Java so no
/// ripgrep or grep binary is needed.
@NotNullByDefault
public final class SearchTool implements Tool {

    private static final List<String> SKIP_DIRS = List.of(
            ".git", "node_modules", ".gradle", "build", "target", ".rescue",
            "out", "dist", ".idea", "__pycache__");
    private static final int MAX_RESULTS = 200;

    @Override
    public String name() {
        return "Grep";
    }

    @Override
    public String description() {
        return "Search file contents and/or file names inside the workspace. Set `pattern` to a regex for "
                + "contents and/or `glob` (e.g. *.java) to filter file names; `path` narrows the directory "
                + "or points at a single file. "
                + "Returns path:line: text for content matches, or matching paths for name-only searches. "
                + "Pure Java, no ripgrep needed; skips dependency/build directories and secret/panel-private files. "
                + "Use this to find unknown content or locations; use Read directly for a known file.";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("pattern", ToolSupport.prop("string", "Regex to search in file contents (optional)"));
        props.add("glob", ToolSupport.prop("string", "Filename glob such as *.java (optional)"));
        props.add("path", ToolSupport.prop("string",
                "Subdirectory or single file to search (default: workspace root)"));
        props.add("context", ToolSupport.prop("integer",
                "Lines of context before and after each content match (default 0, max 10)"));
        return ToolSupport.objectSchema(props);
    }

    @Override
    public boolean mutates() {
        return false;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String pattern = ToolSupport.str(args, "pattern");
        String glob = ToolSupport.str(args, "glob");
        String raw = ToolSupport.str(args, "path");
        if ((pattern == null || pattern.isBlank()) && (glob == null || glob.isBlank())) {
            throw new ToolException("provide at least one of pattern or glob");
        }
        Path base = raw == null || raw.isBlank() ? ctx.workspace() : ctx.resolve(raw);
        if (!Files.exists(base)) {
            throw new ToolException("path does not exist: " + (raw == null ? "." : raw));
        }
        boolean singleFile = Files.isRegularFile(base);
        if (!singleFile && !Files.isDirectory(base)) {
            throw new ToolException("not a directory or file: " + (raw == null ? "." : raw));
        }

        Pattern contentPattern = pattern == null || pattern.isBlank() ? null : Pattern.compile(pattern);
        Pattern globPattern = glob == null || glob.isBlank() ? null : globToRegex(glob);
        int context = Math.max(0, Math.min(10, ToolSupport.intOr(args, "context", 0)));

        List<String> results = new ArrayList<>();
        boolean[] truncated = {false};
        if (singleFile) {
            String relative = base.startsWith(ctx.workspace())
                    ? ctx.workspace().relativize(base).toString().replace('\\', '/')
                    : base.getFileName().toString();
            searchFile(base, relative, contentPattern, globPattern, context, results, truncated);
        } else {
        Files.walkFileTree(base, new java.nio.file.SimpleFileVisitor<>() {
            @Override
            public java.nio.file.FileVisitResult preVisitDirectory(Path dir,
                                                                   java.nio.file.attribute.BasicFileAttributes attrs) {
                // 按 agent uid 的权限位判断目录能否进入：进程内回退路径以面板
                // （容器里是 root）跑，不拦就会读到 uid 1000 读不到的目录。
                if (!org.hdsl.rescue.core.AgentAccess.canRead(dir)) {
                    return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                }
                if (!dir.equals(base) && SKIP_DIRS.contains(dir.getFileName().toString())) {
                    return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                }
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult visitFile(Path file,
                                                           java.nio.file.attribute.BasicFileAttributes attrs) {
                if (results.size() >= MAX_RESULTS) {
                    truncated[0] = true;
                    return java.nio.file.FileVisitResult.TERMINATE;
                }
                searchFile(file, base.relativize(file).toString().replace('\\', '/'),
                        contentPattern, globPattern, context, results, truncated);
                return truncated[0] && results.size() >= MAX_RESULTS
                        ? java.nio.file.FileVisitResult.TERMINATE
                        : java.nio.file.FileVisitResult.CONTINUE;
            }
        });
        }

        StringBuilder out = new StringBuilder();
        out.append(results.size()).append(" result").append(results.size() == 1 ? "" : "s");
        if (truncated[0]) {
            out.append(" (truncated at ").append(MAX_RESULTS).append(")");
        }
        out.append('\n');
        for (String line : results) {
            out.append(line).append('\n');
        }
        return ToolSupport.bound(out.toString(), 12000);
    }

    /// Searches one file. Used for both directory walks and when `path` points
    /// at a single file (a common move: grep a file directly instead of a dir).
    private static void searchFile(Path file, String relative,
                                   @org.jetbrains.annotations.Nullable Pattern contentPattern,
                                   @org.jetbrains.annotations.Nullable Pattern globPattern,
                                   int context,
                                   List<String> results, boolean[] truncated) {
        if (results.size() >= MAX_RESULTS) {
            truncated[0] = true;
            return;
        }
        // Never expose credentials or panel-private files, even when they sit
        // inside the workspace root.
        if (org.hdsl.rescue.core.PermissionGate.secretMarker(file.toString()) != null) {
            return;
        }
        boolean nameMatch = globPattern == null
                || globPattern.matcher(file.getFileName().toString()).matches();
        if (contentPattern == null) {
            if (nameMatch) {
                results.add(relative);
            }
            return;
        }
        if (globPattern != null && !nameMatch) {
            return;
        }
        // Content search on text files only, bounded in size.
        try {
            if (Files.size(file) > 2L * 1024 * 1024) {
                return;
            }
            if (!org.hdsl.rescue.core.AgentAccess.canRead(file)) {
                return;
            }
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            if (context <= 0) {
                for (int i = 0; i < lines.size(); i++) {
                    if (results.size() >= MAX_RESULTS) {
                        truncated[0] = true;
                        return;
                    }
                    if (contentPattern.matcher(lines.get(i)).find()) {
                        results.add(relative + ":" + (i + 1) + ": " + lines.get(i).strip());
                    }
                }
            } else {
                int i = 0;
                while (i < lines.size()) {
                    if (results.size() >= MAX_RESULTS) {
                        truncated[0] = true;
                        return;
                    }
                    if (contentPattern.matcher(lines.get(i)).find()) {
                        int from = Math.max(0, i - context);
                        int to = Math.min(lines.size() - 1, i + context);
                        for (int j = from; j <= to; j++) {
                            if (results.size() >= MAX_RESULTS) {
                                truncated[0] = true;
                                return;
                            }
                            results.add(relative + ":" + (j + 1) + ": " + lines.get(j).strip());
                        }
                        i = to + 1;
                    } else {
                        i++;
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Binary or unreadable file: skip.
        }
    }

    /// Converts a filename glob (`*`, `?`) to a regex.
    private static Pattern globToRegex(String glob) {
        StringBuilder regex = new StringBuilder();
        for (char c : glob.toCharArray()) {
            switch (c) {
                case '*' -> regex.append(".*");
                case '?' -> regex.append('.');
                case '.' -> regex.append("\\.");
                default -> {
                    if ("\\^$|()[]{}+".indexOf(c) >= 0) {
                        regex.append('\\');
                    }
                    regex.append(c);
                }
            }
        }
        return Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE);
    }
}
