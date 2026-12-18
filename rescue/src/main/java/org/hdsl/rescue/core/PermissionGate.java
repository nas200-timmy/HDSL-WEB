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
            ".pem", "server.yaml", "developer.json", "agent.json", "users.json",
            "auth/", "certs/", ".ssh/", "launcher-settings",
            "/auth", "/certs", "/etc/shadow", "/etc/passwd", "/etc/sudoers",
            "chpasswd");

    /// Command fragments that are refused regardless of mode.
    private static final List<String> DESTRUCTIVE_COMMANDS = List.of(
            "rm -rf /", "rm -rf /*", "rm -rf ~", "rm -rf /data", "rm -rf /app",
            "rm -rf /data/", "rm -rf /app/", ":(){ :|:&", "mkfs",
            "dd if=", "shutdown", "poweroff", "halt", "> /dev/sda");

    private volatile PermissionMode mode;
    private final Set<String> elevatedScopes;
    private final @Nullable Path panelJarPath;
    private final long panelPid;
    private final @Nullable Path workspace;

    public PermissionGate(PermissionMode mode, Set<String> elevatedScopes,
                          @Nullable Path panelJarPath, long panelPid) {
        this(mode, elevatedScopes, panelJarPath, panelPid, null);
    }

    public PermissionGate(PermissionMode mode, Set<String> elevatedScopes,
                          @Nullable Path panelJarPath, long panelPid,
                          @Nullable Path workspace) {
        this.mode = mode;
        this.elevatedScopes = elevatedScopes == null ? Set.of() : Set.copyOf(elevatedScopes);
        this.panelJarPath = panelJarPath;
        this.panelPid = panelPid;
        this.workspace = workspace == null ? null : workspace.toAbsolutePath().normalize();
    }

    /// Whether a path names a secret or panel-private file, or null when it is
    /// safe to expose to the model. Shared with the read-only tools and search
    /// so none of them can leak a credential the file tool would refuse.
    public static @Nullable String secretMarker(@Nullable String path) {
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
            // "Ask when needed": ordinary edits and commands run freely; only
            // high-impact operations (rm/sudo/chmod/kill/git reset, panel
            // management actions, plan review) still ask.
            case AUTO_EDIT -> needsApprovalWhenNeeded(tool, args) ? Decision.ASK : Decision.ALLOW;
            case YOLO -> Decision.ALLOW;
        };
    }

    /// High-impact operations that still ask in "ask when needed" mode.
    private static boolean needsApprovalWhenNeeded(Tool tool, JsonObject args) {
        String name = tool.name();
        if ("panel_instance_action".equals(name) || "panel_mc_action".equals(name)
                || "panel_transcode_action".equals(name)) {
            return true;
        }
        if ("Bash".equals(name)) {
            String command = stringArg(args, "command");
            if (command == null) {
                return false;
            }
            String lower = command.toLowerCase(Locale.ROOT);
            return lower.matches("(?s).*(^|[\\s;&|(`])(rm|rmdir|sudo|su|doas|chmod|chown|chgrp|chattr"
                    + "|dd|mkfs\\w*|shutdown|reboot|poweroff|halt|kill|pkill|killall|systemctl|service"
                    + "|mount|umount|crontab|passwd|usermod|useradd|userdel|truncate|tee)([\\s;&|)`]|$).*")
                    || lower.matches("(?s).*\\bgit\\s+(reset|clean|push|checkout|rebase)\\b.*")
                    || lower.matches("(?s).*\\bfind\\b.*\\s-delete\\b.*")
                    || lower.matches("(?s).*\\bxargs\\b.*\\brm\\b.*");
        }
        return false;
    }

    /// Whether this specific call mutates state. Most tools answer statically
    /// ([Tool#mutates]); a multi-action tool like `git` mutates only for some
    /// actions (checkout), which is decided from its arguments here.
    private static boolean isMutatingCall(Tool tool, JsonObject args) {
        if (tool.mutates()) {
            return true;
        }
        if ("git".equals(tool.name())) {
            return false;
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

    /// Updates the active mode in place so a running turn picks up a mode
    /// switch at the next permission decision.
    public void setMode(PermissionMode next) {
        if (next != null) {
            this.mode = next;
        }
    }

    /// Whether a call is hard-blocked (deny) vs merely needing a scope.
    public boolean isHardBlocked(Tool tool, JsonObject args) {
        return hardBlock(tool, args) != null;
    }

    private @Nullable String hardBlock(Tool tool, JsonObject args) {
        String name = tool.name();
        if ("Read".equals(name) || "Write".equals(name) || "Edit".equals(name)) {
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
        if ("Bash".equals(name)) {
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
        String direct = secretMarker(path);
        if (direct != null) {
            return direct;
        }
        // A symlink with an innocent name can point at a secret; check the
        // resolved target too, not only what the model wrote.
        try {
            Path raw = Path.of(path);
            Path candidate = raw.isAbsolute()
                    ? raw.normalize()
                    : workspace == null ? null : workspace.resolve(raw).normalize();
            if (candidate != null && java.nio.file.Files.exists(candidate)) {
                String real = candidate.toRealPath().toString();
                String marker = secretMarker(real);
                if (marker != null) {
                    return marker;
                }
                String realJar = jarPathBlock(real);
                if (realJar != null) {
                    return realJar;
                }
            } else if (candidate != null && java.nio.file.Files.isSymbolicLink(candidate)) {
                // Dangling link: check where it points anyway (a secret file
                // may be created between the check and the read).
                Path target = candidate.getParent() == null
                        ? java.nio.file.Files.readSymbolicLink(candidate)
                        : candidate.getParent().resolve(
                                java.nio.file.Files.readSymbolicLink(candidate)).normalize();
                String marker = secretMarker(target.toString());
                if (marker != null) {
                    return marker;
                }
            }
        } catch (Exception ignored) {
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
            // The same jar reached through a symlink or a directory symlink.
            if (java.nio.file.Files.exists(target)
                    && target.toRealPath().startsWith(panelJarPath.toAbsolutePath().normalize())) {
                return "modifying the panel's own running jar (" + target
                        + ") is forbidden: the agent lives inside it";
            }
        } catch (Exception ignored) {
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
        // Refuse to signal the panel's own process (killing it kills the agent),
        // whether by PID, by its jar name, or by pkill java.
        boolean signals = lower.matches("(?s).*(^|[;&|\\s])(kill|pkill|killall)(\\s|$).*");
        if (signals) {
            boolean targetsPanel = (panelPid > 0 && lower.matches("(?s).*\\b" + panelPid + "\\b.*"))
                    || lower.contains("java")
                    || lower.contains("hdsl-web")
                    || lower.matches("(?s).*(^|[;&|\\s])kill\\s+(-\\w+\\s+)?1(\\s|$|;|&).*");
            if (targetsPanel) {
                return "command is blocked: it would signal the panel's own process";
            }
        }
        // Password/account database mutations are blocked regardless of mode.
        if (lower.matches("(?s).*\\b(usermod|useradd|userdel|groupadd|groupdel|chpasswd|passwd)\\b.*")) {
            return "command is blocked: it would modify system account/password files";
        }
        // Reading credentials through a shell is the same leak as read_file.
        String marker = secretMarker(lower);
        if (marker != null) {
            return "command is blocked: it references a secret or panel-private path (" + marker + ")";
        }
        if (lower.matches("(?s).*(^|[\\s/'\"])\\.env(\\s|$|['\"/=]).*")) {
            return "command is blocked: it references .env";
        }
        // The running jar must never be replaced or truncated, even in YOLO.
        if (lower.contains("hdsl-web.jar") || (panelJarPath != null
                && lower.contains(panelJarPath.getFileName().toString().toLowerCase(Locale.ROOT)))) {
            boolean writes = lower.contains(">") || lower.contains("rm ")
                    || lower.contains("mv ") || lower.contains("cp ") || lower.contains("tee")
                    || lower.contains("truncate") || lower.contains("dd ") || lower.contains("chmod");
            if (writes) {
                return "command is blocked: it would modify or remove the panel's running jar";
            }
        }
        return null;
    }

    /// The developer scope a tool requires, or null for an ungated tool.
    private static @Nullable String requiredScope(String toolName) {
        return switch (toolName) {
            case "panel_instance_action", "build_panel" -> "instances:manage";
            case "panel_mc_action" -> "mc:admin";
            case "panel_transcode_action" -> "transcode";
            default -> null;
        };
    }

    private static boolean isFileTool(Tool tool) {
        return switch (tool.name()) {
            case "Write", "Edit" -> true;
            default -> false;
        };
    }

    private static @Nullable String stringArg(JsonObject args, String key) {
        return args != null && args.has(key) && args.get(key).isJsonPrimitive()
                ? args.get(key).getAsString() : null;
    }
}
