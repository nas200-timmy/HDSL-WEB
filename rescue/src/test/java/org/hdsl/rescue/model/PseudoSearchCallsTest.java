/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.model;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The `<search><query>…</query></search>` pseudo-call recovery, with the two
/// regressions from the panel chat pinned down: a reply that only *mentions*
/// `<search>` must never be truncated, and the markup must not leak into the
/// visible reply when it really is a call.
class PseudoSearchCallsTest {

    private static final Set<String> TOOLS = Set.of("WebSearch", "Bash", "Read");

    @Test
    void aSearchMarkupBlockBecomesAWebSearchCallAndIsStripped() {
        String text = "先查一下。\n<search>\n<query>deepseek v4 release</query>\n</search>\n然后继续。";
        List<DsmlToolCalls.Call> calls = PseudoSearchCalls.parse(text, TOOLS);
        assertEquals(1, calls.size());
        assertEquals("WebSearch", calls.get(0).name());
        assertTrue(calls.get(0).argumentsJson().contains("deepseek v4 release"));

        String visible = PseudoSearchCalls.strip(text, TOOLS);
        assertFalse(visible.contains("<search"), visible);
        assertFalse(visible.contains("<query"), visible);
        assertTrue(visible.contains("先查一下。"), visible);
        assertTrue(visible.contains("然后继续。"), visible);
    }

    /// The 0.6.102 chat bug: a reply that merely writes about the `<search>`
    /// tag (no parseable `<query>`) was cut off from `<search` to the end.
    @Test
    void aProseMentionOfTheSearchTagNeverTruncatesTheAnswer() {
        String text = "正文里提到 `<search>` 标签，但没有 query，不该当成调用";
        assertTrue(PseudoSearchCalls.parse(text, TOOLS).isEmpty());
        assertEquals(text, PseudoSearchCalls.strip(text, TOOLS));

        String longer = "标签 `<search>` 是伪工具调用用的。\n"
                + "下面这段是真正的回答，绝不能被截断：\n"
                + "1. 第一点\n2. 第二点\n3. 第三点\n";
        assertTrue(PseudoSearchCalls.parse(longer, TOOLS).isEmpty());
        assertEquals(longer, PseudoSearchCalls.strip(longer, TOOLS));

        // An opening tag with body text that is not a <query> is prose too.
        String example = "<search>这里写说明文字</search> 之后继续回答";
        assertTrue(PseudoSearchCalls.parse(example, TOOLS).isEmpty());
        assertEquals(example, PseudoSearchCalls.strip(example, TOOLS));

        // A block with an empty <query> is not a call either.
        String empty = "<search><query></query></search> 后面还有正文";
        assertTrue(PseudoSearchCalls.parse(empty, TOOLS).isEmpty());
        assertEquals(empty, PseudoSearchCalls.strip(empty, TOOLS));
    }

    @Test
    void onlyTheDeclaredSearchToolIsInvoked() {
        String text = "<search><query>hello</query></search>";
        assertTrue(PseudoSearchCalls.parse(text, Set.of("Bash", "Read")).isEmpty());
        assertEquals(text, PseudoSearchCalls.strip(text, Set.of("Bash", "Read")));
        assertTrue(PseudoSearchCalls.parse(text, Set.of()).isEmpty());
        assertTrue(PseudoSearchCalls.parse(text, null).isEmpty());

        // Whichever spelling was declared is the tool that gets called.
        assertEquals("search_web",
                PseudoSearchCalls.parse(text, Set.of("search_web")).get(0).name());
    }

    @Test
    void aTruncatedBlockStillYieldsItsQuery() {
        // The stream stopped after a complete <query> but before </search>.
        String cut = "前言\n<search><query>deepseek v4</query>";
        List<DsmlToolCalls.Call> calls = PseudoSearchCalls.parse(cut, TOOLS);
        assertEquals(1, calls.size());
        assertEquals("WebSearch", calls.get(0).name());
        assertTrue(calls.get(0).argumentsJson().contains("deepseek v4"));

        String visible = PseudoSearchCalls.strip(cut, TOOLS);
        assertEquals("前言", visible);

        // Truncated before any complete <query> is prose: keep it.
        String noQuery = "前言\n<search>这只是提到标签";
        assertTrue(PseudoSearchCalls.parse(noQuery, TOOLS).isEmpty());
        assertEquals(noQuery, PseudoSearchCalls.strip(noQuery, TOOLS));
        String halfQuery = "前言\n<search><query>deepseek v4";
        assertTrue(PseudoSearchCalls.parse(halfQuery, TOOLS).isEmpty());
        assertEquals(halfQuery, PseudoSearchCalls.strip(halfQuery, TOOLS));
    }

    @Test
    void severalQueriesBecomeSeveralCallsAndLongQueriesAreClipped() {
        String text = "<search><query>one</query><query>two</query><query>three</query></search>";
        List<DsmlToolCalls.Call> calls = PseudoSearchCalls.parse(text, TOOLS);
        assertEquals(3, calls.size());
        assertTrue(calls.get(0).argumentsJson().contains("one"));
        assertTrue(calls.get(1).argumentsJson().contains("two"));

        String longQuery = "<search><query>" + "q".repeat(300) + "</query></search>";
        List<DsmlToolCalls.Call> clipped = PseudoSearchCalls.parse(longQuery, TOOLS);
        assertEquals(1, clipped.size());
        assertFalse(clipped.get(0).argumentsJson().contains("q".repeat(200)),
                "the query must be clipped to 128 characters");
    }

    @Test
    void tagNameSpellingsAreAccepted() {
        for (String tag : new String[]{"search", "search_web", "websearch"}) {
            String text = "<" + tag + "><query>x</query></" + tag + ">";
            List<DsmlToolCalls.Call> calls = PseudoSearchCalls.parse(text, TOOLS);
            assertEquals(1, calls.size(), tag);
            assertEquals("", PseudoSearchCalls.strip(text, TOOLS));
        }
    }

    /// Streaming: a real call is held back so its markup never flashes into
    /// the reply, and the text around it still streams.
    @Test
    void streamingHoldsTheMarkupOfARealCall() {
        String[] deltas = {
                "先查一下。\n<sea", "rch>\n<que", "ry>deepseek v4</query>\n</sea", "rch>\n然后回答。"};
        StringBuilder held = new StringBuilder();
        StringBuilder emitted = new StringBuilder();
        for (String delta : deltas) {
            held.append(delta);
            int safe = PseudoSearchCalls.safeEmitLength(held);
            if (safe > 0) {
                emitted.append(held, 0, safe);
                held.delete(0, safe);
            }
        }
        assertFalse(emitted.toString().contains("<sea"), "markup must not leak: " + emitted);
        assertTrue(emitted.toString().contains("先查一下。"), emitted.toString());

        String tail = held.toString();
        List<DsmlToolCalls.Call> calls = PseudoSearchCalls.parse(tail, TOOLS);
        assertEquals(1, calls.size());
        String rest = PseudoSearchCalls.strip(tail, TOOLS);
        assertFalse(rest.contains("<sea"), rest);
        assertTrue(rest.contains("然后回答。"), rest);
    }

    /// Streaming: prose that mentions `<search>` is not held for long — once
    /// the body is clearly not a `<query>`, the text is released at once, so
    /// the answer is never seen stalling.
    @Test
    void streamingReleasesProseMentionImmediately() {
        StringBuilder held = new StringBuilder();
        StringBuilder emitted = new StringBuilder();
        for (String delta : new String[]{"用 `<sea", "rch>` 标签表示", "搜索，后面是正文。"}) {
            held.append(delta);
            int safe = PseudoSearchCalls.safeEmitLength(held);
            if (safe > 0) {
                emitted.append(held, 0, safe);
                held.delete(0, safe);
            }
        }
        assertEquals("用 `<search>` 标签表示搜索，后面是正文。", emitted.toString());
        assertEquals("", held.toString());
    }

    @Test
    void holdStartFollowsTheRules() {
        assertEquals(5, PseudoSearchCalls.holdStart("hello"));
        assertEquals(3, PseudoSearchCalls.holdStart("abc<"));
        assertEquals(3, PseudoSearchCalls.holdStart("abc<se"));
        assertEquals(3, PseudoSearchCalls.holdStart("abc<search"));
        assertEquals(3, PseudoSearchCalls.holdStart("abc<search>"));
        assertEquals(3, PseudoSearchCalls.holdStart("abc<search><query>foo"));
        // The opening tag is followed by plain prose -> not held.
        assertEquals("abc<search> 说明文字".length(),
                PseudoSearchCalls.holdStart("abc<search> 说明文字"));
        // Not a search tag at all.
        assertEquals("abc <span>".length(), PseudoSearchCalls.holdStart("abc <span>"));
        assertEquals("a < b".length(), PseudoSearchCalls.holdStart("a < b"));
        // An unclosed block that is call-like is held only up to the cap.
        String longOpen = "<search><query>" + "a".repeat(2_500);
        assertEquals(longOpen.length(), PseudoSearchCalls.holdStart(longOpen));
        String shortOpen = "<search><query>" + "a".repeat(10);
        assertEquals(0, PseudoSearchCalls.holdStart(shortOpen));
    }

    @Test
    void theCombinedHoldStillCoversDsml() {
        String dsml = "hi <|DSML|calls>";
        assertEquals(3, PseudoSearchCalls.safeEmitLength(dsml));
        assertEquals(2, PseudoSearchCalls.safeEmitLength("hi<"));
        assertEquals("plain".length(), PseudoSearchCalls.safeEmitLength("plain"));
    }

    /// A delta can end in the middle of a surrogate pair or a CRLF; those two
    /// characters are held one delta longer so the sanitizer neither splits an
    /// emoji nor doubles a newline.
    @Test
    void aSplitSurrogateOrCrLfIsHeldOneDeltaLonger() {
        String half = "ok \uD83D";
        assertEquals(3, PseudoSearchCalls.safeEmitLength(half));
        assertEquals(2, PseudoSearchCalls.safeEmitLength("ok\r"));
        // Once the pair completes (or the CR is not followed by LF) it is emitted.
        assertEquals("ok \uD83D\uDE00".length(), PseudoSearchCalls.safeEmitLength("ok \uD83D\uDE00"));
        assertEquals("ok\rx".length(), PseudoSearchCalls.safeEmitLength("ok\rx"));
    }
}
