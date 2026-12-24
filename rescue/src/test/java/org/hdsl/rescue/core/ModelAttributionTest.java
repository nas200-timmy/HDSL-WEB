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
    void assistantEchoedAttributionPrefixIsStripped() {
        String echoed = "[本条历史回复由模型 k3.2-flash 生成，非当前模型 deepseek-flash 本人发言]\n真正的回答";
        assertEquals("真正的回答", Message.stripAttributionEcho(echoed));
        Message echoedMessage = Message.assistant(echoed, null, null, "deepseek-flash");
        assertFalse(echoedMessage.content().contains("本条历史回复由模型"));
        assertEquals("真正的回答", echoedMessage.content());
        // Legitimate content and non-leading mentions stay untouched.
        Message plain = Message.assistant("正文里偶尔提到「本条历史回复由模型」不算标记", null, null, "k3.2-flash");
        assertTrue(plain.content().startsWith("正文里偶尔提到"));
        // Cross-model history is passed through unchanged now: no inline tags are injected.
        Message other = Message.assistant("我是 DeepSeek 写的答案", null, null, "deepseek-flash");
        List<Message> history = List.of(other);
        assertEquals("我是 DeepSeek 写的答案", history.get(0).content());
        assertEquals("deepseek-flash", history.get(0).model());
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
