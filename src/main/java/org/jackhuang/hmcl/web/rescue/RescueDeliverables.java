/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.rescue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.hdsl.rescue.core.AgentAccess;
import org.hdsl.rescue.core.PermissionGate;
import org.hdsl.rescue.core.SessionStore;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Pure-Java artifact delivery (`present` tool + durable session events + safe
 * download/preview serving) so a headless rescue agent can hand files back to a
 * browser without Node.js, a desktop shell or a local web server spawned by the model.
 */
final class RescueDeliverables {

    private RescueDeliverables() {
    }

    static final int MAX_FILES_PER_CALL = 8;

    /** Safe canonical file resolved inside the session workspace, or throws. */
    static Path resolveSafeFile(String rawPath, Path workspace) throws ToolException {
        if (rawPath == null || rawPath.isBlank()) throw new ToolException("交付文件路径不能为空");
        Path ws = workspace.toAbsolutePath().normalize();
        Path candidate;
        try {
            candidate = ws.resolve(rawPath.trim()).normalize();
            if (!candidate.startsWith(ws)) throw new ToolException("文件不在当前工作区内: " + rawPath);
            Path wsReal = ws.toRealPath();
            Path real = candidate.toRealPath();
            if (!real.startsWith(wsReal)) {
                throw new ToolException("文件解析后越出当前工作区边界: " + rawPath);
            }
            if (!Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS)) {
                throw new ToolException("目标不是常规文件（目录/设备/链接均不支持交付）: " + rawPath);
            }
            if (PermissionGate.secretMarker(real.toString()) != null || PermissionGate.secretMarker(candidate.toString()) != null) {
                throw new ToolException("出于安全考虑不能交付敏感凭据/密钥类文件: " + rawPath);
            }
            if (!AgentAccess.canRead(real)) {
                throw new ToolException("当前 agent 用户没有该文件的读取权限: " + rawPath);
            }
            return real;
        } catch (ToolException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new ToolException("文件不存在或无法读取: " + rawPath);
        }
    }

    static String mimeOf(Path file) {
        String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        if (name.endsWith(".html") || name.endsWith(".htm")) return "text/html";
        if (name.endsWith(".svg")) return "image/svg+xml";
        if (name.endsWith(".md")) return "text/markdown";
        if (name.endsWith(".json")) return "application/json";
        if (name.endsWith(".js") || name.endsWith(".mjs")) return "text/javascript";
        if (name.endsWith(".css")) return "text/css";
        if (name.endsWith(".csv")) return "text/csv";
        if (name.endsWith(".txt") || name.endsWith(".log")) return "text/plain";
        try {
            String probed = Files.probeContentType(file);
            if (probed != null && !probed.isBlank()) return probed;
        } catch (IOException ignored) {
        }
        return "application/octet-stream";
    }

    static boolean isHtml(Path file) {
        String n = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        return n.endsWith(".html") || n.endsWith(".htm");
    }

    static String toWorkspaceRelative(Path file, Path workspace) throws IOException {
        Path wsReal = workspace.toRealPath();
        return wsReal.relativize(file.toRealPath()).toString().replace('\\', '/');
    }

    /**
     * Creates the `present` tool bound to one session. The callback is invoked
     * after files are validated so the host can append `type="presented"` lines
     * to the session JSONL and broadcast a live event to open browsers.
     */
    static Tool presentTool(String sessionId, Path sessionWorkspace,
                            SessionStore store, Consumer<JsonObject> broadcaster) {
        return new Tool() {
            @Override public String name() { return "present"; }

            @Override public String description() {
                return "Declare one or more finished files as deliverables to hand to the user "
                        + "(HTML pages, images, reports, zip archives, Office docs). The panel runs "
                        + "headless — the user cannot browse your working directory — so after producing "
                        + "files the user needs to view or download, call present once they are final. "
                        + "Files stay at their original path (not copied into model context); the UI "
                        + "shows download cards and sandboxed preview buttons. Use 1-4 important files "
                        + "per call (max " + MAX_FILES_PER_CALL + ").";
            }

            @Override public JsonObject parametersSchema() {
                JsonObject itemProps = new JsonObject();
                itemProps.add("path", prop("string", "工作区内已存在的常规文件路径（相对路径按会话工作区解析）"));
                itemProps.add("description", prop("string", "给用户看的简短说明（这是什么文件、用来做什么）"));
                JsonObject itemSchema = new JsonObject();
                itemSchema.addProperty("type", "object");
                itemSchema.add("properties", itemProps);
                JsonArray itemReq = new JsonArray();
                itemReq.add("path");
                itemSchema.add("required", itemReq);

                JsonObject itemsWrap = new JsonObject();
                itemsWrap.addProperty("type", "array");
                itemsWrap.addProperty("description", "要交付的文件列表，1~" + MAX_FILES_PER_CALL + " 个");
                itemsWrap.add("items", itemSchema);

                // Also accept {path, description} for models that send a single object.
                JsonObject props = new JsonObject();
                props.add("files", itemsWrap);
                props.add("path", prop("string", "单文件交付时的路径（与 files 二选一）"));
                props.add("description", prop("string", "单文件交付时的说明"));

                JsonObject schema = new JsonObject();
                schema.addProperty("type", "object");
                schema.add("properties", props);
                return schema;
            }

            @Override public boolean mutates() { return false; }

            @Override public String execute(JsonObject args, ToolContext ctx) throws Exception {
                if (ctx == null) throw new ToolException("缺少工具执行上下文");
                List<String[]> requested = new ArrayList<>();
                if (args != null && args.has("files") && args.get("files").isJsonArray()) {
                    for (var el : args.getAsJsonArray("files")) {
                        if (!el.isJsonObject()) continue;
                        JsonObject o = el.getAsJsonObject();
                        requested.add(new String[]{str(o, "path"), str(o, "description")});
                    }
                }
                if (requested.isEmpty() && args != null && args.has("path")) {
                    requested.add(new String[]{str(args, "path"), str(args, "description")});
                }
                if (requested.isEmpty()) throw new ToolException("请提供要交付的文件路径（files 数组或 path 字段）");
                if (requested.size() > MAX_FILES_PER_CALL) {
                    throw new ToolException("单次最多交付 " + MAX_FILES_PER_CALL + " 个文件，请分批或先打包成 zip");
                }

                Path ws = ctx.workspace();
                List<JsonObject> delivered = new ArrayList<>();
                for (String[] item : requested) {
                    Path file = resolveSafeFile(item[0], ws);
                    long size = Files.size(file);
                    String rel = toWorkspaceRelative(file, ws);
                    String name = file.getFileName().toString();
                    String description = item[1] == null ? "" : item[1].trim();
                    if (description.length() > 500) description = description.substring(0, 500);
                    long now = System.currentTimeMillis();

                    JsonObject line = new JsonObject();
                    line.addProperty("type", "presented");
                    line.addProperty("path", rel);
                    if (!description.isEmpty()) line.addProperty("description", description);
                    line.addProperty("at", now);
                    try {
                        store.append(sessionId, line);
                    } catch (IOException e) {
                        throw new ToolException("交付记录写入会话文件失败: " + e.getMessage());
                    }

                    JsonObject out = new JsonObject();
                    out.addProperty("path", rel);
                    out.addProperty("name", name);
                    out.addProperty("size", size);
                    out.addProperty("mime", mimeOf(file));
                    if (!description.isEmpty()) out.addProperty("description", description);
                    out.addProperty("isHtml", isHtml(file));
                    String base = "/api/rescue/artifact-file?sessionId="
                            + URLEncoder.encode(sessionId, StandardCharsets.UTF_8)
                            + "&path=" + URLEncoder.encode(rel, StandardCharsets.UTF_8).replace("+", "%20");
                    out.addProperty("downloadUrl", base + "&download=1");
                    out.addProperty("rawUrl", base);
                    delivered.add(out);

                    JsonObject ev = new JsonObject();
                    ev.addProperty("type", "presented");
                    ev.add("file", out.deepCopy());
                    broadcaster.accept(ev);
                }

                JsonObject result = new JsonObject();
                result.addProperty("presented", true);
                result.addProperty("sessionId", sessionId);
                JsonArray arr = new JsonArray();
                delivered.forEach(arr::add);
                result.add("files", arr);
                return result.toString();
            }
        };
    }

    private static JsonObject prop(String type, String desc) {
        JsonObject p = new JsonObject();
        p.addProperty("type", type);
        p.addProperty("description", desc);
        return p;
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    /**
     * Serves `GET /api/rescue/artifact-file?sessionId=&path=[&download=1]`.
     * HTML/SVG are always forced to `attachment` here (never inline `text/html`
     * on the panel's origin); HTML preview in the UI fetches bytes via the
     * authenticated JSON preview endpoint and renders inside a sandboxed iframe.
     */
    static void serveArtifact(jakarta.servlet.http.HttpServletRequest req,
                              jakarta.servlet.http.HttpServletResponse resp,
                              @Nullable String sessionId, @Nullable String relPath,
                              Path sessionWorkspace, boolean asDownload) throws IOException {
        try {
            Path file = resolveSafeFile(relPath == null ? "" : relPath, sessionWorkspace);
            long size = Files.size(file);
            String mime = mimeOf(file);
            boolean inlineSafe = !isHtml(file)
                    && !"image/svg+xml".equals(mime)
                    && !mime.startsWith("text/html");

            long start = 0;
            long length = size;
            int status = 200;
            String rangeHeader = req.getHeader("Range");
            if (rangeHeader != null && rangeHeader.startsWith("bytes=") && size > 0) {
                try {
                    String spec = rangeHeader.substring(6).split(",")[0].trim();
                    String[] parts = spec.split("-");
                    long s = Long.parseLong(parts[0]);
                    long e = parts.length > 1 && !parts[1].isBlank() ? Long.parseLong(parts[1]) : size - 1;
                    if (s >= 0 && s < size && e >= s) {
                        start = s;
                        long end = Math.min(e, size - 1);
                        length = end - start + 1;
                        status = 206;
                        resp.setHeader("Content-Range", "bytes " + start + "-" + end + "/" + size);
                    }
                } catch (NumberFormatException ignored) {
                }
            }

            resp.setStatus(status);
            if (textualMime(mime) && !isHtml(file)) {
                resp.setContentType(mime + "; charset=UTF-8");
            } else {
                resp.setContentType(mime);
            }
            resp.setHeader("X-Content-Type-Options", "nosniff");
            resp.setHeader("Accept-Ranges", "bytes");
            resp.setHeader("Cache-Control", "private, no-store");
            // Never allow a same-origin active document to run scripts from this URL.
            resp.setHeader("Content-Security-Policy", "sandbox; default-src 'none'");
            resp.setContentLengthLong(length);

            String fileName = file.getFileName().toString();
            String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
            String disposition = (asDownload || !inlineSafe) ? "attachment" : "inline";
            resp.setHeader("Content-Disposition", disposition + "; filename*=UTF-8''" + encoded);

            try (InputStream in = Files.newInputStream(file)) {
                long skipped = 0;
                while (skipped < start) {
                    long s = in.skip(start - skipped);
                    if (s <= 0) { if (in.read() < 0) break; s = 1; }
                    skipped += s;
                }
                byte[] buf = new byte[64 * 1024];
                long remaining = length;
                while (remaining > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                    if (n < 0) break;
                    resp.getOutputStream().write(buf, 0, n);
                    remaining -= n;
                }
            }
        } catch (ToolException e) {
            resp.setStatus(400);
            resp.setContentType("application/json;charset=utf-8");
            JsonObject err = new JsonObject();
            err.addProperty("error", e.getMessage());
            resp.getWriter().write(err.toString());
        }
    }

    private static boolean textualMime(String mime) {
        String lower = mime.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("text/") || lower.equals("application/json");
    }

    /** Reads an HTML/text file for the sandboxed browser preview (JSON envelope). */
    static JsonObject readPreviewPayload(@Nullable String relPath, Path sessionWorkspace) throws Exception {
        Path file = resolveSafeFile(relPath == null ? "" : relPath, sessionWorkspace);
        long size = Files.size(file);
        if (size > 4 * 1024 * 1024) throw new ToolException("预览文件过大（超过 4MB），请直接下载到本地查看");
        String content = Files.readString(file, StandardCharsets.UTF_8);
        JsonObject out = new JsonObject();
        out.addProperty("path", toWorkspaceRelative(file, sessionWorkspace));
        out.addProperty("name", file.getFileName().toString());
        out.addProperty("size", size);
        out.addProperty("mime", mimeOf(file));
        out.addProperty("content", content);
        return out;
    }
}
