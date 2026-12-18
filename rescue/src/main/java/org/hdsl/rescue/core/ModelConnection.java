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

/// How to reach a model endpoint.
///
/// Kept protocol-agnostic and flat so it can come from a panel account, an
/// environment variable, or a local endpoint with no key at all.
///
/// @param protocol       `openai` (Chat Completions) or `anthropic` (Messages)
/// @param baseUrl        the endpoint base, e.g. `https://api.deepseek.com`
/// @param apiKey         the bearer key, or empty for a keyless local endpoint
/// @param model          the model id to send
/// @param reasoningLevel the thinking level the user picked (empty = model default;
///                       `off`, `on`, `low`, `medium`, `high`, `xhigh`, `max`)
/// @param reasoningMode  how this model's thinking is controlled, or null when
///                       unknown (the clients then stay conservative)
@NotNullByDefault
public record ModelConnection(String protocol,
                              String baseUrl,
                              @Nullable String apiKey,
                              String model,
                              @Nullable String reasoningLevel,
                              @Nullable ReasoningMode reasoningMode) {

    public static final String PROTOCOL_OPENAI = "openai";
    public static final String PROTOCOL_ANTHROPIC = "anthropic";

    /// The plain four-field form: no explicit thinking level.
    public ModelConnection(String protocol, String baseUrl, @Nullable String apiKey, String model) {
        this(protocol, baseUrl, apiKey, model, null, null);
    }

    public boolean isAnthropic() {
        return PROTOCOL_ANTHROPIC.equalsIgnoreCase(protocol);
    }

    public boolean hasKey() {
        return apiKey != null && !apiKey.isBlank();
    }

    /// The base URL with a single trailing slash removed, so path joins do not
    /// produce `//v1/...`.
    public String base() {
        String b = baseUrl == null ? "" : baseUrl.trim();
        while (b.endsWith("/")) {
            b = b.substring(0, b.length() - 1);
        }
        return b;
    }

    /// The chosen thinking level, or empty when the model's own default applies.
    public String level() {
        return reasoningLevel == null ? "" : reasoningLevel.trim();
    }

    /// A copy with a different thinking level, keeping the resolved mode.
    public ModelConnection withReasoningLevel(@Nullable String level) {
        return new ModelConnection(protocol, baseUrl, apiKey, model,
                level == null || level.isBlank() ? null : level.trim(), reasoningMode);
    }

    /// A copy with the thinking level and mode cleared (used for the
    /// compaction summary request, which must not spend a thinking budget).
    public ModelConnection withoutReasoning() {
        return new ModelConnection(protocol, baseUrl, apiKey, model, null, null);
    }
}
