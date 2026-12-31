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
    /// Head and tail are cut on line boundaries when newlines exist, and the
    /// note names the omitted line range so the model can Read at the exact
    /// offset instead of guessing where the middle starts.
    static String boundHeadTail(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text == null ? "" : text;
        }
        int head = Math.min(HEAD_KEEP_CHARS, maxChars / 3);
        int headCut = head;
        int nl = text.lastIndexOf('\n', head - 1);
        if (nl >= 0) {
            headCut = nl + 1;
        }
        int tailBudget = Math.max(1, maxChars - headCut - 220);
        int tailStart = Math.max(headCut, text.length() - tailBudget);
        if (tailStart < text.length()) {
            int nlTail = text.indexOf('\n', tailStart);
            if (nlTail >= 0 && nlTail + 1 < text.length()) {
                tailStart = nlTail + 1;
            }
        }
        int omittedChars = Math.max(0, tailStart - headCut);
        long nlBeforeHead = countNewlines(text, 0, headCut);
        long nlOmitted = countNewlines(text, headCut, tailStart);
        String marker;
        if (nlOmitted > 0) {
            long omittedFrom = nlBeforeHead + 1;
            long omittedTo = nlBeforeHead + nlOmitted;
            marker = "\n\n… (middle omitted: lines " + omittedFrom + "-" + omittedTo
                    + ", " + omittedChars + " of " + text.length()
                    + " chars; Read offset=" + omittedFrom + " or Grep to inspect the middle) …\n\n";
        } else {
            marker = "\n\n… (middle omitted: " + omittedChars + " of " + text.length() + " chars) …\n\n";
        }
        String result = text.substring(0, headCut) + marker + text.substring(tailStart);
        if (result.length() > maxChars) {
            result = result.substring(0, maxChars);
        }
        return result;
    }

    private static long countNewlines(CharSequence text, int from, int to) {
        long count = 0;
        for (int i = Math.max(0, from); i < Math.min(to, text.length()); i++) {
            if (text.charAt(i) == '\n') {
                count++;
            }
        }
        return count;
    }

    private static long countNewlines(Path file, long from, long to) {
        if (to <= from) {
            return 0;
        }
        long count = 0;
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(file)) {
            channel.position(from);
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(8192);
            long remaining = to - from;
            while (remaining > 0) {
                buffer.clear();
                buffer.limit((int) Math.min(buffer.capacity(), remaining));
                int n = channel.read(buffer);
                if (n <= 0) {
                    break;
                }
                buffer.flip();
                for (int i = 0; i < n; i++) {
                    if (buffer.get(i) == '\n') {
                        count++;
                    }
                }
                remaining -= n;
            }
        } catch (IOException ignored) {
            // Best effort: callers fall back to the char-only marker.
            return -1;
        }
        return count;
    }

    record BoundedResult(String preview, @Nullable Path logFile) {
    }

    /// Bounds an already-written output log file and hands it to the model:
    /// keeps 4 KiB head + tail preview, returns the workspace-visible path.
    static BoundedResult boundExistingFile(Path logFile, long byteSize, int maxChars, ToolContext ctx) {
        String preview;
        try {
            if (byteSize <= maxChars) {
                return new BoundedResult(readOutputLog(logFile), null);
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

    /// Decodes subprocess/task output logs leniently (U+FFFD on undecodable bytes).
    /// `Files.readString` uses REPORT semantics and throws MalformedInputException
    /// when `cut`/`head -c` slices a UTF-8 character in half. Log/output preview
    /// paths must never fail on a sliced byte, while file-editing tools keep strict
    /// decoding so non-UTF-8 bytes are never rewritten as U+FFFD.
    static String readOutputLog(Path logFile) throws IOException {
        byte[] bytes = Files.readAllBytes(logFile);
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static String boundHeadTailBytes(Path file, int maxChars) throws IOException {
        long size = Files.size(file);
        int headBytes = Math.min(HEAD_KEEP_CHARS, maxChars / 3);
        byte[] head = new byte[headBytes];
        int headLen = 0;
        try (var in = Files.newInputStream(file)) {
            int off = 0;
            while (off < headBytes) {
                int n = in.read(head, off, headBytes - off);
                if (n < 0) break;
                off += n;
            }
            headLen = off;
        }
        // Cut the head at the last newline without crossing a multi-byte char.
        int lastNl = -1;
        for (int i = headLen - 1; i >= 0; i--) {
            if (head[i] == '\n') { lastNl = i; break; }
        }
        if (lastNl >= 0) {
            headLen = lastNl + 1;
        }
        int tailBudget = (int) Math.max(1, Math.min(
                Math.max(1, size - headLen), Math.max(1, maxChars - headLen - 220)));
        byte[] tail = new byte[tailBudget];
        long tailStart = Math.max(headLen, size - tailBudget);
        int tailLen = 0;
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(file)) {
            ch.position(tailStart);
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(tail);
            while (buf.hasRemaining()) {
                if (ch.read(buf) < 0) break;
            }
            tailLen = buf.position();
        }
        // Start the tail at a line boundary so the marker's line range is exact.
        int firstNl = -1;
        for (int i = 0; i < tailLen; i++) {
            if (tail[i] == '\n') { firstNl = i; break; }
        }
        if (firstNl >= 0 && tailStart + firstNl + 1 < size) {
            tailStart += firstNl + 1;
            // Re-read only the new tail chunk.
            int newLen = (int) (size - tailStart);
            tail = new byte[newLen];
            try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(file)) {
                ch.position(tailStart);
                java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(tail);
                while (buf.hasRemaining()) {
                    if (ch.read(buf) < 0) break;
                }
                tailLen = buf.position();
            }
        }
        String h = new String(head, 0, headLen, java.nio.charset.StandardCharsets.UTF_8);
        String t = new String(tail, 0, tailLen, java.nio.charset.StandardCharsets.UTF_8);
        long nlBeforeHead = countNewlines(file, 0, headLen);
        long nlOmitted = countNewlines(file, headLen, tailStart);
        if (nlBeforeHead >= 0 && nlOmitted > 0) {
            long omittedFrom = nlBeforeHead + 1;
            long omittedTo = nlBeforeHead + nlOmitted;
            return h + "\n\n… (middle omitted: lines " + omittedFrom + "-" + omittedTo
                    + ", " + (tailStart - headLen) + " of " + size
                    + " bytes; Read offset=" + omittedFrom + " or Grep to inspect the middle) …\n\n" + t;
        }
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
