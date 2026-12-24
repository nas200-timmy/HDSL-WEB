package org.hdsl.rescue.core;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelAttributionTest {

    @Test
    void messageModelPersistsInJsonlAndRoundTrips(@TempDir Path dir) throws Exception {
        SessionStore store = new SessionStore(dir);
        String id = store.create("t", "m", "ask");
        Message a1 = Message.assistant("来自 deepseek 的回答", null, "想了一下", "deepseek-flash");
        store.appendMessage(id, a1);
        store.appendMessage(id, Message.assistant("来自 kimi 的回答", null, null, "k3.2-flash"));
        List<Message> loaded = store.load(id);
        assertEquals("deepseek-flash", loaded.get(0).model());
        assertEquals("想了一下", loaded.get(0).thinking());
        assertEquals("k3.2-flash", loaded.get(1).model());
        assertNull(loaded.get(1).thinking());
    }

    @Test
    void crossModelHistoryTagsOtherModelWithoutMutatingOriginal() {
        Message own = Message.assistant("我的回复", null, null, "k3.2-flash");
        Message other = Message.assistant("我是 DeepSeek 写的答案", null, null, "deepseek-flash");
        Message legacy = Message.assistant("旧消息无模型标记", null, null, null);
        List<Message> history = List.of(own, other, legacy);

        List<Message> forKimi = AgentLoop.attributedForModel(history, "k3.2-flash");
        assertFalse(forKimi.get(0).content().contains("本条历史回复由模型"));
        assertTrue(forKimi.get(1).content().contains("由模型 deepseek-flash 生成"));
        assertTrue(forKimi.get(1).content().contains("非当前模型 k3.2-flash"));
        assertEquals("我是 DeepSeek 写的答案", other.content(), "original history must stay clean");
        assertFalse(forKimi.get(2).content().contains("由模型"), "legacy unattributed messages stay untagged");

        List<Message> forDeepseek = AgentLoop.attributedForModel(history, "deepseek-flash");
        assertFalse(forDeepseek.get(1).content().contains("本条历史回复由模型"));
        assertTrue(forDeepseek.get(0).content().contains("由模型 k3.2-flash 生成"));
    }

    @Test
    void pollingToolsGetLargerDuplicateBudgetThanMutations() {
        assertTrue(AgentLoop.duplicateBudget("TaskOutput") > 10);
        assertTrue(AgentLoop.duplicateBudget("TaskList") > 10);
        assertEquals(2, AgentLoop.duplicateBudget("Bash"));
        assertEquals(2, AgentLoop.duplicateBudget("Edit"));
    }

    @Test
    void sanitizeHistoryKeepsModelAttributionOnRewrittenToolTurn(@TempDir Path dir) {
        Message.assistant("x", List.of(new ToolCall("", "Read", "{}")), "t", "deepseek-flash");
        Message assistant = Message.assistant("x", List.of(new ToolCall("", "Read", "{}")), "t", "deepseek-flash");
        List<Message> h = new java.util.ArrayList<>(List.of(assistant));
        assertTrue(AgentLoop.sanitizeHistory(h));
        assertEquals("deepseek-flash", h.get(0).model());
    }
}
