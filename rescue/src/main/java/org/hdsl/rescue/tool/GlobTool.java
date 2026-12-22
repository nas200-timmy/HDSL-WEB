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
import org.hdsl.rescue.core.PermissionGate;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/// Find files by glob pattern inside the workspace. Pure Java, no shell/ripgrep.
@NotNullByDefault
public final class GlobTool implements Tool {

    private static final List<String> SKIP = List.of(
            ".git", "node_modules", ".gradle", "build", "target", ".rescue", "dist", "out");

    @Override
    public String name() {
        return "Glob";
    }

    @Override
    public String description() {
        return "Find files matching a glob pattern (e.g. *.ts, src/*.ts, **/*.java) inside the workspace, "
                + "sorted by modification time (most recent first). Pure Java, no shell or ripgrep needed; "
                + "dependency/build directories (.git, node_modules, build, dist) are skipped. "
                + "Use this instead of shell find/recursive ls; paths returned are relative to the search root.";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("pattern", ToolSupport.prop("string", "Glob pattern such as *.java or **/*.json"));
        props.add("path", ToolSupport.prop("string", "Directory to search (default workspace root)"));
        return ToolSupport.objectSchema(props, "pattern");
    }

    @Override
    public boolean mutates() {
        return false;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String glob = ToolSupport.requireStr(args, "pattern", new ToolException("pattern is required"));
        String raw = ToolSupport.str(args, "path");
        Path base = raw == null || raw.isBlank() ? ctx.workspace() : ctx.resolve(raw);
        if (!Files.isDirectory(base)) {
            throw new ToolException("not a directory: " + raw);
        }
        Pattern rx = globRegex(glob);
        List<Path> matches = new ArrayList<>();
        Files.walkFileTree(base, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                // 目录按 agent uid 的权限位判断能否进入（与降权 helper 的视角一致）。
                if (!org.hdsl.rescue.core.AgentAccess.canRead(dir)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (!dir.equals(base) && SKIP.contains(dir.getFileName().toString())) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (PermissionGate.secretMarker(file.toString()) != null) {
                    return FileVisitResult.CONTINUE;
                }
                String rel = base.relativize(file).toString().replace('\\', '/');
                if (rx.matcher(rel).matches() || rx.matcher(file.getFileName().toString()).matches()) {
                    matches.add(file);
                }
                return matches.size() >= 200 ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }
        });
        matches.sort((a, b) -> {
            try {
                return Long.compare(Files.getLastModifiedTime(b).toMillis(), Files.getLastModifiedTime(a).toMillis());
            } catch (IOException e) {
                return 0;
            }
        });
        StringBuilder out = new StringBuilder();
        for (Path p : matches) {
            out.append(base.relativize(p).toString().replace('\\', '/')).append('\n');
        }
        return matches.isEmpty() ? "(no matches)" : ToolSupport.bound(out.toString(), 12000);
    }

    private static Pattern globRegex(String glob) {
        String g = glob.replace('\\', '/');
        StringBuilder r = new StringBuilder();
        for (int i = 0; i < g.length(); i++) {
            char c = g.charAt(i);
            if (c == '*') {
                if (i + 1 < g.length() && g.charAt(i + 1) == '*') {
                    i++;
                    if (i + 1 < g.length() && g.charAt(i + 1) == '/') {
                        i++;
                        r.append("(?:.*/)?");
                    } else {
                        r.append(".*");
                    }
                } else {
                    r.append("[^/]*");
                }
            } else if (c == '?') {
                r.append("[^/]");
            } else if ("\\.[]{}()+-^$|".indexOf(c) >= 0) {
                r.append('\\').append(c);
            } else {
                r.append(c);
            }
        }
        return Pattern.compile(r.toString());
    }
}
