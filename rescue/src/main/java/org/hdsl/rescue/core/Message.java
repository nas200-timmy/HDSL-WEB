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
public record Message(Role role,
                      String content,
                      @Nullable List<ToolCall> toolCalls,
                      @Nullable String toolCallId,
                      @Nullable String name,
                      boolean isError,
                      @Nullable java.util.List<String> images) {

    public enum Role {SYSTEM, USER, ASSISTANT, TOOL}

    public static Message system(String text) {
        return new Message(Role.SYSTEM, text, null, null, null, false, null);
    }

    public static Message user(String text) {
        return new Message(Role.USER, text, null, null, null, false, null);
    }

    public static Message user(String text, @Nullable java.util.List<String> images) {
        return new Message(Role.USER, text, null, null, null, false,
                images == null || images.isEmpty() ? null : java.util.List.copyOf(images));
    }

    public static Message assistant(String text, @Nullable List<ToolCall> calls) {
        return new Message(Role.ASSISTANT, text == null ? "" : text, calls, null, null, false, null);
    }

    public static Message toolResult(String toolCallId, String name, String content, boolean isError) {
        return new Message(Role.TOOL, content, null, toolCallId, name, isError, null);
    }

    public List<ToolCall> calls() {
        return toolCalls == null ? List.of() : toolCalls;
    }
}
