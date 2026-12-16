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
/// @param protocol `openai` (Chat Completions) or `anthropic` (Messages)
/// @param baseUrl  the endpoint base, e.g. `https://api.deepseek.com`
/// @param apiKey   the bearer key, or empty for a keyless local endpoint
/// @param model    the model id to send
@NotNullByDefault
public record ModelConnection(String protocol,
                              String baseUrl,
                              @Nullable String apiKey,
                              String model) {

    public static final String PROTOCOL_OPENAI = "openai";
    public static final String PROTOCOL_ANTHROPIC = "anthropic";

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
}
