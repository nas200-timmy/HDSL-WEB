package org.jackhuang.hmcl.web.chat;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PartsPipelineTest {

    @Test
    void previewPreservesStreamingSpacesAndNeverMutatesInput() {
        List<ChatPart> raw = new ArrayList<>(List.of(ChatPart.text("t1", "hello ")));
        List<ChatPart> p1 = PartsPipeline.preview(raw);
        assertEquals("hello ", p1.get(0).text(), "预览不能 trim 掉跨 chunk 空格");

        // 下一轮 builder 追加了完整标签和后半段正文，预览必须无副作用地给干净版本
        List<ChatPart> raw2 = List.of(ChatPart.text("t1", "hello world <inv"));
        List<ChatPart> p2 = PartsPipeline.preview(raw2);
        assertEquals("hello world ", p2.get(0).text());
        assertEquals("hello world <inv", raw2.get(0).text(), "输入列表不被修改");
    }

    @Test
    void leadingThinkOnlyWhenAtStartAndNotDuplicatingNativeReasoning() {
        // 段首 <think> 拆出思考
        List<ChatPart> a = PartsPipeline.finish(List.of(ChatPart.text("t", "  <think>推理内容</think>正式回答")), false);
        assertEquals(2, a.size());
        assertEquals("thinking", a.get(0).type());
        assertEquals("推理内容", a.get(0).text());
        assertEquals("正式回答", a.get(1).text());

        // 普通句子里提到 <think> 不当思考块（但普通 <think> 字面保留）
        List<ChatPart> b = PartsPipeline.finish(List.of(ChatPart.text("t", "这里解释一下 <think> 标签的作用")), false);
        assertEquals(1, b.size());
        assertEquals("text", b.get(0).type());
        assertTrue(b.get(0).text().contains("<think>"));

        // 已有原生思考段时不重复拆 <think>
        List<ChatPart> c = PartsPipeline.finish(List.of(
                ChatPart.thinking("native", "原生思考", 10L),
                ChatPart.text("t", "<think>额外的</think>正文")), false);
        assertEquals(2, c.size());
        assertEquals("原生思考", c.get(0).text());

        // 未闭合的 <mm:think> 全部归思考（MiniMax 典型泄漏）
        List<ChatPart> d = PartsPipeline.finish(List.of(ChatPart.text("t", "前<mm:think>没闭合的思考")), false);
        assertEquals(2, d.size(), "前面已有正文段保留原位，思考段紧随其后");
        assertEquals("text", d.get(0).type());
        assertEquals("前", d.get(0).text());
        assertEquals("thinking", d.get(1).type());
    }

    @Test
    void realDirtyDbSamplesCleanedWithSingleNoticeAndZeroXmlInParts() {
        String dirty1 = "invoke name=\"shell_command\"><command>cd /data/HDSL-WEB && ls</command></invoke>\n</content>";
        List<ChatPart> p1 = PartsPipeline.finish(List.of(ChatPart.text("t", dirty1)), false);
        assertTrue(p1.stream().noneMatch(p -> p.text().contains("invoke") || p.content().contains("shell_command")));
        assertTrue(p1.stream().anyMatch(p -> "notice".equals(p.type())), "伪工具尝试应以提示段呈现");
        assertEquals(0, PartsPipeline.derivedText(p1).length(), "纯伪工具调用剥离后没有正文文本");

        String dirty2 = "收到。我先只做只读勘察，避免覆盖其他会话的工作。"
                + "</invoke name=\"default_api:read\"><tool>read</tool><error>Model tried to call unavailable tool 'read'. "
                + "Available tools: bash, edit, read, write.</error></invoke>\n</invoke>\n</invoke>\n</invoke>\n"
                + "<mm:think>I need to use the correct tool names.</mm:think>";
        List<ChatPart> p2 = PartsPipeline.finish(List.of(ChatPart.text("t", dirty2)), false);
        assertEquals("收到。我先只做只读勘察，避免覆盖其他会话的工作。", PartsPipeline.derivedText(p2));
        assertEquals(1, p2.stream().filter(p -> "notice".equals(p.type())).count());
        for (ChatPart p : p2) {
            assertFalse(p.text().contains("<invoke") || p.text().contains("</invoke") || p.text().contains("mm:think"));
        }
    }

    @Test
    void codeFencesAndInlineBackticksAreProtected() {
        String fenced = "示例：\n```xml\n<invoke name=\"bash\"><command>ls</command></invoke>\n</content>\n```\n保留";
        List<ChatPart> out = PartsPipeline.finish(List.of(ChatPart.text("t", fenced)), false);
        assertEquals(fenced, PartsPipeline.derivedText(out));
        assertFalse(out.stream().anyMatch(p -> "notice".equals(p.type())));

        String inline = "行内 `<invoke name=\"x\">` 例子保留";
        assertEquals(inline, PartsPipeline.derivedText(PartsPipeline.finish(List.of(ChatPart.text("t", inline)), false)));
    }

    @Test
    void modernReplayGroupsToolCallsIntoOneAssistantWithMatchingToolResults() {
        List<ChatPart> parts = List.of(
                ChatPart.text("t1", "先查两个"),
                new ChatPart("tool", "c1", "", "search_web", "{\"query\":\"a\"}", "结果A", "done", 5L, null, null),
                new ChatPart("tool", "c2", "", "search_web", "{\"query\":\"b\"}", "结果B", "done", 4L, null, null),
                ChatPart.text("t2", "最终答案"));
        String json = PartsPipeline.toJson(parts).toString();
        List<ChatProtocol.ChatMessage> out = new ArrayList<>();
        PartsPipeline.appendReplay(out, json);

        assertEquals(List.of("assistant", "tool", "tool", "assistant"),
                out.stream().map(ChatProtocol.ChatMessage::role).toList());
        assertEquals(2, out.get(0).toolCalls().size());
        assertEquals("c1", out.get(1).toolCallId());
        assertEquals("结果A", out.get(1).text());
        assertEquals("c2", out.get(2).toolCallId());
        assertEquals("最终答案", out.get(3).text());

        // 编解码往返无损
        List<ChatPart> roundTrip = PartsPipeline.fromJsonString(json);
        assertEquals(4, roundTrip.size());
        assertEquals("search_web", roundTrip.get(1).name());
        assertEquals("结果A", roundTrip.get(1).content());
    }

    @Test
    void legacyFromJsonFallbackProducesCleanParts() {
        List<ChatPart> parts = PartsPipeline.fromLegacy("干净的旧正文", "旧思考");
        assertEquals("干净的旧正文", PartsPipeline.derivedText(parts));
        assertEquals("旧思考", PartsPipeline.derivedReasoning(parts));
    }

    @Test
    void normalizeStoredMergesLegacyToolCallsIntoSelfContainedTools() {
        com.google.gson.JsonArray legacy = com.google.gson.JsonParser.parseString("""
                [
                  {"type":"thinking","text":"先搜一下","startedAt":1000,"endedAt":1450},
                  {"type":"tool_calls","calls":[{"id":"c1","name":"search_web","arguments":"{\\"query\\":\\"深搜\\"}"}]},
                  {"type":"tool","id":"c1","content":"{\\"items\\":[{\\"url\\":\\"https://a.example\\",\\"title\\":\\"A\\"}]}","hits":1},
                  {"type":"tool_calls","calls":[{"id":"c-missing","name":"scrape_web","arguments":"{\\"url\\":\\"https://b.example\\"}"}]},
                  {"type":"text","text":"最终结论"}
                ]""").getAsJsonArray();

        com.google.gson.JsonArray normalized = PartsPipeline.normalizeStored(legacy);
        List<String> types = new ArrayList<>();
        for (var el : normalized) types.add(el.getAsJsonObject().get("type").getAsString());
        assertEquals(List.of("thinking", "tool", "tool", "text"), types);
        assertEquals(450L, normalized.get(0).getAsJsonObject().get("durationMs").getAsLong());

        com.google.gson.JsonObject firstTool = normalized.get(1).getAsJsonObject();
        assertEquals("search_web", firstTool.get("name").getAsString());
        assertEquals("{\"query\":\"深搜\"}", firstTool.get("arguments").getAsString());
        assertEquals("done", firstTool.get("status").getAsString());
        assertEquals(1, firstTool.get("hits").getAsInt());

        com.google.gson.JsonObject unpaired = normalized.get(2).getAsJsonObject();
        assertEquals("c-missing", unpaired.get("id").getAsString());
        assertEquals("scrape_web", unpaired.get("name").getAsString());

        // 新格式原样保留（深拷贝等价）
        com.google.gson.JsonArray modern = PartsPipeline.toJson(List.of(
                ChatPart.text("t1", "正文"), ChatPart.notice("n1", "hint", "提示")));
        assertEquals(modern.toString(), PartsPipeline.normalizeStored(modern).toString());
    }
}
