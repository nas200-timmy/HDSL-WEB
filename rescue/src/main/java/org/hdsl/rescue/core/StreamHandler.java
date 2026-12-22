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

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

/// The sink a model stream pushes into, one event at a time.
///
/// Both protocol adapters emit through this single shape, so the agent loop
/// never knows whether it is talking to OpenAI or Anthropic.
@NotNullByDefault
public interface StreamHandler {

    /// An incremental piece of assistant text.
    void onTextDelta(String text);

    /// An incremental piece of model reasoning/thinking text, when the
    /// provider exposes it separately from the answer.
    default void onThinkingDelta(String text) {
    }

    /// The provider reported a separate thinking-token count in usage
    /// (`completion_tokens_details.reasoning_tokens` on the OpenAI shape,
    /// `output_tokens_details.thinking_tokens` on Anthropic). Some endpoints
    /// write the thinking into the answer text (MiniMax coding-plan's M3),
    /// so this is the only evidence that thinking actually happened.
    default void onThinkingUsage(long tokens) {
    }

    /// The model has just named a tool it is about to call; arguments are
    /// still streaming. Lets a surface show "preparing <tool>" immediately.
    default void onToolPrepare(String name) {
    }

    /// A complete tool call was parsed from the stream.
    void onToolCall(ToolCall call);

    /// The turn finished.
    ///
    /// @param inputTokens  prompt tokens, when reported
    /// @param outputTokens completion tokens, when reported
    void onDone(@Nullable Long inputTokens, @Nullable Long outputTokens);

    /// The stream failed.
    void onError(String message);
}
