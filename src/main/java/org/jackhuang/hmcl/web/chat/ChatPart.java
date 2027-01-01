/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.chat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.Nullable;

/// 一条助手消息的有序内容片段（唯一事实源）。`content`/`reasoning` 列只由 parts 派生。
///
/// 类型：
/// - `thinking`：思考段（`text` 为内容，`durationMs` 可选）
/// - `text`：正文段（`text` 为 Markdown 正文，一段消息可有多个按顺序交错的 text 段）
/// - `tool`：自包含工具段（`name`/`arguments`/`content`=输出/`status`），调用与结果不再拆成两段
/// - `notice`：轻量提示行（如模型尝试输出文本伪工具调用、未执行）
public record ChatPart(
        String type,
        String id,
        String text,
        String name,
        String arguments,
        String content,
        @Nullable String status,
        @Nullable Long durationMs,
        @Nullable Integer hits,
        @Nullable JsonArray sources) {

    public ChatPart {
        type = type == null ? "text" : type;
        id = id == null ? "" : id;
        text = text == null ? "" : text;
        name = name == null ? "" : name;
        arguments = arguments == null ? "" : arguments;
        content = content == null ? "" : content;
        sources = sources == null ? null : sources.deepCopy();
    }

    public static ChatPart thinking(String id, String text, @Nullable Long durationMs) {
        return new ChatPart("thinking", id, text, "", "", "", null, durationMs, null, null);
    }

    public static ChatPart text(String id, String text) {
        return new ChatPart("text", id, text, "", "", "", null, null, null, null);
    }

    public static ChatPart tool(String id, String name, String arguments) {
        return new ChatPart("tool", id, "", name, arguments, "", "running", null, null, null);
    }

    public static ChatPart notice(String id, String kind, String text) {
        return new ChatPart("notice", id, text, kind, "", "", null, null, null, null);
    }

    public ChatPart withText(String newText) {
        return new ChatPart(type, id, newText, name, arguments, content, status, durationMs, hits, sources);
    }

    public ChatPart withDuration(Long newDurationMs) {
        return new ChatPart(type, id, text, name, arguments, content, status, newDurationMs, hits, sources);
    }

    public ChatPart withTool(String newContent, @Nullable String newStatus, @Nullable Integer newHits,
                             @Nullable JsonArray newSources) {
        return new ChatPart(type, id, text, name, arguments, newContent, newStatus, durationMs, newHits, newSources);
    }

    public ChatPart withStatus(@Nullable String newStatus) {
        return new ChatPart(type, id, text, name, arguments, content, newStatus, durationMs, hits, sources);
    }

    public JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        if (!id.isEmpty()) o.addProperty("id", id);
        switch (type) {
            case "thinking" -> {
                o.addProperty("text", text);
                if (durationMs != null) o.addProperty("durationMs", durationMs);
            }
            case "tool" -> {
                o.addProperty("name", name);
                o.addProperty("arguments", arguments);
                o.addProperty("content", content);
                if (status != null) o.addProperty("status", status);
                if (durationMs != null) o.addProperty("durationMs", durationMs);
                if (hits != null) o.addProperty("hits", hits);
                if (sources != null) o.add("sources", sources.deepCopy());
            }
            case "notice" -> {
                if (!name.isEmpty()) o.addProperty("kind", name);
                o.addProperty("text", text);
            }
            default -> o.addProperty("text", text);
        }
        return o;
    }

    public static ChatPart fromJson(JsonObject o) {
        String type = o.has("type") && !o.get("type").isJsonNull() ? o.get("type").getAsString() : "text";
        String id = str(o, "id");
        String text = str(o, "text");
        String name = str(o, "name");
        String arguments = str(o, "arguments");
        String content = str(o, "content");
        String status = o.has("status") && o.get("status").isJsonPrimitive() ? o.get("status").getAsString() : null;
        Long durationMs = numOrNull(o, "durationMs");
        Integer hits = o.has("hits") && o.get("hits").isJsonPrimitive() ? o.get("hits").getAsInt() : null;
        JsonArray sources = o.has("sources") && o.get("sources").isJsonArray()
                ? o.getAsJsonArray("sources").deepCopy() : null;
        return new ChatPart(type, id, text, name, arguments, content, status, durationMs, hits, sources);
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    private static Long numOrNull(JsonObject o, String key) {
        if (!o.has(key) || o.get(key).isJsonNull() || !o.get(key).isJsonPrimitive()) return null;
        try {
            return o.get(key).getAsLong();
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
