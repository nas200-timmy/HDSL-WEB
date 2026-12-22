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

import java.nio.file.Files;
import java.nio.file.Path;

/// Whether the panel process itself runs as root, and whether the root-only
/// tools (`pkg`, `root_file`) are switched on.
///
/// The rescue agent's ordinary tools act as the agent uid (1000 in a container,
/// the same uid brand instances use). System maintenance — installing a missing
/// package with apt/apk/dnf/zypper/pacman, rewriting a package source, editing
/// a root-owned `/etc` file — needs the panel's own identity instead, so those
/// two tools are only registered when the panel is root. On a bare deployment
/// the panel is not root, the tools do not exist at all, and the model never
/// sees them.
///
/// `HDSL_RESCUE_ROOT_TOOL=0` (or `false`/`off`/`no`) turns them off even for a
/// root panel, for operators who prefer to keep the agent away from system-wide
/// changes.
@NotNullByDefault
public final class RootAccess {

    private RootAccess() {
    }

    /// The effective uid of the running JVM, or `-1` when the platform has no
    /// notion of one. Linux reads `/proc/self/status`; macOS / FreeBSD / OpenBSD
    /// (no `/proc`) fall back to POSIX `id -u` via [HostPlatform].
    public static int effectiveUid() {
        return HostPlatform.effectiveUid();
    }

    /// The pure form of [#effectiveUid] over `/proc/self/status` contents.
    ///
    /// The `Uid:` line lists real, effective, saved and filesystem uids; the
    /// second number is the effective one, which is what decides permissions.
    ///
    /// @param procStatus the file contents, or `null`
    /// @return the effective uid, or `-1` when the line is missing
    static int parseEffectiveUid(@Nullable String procStatus) {
        if (procStatus == null) {
            return -1;
        }
        for (String line : procStatus.split("\\R")) {
            if (!line.startsWith("Uid:")) {
                continue;
            }
            String[] parts = line.substring("Uid:".length()).trim().split("\\s+");
            if (parts.length >= 2) {
                try {
                    return Integer.parseInt(parts[1]);
                } catch (NumberFormatException e) {
                    return -1;
                }
            }
        }
        return -1;
    }

    /// Whether this JVM runs as root.
    public static boolean isRoot() {
        return effectiveUid() == 0;
    }

    /// Whether the root-only tools should be registered.
    ///
    /// Root alone is not enough: an operator can set `HDSL_RESCUE_ROOT_TOOL=0`
    /// to keep the panel's own identity out of the agent's reach.
    public static boolean rootToolsEnabled() {
        return rootToolsEnabled(isRoot(), System.getenv("HDSL_RESCUE_ROOT_TOOL"));
    }

    /// The decision with its inputs named so a test can drive every branch.
    ///
    /// @param root      whether the JVM is root
    /// @param envToggle the value of `HDSL_RESCUE_ROOT_TOOL`, or `null`
    /// @return whether `pkg` / `root_file` are registered
    public static boolean rootToolsEnabled(boolean root, @Nullable String envToggle) {
        if (!root) {
            return false;
        }
        if (envToggle == null || envToggle.isBlank()) {
            return true;
        }
        String v = envToggle.trim().toLowerCase(java.util.Locale.ROOT);
        return !(v.equals("0") || v.equals("false") || v.equals("off") || v.equals("no"));
    }

    /// Throws a model-actionable refusal when the panel is not root.
    ///
    /// @throws ToolException always when not root
    public static void requireRoot() throws ToolException {
        requireRoot(isRoot());
    }

    /// The pure form of [#requireRoot].
    ///
    /// @param root whether this JVM is root
    /// @throws ToolException when not root
    public static void requireRoot(boolean root) throws ToolException {
        if (!root) {
            throw new ToolException("该工具需要面板进程以 root 运行；当前面板身份 uid " + effectiveUid()
                    + "（非 root 部署下 root 工具不注册）");
        }
    }

    private static @Nullable String readQuietly(Path file) {
        try {
            return Files.readString(file);
        } catch (Exception e) {
            return null;
        }
    }
}
