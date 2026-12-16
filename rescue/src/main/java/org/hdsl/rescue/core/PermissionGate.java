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

import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/// Decides whether a tool call may run, must ask, or is refused.
///
/// Three layers, in order, so the strictest always wins:
///
/// 1. **Hard blocks** — secret files, the panel's own jar and process, and
///    self-destructive commands. These refuse in every mode and cannot be
///    unlocked by approval, because this agent runs inside the panel: killing
///    the panel kills the agent with it ("一荣俱荣，一损俱损").
/// 2. **Scope gates** — tools marked with a required developer scope refuse
///    until the session is elevated for that scope.
/// 3. **Mode** — read-only tools always allow; mutating tools follow the
///    session's [PermissionMode].
@NotNullByDefault
public final class PermissionGate {

    /// Paths that must never be read or written by the generic file tools.
    private static final List<String> SECRET_PATH_MARKERS = List.of(
            "/.env", "/id_rsa", "/id_ed25519", "/id_dsa", "/id_ecdsa",
            ".pem", "server.yaml", "developer.json", "/auth/", "/certs/");

    /// Command fragments that are refused regardless of mode.
    private static final List<String> DESTRUCTIVE_COMMANDS = List.of(
            "rm -rf /", "rm -rf /*", "rm -rf ~", ":(){ :|:&", "mkfs",
            "dd if=", "shutdown", "poweroff", "halt", "> /dev/sda");

    private final PermissionMode mode;
    private final Set<String> elevatedScopes;
    private final @Nullable Path panelJarPath;
    private final long panelPid;

    public PermissionGate(PermissionMode mode, Set<String> elevatedScopes,
                          @Nullable Path panelJarPath, long panelPid) {
        this.mode = mode;
        this.elevatedScopes = elevatedScopes == null ? Set.of() : Set.copyOf(elevatedScopes);
        this.panelJarPath = panelJarPath;
        this.panelPid = panelPid;
    }

    /// The decision for one tool call.
    public Decision decide(Tool tool, JsonObject args) {
        // 1. Hard blocks first: nothing below can relax these.
        String block = hardBlock(tool, args);
        if (block != null) {
            return Decision.DENY;
        }

        // 2. Scope gates: a tool that names a required scope refuses until the
        //    session carries it.
        String requiredScope = requiredScope(tool.name());
        if (requiredScope != null && !elevatedScopes.contains(requiredScope)) {
            return Decision.DENY;
        }

        // 3. Mode: read-only is always free; mutation follows the mode.
        if (!isMutatingCall(tool, args)) {
            return Decision.ALLOW;
        }
        return switch (mode) {
            case ASK -> Decision.ASK;
            case AUTO_EDIT -> isFileTool(tool) ? Decision.ALLOW : Decision.ASK;
            case YOLO -> Decision.ALLOW;
        };
    }

    /// Whether this specific call mutates state. Most tools answer statically
    /// ([Tool#mutates]); a multi-action tool like `git` mutates only for some
    /// actions (checkout), which is decided from its arguments here.
    private static boolean isMutatingCall(Tool tool, JsonObject args) {
        if (tool.mutates()) {
            return true;
        }
        if ("git".equals(tool.name())) {
            return "checkout".equalsIgnoreCase(stringArg(args, "action"));
        }
        return false;
    }

    /// The refusal reason for a hard-blocked or scope-blocked call, or null.
    public @Nullable String refusalReason(Tool tool, JsonObject args) {
        String block = hardBlock(tool, args);
        if (block != null) {
            return block;
        }
        String requiredScope = requiredScope(tool.name());
        if (requiredScope != null && !elevatedScopes.contains(requiredScope)) {
            return "tool '" + tool.name() + "' requires the '" + requiredScope
                    + "' developer scope; the user must elevate this session first";
        }
        return null;
    }

    /// Whether a call is hard-blocked (deny) vs merely needing a scope.
    public boolean isHardBlocked(Tool tool, JsonObject args) {
        return hardBlock(tool, args) != null;
    }

    private @Nullable String hardBlock(Tool tool, JsonObject args) {
        String name = tool.name();
        if ("read_file".equals(name) || "write_file".equals(name) || "edit_file".equals(name)) {
            String path = stringArg(args, "path");
            String secret = secretPath(path);
            if (secret != null) {
                return "access to '" + path + "' is blocked: it names a secret or panel-private file";
            }
            String jarBlock = jarPathBlock(path);
            if (jarBlock != null) {
                return jarBlock;
            }
        }
        if ("run_command".equals(name)) {
            String command = stringArg(args, "command");
            String cmdBlock = commandBlock(command);
            if (cmdBlock != null) {
                return cmdBlock;
            }
        }
        return null;
    }

    private @Nullable String secretPath(@Nullable String path) {
        if (path == null) {
            return null;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        for (String marker : SECRET_PATH_MARKERS) {
            if (lower.contains(marker.toLowerCase(Locale.ROOT))) {
                return marker;
            }
        }
        return null;
    }

    private @Nullable String jarPathBlock(@Nullable String path) {
        if (path == null || panelJarPath == null) {
            return null;
        }
        try {
            java.nio.file.Path target = java.nio.file.Path.of(path).toAbsolutePath().normalize();
            if (target.startsWith(panelJarPath.toAbsolutePath().normalize())) {
                return "modifying the panel's own running jar (" + target
                        + ") is forbidden: the agent lives inside it";
            }
        } catch (RuntimeException ignored) {
        }
        return null;
    }

    private @Nullable String commandBlock(@Nullable String command) {
        if (command == null) {
            return null;
        }
        String lower = command.toLowerCase(Locale.ROOT);
        for (String destructive : DESTRUCTIVE_COMMANDS) {
            if (lower.contains(destructive)) {
                return "command is blocked as self-destructive: " + destructive;
            }
        }
        // Refuse to signal the panel's own process (killing it kills the agent).
        if (panelPid > 0 && (lower.contains("kill") || lower.contains("pkill")
                || lower.contains("killall")) && lower.contains(String.valueOf(panelPid))) {
            return "command is blocked: it would signal the panel's own process (" + panelPid + ")";
        }
        return null;
    }

    /// The developer scope a tool requires, or null for an ungated tool.
    private static @Nullable String requiredScope(String toolName) {
        return switch (toolName) {
            case "instance_action", "build_panel" -> "instances:manage";
            case "mc_inspect", "mc_maintain" -> "mc:admin";
            default -> null;
        };
    }

    private static boolean isFileTool(Tool tool) {
        return switch (tool.name()) {
            case "write_file", "edit_file" -> true;
            default -> false;
        };
    }

    private static @Nullable String stringArg(JsonObject args, String key) {
        return args != null && args.has(key) && args.get(key).isJsonPrimitive()
                ? args.get(key).getAsString() : null;
    }
}
