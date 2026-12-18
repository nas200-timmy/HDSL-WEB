/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The JSONL session store: append, replay, and the torn-tail repair that makes
/// a crash mid-write survivable.
class SessionStoreTest {

    @TempDir
    Path dir;

    @Test
    void createAppendsMetaAndMessagesRoundTrip() throws Exception {
        SessionStore store = new SessionStore(dir);
        String id = store.create("修 Pi 启动", "deepseek-chat", "ask");
        assertNotNull(id);
        store.appendMessage(id, Message.user("看一下为什么起不来"));
        store.appendMessage(id, Message.assistant("我先看下日志", null));
        store.appendMessage(id, Message.toolResult("c1", "read_logs", "error: timeout", true));

        List<Message> history = store.load(id);
        assertEquals(3, history.size());
        assertEquals(Message.Role.USER, history.get(0).role());
        assertEquals("看一下为什么起不来", history.get(0).content());
        assertEquals(Message.Role.TOOL, history.get(2).role());
        assertTrue(history.get(2).isError());
        assertEquals("c1", history.get(2).toolCallId());

        var meta = store.meta(id);
        assertNotNull(meta);
        assertEquals("修 Pi 启动", meta.get("title").getAsString());
        assertEquals("deepseek-chat", meta.get("model").getAsString());
    }

    @Test
    void aTornTailIsTruncatedAndTheSessionStillLoads() throws Exception {
        SessionStore store = new SessionStore(dir);
        String id = store.create("t", "m", "ask");
        store.appendMessage(id, Message.user("第一条"));
        // Simulate a crash mid-write: append a partial JSON line with no newline.
        Files.writeString(store.file(id), "{\"type\":\"message\",\"role\":\"assistant\",\"con",
                StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);

        List<Message> history = store.load(id);
        assertEquals(1, history.size(), "the torn tail must be dropped, not fatal");
        assertEquals("第一条", history.get(0).content());
    }

    @Test
    void toolCallsSurviveTheRoundTrip() throws Exception {
        SessionStore store = new SessionStore(dir);
        String id = store.create("t", "m", "ask");
        ToolCall call = new ToolCall("call_1", "run_command", "{\"command\":\"ls\"}");
        store.appendMessage(id, Message.assistant("", List.of(call)));

        List<Message> history = store.load(id);
        assertEquals(1, history.size());
        assertEquals(1, history.get(0).calls().size());
        assertEquals("run_command", history.get(0).calls().get(0).name());
        assertEquals("{\"command\":\"ls\"}", history.get(0).calls().get(0).argumentsJson());
    }

    @Test
    void missingSessionLoadsEmptyAndMetaIsNull() throws Exception {
        SessionStore store = new SessionStore(dir);
        assertTrue(store.load("absent").isEmpty());
        assertNull(store.meta("absent"));
    }

    /// Compaction drops old messages from the session file; they are appended
    /// to a separate archive so `RecallContext` can read them back. The archive
    /// is append-only, keeps its indexes across compactions, is not listed as a
    /// session of its own, and is removed with the session.
    @Test
    void compactionArchiveRoundTripsAndIsNotASession() throws Exception {
        SessionStore store = new SessionStore(dir);
        String id = store.create("t", "m", "ask");
        store.appendMessage(id, Message.user("当前请求"));
        store.appendArchive(id, Message.user("旧问题"));
        store.appendArchive(id, Message.assistant("旧回答", null));
        store.appendArchive(id, Message.toolResult("c1", "Bash", "旧输出", false));

        List<Message> archive = store.readArchive(id);
        assertEquals(3, archive.size());
        assertEquals("旧问题", archive.get(0).content());
        assertEquals("旧回答", archive.get(1).content());
        assertEquals(Message.Role.TOOL, archive.get(2).role());
        assertEquals("Bash", archive.get(2).name());
        assertEquals("旧输出", archive.get(2).content());

        // Active conversation and session listing do not see the archive.
        assertEquals(1, store.load(id).size());
        assertEquals(List.of(id), store.list());
        assertTrue(Files.exists(store.archiveFile(id)));

        // A second compaction appends and keeps earlier indexes stable.
        store.appendArchive(id, Message.user("第二轮压缩"));
        assertEquals(4, store.readArchive(id).size());
        assertEquals("旧问题", store.readArchive(id).get(0).content());

        assertTrue(store.delete(id));
        assertFalse(Files.exists(store.archiveFile(id)));
        assertTrue(store.readArchive(id).isEmpty());
    }
}
