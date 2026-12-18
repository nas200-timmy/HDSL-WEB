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

/// Fingerprint of a file captured when the agent last read or wrote it.
/// Used to reject edits/writes when the file changed on disk underneath the
/// model's view (undo checkpoints, shell commands, user edits, another agent).
public record FileStamp(long mtimeMs, long size, String sha256) {
}
