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
    void serverAttributedOriginSurvivesTheRoundTripAndNormalMessagesStayUnmarked() throws Exception {
        SessionStore store = new SessionStore(dir);
        String id = store.create("t", "m", "ask");
        store.appendMessage(id, Message.user("[外部无头调用]\n正文", null, null, "external_headless"));
        store.appendMessage(id, Message.user("普通用户消息"));

        List<Message> history = store.load(id);
        assertEquals(2, history.size());
        assertEquals("external_headless", history.get(0).origin());
        assertNull(history.get(1).origin());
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

    /// The model's thinking text persists with the assistant message so a
    /// reopened session can show it for review.
    @Test
    void thinkingTextSurvivesTheRoundTrip() throws Exception {
        SessionStore store = new SessionStore(dir);
        String id = store.create("t", "m", "ask");
        store.appendMessage(id, Message.assistant("答案", null, "先看日志，再修配置"));
        // 只含思考、还没有正文/工具调用的中间步骤也要保留。
        store.appendMessage(id, Message.assistant("", null, "只有思考"));

        List<Message> history = store.load(id);
        assertEquals(2, history.size());
        assertEquals("先看日志，再修配置", history.get(0).thinking());
        assertEquals("答案", history.get(0).content());
        assertEquals("只有思考", history.get(1).thinking());
        assertEquals("", history.get(1).content());
    }

    /// Old session files have no thinking field: loading them yields null, not
    /// an error, and writing them back omits the field.
    @Test
    void legacyMessagesWithoutThinkingLoadAsNull() throws Exception {
        SessionStore store = new SessionStore(dir);
        String id = store.create("t", "m", "ask");
        Files.writeString(store.file(id),
                "{\"type\":\"message\",\"role\":\"assistant\",\"content\":\"旧回答\"}\n",
                StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
        List<Message> history = store.load(id);
        assertEquals(1, history.size());
        assertEquals("旧回答", history.get(0).content());
        assertNull(history.get(0).thinking());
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

    /// Attachment messages persist metadata only: no data URLs, no extracted
    /// text in the JSONL (the rescue service rehydrates both from the
    /// attachment store), so large base64 payloads and documents stay out of
    /// the session file.
    @Test
    void attachmentMessagesArePersistedAsMetadataOnly() throws Exception {
        SessionStore store = new SessionStore(dir);
        String id = store.create("t", "m", "ask");
        Message.Attachment image = new Message.Attachment("att-1", "shot.png", "image/png", "image", 12345);
        Message.Attachment doc = new Message.Attachment("att-2", "report.pdf", "application/pdf",
                "document", 99999, "抽取出来的正文内容");
        store.appendMessage(id, Message.user("看下这两个",
                List.of("data:image/png;base64,AAAA"), List.of(image, doc)));

        String raw = Files.readString(store.file(id), StandardCharsets.UTF_8);
        assertFalse(raw.contains("data:image/png"), "image data URL must not be persisted: " + raw);
        assertFalse(raw.contains("抽取出来的正文内容"), "extracted text must not be persisted: " + raw);
        assertTrue(raw.contains("\"attachments\""), raw);
        assertTrue(raw.contains("report.pdf"), raw);

        List<Message> loaded = store.load(id);
        assertEquals(1, loaded.size());
        Message m = loaded.get(0);
        assertEquals(null, m.images(), "images are rebuilt from the attachment store on load");
        assertEquals(2, m.attachments().size());
        assertEquals("att-1", m.attachments().get(0).id());
        assertEquals("image", m.attachments().get(0).kind());
        assertEquals("report.pdf", m.attachments().get(1).name());
        assertEquals("document", m.attachments().get(1).kind());
        assertEquals(99999L, m.attachments().get(1).size());
        assertEquals(null, m.attachments().get(1).text(), "text is filled in memory later");
    }

    /// A legacy message without attachments still round-trips its inline
    /// images as before.
    @Test
    void legacyMessagesKeepTheirInlineImages() throws Exception {
        SessionStore store = new SessionStore(dir);
        String id = store.create("t", "m", "ask");
        store.appendMessage(id, Message.user("旧图片", List.of("data:image/png;base64,AAAA")));
        Message loaded = store.load(id).get(0);
        assertEquals(1, loaded.images().size());
        assertTrue(loaded.attachments().isEmpty());
    }

    /// Each model step appends a `usage` line; the cumulative totals sum them
    /// and the last one is the live context size.
    @Test
    void usageLinesAccumulateAndTheLastOneIsTheLiveContext() throws Exception {
        SessionStore store = new SessionStore(dir);
        String id = store.create("t", "m", "ask");
        com.google.gson.JsonObject first = new com.google.gson.JsonObject();
        first.addProperty("type", "usage");
        first.addProperty("input", 1000);
        first.addProperty("output", 200);
        store.append(id, first);
        com.google.gson.JsonObject second = new com.google.gson.JsonObject();
        second.addProperty("type", "usage");
        second.addProperty("input", 1500);
        second.addProperty("output", 300);
        store.append(id, second);

        long[] totals = store.usageTotals(id);
        assertEquals(2500, totals[0]);
        assertEquals(500, totals[1]);
        long[] last = store.lastUsage(id);
        assertNotNull(last);
        assertEquals(1500, last[0]);
        assertEquals(300, last[1]);
    }

    /// After a rewrite (compaction) a baseline line keeps the cumulative totals
    /// while the live context is reset or restored as requested.
    @Test
    void rewriteWithUsageBaselineKeepsTotalsAndResetsOrRestoresContext() throws Exception {
        SessionStore store = new SessionStore(dir);
        String id = store.create("t", "m", "ask");
        com.google.gson.JsonObject earlier = new com.google.gson.JsonObject();
        earlier.addProperty("type", "usage");
        earlier.addProperty("input", 9000);
        earlier.addProperty("output", 1000);
        store.append(id, earlier);

        com.google.gson.JsonObject baseline = new com.google.gson.JsonObject();
        baseline.addProperty("type", "usage");
        baseline.addProperty("baseline", true);
        baseline.addProperty("totalInput", 9000);
        baseline.addProperty("totalOutput", 1000);
        // contextInput/contextOutput absent: the live context was reset.
        store.rewriteWithUsage(id, store.meta(id), List.of(Message.user("摘要")), baseline);

        long[] totals = store.usageTotals(id);
        assertEquals(9000, totals[0]);
        assertEquals(1000, totals[1]);
        assertNull(store.lastUsage(id), "compaction resets the live context");

        // A later step adds on top of the baseline.
        com.google.gson.JsonObject next = new com.google.gson.JsonObject();
        next.addProperty("type", "usage");
        next.addProperty("input", 400);
        next.addProperty("output", 100);
        store.append(id, next);
        long[] after = store.usageTotals(id);
        assertEquals(9400, after[0]);
        assertEquals(1100, after[1]);
        long[] last = store.lastUsage(id);
        assertNotNull(last);
        assertEquals(400, last[0]);

        // A baseline that carries contextInput/contextOutput restores the live context.
        com.google.gson.JsonObject keep = new com.google.gson.JsonObject();
        keep.addProperty("type", "usage");
        keep.addProperty("baseline", true);
        keep.addProperty("totalInput", 9400);
        keep.addProperty("totalOutput", 1100);
        keep.addProperty("contextInput", 8000);
        keep.addProperty("contextOutput", 700);
        store.rewriteWithUsage(id, store.meta(id), List.of(Message.user("摘要")), keep);
        long[] restored = store.lastUsage(id);
        assertNotNull(restored);
        assertEquals(8000, restored[0]);
        assertEquals(700, restored[1]);
    }

    /// Sub-agent records are persisted as `subagent` lines; a later line for
    /// the same id (the end record) replaces the start one, and the type tag
    /// is stripped from the returned records.
    @Test
    void subagentRecordsKeepTheLatestLinePerId() throws Exception {
        SessionStore store = new SessionStore(dir);
        String id = store.create("t", "m", "ask");
        com.google.gson.JsonObject start = new com.google.gson.JsonObject();
        start.addProperty("type", "subagent");
        start.addProperty("id", "sub-aaa");
        start.addProperty("description", "巡检");
        start.addProperty("status", "running");
        store.append(id, start);
        com.google.gson.JsonObject other = new com.google.gson.JsonObject();
        other.addProperty("type", "subagent");
        other.addProperty("id", "sub-bbb");
        other.addProperty("description", "第二个");
        other.addProperty("status", "done");
        store.append(id, other);
        com.google.gson.JsonObject end = new com.google.gson.JsonObject();
        end.addProperty("type", "subagent");
        end.addProperty("id", "sub-aaa");
        end.addProperty("description", "巡检");
        end.addProperty("status", "done");
        end.addProperty("result", "一切正常");
        store.append(id, end);

        var agents = store.lastSubagents(id);
        assertEquals(2, agents.size());
        com.google.gson.JsonObject first = agents.get(0).getAsJsonObject();
        assertEquals("sub-aaa", first.get("id").getAsString());
        assertEquals("done", first.get("status").getAsString());
        assertEquals("一切正常", first.get("result").getAsString());
        assertTrue(!first.has("type"), "the type tag is stripped from the record");
        assertEquals("sub-bbb", agents.get(1).getAsJsonObject().get("id").getAsString());
    }
}
