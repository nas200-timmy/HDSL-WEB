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
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.hdsl.rescue.core.DefaultToolContext;
import org.hdsl.rescue.core.SessionRuntime;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The TodoList tool: the shapes models actually send, and the refusal that
/// keeps a lost list from being silently wiped.
class TodoListToolTest {

    @TempDir
    Path workspace;

    private ToolContext ctx(SessionRuntime runtime) {
        return new DefaultToolContext(workspace, () -> false, runtime);
    }

    private static Tool tool() {
        Tool tool = CommonTools.registry().find("TodoList");
        assertNotNull(tool, "TodoList is part of the common tool set");
        return tool;
    }

    private static JsonObject args(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    @Test
    void writesTheListAndEchoesItBack() throws Exception {
        SessionRuntime runtime = new SessionRuntime();
        String out = tool().execute(args("{\"todos\":["
                + "{\"title\":\"读日志\",\"status\":\"in_progress\"},"
                + "{\"title\":\"写补丁\",\"status\":\"pending\"}]}"), ctx(runtime));
        JsonArray stored = runtime.todos();
        assertEquals(2, stored.size());
        assertEquals("读日志", stored.get(0).getAsJsonObject().get("title").getAsString());
        assertEquals("in_progress", stored.get(0).getAsJsonObject().get("status").getAsString());
        // The echo is what the model checks itself against — it must show the
        // stored list, not a bare JSON dump.
        assertTrue(out.contains("清单 0/2 完成"), out);
        assertTrue(out.contains("1. [in_progress] 读日志"), out);
    }

    /// The status spellings models use: `completed` (the sub-agent vocabulary),
    /// `doing`, and Chinese. A mistyped status must not lose the item.
    @Test
    void normalizesStatusSpellings() throws Exception {
        SessionRuntime runtime = new SessionRuntime();
        tool().execute(args("{\"todos\":["
                + "{\"title\":\"一\",\"status\":\"completed\"},"
                + "{\"title\":\"二\",\"status\":\"doing\"},"
                + "{\"title\":\"三\",\"status\":\"完成\"},"
                + "{\"title\":\"四\",\"status\":\"weird\"}]}"), ctx(runtime));
        JsonArray stored = runtime.todos();
        assertEquals("done", stored.get(0).getAsJsonObject().get("status").getAsString());
        assertEquals("in_progress", stored.get(1).getAsJsonObject().get("status").getAsString());
        assertEquals("done", stored.get(2).getAsJsonObject().get("status").getAsString());
        assertEquals("pending", stored.get(3).getAsJsonObject().get("status").getAsString());
    }

    /// A bare string is accepted as a pending title, and `text`/`content` work
    /// as title aliases.
    @Test
    void acceptsBareStringsAndTitleAliases() throws Exception {
        SessionRuntime runtime = new SessionRuntime();
        tool().execute(args("{\"todos\":[\"只写标题\","
                + "{\"text\":\"别名 text\"},{\"content\":\"别名 content\"}]}"), ctx(runtime));
        JsonArray stored = runtime.todos();
        assertEquals(3, stored.size());
        assertEquals("只写标题", stored.get(0).getAsJsonObject().get("title").getAsString());
        assertEquals("pending", stored.get(0).getAsJsonObject().get("status").getAsString());
        assertEquals("别名 text", stored.get(1).getAsJsonObject().get("title").getAsString());
        assertEquals("别名 content", stored.get(2).getAsJsonObject().get("title").getAsString());
    }

    /// The failure that made this tool look broken: a write whose items carry
    /// no title (whitespace-only, typically after a compaction) used to clear
    /// the list and answer `[]`, so the model retried the same empty write.
    @Test
    void anAllEmptyWriteKeepsThePreviousListInsteadOfWipingIt() throws Exception {
        SessionRuntime runtime = new SessionRuntime();
        tool().execute(args("{\"todos\":[{\"title\":\"保留我\",\"status\":\"in_progress\"}]}"),
                ctx(runtime));
        String out = tool().execute(args("{\"todos\":[{\"title\":\"   \"},{\"status\":\"pending\"},"
                + "{\"title\":\"\\t\"}]}"), ctx(runtime));
        assertEquals(1, runtime.todos().size(), "the previous list must survive an empty write");
        assertTrue(out.startsWith("未写入"), out);
        assertTrue(out.contains("保留我"), out);
    }

    /// A partial write keeps the usable items and says how many were skipped.
    @Test
    void aPartialWriteKeepsUsableItemsAndReportsSkips() throws Exception {
        SessionRuntime runtime = new SessionRuntime();
        String out = tool().execute(args("{\"todos\":[{\"title\":\"可用\"},{\"title\":\"  \"}]}"),
                ctx(runtime));
        assertEquals(1, runtime.todos().size());
        assertTrue(out.contains("跳过 1 项"), out);
        assertTrue(out.contains("可用"), out);
    }

    /// `[]` is the documented way to clear, and an omitted `todos` only reads.
    @Test
    void emptyArrayClearsAndOmittedTodosReads() throws Exception {
        SessionRuntime runtime = new SessionRuntime();
        tool().execute(args("{\"todos\":[{\"title\":\"x\"}]}"), ctx(runtime));
        String read = tool().execute(new JsonObject(), ctx(runtime));
        assertTrue(read.contains("清单 0/1 完成"), read);
        assertEquals(1, runtime.todos().size(), "reading must not change the list");
        String cleared = tool().execute(args("{\"todos\":[]}"), ctx(runtime));
        assertEquals(0, runtime.todos().size());
        assertTrue(cleared.contains("清单为空"), cleared);
    }

    /// The schema tells the model what an item looks like, so it stops inventing
    /// shapes: an array of objects with a required `title` and an enum status.
    @Test
    void schemaDescribesTheItemShape() {
        JsonObject schema = tool().parametersSchema();
        JsonObject todos = schema.getAsJsonObject("properties").getAsJsonObject("todos");
        assertEquals("array", todos.get("type").getAsString());
        JsonObject item = todos.getAsJsonObject("items");
        assertEquals("object", item.get("type").getAsString());
        assertTrue(item.getAsJsonArray("required").toString().contains("title"));
        JsonObject status = item.getAsJsonObject("properties").getAsJsonObject("status");
        assertTrue(status.getAsJsonArray("enum").toString().contains("in_progress"));
    }
}
