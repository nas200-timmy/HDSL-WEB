package org.jackhuang.hmcl.web.chat;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PseudoToolCallsTest {

    @Test
    void parsesRealProductionMimoToolCallXmlMixedWithAnswer() {
        // 来自线上库 xiaomi/mimo-v2.6-pro-ultraspeed 的真实残留形态
        String text = "啊，认错对象了，抱歉！让我重新找 HDSL-web 的正确仓库。"
                + "<tool_call><function=search_web><parameter=query>HDSL-web github 无头服务器 web 版</parameter>"
                + "</function></tool_call><tool_call><function=search_web><parameter=query>\"HDSL-web\" github 多agent 容器 部署"
                + "</parameter></function></tool_call>";

        List<PseudoToolCalls.Parsed> items = PseudoToolCalls.parse(text);
        assertEquals(2, items.size());
        assertTrue(items.get(0).isSearch());
        assertEquals("HDSL-web github 无头服务器 web 版", items.get(0).queryOrUrl());

        String cleaned = PseudoToolCalls.stripText(text, items);
        assertEquals("啊，认错对象了，抱歉！让我重新找 HDSL-web 的正确仓库。", cleaned);
        assertFalse(cleaned.contains("tool_call"));
    }

    @Test
    void recognizesSearchAliasesAndScrapeAliases() {
        String dsml = "<|DSML|calls><|DSML|invoke name=\"web_search\">"
                + "<|DSML|parameter name=\"query\">PDP-11 C language</|DSML|parameter>"
                + "</|DSML|invoke></|DSML|calls>";
        List<PseudoToolCalls.Parsed> items = PseudoToolCalls.parse(dsml);
        assertEquals(1, items.size());
        assertEquals("search", items.get(0).toolKind());
        assertEquals("PDP-11 C language", items.get(0).queryOrUrl());

        assertEquals("search", PseudoToolCalls.parse(
                "<tool_call><function=google_search><parameter=q>foo</parameter></function></tool_call>").get(0).toolKind());
        assertEquals("scrape", PseudoToolCalls.parse(
                "<tool_call><function=web_fetch><parameter=url>https://example.com</parameter></function></tool_call>").get(0).toolKind());
    }

    @Test
    void protectsMarkdownCodeFencesAndInlineBackticksFromCleaning() {
        // 真实库里的讨论样本：模型在讲解泄漏原因或展示 commit 名时提到工具语法，绝不能误删
        String fenced = "这是上一轮泄露出来的原始标记：\n```xml\n<|DSML|calls><|DSML|invoke name=\"search_web\">"
                + "<|DSML|parameter name=\"query\">abc</|DSML|parameter></|DSML|invoke></|DSML|calls>\n```\n你看格式就是这样。";
        assertTrue(PseudoToolCalls.parse(fenced).isEmpty(), "代码围栏里的 DSML 是示例，不能解析成调用");

        String inline = "原先写死的是 `<|DSML|calls>` 和 `<tool_call>` 标签，别乱写。";
        assertTrue(PseudoToolCalls.parse(inline).isEmpty(), "行内代码里的标记是正文讨论");

        // 讨论正文 + 正文末尾真调用：代码块里的保留，正文外的调用剥离
        String mixed = "正常回答。\n```xml\n<|DSML|calls></|DSML|calls>\n```\n再补充一句。"
                + "<|DSML|calls><|DSML|invoke name=\"search_web\"><|DSML|parameter name=\"query\">real</|DSML|parameter></|DSML|invoke></|DSML|calls>";
        List<PseudoToolCalls.Parsed> found = PseudoToolCalls.parse(mixed);
        assertEquals(1, found.size());
        String cleaned = PseudoToolCalls.stripText(mixed, found);
        assertTrue(cleaned.contains("```xml\n<|DSML|calls></|DSML|calls>\n```"));
        assertFalse(cleaned.contains("real"));
        assertTrue(cleaned.contains("再补充一句。"));
    }

    @Test
    void unknownToolsBecomeNonActionableButStrippable() {
        String text = "<tool_call><function=get_weather><parameter=city>深圳</parameter></function></tool_call>";
        List<PseudoToolCalls.Parsed> items = PseudoToolCalls.parse(text);
        assertEquals(1, items.size());
        assertEquals("unknown", items.get(0).toolKind());
        assertEquals("", PseudoToolCalls.stripText(text, items));
    }

    @Test
    void safeEmitHoldsToolCallXmlAndDsmlButReleasesNormalText() {
        assertEquals("前缀。".length(), ChatTurnManager.dsmlSafeEmitLength("前缀。<tool_call><function=search"));
        assertEquals("前缀。".length(), ChatTurnManager.dsmlSafeEmitLength("前缀。<tool_c"));
        assertEquals("前缀。".length(), ChatTurnManager.dsmlSafeEmitLength("前缀。<func"));
        assertEquals("前缀。".length(), ChatTurnManager.dsmlSafeEmitLength("前缀。<sea"));
        assertEquals("前缀。".length(), ChatTurnManager.dsmlSafeEmitLength("前缀。<|DSML|calls>"));

        // 普通比较运算、HTML 标签、闭合代码行内提及不被误扣
        String plain = "if (a < b) { return c; } 这是 <div> 标签。";
        assertEquals(plain.length(), ChatTurnManager.dsmlSafeEmitLength(plain));
    }

    @Test
    void foreignModelFamilyDetectionBlocksCrossProviderMixups() {
        assertTrue(ChatTurnManager.isClearlyForeignModelFamily("deepseek|deepseek", "k3.2-flash"));
        assertTrue(ChatTurnManager.isClearlyForeignModelFamily("deepseek", "k3.1-pro"));
        assertTrue(ChatTurnManager.isClearlyForeignModelFamily("moonshotai-cn", "deepseek-flash"));
        assertFalse(ChatTurnManager.isClearlyForeignModelFamily("deepseek|deepseek", "deepseek-flash"));
        assertFalse(ChatTurnManager.isClearlyForeignModelFamily("deepseek|deepseek", "deepseek-v4-pro"));
        // 百炼/硅基流动等聚合中转站同时卖多家模型，绝不错误拦截
        assertFalse(ChatTurnManager.isClearlyForeignModelFamily("alibaba-cn", "k3.2-flash"));
        assertFalse(ChatTurnManager.isClearlyForeignModelFamily("openrouter", "deepseek-flash"));
    }

    @Test
    void noSearchDeclarationExplicitlyForbidsToolMarkup() {
        String off = ChatSearchService.declaration("bocha", true, false, false, false);
        assertTrue(off.contains("没有开启"));
        assertTrue(off.contains("严禁"));
        assertTrue(off.contains("DSML"));
        String exhausted = ChatSearchService.exhaustedDeclaration("bocha");
        assertTrue(exhausted.contains("严禁") || exhausted.contains("DSML"));
    }
}
