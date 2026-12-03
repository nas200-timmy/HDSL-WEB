/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.jackhuang.hmcl.web.chat;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// 历史工具轮次的结构修复：供应商要求每个 tool_calls 都有紧随其后的 tool 消息。
class ChatToolHistoryTest {

    @Test
    void repairsMissingToolResultInCallOrder() {
        List<ChatProtocol.ChatMessage> messages = new ArrayList<>(List.of(
                new ChatProtocol.ChatMessage("user", "查两件事", List.of()),
                new ChatProtocol.ChatMessage("assistant", "", List.of(), List.of(
                        new ChatProtocol.ToolCall("call_1", "search_web", "{\"query\":\"a\"}"),
                        new ChatProtocol.ToolCall("call_2", "search_web", "{\"query\":\"b\"}")), null),
                new ChatProtocol.ChatMessage("tool", "{\"hits\":[]}", List.of(), List.of(), "call_1"),
                new ChatProtocol.ChatMessage("user", "继续", List.of())));

        ChatTurnManager.ensureToolResultPairs(messages);

        assertEquals(List.of("user", "assistant", "tool", "tool", "user"),
                messages.stream().map(ChatProtocol.ChatMessage::role).toList());
        assertEquals("call_1", messages.get(2).toolCallId());
        assertEquals("call_2", messages.get(3).toolCallId(), "补齐消息必须按调用顺序");
        assertTrue(messages.get(3).text().contains("tool result missing"));
        assertEquals("继续", messages.get(4).text());
    }

    @Test
    void repairsRecordedPartsWithHalfToolRound() {
        String parts = """
                [
                  {"type":"text","text":"我查一下"},
                  {"type":"tool_calls","calls":[
                    {"id":"call_1","name":"search_web","arguments":"{}"},
                    {"id":"call_2","name":"search_web","arguments":"{}"}
                  ]},
                  {"type":"tool","id":"call_1","content":"{\\"hits\\":[]}",
                   "startedAt":1,"endedAt":2,"durationMs":1}
                ]""";
        List<ChatProtocol.ChatMessage> messages = new ArrayList<>();

        ChatTurnManager.appendRecordedParts(messages, parts);
        ChatTurnManager.ensureToolResultPairs(messages);

        assertEquals(3, messages.size(), "assistant + 两条 tool");
        ChatProtocol.ChatMessage assistant = messages.get(0);
        assertEquals("assistant", assistant.role());
        assertEquals(2, assistant.toolCalls().size());
        assertEquals("我查一下", assistant.text());
        assertEquals("call_1", messages.get(1).toolCallId());
        assertEquals("call_2", messages.get(2).toolCallId());
        assertTrue(messages.get(2).text().contains("tool result missing"));
    }

    @Test
    void dropsToolMessagesThatDoNotBelongToAnyCall() {
        List<ChatProtocol.ChatMessage> messages = new ArrayList<>(List.of(
                new ChatProtocol.ChatMessage("user", "hi", List.of()),
                new ChatProtocol.ChatMessage("tool", "orphan", List.of(), List.of(), "ghost"),
                new ChatProtocol.ChatMessage("assistant", "", List.of(), List.of(
                        new ChatProtocol.ToolCall("call_1", "search_web", "{}")), null),
                new ChatProtocol.ChatMessage("tool", "wrong-id", List.of(), List.of(), "other"),
                new ChatProtocol.ChatMessage("assistant", "done", List.of())));

        ChatTurnManager.ensureToolResultPairs(messages);

        assertEquals(List.of("user", "assistant", "tool", "assistant"),
                messages.stream().map(ChatProtocol.ChatMessage::role).toList());
        assertEquals("call_1", messages.get(2).toolCallId());
    }

    @Test
    void toolExceptionResultStillFitsAValidPair() {
        // appendToolRound 的异常分支写入的错误文案也必须能作为一个合法 tool 结果回放。
        List<ChatProtocol.ChatMessage> messages = new ArrayList<>(List.of(
                new ChatProtocol.ChatMessage("assistant", "", List.of(), List.of(
                        new ChatProtocol.ToolCall("call_1", "search_web", "{}")), null),
                new ChatProtocol.ChatMessage("tool",
                        "工具执行失败：boom。请向用户说明，不要重复同样的调用。",
                        List.of(), List.of(), "call_1")));

        ChatTurnManager.ensureToolResultPairs(messages);

        assertEquals(2, messages.size());
        assertEquals("call_1", messages.get(1).toolCallId());
        assertTrue(messages.get(1).text().contains("工具执行失败"));
    }
}
