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

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/// A minimal Server-Sent Events reader.
///
/// Reads `event:` / `data:` pairs line by line, supports multi-line `data:`
/// blocks, and stops at EOF or `[DONE]`. No external SSE library is used so
/// the rescue core stays dependency-light.
@NotNullByDefault
public final class SseReader {

    /// One parsed SSE event.
    public record Event(@Nullable String event, String data) {
    }

    private SseReader() {
    }

    /// Streams events from `in` to `consumer` until EOF.
    ///
    /// @param in       the response body stream
    /// @param consumer receives each complete event
    /// @throws IOException on read failure
    public static void read(InputStream in, Consumer<Event> consumer) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            StringBuilder data = new StringBuilder();
            String eventType = null;
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    // Blank line terminates an event.
                    if (data.length() > 0) {
                        consumer.accept(new Event(eventType, data.toString()));
                        data.setLength(0);
                        eventType = null;
                    }
                    continue;
                }
                if (line.startsWith(":")) {
                    continue; // comment / keepalive
                }
                if (line.startsWith("event:")) {
                    eventType = line.substring("event:".length()).trim();
                } else if (line.startsWith("data:")) {
                    if (data.length() > 0) {
                        data.append('\n');
                    }
                    data.append(line.substring("data:".length()).replaceFirst("^ ", ""));
                }
            }
            if (data.length() > 0) {
                consumer.accept(new Event(eventType, data.toString()));
            }
        }
    }
}
