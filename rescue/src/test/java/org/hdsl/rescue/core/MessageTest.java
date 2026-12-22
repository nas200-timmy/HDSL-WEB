/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.core;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The text a user message sends to the model when it carries attachments:
/// document/text content is quoted inline, images stay out of the text (they
/// travel as image blocks), audio/video get a short note.
class MessageTest {

    @Test
    void textAttachmentsAreQuotedWithTheirNameAndContent() {
        Message m = Message.user("帮我看这个", null, List.of(
                new Message.Attachment("a1", "notes.md", "text/markdown", "text", 12, "第一行\n第二行")));
        String text = m.textWithAttachments();
        assertEquals("帮我看这个\n\n[附件: notes.md]\n第一行\n第二行", text);
    }

    @Test
    void documentsWithoutExtractedTextSaySoInsteadOfDroppingTheAttachment() {
        Message m = Message.user("读一下", null, List.of(
                new Message.Attachment("a2", "scan.pdf", "application/pdf", "document", 4000)));
        assertTrue(m.textWithAttachments().contains("[附件: scan.pdf]"));
        assertTrue(m.textWithAttachments().contains("未抽取到文本"));
    }

    @Test
    void imageAttachmentsAreNotRepeatedInTheText() {
        Message m = Message.user("看图", List.of("data:image/png;base64,AAAA"),
                List.of(new Message.Attachment("a3", "shot.png", "image/png", "image", 1234)));
        assertEquals("看图", m.textWithAttachments());
    }

    @Test
    void audioAndVideoGetANoteThatTheyAreStoredButNotSent() {
        Message m = Message.user("听一下", null, List.of(
                new Message.Attachment("a4", "call.mp3", "audio/mpeg", "audio", 100),
                new Message.Attachment("a5", "clip.mp4", "video/mp4", "video", 200)));
        String text = m.textWithAttachments();
        assertTrue(text.contains("[附件: call.mp3（音视频，已保存可预览，未发送给模型）]"), text);
        assertTrue(text.contains("clip.mp4"), text);
    }

    @Test
    void messagesWithoutAttachmentsKeepTheirContent() {
        assertEquals("hello", Message.user("hello").textWithAttachments());
        assertTrue(Message.user("").attachments().isEmpty());
        Message empty = Message.assistant("", null);
        assertEquals("", empty.textWithAttachments());
        assertFalse(empty.attachments().stream().findAny().isPresent());
    }

    @Test
    void attachmentOnlyMessageProducesItsQuotedBlocks() {
        Message m = Message.user("", null, List.of(
                new Message.Attachment("a6", "a.txt", "text/plain", "text", 3, "abc")));
        assertEquals("\n\n[附件: a.txt]\nabc", m.textWithAttachments());
    }
}
