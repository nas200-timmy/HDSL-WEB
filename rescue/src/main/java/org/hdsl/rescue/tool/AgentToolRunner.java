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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.hdsl.rescue.core.DefaultToolContext;
import org.hdsl.rescue.core.FileStamp;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

/// Executes one file tool as the calling process's own uid.
///
/// The panel runs as root in a container while the agent acts as uid 1000.
/// File tools would otherwise run in the root JVM and only *emulate* the
/// agent's permission bits ([org.hdsl.rescue.core.AgentAccess]). The panel
/// spawns this helper through `setpriv` (see `RescueAgentExec` in the web
/// layer), so by the time [#main] starts the process is already uid 1000: the
/// kernel enforces every read and write, and a file it creates belongs to the
/// agent uid from the first byte — the same identity a brand instance has.
///
/// Request (stdin, one JSON object):
/// `{"workspace":"/data","tool":"Write","args":{...},"fileStates":{"/abs/path":{"mtimeMs":1,"size":2,"sha256":"..."}}}`
///
/// Response (stdout, one JSON object):
/// `{"ok":true,"output":"...","fileStates":{...}}` or
/// `{"ok":false,"error":"..."}`.
@NotNullByDefault
public final class AgentToolRunner {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private AgentToolRunner() {
    }

    public static void main(String[] args) throws java.io.IOException {
        String request = new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
        String response = handle(request);
        System.out.print(response);
        System.out.flush();
    }

    /// Runs one tool call and returns the JSON response. Pure apart from the
    /// filesystem access the tool itself performs, so tests can call it without
    /// spawning a JVM.
    ///
    /// @param requestJson the request object
    /// @return the response object serialized as JSON
    public static String handle(String requestJson) {
        JsonObject response = new JsonObject();
        try {
            JsonObject request = JsonParser.parseString(requestJson).getAsJsonObject();
            String workspace = requireString(request, "workspace");
            String toolName = requireString(request, "tool");
            JsonObject args = request.has("args") && request.get("args").isJsonObject()
                    ? request.getAsJsonObject("args") : new JsonObject();
            Tool tool = tool(toolName);
            DefaultToolContext ctx = new DefaultToolContext(Path.of(workspace), () -> false);
            if (request.has("fileStates") && request.get("fileStates").isJsonObject()) {
                JsonObject states = request.getAsJsonObject("fileStates");
                for (String path : states.keySet()) {
                    FileStamp stamp = parseStamp(states.get(path));
                    if (stamp != null) {
                        ctx.recordFileState(Path.of(path), stamp);
                    }
                }
            }
            String output = tool.execute(args, ctx);
            response.addProperty("ok", true);
            response.addProperty("output", output);
            response.add("fileStates", statesJson(ctx.fileStates()));
            if ("Read".equals(toolName)) {
                for (String key : ctx.fileStates().keySet()) {
                    Path p = Path.of(key);
                    int[] r = ctx.lastReadRange(p);
                    if (r != null) {
                        JsonObject range = new JsonObject();
                        range.addProperty("path", key);
                        range.addProperty("from", r[0]);
                        range.addProperty("to", r[1]);
                        response.add("readRange", range);
                    }
                }
            }
        } catch (Exception e) {
            String message = e.getMessage();
            if (message == null || message.isBlank()) {
                message = e.getClass().getSimpleName();
            }
            response.addProperty("ok", false);
            response.addProperty("error", message);
        }
        return GSON.toJson(response);
    }

    /// The file tools a dropped helper is allowed to run. Anything else
    /// (Bash, panel tools, ...) is rejected: those have their own host-side
    /// privilege handling and must not be smuggled through this channel.
    private static Tool tool(String name) throws ToolException {
        return switch (name) {
            case "Read" -> new ReadFileTool();
            case "Write" -> new WriteFileTool();
            case "Edit" -> new EditFileTool();
            case "Glob" -> new GlobTool();
            case "Grep" -> new SearchTool();
            case "Patch" -> new PatchTool();
            case "JsonEdit" -> new JsonEditTool();
            case "Archive" -> new ArchiveTool();
            case "CopyDir" -> new CopyDirTool();
            default -> throw new ToolException("unsupported tool for agent helper: " + name);
        };
    }

    private static String requireString(JsonObject o, String key) throws ToolException {
        JsonElement el = o.get(key);
        if (el == null || !el.isJsonPrimitive() || el.getAsString().isBlank()) {
            throw new ToolException(key + " is required");
        }
        return el.getAsString();
    }

    private static @Nullable FileStamp parseStamp(@Nullable JsonElement el) {
        if (el == null || !el.isJsonObject()) {
            return null;
        }
        JsonObject o = el.getAsJsonObject();
        try {
            long mtime = o.has("mtimeMs") ? o.get("mtimeMs").getAsLong() : 0L;
            long size = o.has("size") ? o.get("size").getAsLong() : 0L;
            String sha = o.has("sha256") && o.get("sha256").isJsonPrimitive()
                    ? o.get("sha256").getAsString() : "";
            return new FileStamp(mtime, size, sha);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static JsonObject statesJson(Map<String, FileStamp> states) {
        JsonObject out = new JsonObject();
        for (Map.Entry<String, FileStamp> entry : states.entrySet()) {
            FileStamp stamp = entry.getValue();
            if (stamp == null) {
                continue;
            }
            JsonObject o = new JsonObject();
            o.addProperty("mtimeMs", stamp.mtimeMs());
            o.addProperty("size", stamp.size());
            o.addProperty("sha256", stamp.sha256());
            out.add(entry.getKey(), o);
        }
        return out;
    }
}
