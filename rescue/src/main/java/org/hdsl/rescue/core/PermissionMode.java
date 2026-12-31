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

/// The permission mode of a session.
///
/// These are the three shapes a session can take, mirroring the discipline the
/// panel uses elsewhere: read-only is always free; the modes differ only in
/// how much mutation they let through without asking.
public enum PermissionMode {

    /// Read-only tools run automatically; every mutating tool asks.
    ASK,

    /// Workspace file edits and ordinary commands run automatically; only
    /// the built-in dangerous-command guard (and panel-level actions that
    /// explicitly require confirmation) still ask.
    AUTO_EDIT,

    /// Routine edits and commands run automatically. Hard blocks (secret
    /// files, the panel's own jar/process, self-destructive commands) still
    /// refuse; they are not part of what this mode relaxes.
    YOLO;

    public static PermissionMode parse(String name, PermissionMode fallback) {
        if (name == null) {
            return fallback;
        }
        try {
            return PermissionMode.valueOf(name.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    public String id() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
