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
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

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
