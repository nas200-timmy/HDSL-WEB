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

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/// The policy of the two root-only tools: `pkg` (package managers and package
/// sources) and `root_file` (cat / write with the panel's own identity).
///
/// Both tools are one call name with many actions, like `Git`, so the
/// permission gate cannot rely on the static `mutates()` flag. This class
/// answers the two questions the gate needs:
///
/// - which actions change the system ([#isMutating]), and
/// - which paths stay forbidden even for root ([#pathBlockReason]).
@NotNullByDefault
public final class RootPolicy {

    /// The developer scope required for the mutating actions of both tools.
    public static final String ROOT_SCOPE = "root:system";

    /// Filesystem trees that are never edited or read through `root_file`:
    /// kernel and device state belongs to the kernel itself, and `/proc`
    /// holds other processes' environments and memory.
    private static final List<String> BLOCKED_TREES = List.of("/proc", "/sys", "/dev");

    private RootPolicy() {
    }

    /// The `action` argument, lowercased and trimmed, or an empty string.
    public static String actionOf(@Nullable JsonObject args) {
        if (args == null || !args.has("action") || !args.get("action").isJsonPrimitive()) {
            return "";
        }
        String action = args.get("action").getAsString();
        return action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
    }

    /// A string-array argument (or a single string accepted for convenience).
    public static List<String> stringList(@Nullable JsonObject args, String key) {
        List<String> out = new ArrayList<>();
        if (args == null || !args.has(key)) {
            return out;
        }
        JsonElement el = args.get(key);
        if (el.isJsonArray()) {
            JsonArray arr = el.getAsJsonArray();
            for (JsonElement item : arr) {
                if (item.isJsonPrimitive()) {
                    out.add(item.getAsString());
                }
            }
        } else if (el.isJsonPrimitive()) {
            out.add(el.getAsString());
        }
        return out;
    }

    /// Whether a call of one of the root-only tools changes the system.
    ///
    /// Unknown actions count as mutating: a gate that errs open on a typo is a
    /// gate that will be bypassed by one.
    ///
    /// @param toolName `pkg` or `root_file`
    /// @param args     the parsed arguments
    /// @return whether the call needs approval / the `root:system` scope
    public static boolean isMutating(@Nullable String toolName, @Nullable JsonObject args) {
        String action = actionOf(args);
        if ("pkg".equals(toolName)) {
            return switch (action) {
                case "detect", "search", "info", "status", "verify", "sources_list" -> false;
                default -> true;
            };
        }
        if ("root_file".equals(toolName)) {
            return switch (action) {
                case "read", "stat", "list_backups" -> false;
                default -> true;
            };
        }
        return true;
    }

    /// Whether `path` is forbidden for `root_file` (read or write), or `null`
    /// when it may be used.
    ///
    /// The rules, in order: the path must be absolute; `/proc`, `/sys` and
    /// `/dev` are out of bounds; every secret marker the file tools honor
    /// applies here too, on the literal path and on the resolved target (so a
    /// symlink cannot smuggle a secret through an innocent name); a write to
    /// the panel's own running jar is refused because the agent lives inside
    /// it.
    ///
    /// @param rawPath   the path the model wrote
    /// @param write     whether the call would write
    /// @param panelJar  the panel's jar path, or `null` when unknown
    /// @return the refusal reason, or `null` when allowed
    public static @Nullable String pathBlockReason(@Nullable String rawPath, boolean write,
                                                   @Nullable Path panelJar) {
        if (rawPath == null || rawPath.isBlank()) {
            return "path is required";
        }
        Path raw;
        try {
            raw = Path.of(rawPath);
        } catch (RuntimeException e) {
            return "invalid path: " + rawPath;
        }
        if (!raw.isAbsolute()) {
            return "root_file requires an absolute path: " + rawPath;
        }
        Path normalized = raw.normalize();
        String direct = PermissionGate.secretMarker(normalized.toString());
        if (direct != null) {
            return "access to '" + rawPath + "' is blocked: it names a secret or panel-private file (" + direct + ")";
        }
        Path real = normalized;
        try {
            if (Files.exists(normalized)) {
                real = normalized.toRealPath();
            } else if (Files.isSymbolicLink(normalized) && normalized.getParent() != null) {
                real = normalized.getParent().resolve(Files.readSymbolicLink(normalized)).normalize();
            }
        } catch (IOException ignored) {
            // Check what we have textually below.
        }
        String resolved = PermissionGate.secretMarker(real.toString());
        if (resolved != null) {
            return "access to '" + rawPath + "' is blocked: it resolves to a secret or panel-private file ("
                    + resolved + ")";
        }
        for (Path candidate : List.of(normalized, real)) {
            for (String tree : BLOCKED_TREES) {
                if (candidate.startsWith(tree)) {
                    return "access to '" + rawPath + "' is blocked: " + tree
                            + " is kernel state and not reachable through root_file (use Bash for read-only probes)";
                }
            }
        }
        if (write && panelJar != null) {
            Path jar = panelJar.toAbsolutePath().normalize();
            for (Path candidate : List.of(normalized, real)) {
                if (candidate.equals(jar) || candidate.startsWith(jar)) {
                    return "modifying the panel's own running jar (" + candidate
                            + ") is forbidden: the agent lives inside it";
                }
            }
        }
        return null;
    }

    /// A short human summary of a root tool call for the approval card, or
    /// `null` when the call is not one of the root tools.
    ///
    /// @param toolName the tool name
    /// @param args     parsed arguments, or `null`
    /// @return a one-line preview
    public static @Nullable String preview(@Nullable String toolName, @Nullable JsonObject args) {
        if (!"pkg".equals(toolName) && !"root_file".equals(toolName)) {
            return null;
        }
        String action = actionOf(args);
        StringBuilder out = new StringBuilder(toolName).append(' ');
        out.append(action.isEmpty() ? "(no action)" : action);
        if ("pkg".equals(toolName)) {
            List<String> pkgs = stringList(args, "packages");
            if (!pkgs.isEmpty()) {
                out.append(' ').append(String.join(" ", pkgs));
            }
            if (args != null && args.has("query") && args.get("query").isJsonPrimitive()) {
                out.append(" query=").append(args.get("query").getAsString());
            }
            if (args != null && args.has("mirror") && args.get("mirror").isJsonPrimitive()) {
                out.append(" mirror=").append(args.get("mirror").getAsString());
            }
        } else {
            if (args != null && args.has("path") && args.get("path").isJsonPrimitive()) {
                out.append(' ').append(args.get("path").getAsString());
            }
            if (args != null && args.has("backup") && args.get("backup").isJsonPrimitive()) {
                out.append(' ').append(args.get("backup").getAsString());
            }
        }
        return out.length() > 160 ? out.substring(0, 160) + "…" : out.toString();
    }
}
