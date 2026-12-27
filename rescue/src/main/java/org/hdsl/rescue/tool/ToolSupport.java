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
}
