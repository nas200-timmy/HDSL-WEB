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
 */
package org.jackhuang.hmcl.web.rescue;

import org.hdsl.rescue.core.Message;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The history a compaction leaves: the summary, the model's own hand-over kept
/// verbatim, the kept tail (with the CompactContext trigger pair stripped), and the reminder last.
class RescueCompactionHistoryTest {

    private static final String REMINDER = "<system-reminder>";

    @Test
    void theHandoverIsKeptVerbatimRightAfterTheSummary() {
        String handover = "我正在改 SessionRuntime 的压缩请求。\n"
                + "下一步：跑 :rescue:test。\n"
                + "不要重试 bash 里的 rm -rf /data（被硬阻断）。";
        List<Message> kept = RescueService.buildCompactedHistory("摘要正文", handover, 7,
                List.of(Message.user("最新请求")));
        assertEquals(4, kept.size());
        assertEquals("[历史上下文压缩摘要]\n摘要正文", kept.get(0).content());
        assertEquals("[压缩前模型自己写的交接]\n" + handover, kept.get(1).content(),
                "the hand-over must survive word for word");
        assertEquals("最新请求", kept.get(2).content(), "latest user request sits before the closing reminder");
        assertTrue(kept.get(3).content().startsWith(REMINDER));
        assertTrue(kept.get(3).content().contains("同样不是实时状态"),
                "the reminder must say the hand-over is not live state either");
        assertTrue(kept.get(3).content().contains("RecallContext"));
        assertTrue(kept.get(3).content().contains("不要重复调用 CompactContext"));
    }

    /// Automatic (host-initiated) compaction has no hand-over: the history must
    /// not grow an empty "交接" block.
    @Test
    void withoutAHandoverTheReminderStandsAlone() {
        List<Message> kept = RescueService.buildCompactedHistory("摘要", null, 0,
                List.of(Message.user("最新请求")));
        assertEquals(3, kept.size());
        assertEquals("[历史上下文压缩摘要]\n摘要", kept.get(0).content());
        assertEquals("最新请求", kept.get(1).content());
        assertTrue(kept.get(2).content().startsWith(REMINDER));
        assertFalse(kept.get(2).content().contains("你自己写的"));
        assertFalse(kept.get(2).content().contains("RecallContext"),
                "nothing was archived, so there is nothing to recall");
    }

    /// A blank hand-over is treated as none (a model that sends whitespace must
    /// not produce a message with only a prefix).
    @Test
    void aBlankHandoverIsTreatedAsNone() {
        List<Message> kept = RescueService.buildCompactedHistory("摘要", "   \n ", 1,
                List.of());
        assertEquals(2, kept.size());
        assertTrue(kept.get(1).content().startsWith(REMINDER));
    }

    /// The summary and the hand-over are both recognised as injected content, so
    /// the next compaction's search for "the latest real user request" skips them
    /// instead of anchoring on the model's own words.
    @Test
    void neitherSummaryNorHandoverCountsAsAUserRequest() {
        List<Message> kept = RescueService.buildCompactedHistory("摘要", "交接", 0, List.of());
        assertTrue(RescueService.isCompactionSummary(kept.get(0)));
        assertTrue(RescueService.isCompactionSummary(kept.get(1)));
        assertFalse(RescueService.isCompactionSummary(Message.user("真实请求")));
    }

    /// Multi-word archive queries match when every token appears (case-insensitive),
    /// rather than requiring the whole phrase as one substring (which silently
    /// returned 0 for "TaskStop timeout").
    @Test
    void archiveMultiWordQueryRequiresAllTokens() {
        assertTrue(RescueService.archiveNeedleMatches("TaskStop then timeout happened", "TaskStop timeout"));
        assertFalse(RescueService.archiveNeedleMatches("TaskStop only", "TaskStop timeout"));
        assertTrue(RescueService.archiveNeedleMatches("taskstop", "TaskStop"));
    }
}
