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

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.hdsl.rescue.core.AgentAccess;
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

/// Pure-Java JSON reader/editor (get / set / remove by dotted key path).
@NotNullByDefault
public final class JsonEditTool implements Tool {

    @Override
    public String name() {
        return "JsonEdit";
    }

    @Override
    public String description() {
        return "Read, set, or remove a value in a JSON file using a dotted path (e.g. server.port, items[0].name), "
                + "implemented in pure Java inside the panel JVM — no python3 / jq / node required. "
                + "PREFERENCE ORDER: when a proper shell AND python3/jq exist AND you are doing multi-step scripting, "
                + "you may use them; on busybox-only containers, minimal Debian/Alpine without python3, Windows, or whenever "
                + "you would otherwise write a python/jq one-liner just to change one JSON field, use this tool FIRST — "
                + "it avoids quoting/encoding bugs, backs up the file, and writes atomically (safe against antivirus brief locks). "
                + "Actions: get (path optional: omit to print whole file), set (value as JSON text; strings need quotes or set valueRaw=true), "
                + "remove. Array append: set with key `list[+]` (or index = current size) adds a value at the end. "
                + "Existing files must have been Read in this session (same freshness rule as Edit).";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("path", ToolSupport.prop("string", "Target JSON file path (inside workspace)"));
        props.add("action", ToolSupport.prop("string", "get | set | remove (default get)"));
        props.add("key", ToolSupport.prop("string",
                "Dotted path to a key, e.g. server.port or list[0].id; list[+] appends; empty = root"));
        props.add("value", ToolSupport.prop("string", "For set: JSON text to store (e.g. 8080, true, {\"a\":1}, or \"text\")"));
        props.add("valueRaw", ToolSupport.prop("boolean", "For set: true = treat value as a plain string without JSON-parsing it"));
        return ToolSupport.objectSchema(props, "path");
    }

    @Override
    public boolean mutates() {
        return true;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String raw = ToolSupport.requireStr(args, "path", new ToolException("path is required"));
        String action = ToolSupport.str(args, "action");
        if (action == null || action.isBlank()) action = "get";
        action = action.trim().toLowerCase(java.util.Locale.ROOT);
        String keyPath = ToolSupport.str(args, "key");
        Path file = ctx.resolve(raw);
        if (!AgentAccess.canRead(file)) {
            throw new ToolException("当前 agent 身份无权读取: " + raw);
        }
        if (!Files.isRegularFile(file)) {
            throw new ToolException("not a regular file: " + raw);
        }
        JsonElement root;
        try {
            root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new ToolException("目标不是合法 JSON（先用 Read 检查格式）: " + e.getMessage());
        }
        List<String> segments = parsePath(keyPath);

        if ("get".equals(action)) {
            JsonElement cur = root;
            for (String seg : segments) {
                cur = descend(cur, seg, false, null);
            }
            if (cur == null) return "NOT FOUND: path " + keyPath + " is absent in " + raw;
            String text = pretty(cur);
            return ToolSupport.bound("value at " + (keyPath.isEmpty() ? "$" : keyPath) + " in " + raw + ":\n" + text, 12000);
        }

        if (!"set".equals(action) && !"remove".equals(action)) {
            throw new ToolException("action 必须是 get / set / remove，收到: " + action);
        }
        if (segments.isEmpty()) {
            throw new ToolException("set/remove 必须提供非空 key（避免误覆盖整个根文件）");
        }
        if (!AgentAccess.canWrite(file)) {
            throw new ToolException("当前 agent 身份无权修改此文件（需要写权限）: " + raw);
        }
        FileGuardAndAccess.checkFresh(ctx, file, raw);
        if ("set".equals(action)) {
            String valueText = ToolSupport.str(args, "value");
            if (valueText == null) throw new ToolException("set 需要 value 参数");
            JsonElement value;
            if (ToolSupport.boolOr(args, "valueRaw", false)) {
                value = new com.google.gson.JsonPrimitive(valueText);
            } else {
                try {
                    value = JsonParser.parseString(valueText);
                } catch (Exception e) {
                    value = new com.google.gson.JsonPrimitive(valueText);
                }
            }
            setAt(root, segments, value);
        } else {
            removeAt(root, segments);
        }
        String updated = pretty(root);
        Path backup = Checkpoints.backup(ctx.workspace(), file);
        try {
            AtomicWrites.writeString(file, updated);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new ToolException("写入被中断");
        }
        FileGuard.record(ctx, file);
        ctx.afterFileWritten(file);
        return action + " ok at " + keyPath + " -> " + file
                + (backup != null ? "\nprevious backed up to " + backup : "")
                + "\n" + ToolSupport.bound(updated, 6000);
    }

    private static List<String> parsePath(@org.jetbrains.annotations.Nullable String path) {
        List<String> out = new ArrayList<>();
        if (path == null || path.isBlank()) return out;
        String cleaned = path.trim().replace("[", ".").replace("]", "");
        for (String part : cleaned.split("\\.")) {
            if (!part.isEmpty()) out.add(part.trim());
        }
        return out;
    }

    private static JsonElement descend(JsonElement cur, String seg, boolean create, @org.jetbrains.annotations.Nullable JsonObject parent) throws ToolException {
        if (cur != null && cur.isJsonObject()) {
            JsonObject o = cur.getAsJsonObject();
            if (!o.has(seg)) {
                if (!create) return null;
                throw new ToolException("中间键不存在: " + seg + "（set 仅自动创建缺失的末端键，请先确认父路径）");
            }
            return o.get(seg);
        }
        if (cur != null && cur.isJsonArray() && seg.matches("\\d+")) {
            int i = Integer.parseInt(seg);
            JsonArray arr = cur.getAsJsonArray();
            if (i >= 0 && i < arr.size()) return arr.get(i);
            if (!create) return null;
            throw new ToolException("数组下标越界: " + i + " (size=" + arr.size() + ")");
        }
        if (cur != null && cur.isJsonArray() && "+".equals(seg)) {
            throw new ToolException("数组追加符号 '+' 只能用在路径末尾（例如 list[+]）");
        }
        throw new ToolException("路径段 '" + seg + "' 无法匹配对象键或数组下标");
    }

    private static void setAt(JsonElement root, List<String> segs, JsonElement value) throws ToolException {
        JsonElement cur = root;
        for (int i = 0; i < segs.size() - 1; i++) {
            cur = descend(cur, segs.get(i), true, null);
        }
        String last = segs.get(segs.size() - 1);
        if (cur.isJsonObject()) {
            cur.getAsJsonObject().add(last, value);
            return;
        }
        if (cur.isJsonArray() && (last.equals("+") || last.matches("\\d+"))) {
            JsonArray arr = cur.getAsJsonArray();
            if (last.equals("+")) {
                arr.add(value);
                return;
            }
            int idx = Integer.parseInt(last);
            if (idx == arr.size()) {
                arr.add(value);
                return;
            }
            if (idx > arr.size()) {
                throw new ToolException("数组下标越界: " + idx + " (size=" + arr.size()
                        + "); 追加一项请用 list[+] 或下标 = size (" + arr.size() + ")");
            }
            arr.set(idx, value);
            return;
        }
        throw new ToolException("末端路径无法写入（父节点既不是对象也不是匹配数字下标的数组）");
    }

    private static void removeAt(JsonElement root, List<String> segs) throws ToolException {
        JsonElement cur = root;
        for (int i = 0; i < segs.size() - 1; i++) {
            cur = descend(cur, segs.get(i), false, null);
        }
        String last = segs.get(segs.size() - 1);
        if (cur.isJsonObject()) {
            cur.getAsJsonObject().remove(last);
            return;
        }
        if (cur.isJsonArray() && last.matches("\\d+")) {
            int idx = Integer.parseInt(last);
            JsonArray arr = cur.getAsJsonArray();
            if (idx >= 0 && idx < arr.size()) arr.remove(idx);
            return;
        }
        throw new ToolException("找不到要删除的路径段: " + last);
    }

    private static String pretty(JsonElement e) {
        return new com.google.gson.GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(e);
    }

    /// 内部小包装：复用 FileGuard 的读前校验与写后记录。
    private static final class FileGuardAndAccess {
        static void checkFresh(ToolContext ctx, Path file, String raw) throws ToolException {
            org.hdsl.rescue.core.FileGuard.requireFresh(ctx, file, raw);
        }
    }
}
