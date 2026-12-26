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

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatTurnManagerDsmlTest {

    private static final ChatProtocol.ToolSpec SEARCH =
            new ChatProtocol.ToolSpec("search_web", "", "{}");

    @Test
    void parsesFullwidthDsmlToolCall() {
        String text = """
                <｜｜DSML｜｜ calls>
                <｜｜DSML｜｜ invoke name="search_web">
                <｜｜DSML｜｜ parameter name="query" string="true">HDSL-WEB README</｜｜DSML｜｜ parameter>
                </｜｜DSML｜｜ invoke>
                </｜｜DSML｜｜ calls>""";

        List<ChatProtocol.ToolCall> calls =
                ChatTurnManager.parseDsmlToolCalls(ChatTurnManager.normalizeDsml(text), List.of(SEARCH));

        assertEquals(1, calls.size());
        assertEquals("search_web", calls.get(0).name());
        assertEquals("HDSL-WEB README", JsonParser.parseString(calls.get(0).arguments())
                .getAsJsonObject().get("query").getAsString());
        assertTrue(calls.get(0).id().startsWith("call_dsml_"));
    }

    @Test
    void parsesAsciiDsmlToolCall() {
        String text = """
                <|DSML| calls>
                <|DSML| invoke name="search_web">
                <|DSML| parameter name="query" string="true">panel chat</|DSML| parameter>
                </|DSML| invoke>
                </|DSML| calls>""";

        List<ChatProtocol.ToolCall> calls =
                ChatTurnManager.parseDsmlToolCalls(ChatTurnManager.normalizeDsml(text), List.of(SEARCH));

        assertEquals(1, calls.size());
        assertEquals("panel chat", JsonParser.parseString(calls.get(0).arguments())
                .getAsJsonObject().get("query").getAsString());
    }

    @Test
    void ignoresUnknownTools() {
        String text = """
                <｜｜DSML｜｜ calls>
                <｜｜DSML｜｜ invoke name="search_web">
                <｜｜DSML｜｜ parameter name="query" string="true">x</｜｜DSML｜｜ parameter>
                </｜｜DSML｜｜ invoke>
                </｜｜DSML｜｜ calls>""";

        assertTrue(ChatTurnManager.parseDsmlToolCalls(
                ChatTurnManager.normalizeDsml(text),
                List.of(new ChatProtocol.ToolSpec("scrape_web", "", "{}"))).isEmpty());
    }

    @Test
    void extractsCallsFromWrappedText() {
        String text = """
                before
                <|DSML| calls>
                <|DSML| invoke name="search_web">
                <|DSML| parameter name="query" string="true">wrapped</|DSML| parameter>
                </|DSML| invoke>
                </|DSML| calls>
                after""";

        List<ChatProtocol.ToolCall> calls =
                ChatTurnManager.dsmlCallsFromText(text, List.of(SEARCH));
        assertEquals(1, calls.size());
        assertEquals("wrapped", JsonParser.parseString(calls.get(0).arguments())
                .getAsJsonObject().get("query").getAsString());
    }

    /// MiMo (and some DeepSeek streams) spell the tag `tool_calls`, not `calls`.
    /// The matcher used to accept only the latter, so the raw XML was persisted
    /// as the answer body — the "search text in the transcript" regression.
    @Test
    void extractsCallsFromTheToolCallsSpelling() {
        String text = """
                <｜｜DSML｜｜tool_calls>
                <｜｜DSML｜｜invoke name="search_web">
                <｜｜DSML｜｜parameter name="query" string="true">mimo tool_calls</｜｜DSML｜｜parameter>
                </｜｜DSML｜｜invoke>
                </｜｜DSML｜｜tool_calls>""";

        List<ChatProtocol.ToolCall> calls =
                ChatTurnManager.dsmlCallsFromText(text, List.of(SEARCH));

        assertEquals(1, calls.size());
        assertEquals("search_web", calls.get(0).name());
        assertEquals("mimo tool_calls", JsonParser.parseString(calls.get(0).arguments())
                .getAsJsonObject().get("query").getAsString());
    }

    /// 流式扣留：与 Studio 的 DsmlToolCalls.safeEmitLength 同一套规则。
    /// 拦截和轮末清洗必须用同一套匹配，否则就是「流式漏出 + 事后才清干净」。
    @Test
    void safeEmitHoldsEveryMarkerVariant() {
        String[] tails = {
            "<|DSML|calls>",                       // 单竖线
            "<||DSML|| calls>",                    // 双竖线 + 空格（线上实际形态）
            "<||DSML||tool_calls>",                // 双竖线无空格 + tool_ 前缀
            "<\uFF5C\uFF5CDSML\uFF5C\uFF5C calls>",  // 全角双竖线
        };
        for (String tail : tails) {
            StringBuilder buffer = new StringBuilder("前面。" + tail + "后半截");
            assertEquals("前面。".length(), ChatTurnManager.dsmlSafeEmitLength(buffer),
                    "没扣住：" + tail);
        }
    }

    @Test
    void safeEmitHoldsPartialMarkerPrefix() {
        // 标记被拆在多个 delta 里：尾巴停在任意位置都要扣住
        String[] prefixes = {"<", "<|", "<||", "<||D", "<||DSML", "<||DSML|",
            "<||DSML||", "<||DSML|| ", "<||DSML|| c", "<||DSML|| calls", "<||DSML|| tool_"};
        for (String prefix : prefixes) {
            StringBuilder buffer = new StringBuilder("好。" + prefix);
            assertEquals("好。".length(), ChatTurnManager.dsmlSafeEmitLength(buffer),
                    "没扣住前缀：" + prefix);
        }
    }

    @Test
    void safeEmitReleasesOrdinaryText() {
        StringBuilder plain = new StringBuilder("if (a < b) 就交换");
        assertEquals(plain.length(), ChatTurnManager.dsmlSafeEmitLength(plain));
        StringBuilder html = new StringBuilder("这是 <div> 标签");
        assertEquals(html.length(), ChatTurnManager.dsmlSafeEmitLength(html));
    }

    /// 正文里举例写一段 DSML（比如讨论这个 bug 本身）不是调用指令，不能被删掉——
    /// 删掉的表现就是回答在示例处凭空截断。
    @Test
    void proseShowingAMarkerIsNotTreatedAsACall() {
        String prose = "原先写死的是 `<|DSML|calls><|DSML|invoke name=\"not_a_tool\">"
                + "</|DSML|invoke></|DSML|calls>`，现在换成正则。";
        assertTrue(ChatTurnManager.parseDsmlToolCalls(
                "<|DSML|calls><|DSML|invoke name=\"not_a_tool\"></|DSML|invoke></|DSML|calls>",
                List.of(SEARCH)).isEmpty(), "未声明的工具不该解析成调用");
        assertTrue(!ChatTurnManager.invokesDeclaredTool(prose, List.of(SEARCH)),
                "举例文本里没有被声明的工具，不该当成调用");
    }

    @Test
    void truncatedRealCallIsStillRecognised() {
        // 真的在调用声明过的工具、只是被截断：仍然要认得出来（好让正文截掉半截标记）
        String text = "前面。<|DSML|calls><|DSML|invoke name=\"search_web\"";
        assertTrue(ChatTurnManager.invokesDeclaredTool(text, List.of(SEARCH)));
    }

    @Test
    void markerWithoutInvokeIsNotACall() {
        String prose = "起始标记长这样：`<|DSML|calls>`，闭合是 `</|DSML|calls>`。";
        assertTrue(!ChatTurnManager.invokesDeclaredTool(prose, List.of(SEARCH)));
    }

    @Test
    void officialServerToolModeExtractsSearchWebDsmlForProxyExecution() {
        // 线上 2026-12-26 实测样本（deepseek-flash 在官方 DeepseekProtocol 下输出）：
        // 全角双竖线 + 「 calls」带空格 + 工具名 search_web。
        // 官方协议 turn.tools 为空，旧逻辑把它当「正文举例」原样落库展示给用户。
        String sample = "<\uFF5C\uFF5CDSML\uFF5C\uFF5C calls>\n"
                + "<\uFF5C\uFF5CDSML\uFF5C\uFF5C invoke name=\"search_web\">\n"
                + "<\uFF5C\uFF5CDSML\uFF5C\uFF5C parameter name=\"query\" string=\"true\">沙贝立交 广佛高速 北环 西环 三个枢纽 堵车 黑点</\uFF5C\uFF5CDSML\uFF5C\uFF5C parameter>\n"
                + "</\uFF5C\uFF5CDSML\uFF5C\uFF5C invoke>\n"
                + "<\uFF5C\uFF5CDSML\uFF5C\uFF5C invoke name=\"search_web\">\n"
                + "<\uFF5C\uFF5CDSML\uFF5C\uFF5C parameter name=\"query\" string=\"true\">高速公路 互通立交 最小间距 规范 不宜小于 3km 4km</\uFF5C\uFF5CDSML\uFF5C\uFF5C parameter>\n"
                + "</\uFF5C\uFF5CDSML\uFF5C\uFF5C invoke>\n"
                + "</\uFF5C\uFF5CDSML\uFF5C\uFF5C calls>";

        List<ChatProtocol.ToolCall> calls = ChatTurnManager.parseProxiedSearchCalls(
                ChatTurnManager.normalizeDsml(sample));
        assertEquals(2, calls.size());
        assertEquals("search_web", calls.get(0).name());
        assertEquals("沙贝立交 广佛高速 北环 西环 三个枢纽 堵车 黑点",
                JsonParser.parseString(calls.get(0).arguments()).getAsJsonObject().get("query").getAsString());
        assertEquals("高速公路 互通立交 最小间距 规范 不宜小于 3km 4km",
                JsonParser.parseString(calls.get(1).arguments()).getAsJsonObject().get("query").getAsString());

        // 正文里举例未知工具或无 query 参数时，绝不能误识别为代理调用
        String prose = "<\uFF5C\uFF5CDSML\uFF5C\uFF5C calls>"
                + "<\uFF5C\uFF5CDSML\uFF5C\uFF5C invoke name=\"bash\">"
                + "<\uFF5C\uFF5CDSML\uFF5C\uFF5C parameter name=\"command\" string=\"true\">ls</\uFF5C\uFF5CDSML\uFF5C\uFF5C parameter>"
                + "</\uFF5C\uFF5CDSML\uFF5C\uFF5C invoke></\uFF5C\uFF5CDSML\uFF5C\uFF5C calls>";
        assertTrue(ChatTurnManager.parseProxiedSearchCalls(ChatTurnManager.normalizeDsml(prose)).isEmpty());
    }
}
