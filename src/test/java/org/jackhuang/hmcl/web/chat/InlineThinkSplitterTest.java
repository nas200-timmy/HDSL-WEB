package org.jackhuang.hmcl.web.chat;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class InlineThinkSplitterTest {

    private static String[] run(String[] chunks) {
        InlineThinkSplitter sp = new InlineThinkSplitter();
        StringBuilder content = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        for (String c : chunks) {
            sp.feed(c, content::append, reasoning::append);
        }
        sp.finish(content::append, reasoning::append);
        return new String[] { content.toString(), reasoning.toString() };
    }

    @Test
    void routesMmThinkInnerTextToReasoningEvenWhenTagsSplitAcrossChunks() {
        String[] out = run(new String[] { "答案前段<mm", ":thi", "nk>内部思考 a < b 比较", "值</mm:t", "hink>答案后段" });
        assertEquals("答案前段答案后段", out[0]);
        assertEquals("内部思考 a < b 比较值", out[1]);
    }

    @Test
    void unclosedMmThinkRoutesTrailingToReasoningAndSwallowsStrayClose() {
        String[] out = run(new String[] { "前半<mm:think>思考中</mm:think>正文</mm:think>尾巴" });
        assertEquals("前半正文尾巴", out[0]);
        assertEquals("思考中", out[1]);

        String[] unclosed = run(new String[] { "正文<mm:think>还在思考没有闭合" });
        assertEquals("正文", unclosed[0]);
        assertEquals("还在思考没有闭合", unclosed[1]);
    }

    @Test
    void ordinaryAngleBracketsAndTextArePreserved() {
        String[] out = run(new String[] { "if (a < b) 成立，x<y 或写 <m 都是普通符号", "<>" });
        assertEquals("if (a < b) 成立，x<y 或写 <m 都是普通符号<>", out[0]);
        assertEquals("", out[1]);
    }
}
