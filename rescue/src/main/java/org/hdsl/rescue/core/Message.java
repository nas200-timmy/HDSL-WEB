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

import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// One message in the conversation, in the neutral form every model client and
/// the session file share.
///
/// The rescue core keeps its own message shape rather than leaking a vendor
/// SDK's, so OpenAI and Anthropic are two thin adapters over the same loop.
///
/// @param role        who produced this message
/// @param content     the text part (may be empty for a pure tool-call turn)
/// @param toolCalls   tool calls the assistant asked for (assistant only)
/// @param toolCallId  the call this is the result for (tool role only)
/// @param name        the tool name (tool role only)
/// @param isError     whether a tool result reports a failure
/// @param images      image data URLs attached to a user message
/// @param attachments files (image / document / text / audio / video) attached
///                    to a user message; see [Attachment]
/// @param thinking    the model's reasoning/thinking text for this assistant
///                    message, kept for review only (never sent back to the
///                    model: most providers reject reasoning_content in input)
/// @param model       for assistant messages, the model id that produced it
///                    (e.g. `deepseek-flash`, `k3.2-flash`), so a conversation
///                    spanning model switches never confuses authorship
/// @param origin      server-attributed user-message origin (for example
///                    `external_headless`). It is set only by server-side
///                    callers and is what makes the injected envelope visible
///                    as server-authored in the session UI; ordinary messages
///                    leave it null.
public record Message(Role role,
                      String content,
                      @Nullable List<ToolCall> toolCalls,
                      @Nullable String toolCallId,
                      @Nullable String name,
                      boolean isError,
                      @Nullable java.util.List<String> images,
                      @Nullable java.util.List<Attachment> attachments,
                      @Nullable String thinking,
                      @Nullable String model,
                      @Nullable String origin) {

    public enum Role {SYSTEM, USER, ASSISTANT, TOOL}

    /// One file attached to a user message. The session file keeps only the
    /// metadata (id / name / mime / kind / size); [text] is the extracted text
    /// of a document or text attachment, filled in memory when the history is
    /// hydrated and never written into the JSONL.
    ///
    /// @param id   the attachment store id (`/api/rescue/attachments/{id}`)
    /// @param kind `image`, `document`, `text`, `audio` or `video`
    /// @param size original size in bytes
    /// @param text extracted text (documents and text files), or null
    public record Attachment(String id, String name, String mime, String kind, long size,
                             @Nullable String text) {

        public Attachment(String id, String name, String mime, String kind, long size) {
            this(id, name, mime, kind, size, null);
        }

        public Attachment withText(@Nullable String text) {
            return new Attachment(id, name, mime, kind, size, text);
        }
    }

    /// The ten-argument form kept for existing callers; origin is null.
    public Message(Role role, String content, @Nullable List<ToolCall> toolCalls,
                   @Nullable String toolCallId, @Nullable String name, boolean isError,
                   @Nullable java.util.List<String> images,
                   @Nullable java.util.List<Attachment> attachments,
                   @Nullable String thinking,
                   @Nullable String model) {
        this(role, content, toolCalls, toolCallId, name, isError, images, attachments, thinking, model, null);
    }

    /// The seven-argument form: a message without attachments.
    public Message(Role role, String content, @Nullable List<ToolCall> toolCalls,
                   @Nullable String toolCallId, @Nullable String name, boolean isError,
                   @Nullable java.util.List<String> images) {
        this(role, content, toolCalls, toolCallId, name, isError, images, null, null, null);
    }

    /// The eight-argument form: a message without thinking.
    public Message(Role role, String content, @Nullable List<ToolCall> toolCalls,
                   @Nullable String toolCallId, @Nullable String name, boolean isError,
                   @Nullable java.util.List<String> images,
                   @Nullable java.util.List<Attachment> attachments) {
        this(role, content, toolCalls, toolCallId, name, isError, images, attachments, null, null);
    }

    /// Nine-argument form without model attribution (for non-assistant or legacy callers).
    public Message(Role role, String content, @Nullable List<ToolCall> toolCalls,
                   @Nullable String toolCallId, @Nullable String name, boolean isError,
                   @Nullable java.util.List<String> images,
                   @Nullable java.util.List<Attachment> attachments,
                   @Nullable String thinking) {
        this(role, content, toolCalls, toolCallId, name, isError, images, attachments, thinking, null);
    }

    /// Never null: an empty list when the message carries no attachments.
    public List<Attachment> attachments() {
        return attachments == null ? List.of() : attachments;
    }

    public static Message system(String text) {
        return new Message(Role.SYSTEM, text, null, null, null, false, null, null, null, null);
    }

    public static Message user(String text) {
        return new Message(Role.USER, text, null, null, null, false, null, null, null, null);
    }

    public static Message user(String text, @Nullable java.util.List<String> images) {
        return user(text, images, null);
    }

    public static Message user(String text, @Nullable java.util.List<String> images,
                               @Nullable java.util.List<Attachment> attachments) {
        return user(text, images, attachments, null);
    }

    /// A user message with a server-attributed origin. The envelope itself is
    /// in [content] for the model and the reader; [origin] is the non-spoofable
    /// marker the UI uses to render it as server-injected.
    public static Message user(String text, @Nullable java.util.List<String> images,
                               @Nullable java.util.List<Attachment> attachments,
                               @Nullable String origin) {
        return new Message(Role.USER, text, null, null, null, false,
                images == null || images.isEmpty() ? null : java.util.List.copyOf(images),
                attachments == null || attachments.isEmpty() ? null : java.util.List.copyOf(attachments),
                null, null, origin);
    }

    public static Message assistant(String text, @Nullable List<ToolCall> calls) {
        return assistant(text, calls, null);
    }

    /// An assistant message that also carries the model's thinking text, which
    /// is shown for review but never sent back to the model.
    public static Message assistant(String text, @Nullable List<ToolCall> calls,
                                    @Nullable String thinking) {
        return assistant(text, calls, thinking, null);
    }

    /// An assistant message attributed to the model id that produced it.
    public static Message assistant(String text, @Nullable List<ToolCall> calls,
                                    @Nullable String thinking, @Nullable String model) {
        String reason = thinking == null || thinking.isBlank() ? null : thinking;
        String modelId = model == null || model.isBlank() ? null : model;
        return new Message(Role.ASSISTANT, stripAttributionEcho(text), calls, null, null, false,
                null, null, reason, modelId);
    }

    /// Models used to be shown an injected transcript tag when a history reply
    /// came from another model, and some models learned to echo that tag at the
    /// start of their own answers. Strip any such echoed tags from assistant
    /// content so stored history and prompts stay clean.
    private static final Pattern ATTRIBUTION_ECHO = Pattern.compile(
            "^\\s*\\[本条历史回复由模型 [^\\]\\r\\n]+ 生成，非当前模型 [^\\]\\r\\n]+ 本人发言\\]\\s*");

    public static String stripAttributionEcho(@Nullable String text) {
        if (text == null || text.isEmpty()) return "";
        String cleaned = text;
        while (true) {
            Matcher matcher = ATTRIBUTION_ECHO.matcher(cleaned);
            if (!matcher.find() || matcher.start() != 0) break;
            cleaned = cleaned.substring(matcher.end());
        }
        return cleaned;
    }

    public static Message toolResult(String toolCallId, String name, String content, boolean isError) {
        return new Message(Role.TOOL, content, null, toolCallId, name, isError, null, null, null, null);
    }

    public List<ToolCall> calls() {
        return toolCalls == null ? List.of() : toolCalls;
    }

    /// The text sent to the model for this message: the content plus one
    /// quoted block per document/text attachment (the same shape panel chat
    /// gives a model without native file support), and a short note for
    /// audio/video attachments, which are stored and previewable but not sent.
    /// Image attachments travel separately as [images].
    public String textWithAttachments() {
        String base = content == null ? "" : content;
        if (attachments == null || attachments.isEmpty()) {
            return base;
        }
        StringBuilder sb = new StringBuilder(base);
        for (Attachment a : attachments) {
            switch (a.kind()) {
                case "image" -> {
                    // Images are sent as image blocks via `images`, not as text.
                }
                case "text", "document" -> {
                    sb.append("\n\n[附件: ").append(a.name()).append(']');
                    String text = a.text();
                    if (text != null && !text.isBlank()) {
                        sb.append('\n').append(text);
                    } else {
                        sb.append("\n（未抽取到文本，仅收到文件名）");
                    }
                }
                default -> sb.append("\n\n[附件: ").append(a.name())
                        .append("（音视频，已保存可预览，未发送给模型）]");
            }
        }
        return sb.toString();
    }
}
