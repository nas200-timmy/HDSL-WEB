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

/// One tool call a model asked for.
///
/// @param id            the vendor-assigned call id (echoed back in the result)
/// @param name          the tool to run
/// @param argumentsJson the raw JSON arguments, kept as text so the executor
///                      parses them once, against the tool's own schema
@NotNullByDefault
public record ToolCall(String id, String name, String argumentsJson) {
}
