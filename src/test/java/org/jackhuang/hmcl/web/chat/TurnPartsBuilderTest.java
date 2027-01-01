package org.jackhuang.hmcl.web.chat;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TurnPartsBuilderTest {

    @Test
    void interleavedThinkingTextToolsKeepExactPartOrder() {
        TurnPartsBuilder b = new TurnPartsBuilder();
        b.appendReasoning("先想一下");
        b.appendText("我去查一下。");
        b.addToolCalls(List.of(
                new ChatProtocol.ToolCall("call_1", "search_web", "{\"query\":\"a\"}"),
                new ChatProtocol.ToolCall("call_2", "search_web", "{\"query\":\"b\"}")));
        b.completeTool("call_1", "结果1", "done", 3, null);
        b.completeTool("call_2", "结果2", "done", 2, null);
        b.closeReasoningBoundary();
        b.appendReasoning("查完了总结");
        b.appendText("最终结论");

        List<ChatPart> parts = b.snapshot();
        assertEquals(List.of("thinking", "text", "tool", "tool", "thinking", "text"),
                parts.stream().map(ChatPart::type).toList());
        assertEquals("查完了总结", parts.get(4).text());
        assertEquals("结果1", parts.get(2).content());
        assertEquals(Integer.valueOf(3), parts.get(2).hits());
        assertTrue(parts.get(2).durationMs() != null);
        assertNotEquals(parts.get(2).id(), parts.get(3).id());
    }

    @Test
    void preparingToolSlotsPromotedWithoutDuplicatesAndLeftoversRemoved() {
        TurnPartsBuilder b = new TurnPartsBuilder();
        b.prepareTool("search_web", 0);
        b.prepareTool("search_web", 1);
        List<ChatPart> mid = b.snapshot();
        assertEquals(2, mid.size());
        assertEquals("preparing", mid.get(0).status());

        b.addToolCalls(List.of(new ChatProtocol.ToolCall("real-1", "search_web", "{}")));
        List<ChatPart> after = b.snapshot();
        assertEquals(1, after.size(), "多余 preparing 占位必须清掉");
        assertEquals("real-1", after.get(0).id());
        assertEquals("running", after.get(0).status());
    }

    @Test
    void currentRoundTextResetsPerRoundAndReasoningTotalsAccurate() {
        TurnPartsBuilder b = new TurnPartsBuilder();
        b.beginRound();
        b.appendText("第一轮说明");
        b.appendReasoning("r1");
        b.addToolCalls(List.of(new ChatProtocol.ToolCall("c1", "search_web", "{}")));
        assertEquals("第一轮说明", b.currentRoundText());

        b.completeTool("c1", "ok", "done", 1, null);
        b.beginRound();
        assertEquals("", b.currentRoundText(), "新一轮未产正文时本轮回文字数应为空");
        b.appendText("最终答案");
        assertEquals("最终答案", b.currentRoundText());
        assertEquals("r1", PartsPipeline.derivedReasoning(b.snapshot()));
        assertEquals(2, b.totalReasoningChars());
    }
}
