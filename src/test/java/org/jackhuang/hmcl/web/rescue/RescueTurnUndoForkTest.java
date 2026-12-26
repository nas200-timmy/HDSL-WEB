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

import com.google.gson.JsonObject;
import org.hdsl.rescue.core.Message;
import org.hdsl.rescue.core.ModelConnection;
import org.hdsl.rescue.core.SessionStore;
import org.hdsl.rescue.core.ToolCall;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RescueTurnUndoForkTest {

    @TempDir
    Path dataDir;

    private SessionStore storeOf(RescueService service) throws Exception {
        Field storeField = RescueService.class.getDeclaredField("store");
        storeField.setAccessible(true);
        return (SessionStore) storeField.get(service);
    }

    private String seed(RescueService service) {
        ModelConnection conn = new ModelConnection("openai", "https://example.invalid/v1", "k", "test-model");
        List<Message> history = new ArrayList<>();
        history.add(Message.user("[历史上下文压缩摘要]\n内部摘要不该算一轮用户提问"));
        history.add(Message.user("第一问：列出文件"));
        history.add(Message.assistant("先看一下", List.of(new ToolCall("c1", "Bash", "{\"command\":\"ls\"}"))));
        history.add(Message.toolResult("c1", "Bash", "a.txt", false));
        history.add(Message.assistant("第一答：有 a.txt", null));
        history.add(Message.user("第二问：删掉它"));
        history.add(Message.assistant("第二答：已删", null));
        history.add(Message.user("<system-reminder>\nreminder\n</system-reminder>"));
        history.add(Message.user("第三问：最新提示词还没改好"));
        history.add(Message.assistant("第三轮回答（可能效果差）", null));
        return service.seedSessionForTests(conn, history);
    }

    @Test
    void undoTurnPersistsToDiskAndRestoresPromptSkippingSummaries() throws Exception {
        var cfg = new org.jackhuang.hmcl.web.config.ServerConfig();
        cfg.dataDir = dataDir;
        RescueService service = new RescueService(cfg, null);
        String id = seed(service);

        JsonObject out = service.undoTurn(id, 2);
        assertEquals("第二问：删掉它", out.get("undoPrompt").getAsString());

        List<Message> reloaded = storeOf(service).load(id);
        long realPrompts = reloaded.stream()
                .filter(m -> m.role() == Message.Role.USER
                        && !m.content().startsWith("[") && !m.content().startsWith("<"))
                .count();
        assertEquals(1L, realPrompts, "reload from disk after undo keeps only real turn 1");
        assertTrue(reloaded.stream().anyMatch(m -> "第一答：有 a.txt".equals(m.content())));
        assertTrue(reloaded.stream().noneMatch(m -> "第二答：已删".equals(m.content())));
    }

    @Test
    void forkAfterTurnKeepsCompleteTurnsUpToRequestedTurn() throws Exception {
        var cfg = new org.jackhuang.hmcl.web.config.ServerConfig();
        cfg.dataDir = dataDir;
        RescueService service = new RescueService(cfg, null);
        String id = seed(service);

        JsonObject forkBootstrap = service.forkSession(id, 1);
        String forkId = forkBootstrap.get("id").getAsString();
        List<Message> branch = storeOf(service).load(forkId);
        assertTrue(branch.stream().anyMatch(m -> "第一答：有 a.txt".equals(m.content())));
        assertTrue(branch.stream().noneMatch(m -> "第二问：删掉它".equals(m.content())));
        Message last = branch.get(branch.size() - 1);
        assertTrue(!(last.role() == Message.Role.ASSISTANT
                && last.toolCalls() != null && !last.toolCalls().isEmpty()),
                "branch must not end with an unanswered assistant tool_call");
        assertTrue(branch.stream().anyMatch(m -> m.role() == Message.Role.TOOL && "a.txt".equals(m.content())));

        // Original session still has turn 2 and turn 3 untouched by the fork.
        assertEquals("第一问：列出文件", service.undoTurn(id, 1).get("undoPrompt").getAsString());
    }

    @Test
    void undoLastPromptsSupportsCountAndValidatesLimit() throws Exception {
        var cfg = new org.jackhuang.hmcl.web.config.ServerConfig();
        cfg.dataDir = dataDir;
        RescueService service = new RescueService(cfg, null);
        String id = seed(service);

        try {
            service.undoLastPrompts(id, 4);
            throw new AssertionError("expected count limit error");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("3"));
        }

        JsonObject out = service.undoLastPrompts(id, 2);
        assertEquals("第二问：删掉它", out.get("undoPrompt").getAsString());
        long realPrompts = storeOf(service).load(id).stream()
                .filter(m -> m.role() == Message.Role.USER
                        && !m.content().startsWith("[") && !m.content().startsWith("<"))
                .count();
        assertEquals(1L, realPrompts);
    }

    @Test
    void pinStatePersistsAcrossServiceInstances() throws Exception {
        var cfg = new org.jackhuang.hmcl.web.config.ServerConfig();
        cfg.dataDir = dataDir;
        RescueService service = new RescueService(cfg, null);
        String id = seed(service);

        assertEquals(false, service.listSessions().get(0).getAsJsonObject().get("pinned").getAsBoolean());
        service.setSessionPinned(id, true);
        assertEquals(true, service.listSessions().get(0).getAsJsonObject().get("pinned").getAsBoolean());

        RescueService reloaded = new RescueService(cfg, null);
        assertEquals(true, reloaded.listSessions().get(0).getAsJsonObject().get("pinned").getAsBoolean());
        reloaded.setSessionPinned(id, false);
        assertEquals(false, reloaded.listSessions().get(0).getAsJsonObject().get("pinned").getAsBoolean());
    }

    @Test
    void undoInjectsPersistedFileImpactReminderForModel() throws Exception {
        var cfg = new org.jackhuang.hmcl.web.config.ServerConfig();
        cfg.dataDir = dataDir;
        RescueService service = new RescueService(cfg, null);
        ModelConnection conn = new ModelConnection("openai", "https://example.invalid/v1", "k", "test-model");
        List<Message> history = new ArrayList<>();
        history.add(Message.user("第一问：先做准备"));
        history.add(Message.assistant("好", null));
        history.add(Message.user("第二问：改文件"));
        history.add(Message.assistant("改文件", List.of(
                new ToolCall("w1", "Edit", "{\"path\":\"src/A.java\"}"),
                new ToolCall("w2", "Write", "{\"path\":\"tmp/out.txt\"}"),
                new ToolCall("w3", "Write", "{\"path\":\"failed.txt\"}"),
                new ToolCall("w4", "Write", "{\"path\":\"unexecuted.txt\"}"))));
        history.add(Message.toolResult("w1", "Edit", "ok", false));
        history.add(Message.toolResult("w2", "Write", "ok", false));
        history.add(Message.toolResult("w3", "Write", "user rejected", true));
        history.add(Message.assistant("改完了", null));
        String id = service.seedSessionForTests(conn, history);

        JsonObject out = service.undoTurn(id, 2);
        assertEquals("第二问：改文件", out.get("undoPrompt").getAsString());
        assertEquals(2, out.getAsJsonArray("undoFiles").size());

        List<Message> reloaded = storeOf(service).load(id);
        Message last = reloaded.get(reloaded.size() - 1);
        assertEquals(Message.Role.USER, last.role());
        assertTrue(last.content().startsWith("<system-reminder>\n"), "impact note must use system-reminder prefix");
        assertTrue(last.content().contains("src/A.java") && last.content().contains("tmp/out.txt"));
        assertTrue(!last.content().contains("failed.txt"), "rejected write must not be listed as modified");
        assertTrue(!last.content().contains("unexecuted.txt"), "unexecuted write must not be listed as modified");
        assertTrue(last.content().contains("2 次文件写入调用未成功落盘"));

        // Reminder is skipped by real-turn counting: turn 1 is still ordinal 1.
        assertEquals("第一问：先做准备", service.undoTurn(id, 1).get("undoPrompt").getAsString());
    }

    @Test
    void undoAutoStopsRunningTurnInsteadOfRefusing() throws Exception {
        var cfg = new org.jackhuang.hmcl.web.config.ServerConfig();
        cfg.dataDir = dataDir;
        RescueService service = new RescueService(cfg, null);
        ModelConnection conn = new ModelConnection("openai", "https://example.invalid/v1", "k", "test-model");
        String id = service.seedSessionForTests(conn, List.of(
                Message.user("第一问"), Message.assistant("第一答", null),
                Message.user("第二问"), Message.assistant("第二答进行中", null)));

        // Simulate an in-flight worker holding session.running=true.
        Field sessionsField = RescueService.class.getDeclaredField("sessions");
        sessionsField.setAccessible(true);
        var sessionsMap = (java.util.Map<String, Object>) sessionsField.get(service);
        Object sessionObj = sessionsMap.get(id);
        Field runningField = sessionObj.getClass().getDeclaredField("running");
        runningField.setAccessible(true);
        var running = (java.util.concurrent.atomic.AtomicBoolean) runningField.get(sessionObj);
        running.set(true);

        Thread fakeWorker = new Thread(() -> {
            long deadline = System.currentTimeMillis() + 3000;
            try {
                while (System.currentTimeMillis() < deadline) {
                    Thread.sleep(30);
                }
            } catch (InterruptedException ignored) {
            } finally {
                running.set(false);
            }
        });
        fakeWorker.start();
        try {
            JsonObject out = service.undoTurn(id, 2);
            assertEquals("第二问", out.get("undoPrompt").getAsString());
            assertEquals(false, running.get(), "undo must have stopped the running turn");
        } finally {
            fakeWorker.interrupt();
            fakeWorker.join(2000);
            running.set(false);
        }
    }
}
