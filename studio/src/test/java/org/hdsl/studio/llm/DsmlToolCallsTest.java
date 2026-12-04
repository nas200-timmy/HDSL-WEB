package org.hdsl.studio.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** DSML 工具调用：识别、转调用、从正文剥掉，以及流式扣留长度。 */
class DsmlToolCallsTest {

    private static final Set<String> TOOLS = Set.of("shell_exec", "image_generate");

    @Test
    void parsesInvokeAndParameters() {
        String text = """
                先看一下目录。<|DSML|calls>
                <|DSML|invoke name="shell_exec">
                <|DSML|parameter name="command" string="true">ls -la /data</|DSML|parameter>
                <|DSML|parameter name="timeoutSeconds" string="false">30</|DSML|parameter>
                </|DSML|invoke>
                </|DSML|calls>""";
        List<DsmlToolCalls.Call> calls = DsmlToolCalls.parse(text, TOOLS);

        assertEquals(1, calls.size());
        assertEquals("shell_exec", calls.get(0).name());
        var args = JsonParser.parseString(calls.get(0).argumentsJson()).getAsJsonObject();
        assertEquals("ls -la /data", args.get("command").getAsString());
        // string="false" 的值按 JSON 解析，不是字符串 "30"
        assertEquals(30, args.get("timeoutSeconds").getAsInt());
    }

    @Test
    void multipleInvokesKeepOrder() {
        String text = """
                <|DSML|tool_calls>
                <|DSML|invoke name="shell_exec"><|DSML|parameter name="command" string="true">pwd</|DSML|parameter></|DSML|invoke>
                <|DSML|invoke name="image_generate"><|DSML|parameter name="prompt" string="true">柴犬</|DSML|parameter></|DSML|invoke>
                </|DSML|tool_calls>""";
        List<DsmlToolCalls.Call> calls = DsmlToolCalls.parse(text, TOOLS);

        assertEquals(2, calls.size());
        assertEquals("shell_exec", calls.get(0).name());
        assertEquals("image_generate", calls.get(1).name());
    }

    @Test
    void fullWidthSeparatorIsNormalized() {
        // 模型有时发全角 ｜（U+FF5C）而不是 |
        String text = "<\uFF5CDSML\uFF5Ccalls><\uFF5CDSML\uFF5Cinvoke name=\"shell_exec\">"
                + "<\uFF5CDSML\uFF5Cparameter name=\"command\" string=\"true\">ls</|DSML|parameter>"
                + "</\uFF5CDSML\uFF5Cinvoke></\uFF5CDSML\uFF5Ccalls>";
        List<DsmlToolCalls.Call> calls = DsmlToolCalls.parse(text, TOOLS);

        assertEquals(1, calls.size());
        assertEquals("shell_exec", calls.get(0).name());
    }

    @Test
    void unknownToolNameIsNotExecuted() {
        // 模型编出来的工具名不能变成真调用
        String text = "<|DSML|calls><|DSML|invoke name=\"rm_everything\">"
                + "</|DSML|invoke></|DSML|calls>";
        assertTrue(DsmlToolCalls.parse(text, TOOLS).isEmpty());
    }

    @Test
    void stripRemovesBlockButKeepsSurroundingText() {
        String text = "前面的话。<|DSML|calls><|DSML|invoke name=\"shell_exec\">"
                + "</|DSML|invoke></|DSML|calls>后面的话。";
        assertEquals("前面的话。后面的话。", DsmlToolCalls.strip(text, TOOLS));
    }

    @Test
    void stripDropsTruncatedBlock() {
        // 流被截断时没有闭合标签：从起始标记起全丢，至少不让正文长出尖括号
        String text = "前面的话。<|DSML|calls><|DSML|invoke name=\"shell_exec\">";
        assertEquals("前面的话。", DsmlToolCalls.strip(text, TOOLS));
    }

    @Test
    void plainTextIsLeftAlone() {
        assertEquals("就是普通一句话。", DsmlToolCalls.strip("就是普通一句话。", TOOLS));
        assertFalse(DsmlToolCalls.looksLikeDsml("正文里提到 DSML 这个词而已"));
    }

    @Test
    void safeEmitHoldsPartialMarkerPrefix() {
        // 标记被拆在多个 delta 里：尾巴是起始标记的前缀就先扣住
        StringBuilder buffer = new StringBuilder("好的，我查一下。<|DSML|cal");
        int safe = DsmlToolCalls.safeEmitLength(buffer);
        assertEquals("好的，我查一下。".length(), safe);
    }

    @Test
    void safeEmitHoldsEverythingAfterACompleteMarker() {
        StringBuilder buffer = new StringBuilder(
                "前面。<|DSML|calls><|DSML|invoke name=\"shell_exec\">半截");
        assertEquals("前面。".length(), DsmlToolCalls.safeEmitLength(buffer));
    }

    @Test
    void safeEmitHoldsDoublePipeVariantWithSpaces() {
        // 线上实际形态：双竖线 + 竖线与 calls 之间有空格。以前 STARTS 是手写字面量
        // （单竖线无空格），这种形态完全扣不住，标记原样漏到前端。
        StringBuilder buffer = new StringBuilder("前面。<||DSML|| calls><||DSML|| invoke name=\"shell_exec\">");
        assertEquals("前面。".length(), DsmlToolCalls.safeEmitLength(buffer));
    }

    @Test
    void safeEmitHoldsDoublePipePartialPrefix() {
        // 双竖线形态被拆在多个 delta 里：尾巴停在任意位置都要扣住
        for (String tail : new String[]{"<", "<|", "<||", "<||D", "<||DSML", "<||DSML|",
                "<||DSML||", "<||DSML|| ", "<||DSML|| c", "<||DSML|| calls",
                "<||DSML|| tool_"}) {
            StringBuilder buffer = new StringBuilder("好。" + tail);
            assertEquals("好。".length(), DsmlToolCalls.safeEmitLength(buffer),
                    "没扣住前缀：" + tail);
        }
    }

    @Test
    void safeEmitHoldsFullWidthDoublePipe() {
        // 全角双竖线：归一化后仍是双竖线，同样要扣住
        StringBuilder buffer = new StringBuilder(
                "前面。<｜｜DSML｜｜ calls><｜｜DSML｜｜ invoke");
        assertEquals("前面。".length(), DsmlToolCalls.safeEmitLength(buffer));
    }

    @Test
    void doublePipeVariantIsParsedAndStripped() {
        String text = "前面。<||DSML|| calls><||DSML|| invoke name=\"shell_exec\">"
                + "<||DSML|| parameter name=\"command\" string=\"true\">ls</||DSML|| parameter>"
                + "</||DSML|| invoke></||DSML|| calls>后面。";
        List<DsmlToolCalls.Call> calls = DsmlToolCalls.parse(text, TOOLS);
        assertEquals(1, calls.size());
        assertEquals("shell_exec", calls.get(0).name());
        assertEquals("前面。后面。", DsmlToolCalls.strip(text, TOOLS));
    }

    @Test
    void proseThatMerelyShowsAMarkerIsNotDeleted() {
        // 模型在正文里举例写一段 DSML（比如讨论这个 bug）：invoke 的是没声明过的名字，
        // 不是调用指令。删掉就是把用户要看的内容吃掉——表现为回答在示例处凭空截断。
        String prose = "原先写死的是 `<|DSML|calls><|DSML|invoke name=\"not_a_tool\">"
                + "</|DSML|invoke></|DSML|calls>`，现在换成正则。";
        assertEquals(prose, DsmlToolCalls.strip(prose, TOOLS));
    }

    @Test
    void proseWithNoInvokeAtAllIsNotDeleted() {
        // 只有起始标记、连 invoke 都没有：更是在讨论，不能截断
        String prose = "起始标记长这样：`<|DSML|calls>`，闭合是 `</|DSML|calls>`。";
        assertEquals(prose, DsmlToolCalls.strip(prose, TOOLS));
    }

    @Test
    void truncatedRealCallIsStillStripped() {
        // 真的在调用声明过的工具、只是被截断：仍然要截掉，不能让半截标记留在正文里
        String text = "前面。<|DSML|calls><|DSML|invoke name=\"shell_exec\">";
        assertEquals("前面。", DsmlToolCalls.strip(text, TOOLS));
    }

    @Test
    void safeEmitReleasesOrdinaryTextIncludingAngleBrackets() {
        // 普通的小于号不能一直扣着：只有「可能是标记前缀」的尾巴才扣
        StringBuilder buffer = new StringBuilder("if (a < b) 就交换");
        assertEquals(buffer.length(), DsmlToolCalls.safeEmitLength(buffer));
        // 光秃秃的 < 是标记的可能开头，先扣住，流结束时会补发
        StringBuilder lone = new StringBuilder("比较 a <");
        assertEquals("比较 a ".length(), DsmlToolCalls.safeEmitLength(lone));
    }
}
