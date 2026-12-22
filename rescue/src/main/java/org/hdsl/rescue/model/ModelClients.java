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

import org.hdsl.rescue.core.ModelClient;
import org.hdsl.rescue.core.ModelConnection;
import org.jetbrains.annotations.NotNullByDefault;

/// Picks the right [ModelClient] for a connection's protocol.
@NotNullByDefault
public final class ModelClients {

    private ModelClients() {
    }

    /// The client for a connection. Anthropic goes to the Messages adapter;
    /// everything else is treated as OpenAI Chat Completions compatible.
    public static ModelClient forConnection(ModelConnection connection) {
        return connection.isAnthropic() ? new AnthropicClient() : new OpenAiClient();
    }
}
