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

import java.io.IOException;
import java.util.List;

/// A streaming chat client for one model connection.
@NotNullByDefault
public interface ModelClient {

    /// Streams one chat completion, emitting deltas through `handler`.
    ///
    /// The implementation blocks until the stream ends, errors, or the calling
    /// thread is interrupted. Tool argument JSON is assembled across deltas by
    /// the adapter before [StreamHandler#onToolCall] fires.
    ///
    /// @param connection the endpoint and credentials
    /// @param messages   the conversation so far
    /// @param tools      the tools the model may call
    /// @param handler    the event sink
    /// @throws IOException          on transport or protocol failure
    /// @throws InterruptedException when cancelled
    void streamChat(ModelConnection connection,
                    List<Message> messages,
                    List<Tool> tools,
                    StreamHandler handler) throws IOException, InterruptedException;

    /// Aborts the in-flight HTTP request or response stream, if one is running.
    default void cancelCurrent() {
    }
}
