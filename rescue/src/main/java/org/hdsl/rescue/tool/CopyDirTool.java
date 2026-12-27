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
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;

/// Pure-Java directory/file recursive copy (no cp -r / robocopy exit-code quirks).
@NotNullByDefault
public final class CopyDirTool implements Tool {

    @Override
    public String name() {
        return "CopyDir";
    }

    @Override
    public String description() {
        return "Recursively copy a directory or file to a destination inside the workspace using pure Java (walkFileTree). "
                + "Never follows symbolic links (symlink subtrees are skipped so circular links cannot loop forever), and "
                + "refuses to overwrite non-empty directories unless overwrite=true. No weird exit-code meanings (unlike robocopy "
                + "where exit code 1 = success). "
                + "PREFERENCE ORDER: on POSIX shells `cp -a` is fine and familiar; use CopyDir when cp/robocopy are unavailable "
                + "(Windows cmd without robocopy, minimal containers), when backing up instance config/data directories before "
                + "modifying them, or whenever predictable exit results and symlink safety matter.";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("source", ToolSupport.prop("string", "Source file or directory (inside workspace)"));
        props.add("dest", ToolSupport.prop("string", "Destination path (inside workspace)"));
        props.add("overwrite", ToolSupport.prop("boolean", "Allow overwriting existing destination files (default false)"));
        return ToolSupport.objectSchema(props, "source", "dest");
    }

    @Override
    public boolean mutates() {
        return true;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String srcRaw = ToolSupport.requireStr(args, "source", new ToolException("source is required"));
        String dstRaw = ToolSupport.requireStr(args, "dest", new ToolException("dest is required"));
        boolean overwrite = ToolSupport.boolOr(args, "overwrite", false);
        Path source = ctx.resolve(srcRaw);
        Path dest = ctx.resolve(dstRaw);
        if (!Files.exists(source)) throw new ToolException("源路径不存在: " + srcRaw);
        if (!AgentAccess.canRead(source)) throw new ToolException("无权读取源路径: " + srcRaw);
        ToolSupport.verifyArchiveOrCopySources(java.util.List.of(source));
        if (dest.startsWith(source) && !source.equals(dest)) {
            throw new ToolException("目标目录位于源目录内部，递归复制会无限嵌套（被拒绝）: " + dstRaw);
        }
        if (!AgentAccess.canWrite(dest)) throw new ToolException("无权写入目标路径: " + dstRaw);
        if (Files.exists(dest)) {
            if (!overwrite) {
                throw new ToolException("目标路径已存在（如需覆盖请设 overwrite=true）: " + dstRaw);
            }
            if (Files.isRegularFile(dest, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                org.hdsl.rescue.core.FileGuard.requireFresh(ctx, dest, dstRaw);
            }
        }
        long[] stats = {0L, 0L}; // files, bytes
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (Files.isSymbolicLink(dir)) return FileVisitResult.SKIP_SUBTREE;
                Files.createDirectories(dest.resolve(source.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (Files.isSymbolicLink(file)) return FileVisitResult.CONTINUE;
                Path target = dest.resolve(source.relativize(file).toString());
                if (!overwrite && Files.exists(target)) {
                    throw new java.nio.file.FileAlreadyExistsException(target.toString());
                }
                if (Files.exists(target)) {
                    try {
                        org.hdsl.rescue.core.FileGuard.requireFresh(ctx, target, target.toString());
                    } catch (ToolException e) {
                        throw new java.io.IOException(e.getMessage(), e);
                    }
                }
                Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
                ctx.afterFileWritten(target);
                org.hdsl.rescue.core.FileGuard.record(ctx, target);
                stats[0]++;
                stats[1] += attrs.size();
                return FileVisitResult.CONTINUE;
            }
        });
        ctx.afterFileWritten(dest);
        return "copied " + stats[0] + " files (" + stats[1] + " bytes) from " + source + " to " + dest
                + "（未跟随符号链接）";
    }
}
