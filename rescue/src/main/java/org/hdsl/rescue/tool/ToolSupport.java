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
import org.hdsl.rescue.core.PermissionGate;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;

/// Small helpers shared by the file and command tools: JSON Schema builders,
/// argument extraction, and output bounding.
@NotNullByDefault
final class ToolSupport {

    private ToolSupport() {
    }

    /// An object schema with the given property schemas and required names.
    static JsonObject objectSchema(JsonObject properties, String... required) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", properties);
        if (required != null && required.length > 0) {
            com.google.gson.JsonArray req = new com.google.gson.JsonArray();
            for (String name : required) {
                req.add(name);
            }
            schema.add("required", req);
        }
        return schema;
    }

    /// A property schema of one type with a description.
    static JsonObject prop(String type, String description) {
        JsonObject p = new JsonObject();
        p.addProperty("type", type);
        p.addProperty("description", description);
        return p;
    }

    static @Nullable String str(JsonObject args, String key) {
        return args != null && args.has(key) && args.get(key).isJsonPrimitive()
                ? args.get(key).getAsString() : null;
    }

    static String requireStr(JsonObject args, String key, org.hdsl.rescue.core.ToolException missing)
            throws org.hdsl.rescue.core.ToolException {
        String v = str(args, key);
        if (v == null || v.isBlank()) {
            throw missing;
        }
        return v;
    }

    static int intOr(JsonObject args, String key, int fallback) {
        return args != null && args.has(key) && args.get(key).isJsonPrimitive()
                ? args.get(key).getAsInt() : fallback;
    }

    static boolean boolOr(JsonObject args, String key, boolean fallback) {
        return args != null && args.has(key) && args.get(key).isJsonPrimitive()
                ? args.get(key).getAsBoolean() : fallback;
    }

    /// `Archive`/`CopyDir` 源树预检：不只查根路径 `canRead`，而是遍历所有将被读取的
    /// 文件与目录（跳过软链本身），只要任一子项是硬阻断凭据或当前工作身份不可读，
    /// 就在写任何输出前抛 `ToolException` 拒绝整个调用，防止打包父目录绕过单路径硬阻断。
    static void verifyArchiveOrCopySources(List<Path> sources) throws ToolException {
        for (Path source : sources) {
            if (PermissionGate.secretMarker(source.toAbsolutePath().normalize().toString()) != null) {
                throw new ToolException("源路径是受保护的凭据/私有文件，拒绝打包或复制: " + source);
            }
            if (!AgentAccess.canRead(source)) {
                throw new ToolException("当前工作身份无权读取源路径: " + source);
            }
            try {
                Files.walkFileTree(source, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                        if (Files.isSymbolicLink(dir)) return FileVisitResult.SKIP_SUBTREE;
                        if (PermissionGate.secretMarker(dir.toString()) != null) {
                            throw new IOException("目录命中受保护凭据目录标记: " + dir);
                        }
                        if (!AgentAccess.canRead(dir)) {
                            throw new IOException("当前工作身份无权读取目录: " + dir);
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        if (Files.isSymbolicLink(file)) return FileVisitResult.CONTINUE;
                        if (PermissionGate.secretMarker(file.toString()) != null) {
                            throw new IOException("子文件是受保护的凭据/私有文件: " + file);
                        }
                        if (!AgentAccess.canRead(file)) {
                            throw new IOException("当前工作身份无权读取子文件: " + file);
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exc) throws IOException {
                        throw new IOException("无法访问源路径项: " + file + " (" + exc.getMessage() + ")");
                    }
                });
            } catch (IOException e) {
                throw new ToolException("拒绝打包/复制该源路径（含受保护或不可读子项，请指定更具体的源目录）: "
                        + e.getMessage(), e);
            }
        }
    }

    /// Bounds a tool result so a huge file or command output cannot blow up the
    /// context window. Keeps the head and notes the truncation.
    static String bound(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        if (text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars)
                + "\n\n… (output truncated, " + text.length() + " characters total)";
    }

    private static final int HEAD_KEEP_CHARS = 4096;

    /// Keeps the head (4 KiB by default, or one third of small limits) and the tail so the
    /// model still sees the final error summary / exit diagnostics that usually
    /// explain a failure. Fits inside `maxChars` including the omission note.
    static String boundHeadTail(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text == null ? "" : text;
        }
        int head = Math.min(HEAD_KEEP_CHARS, maxChars / 3);
        int tail = Math.max(1, maxChars - head - 72);
        String marker = "\n\n… (middle omitted: "
                + (text.length() - head - tail) + " of " + text.length() + " chars) …\n\n";
        tail = Math.max(1, maxChars - head - marker.length());
        return text.substring(0, head) + marker + text.substring(text.length() - tail);
    }

    record BoundedResult(String preview, @Nullable Path logFile) {
    }

    /// Bounds an already-written output log file and hands it to the model:
    /// keeps 4 KiB head + tail preview, returns the workspace-visible path.
    static BoundedResult boundExistingFile(Path logFile, long byteSize, int maxChars, ToolContext ctx) {
        String preview;
        try {
            if (byteSize <= maxChars) {
                return new BoundedResult(Files.readString(logFile, java.nio.charset.StandardCharsets.UTF_8), null);
            }
            preview = boundHeadTailBytes(logFile, maxChars);
        } catch (Exception e) {
            preview = bound(textFallbackNote(logFile), maxChars);
        }
        try {
            Object wsOwner = Files.getOwner(ctx.workspace());
            if (wsOwner instanceof java.nio.file.attribute.UserPrincipal owner) {
                Files.setOwner(logFile, owner);
            }
            Files.setPosixFilePermissions(logFile, java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-r--"));
        } catch (Exception ignored) {
        }
        ctx.afterFileWritten(logFile);
        return new BoundedResult(preview
                + "\n[full output saved to: " + logFile + " — use Read with offset/limit or Grep to inspect the omitted middle]",
                logFile);
    }

    private static String textFallbackNote(Path p) {
        return "(output saved to " + p + " but preview decoding failed)";
    }

    private static String boundHeadTailBytes(Path file, int maxChars) throws IOException {
        long size = Files.size(file);
        int headBytes = Math.min(HEAD_KEEP_CHARS, maxChars / 3);
        byte[] head = new byte[headBytes];
        byte[] tail = new byte[headBytes];
        try (var in = Files.newInputStream(file)) {
            int off = 0;
            while (off < headBytes) {
                int n = in.read(head, off, headBytes - off);
                if (n < 0) break;
                off += n;
            }
            long skip = Math.max(0, size - headBytes - tail.length);
            long skipped = 0;
            while (skipped < skip) {
                long s = in.skip(skip - skipped);
                if (s <= 0) { if (in.read() < 0) break; s = 1; }
                skipped += s;
            }
            int toff = 0;
            while (toff < tail.length) {
                int n = in.read(tail, toff, tail.length - toff);
                if (n < 0) break;
                toff += n;
            }
        }
        String h = new String(head, java.nio.charset.StandardCharsets.UTF_8);
        String t = new String(tail, java.nio.charset.StandardCharsets.UTF_8);
        return h + "\n\n… (middle omitted from " + size + " byte output) …\n\n" + t;
    }

    /// Bounds a tool output to head + tail and, when truncated, writes the full
    /// text to `<workspace>/.rescue/tool-output/<label>.log` so the model can read
    /// or grep the omitted middle with Read/Grep (both resolve inside workspace).
    /// Failure to write the log degrades gracefully to head+tail truncation.
    static BoundedResult boundWithLog(String text, int maxChars, @Nullable ToolContext ctx, String label) {
        String safe = text == null ? "" : text;
        if (safe.length() <= maxChars) {
            return new BoundedResult(safe, null);
        }
        Path file = writeToolOutputLog(safe, ctx, label);
        String preview = boundHeadTail(safe, maxChars);
        if (file != null) {
            preview += "\n[full output saved to: " + file + " — use Read with offset/limit or Grep to inspect the omitted middle]";
        } else {
            preview += "\n[full output could not be saved to disk; only head and tail are shown]";
        }
        return new BoundedResult(preview, file);
    }

    private static @Nullable Path writeToolOutputLog(String text, @Nullable ToolContext ctx, String label) {
        try {
            Path ws = ctx != null ? ctx.workspace() : Path.of("").toAbsolutePath().normalize();
            Path dir = ws.resolve(".rescue").resolve("tool-output").normalize();
            if (!dir.startsWith(ws)) return null;
            Files.createDirectories(dir);
            String cleanLabel = label == null ? "tool" : label.replaceAll("[^A-Za-z0-9._-]", "_");
            if (cleanLabel.length() > 40) cleanLabel = cleanLabel.substring(0, 40);
            String callPart = ctx != null && ctx.activeCallId() != null
                    ? ctx.activeCallId().replaceAll("[^A-Za-z0-9._-]", "") : "";
            if (callPart.length() > 24) callPart = callPart.substring(0, 24);
            String name = cleanLabel + "-" + System.currentTimeMillis()
                    + "-" + java.util.UUID.randomUUID().toString().substring(0, 8)
                    + (callPart.isEmpty() ? "" : "-" + callPart) + ".log";
            Path file = dir.resolve(name).normalize();
            if (!file.startsWith(dir)) return null;
            Files.writeString(file, text, java.nio.charset.StandardCharsets.UTF_8);
            // Hand ownership to the workspace owner (usually uid 1000 when panel runs as
            // root) and make it group/world readable so dropped-uid Read helpers succeed.
            try {
                Object wsOwner = Files.getOwner(ws);
                if (wsOwner instanceof java.nio.file.attribute.UserPrincipal owner) {
                    Files.setOwner(file, owner);
                }
                Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-r--"));
            } catch (Exception ignored) {
                try {
                    Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
                } catch (Exception ignored2) {
                    // Non-POSIX filesystem: default permissions apply.
                }
            }
            if (ctx != null) {
                ctx.afterFileWritten(file);
            }
            return file.toAbsolutePath().normalize();
        } catch (Exception e) {
            return null;
        }
    }
}
