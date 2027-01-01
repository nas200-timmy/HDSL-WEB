package org.jackhuang.hmcl.web.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/// 来自线上 H2 聊天库 MiniMax-M4 (coding-plan) 的真实脏正文样本，确保不再作为答案展示或回喂模型。
class PseudoToolInvokeSanitizeTest {

    @Test
    void realDirtySampleBareInvokeAndContentTailIsFullyStripped() {
        String raw = "invoke name=\"shell_command\"><command>cd /data/HDSL-WEB && git status --short</command></invoke>\n</content>";
        assertEquals("", PseudoToolCalls.cleanForContext(raw));
    }

    @Test
    void realDirtySampleProseBeforeMalformedInvokeIsKeptAndXmlNoiseRemoved() {
        String raw = "收到。我先只做只读勘察：确认仓库当前状态、并发改动，避免覆盖其他会话的工作。"
                + "</invoke name=\"default_api:read\"><tool>read</tool><error>Model tried to call unavailable tool 'read'. "
                + "Available tools: bash, edit, read, write.</error></invoke>\n</invoke>\n</invoke>\n</invoke>\n"
                + "<mm:think>I need to use the correct tool names.</mm:think>";
        String clean = PseudoToolCalls.cleanForContext(raw);
        assertEquals("收到。我先只做只读勘察：确认仓库当前状态、并发改动，避免覆盖其他会话的工作。", clean);
        assertFalse(clean.contains("invoke"));
        assertFalse(clean.contains("mm:think"));
        assertFalse(clean.contains("error"));
    }

    @Test
    void standardInvokeAndUnclosedInvokeAreStrippedWhileCodeExamplesSurvive() {
        String text = "先看一下文件。<invoke name=\"bash\"><command>ls</command></invoke>看完了。";
        assertEquals("先看一下文件。看完了。", PseudoToolCalls.cleanForContext(text));

        String fenced = "给你看示例：\n```xml\n<invoke name=\"bash\"><command>ls</command></invoke>\n</content>\n```\n不要用。";
        assertEquals(fenced, PseudoToolCalls.cleanForContext(fenced));
        assertEquals("行内 `<invoke name=\"x\">` 例子保留", PseudoToolCalls.cleanForContext("行内 `<invoke name=\"x\">` 例子保留"));
    }

    @Test
    void safeEmitHoldsInvokeAndMmThinkPrefixesWithoutStickingOnHtmlTags() {
        assertEquals("前文".length(), ChatTurnManager.dsmlSafeEmitLength("前文<inv"));
        assertEquals("前文".length(), ChatTurnManager.dsmlSafeEmitLength("前文<invoke name=\"bash\">后"));
        assertEquals("前文".length(), ChatTurnManager.dsmlSafeEmitLength("前文<mm:th"));
        assertEquals("前文".length(), ChatTurnManager.dsmlSafeEmitLength("前文</content"));
        String html = "看 <img src=\"a.png\"> 和 <input> 标签后续正文";
        assertEquals(html.length(), ChatTurnManager.dsmlSafeEmitLength(html));
    }
}
