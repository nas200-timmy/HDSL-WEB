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
import org.hdsl.rescue.core.DiffUtil;
import org.hdsl.rescue.core.RootAccess;
import org.hdsl.rescue.core.RootBackups;
import org.hdsl.rescue.core.RootPolicy;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/// `cat` and write with the panel's own identity (`root_file`), for files the
/// ordinary uid-1000 tools cannot touch.
///
/// Only registered when the panel runs as root ([RootAccess]). Reads print
/// line-numbered UTF-8 text (with offset/limit) or a directory listing; writes
/// back up the previous content under `<workspace>/.rescue/root-backups/` and
/// replace the file atomically while keeping its mode and owner. Every path is
/// absolute and passes [RootPolicy#pathBlockReason]: secrets, `/proc`, `/sys`,
/// `/dev` and the panel's own running jar stay unreachable even as root.
@NotNullByDefault
public final class RootFileTool implements Tool {

    private static final int MAX_CHARS = 20000;
    private static final long MAX_READ_BYTES = 8L * 1024 * 1024;
    private static final int MAX_DIFF_CHARS = 12000;

    private final boolean forceRoot;

    public RootFileTool() {
        this(RootAccess.isRoot());
    }

    /// Test seam: lets a unit test drive the tool as if the panel were root
    /// (or not) without running the test JVM as root.
    RootFileTool(boolean forceRoot) {
        this.forceRoot = forceRoot;
    }

    @Override
    public String name() {
        return "root_file";
    }

    @Override
    public String description() {
        return "Read (cat) or write files with the panel's own root identity — use only for paths the ordinary "
                + "Read/Write/Edit tools cannot access (e.g. root-owned /etc configs or /usr/local). "
                + "Requires the panel to run as root; paths must be absolute. "
                + "Actions: read (path, optional offset/limit; line-numbered UTF-8 text, or directory listing); "
                + "write (path, content, mode=overwrite|append, createDirs; backs up the previous file and "
                + "replaces atomically keeping mode/owner; returns a diff); stat (path: type, mode, owner, size); "
                + "list_backups; restore (backup name — puts the saved file back). "
                + "Secrets, /proc, /sys, /dev and the panel's running jar are always blocked. "
                + "Writes need the 'root:system' developer scope and approval (in non-auto modes).";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("action", ToolSupport.prop("string", "read | write | stat | list_backups | restore"));
        props.add("path", ToolSupport.prop("string", "Absolute file path (required for read/write/stat)"));
        props.add("content", ToolSupport.prop("string", "Text to write (for write)"));
        props.add("mode", ToolSupport.prop("string", "overwrite (default) or append (for write)"));
        props.add("createDirs", ToolSupport.prop("boolean", "Create missing parent directories (for write, default false)"));
        props.add("offset", ToolSupport.prop("integer", "1-based starting line (for read)"));
        props.add("limit", ToolSupport.prop("integer", "Maximum lines to return (for read)"));
        props.add("backup", ToolSupport.prop("string", "Backup name (for restore, see list_backups)"));
        return ToolSupport.objectSchema(props, "action");
    }

    @Override
    public boolean mutates() {
        return true;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        RootAccess.requireRoot(forceRoot);
        String action = ToolSupport.requireStr(args, "action",
                new ToolException("action is required (read/write/stat/list_backups/restore)"))
                .trim().toLowerCase(java.util.Locale.ROOT);
        Path panelJar = panelJar();
        return switch (action) {
            case "read" -> read(args, panelJar);
            case "write" -> write(args, ctx, panelJar);
            case "stat" -> stat(args, panelJar);
            case "list_backups" -> listBackups(ctx);
            case "restore" -> restore(args, ctx, panelJar);
            default -> throw new ToolException("unknown action '" + action
                    + "' (supported: read, write, stat, list_backups, restore)");
        };
    }

    // ------------------------------------------------------------ actions

    private String read(JsonObject args, @Nullable Path panelJar) throws ToolException {
        String raw = ToolSupport.requireStr(args, "path", new ToolException("path is required"));
        String block = RootPolicy.pathBlockReason(raw, false, panelJar);
        if (block != null) {
            throw new ToolException(block);
        }
        Path file;
        try {
            file = Path.of(raw).normalize();
        } catch (RuntimeException e) {
            throw new ToolException("invalid path: " + raw);
        }
        if (!Files.exists(file)) {
            throw new ToolException("file not found: " + raw);
        }
        if (Files.isDirectory(file)) {
            return listDirectory(file);
        }
        if (!Files.isRegularFile(file)) {
            throw new ToolException("not a regular file or directory: " + raw);
        }
        try {
            long size = Files.size(file);
            if (size > MAX_READ_BYTES) {
                throw new ToolException("file is too large to read directly (" + size
                        + " bytes > " + MAX_READ_BYTES + "); use Bash head/tail/sed for a range");
            }
            byte[] bytes = Files.readAllBytes(file);
            String decoded;
            try {
                decoded = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes)).toString();
            } catch (CharacterCodingException e) {
                throw new ToolException("binary file (not valid UTF-8 text): " + raw
                        + " — root_file reads text only");
            }
            if (decoded.indexOf('\u0000') >= 0) {
                throw new ToolException("binary file (contains NUL bytes): " + raw
                        + " — root_file reads text only");
            }
            List<String> lines = decoded.lines().toList();
            int offset = Math.max(1, ToolSupport.intOr(args, "offset", 1));
            int limit = Math.max(1, Math.min(2000, ToolSupport.intOr(args, "limit", 400)));
            int from = Math.min(offset - 1, lines.size());
            int to = Math.min(from + limit, lines.size());
            StringBuilder out = new StringBuilder();
            out.append("path: ").append(file).append(" (lines ").append(from + 1).append('-').append(to)
                    .append(" of ").append(lines.size()).append(", uid ").append(uid(file))
                    .append(", mode ").append(mode(file)).append(")\n");
            for (int i = from; i < to; i++) {
                out.append(i + 1).append('\t').append(lines.get(i)).append('\n');
            }
            if (to < lines.size()) {
                out.append("… (").append(lines.size() - to).append(" more lines; continue with offset=")
                        .append(to + 1).append(")\n");
            }
            return ToolSupport.bound(out.toString(), MAX_CHARS);
        } catch (IOException e) {
            throw new ToolException("could not read " + raw + ": " + e.getMessage(), e);
        }
    }

    private String listDirectory(Path dir) throws ToolException {
        try (var stream = Files.list(dir)) {
            List<Path> entries = new ArrayList<>(stream.toList());
            entries.sort(Comparator.comparing(p -> p.getFileName().toString()));
            StringBuilder out = new StringBuilder();
            out.append("directory: ").append(dir).append(" (").append(entries.size()).append(" entries, uid ")
                    .append(uid(dir)).append(", mode ").append(mode(dir)).append(")\n");
            int shown = 0;
            for (Path p : entries) {
                if (shown++ >= 200) {
                    out.append("… (truncated at 200 entries)\n");
                    break;
                }
                String type = Files.isSymbolicLink(p) ? "l" : Files.isDirectory(p) ? "d" : "f";
                String extra = "";
                if (Files.isSymbolicLink(p)) {
                    try {
                        extra = " -> " + Files.readSymbolicLink(p);
                    } catch (IOException ignored) {
                    }
                }
                out.append(type).append(' ').append(mode(p)).append(' ')
                        .append(uid(p)).append(':').append(gid(p)).append(' ')
                        .append(p.getFileName()).append(extra).append('\n');
            }
            return ToolSupport.bound(out.toString(), MAX_CHARS);
        } catch (IOException e) {
            throw new ToolException("could not list " + dir + ": " + e.getMessage(), e);
        }
    }

    private String write(JsonObject args, ToolContext ctx, @Nullable Path panelJar) throws ToolException {
        String raw = ToolSupport.requireStr(args, "path", new ToolException("path is required"));
        String content = ToolSupport.str(args, "content");
        if (content == null) {
            throw new ToolException("content is required");
        }
        if (content.length() > 4 * 1024 * 1024) {
            throw new ToolException("content is too large (> 4 MB); use Bash or a heredoc script instead");
        }
        String block = RootPolicy.pathBlockReason(raw, true, panelJar);
        if (block != null) {
            throw new ToolException(block);
        }
        String modeArg = ToolSupport.str(args, "mode");
        boolean append = "append".equalsIgnoreCase(modeArg);
        boolean createDirs = ToolSupport.boolOr(args, "createDirs", false);
        Path target;
        try {
            target = resolveTarget(raw);
        } catch (IOException e) {
            throw new ToolException("could not resolve " + raw + ": " + e.getMessage(), e);
        }
        if (!target.toString().equals(Path.of(raw).normalize().toString())) {
            String realBlock = RootPolicy.pathBlockReason(target.toString(), true, panelJar);
            if (realBlock != null) {
                throw new ToolException(realBlock);
            }
        }
        if (Files.isDirectory(target)) {
            throw new ToolException("target is a directory: " + raw);
        }
        Path parent = target.getParent();
        if (parent == null) {
            throw new ToolException("target has no parent directory: " + raw);
        }
        if (!Files.isDirectory(parent)) {
            if (!createDirs) {
                throw new ToolException("parent directory does not exist: " + parent
                        + " (pass createDirs=true to create it)");
            }
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw new ToolException("could not create parent directory " + parent + ": " + e.getMessage(), e);
            }
        }
        boolean existed = Files.exists(target);
        String backup = null;
        String oldText = null;
        String oldMode = null;
        int oldUid = -1;
        int oldGid = -1;
        if (existed) {
            if (!Files.isRegularFile(target)) {
                throw new ToolException("not a regular file: " + raw);
            }
            backup = RootBackups.backup(ctx.workspace(), target);
            try {
                if (Files.size(target) <= 2L * 1024 * 1024) {
                    oldText = Files.readString(target, StandardCharsets.UTF_8);
                }
            } catch (IOException | RuntimeException ignored) {
                // Binary or unreadable: skip the diff.
            }
            PosixFileAttributes attrs = null;
            try {
                attrs = Files.readAttributes(target, PosixFileAttributes.class);
                oldMode = PosixFilePermissions.toString(attrs.permissions());
                oldUid = uid(target);
                oldGid = gid(target);
            } catch (IOException | RuntimeException ignored) {
            }
        }
        try {
            if (append) {
                Files.writeString(target, content, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } else {
                String newMode = oldMode == null ? "rw-r--r--" : oldMode;
                RootBackups.writeAtomically(target, content.getBytes(StandardCharsets.UTF_8),
                        newMode, oldUid, oldGid);
            }
        } catch (IOException e) {
            throw new ToolException("could not write " + raw + ": " + e.getMessage(), e);
        }
        long size;
        try {
            size = Files.size(target);
        } catch (IOException e) {
            size = content.getBytes(StandardCharsets.UTF_8).length;
        }
        StringBuilder out = new StringBuilder();
        out.append(existed ? (append ? "appended " : "wrote ") : "created ")
                .append(size).append(" bytes at ").append(target);
        if (backup != null) {
            out.append(" (backup: ").append(backup).append(')');
        }
        if (!append && oldText != null) {
            String newText = content;
            String diff = DiffUtil.unified(raw, oldText, newText);
            if (!diff.isBlank()) {
                out.append('\n').append(ToolSupport.bound(diff, MAX_DIFF_CHARS));
            }
        }
        return out.toString();
    }

    private String stat(JsonObject args, @Nullable Path panelJar) throws ToolException {
        String raw = ToolSupport.requireStr(args, "path", new ToolException("path is required"));
        String block = RootPolicy.pathBlockReason(raw, false, panelJar);
        if (block != null) {
            throw new ToolException(block);
        }
        Path path;
        try {
            path = Path.of(raw).normalize();
        } catch (RuntimeException e) {
            throw new ToolException("invalid path: " + raw);
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new ToolException("path not found: " + raw);
        }
        StringBuilder out = new StringBuilder();
        out.append("path: ").append(path).append('\n');
        try {
            if (Files.isSymbolicLink(path)) {
                Path link = Files.readSymbolicLink(path);
                out.append("type: symlink -> ").append(link).append('\n');
                if (Files.exists(path)) {
                    Path real = path.toRealPath();
                    out.append("real: ").append(real).append('\n');
                    PosixFileAttributes attrs = Files.readAttributes(real, PosixFileAttributes.class);
                    out.append("target type: ").append(attrs.isDirectory() ? "directory" : "file").append('\n');
                    out.append("target size: ").append(attrs.size()).append(" bytes\n");
                    out.append("target mode: ").append(PosixFilePermissions.toString(attrs.permissions()))
                            .append(" (uid ").append(uid(real)).append(", gid ").append(gid(real)).append(")\n");
                }
            } else {
                PosixFileAttributes attrs = Files.readAttributes(path, PosixFileAttributes.class);
                out.append("type: ").append(attrs.isDirectory() ? "directory" : "file").append('\n');
                out.append("size: ").append(attrs.size()).append(" bytes\n");
                out.append("mode: ").append(PosixFilePermissions.toString(attrs.permissions()))
                        .append(" (uid ").append(uid(path)).append(", gid ").append(gid(path)).append(")\n");
                out.append("modified: ").append(attrs.lastModifiedTime()).append('\n');
            }
        } catch (IOException e) {
            throw new ToolException("could not stat " + raw + ": " + e.getMessage(), e);
        }
        return out.toString().stripTrailing();
    }

    private String listBackups(ToolContext ctx) {
        List<RootBackups.Entry> entries = RootBackups.list(ctx.workspace());
        if (entries.isEmpty()) {
            return "没有 root 文件备份（写入 root 文件时会自动备份到 " + ctx.workspace().resolve(RootBackups.DIR) + "）";
        }
        StringBuilder out = new StringBuilder();
        out.append("root 文件备份（").append(entries.size()).append(" 个，最新在前）:\n");
        for (RootBackups.Entry e : entries) {
            out.append("  ").append(e.backupName()).append("  ").append(e.size()).append(" bytes  ")
                    .append(e.originalPath()).append('\n');
        }
        return ToolSupport.bound(out.toString(), 12000);
    }

    private String restore(JsonObject args, ToolContext ctx, @Nullable Path panelJar) throws ToolException {
        String backup = ToolSupport.requireStr(args, "backup", new ToolException("backup is required"));
        RootBackups.Entry entry = RootBackups.entry(ctx.workspace(), backup);
        if (entry == null) {
            throw new ToolException("backup not found: " + backup + " (call list_backups to see available names)");
        }
        String block = RootPolicy.pathBlockReason(entry.originalPath(), true, panelJar);
        if (block != null) {
            throw new ToolException(block);
        }
        Path target;
        try {
            target = Path.of(entry.originalPath()).normalize();
        } catch (RuntimeException e) {
            throw new ToolException("invalid original path in backup metadata: " + entry.originalPath());
        }
        try {
            byte[] content = RootBackups.read(ctx.workspace(), backup);
            // Back up the current file first so the restore itself can be undone.
            if (Files.isRegularFile(target)) {
                RootBackups.backup(ctx.workspace(), target);
            }
            RootBackups.writeAtomically(target, content, entry.mode(), entry.uid(), entry.gid());
        } catch (IOException e) {
            throw new ToolException("could not restore " + entry.originalPath() + ": " + e.getMessage(), e);
        }
        return "restored " + target + " from backup " + backup
                + " (" + contentLength(target) + " bytes)";
    }

    // ------------------------------------------------------------ helpers

    /// Resolves the path a write would actually touch: the real target when the
    /// file exists, otherwise the nearest existing ancestor resolved through
    /// symlinks with the remaining names appended.
    private static Path resolveTarget(String raw) throws IOException {
        Path normalized = Path.of(raw).normalize();
        if (Files.exists(normalized)) {
            return normalized.toRealPath();
        }
        List<Path> tail = new ArrayList<>();
        Path current = normalized;
        while (current != null && !Files.exists(current)) {
            Path name = current.getFileName();
            if (name == null) {
                break;
            }
            tail.add(0, name);
            current = current.getParent();
        }
        Path base = current == null ? normalized.getRoot() : current.toRealPath();
        if (base == null) {
            return normalized;
        }
        Path result = base;
        for (Path name : tail) {
            result = result.resolve(name);
        }
        return result;
    }

    private static @Nullable Path panelJar() {
        try {
            Path location = Path.of(RootFileTool.class.getProtectionDomain().getCodeSource()
                    .getLocation().toURI()).toAbsolutePath().normalize();
            return location.getFileName() != null && location.getFileName().toString().endsWith(".jar")
                    ? location : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String mode(Path path) {
        try {
            return PosixFilePermissions.toString(Files.getPosixFilePermissions(path));
        } catch (IOException | RuntimeException e) {
            return "?";
        }
    }

    private static int uid(Path path) {
        try {
            Object value = Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS);
            return value instanceof Integer i ? i : -1;
        } catch (IOException | RuntimeException e) {
            return -1;
        }
    }

    private static int gid(Path path) {
        try {
            Object value = Files.getAttribute(path, "unix:gid", LinkOption.NOFOLLOW_LINKS);
            return value instanceof Integer i ? i : -1;
        } catch (IOException | RuntimeException e) {
            return -1;
        }
    }

    private static String contentLength(Path file) {
        try {
            return String.valueOf(Files.size(file));
        } catch (IOException e) {
            return "?";
        }
    }
}
