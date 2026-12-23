/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 */
package org.hdsl.rescue.core;

import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;

/// The pure policy of the panel's managed-runtime tool `panel_runtime_manage`.
///
/// Keeping the policy here (in the dependency-free `rescue` core) lets
/// [PermissionGate], [ShellPolicy] and [AgentLoop] agree on what is read-only,
/// which developer scope gates mutations, and whether one-click "approve for
/// this session" is allowed, without the core depending on the panel's web classes.
@NotNullByDefault
public final class RuntimePolicy {

    public static final String TOOL_NAME = "panel_runtime_manage";

    /// Mutating actions manage root-owned directories under the data directory,
    /// the same trust level as installing OS packages or writing system files.
    public static final String MANAGE_SCOPE = "root:system";

    private RuntimePolicy() {
    }

    public static String actionOf(@Nullable JsonObject args) {
        String action = args != null && args.has("action") && args.get("action").isJsonPrimitive()
                ? args.get("action").getAsString() : null;
        return action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
    }

    /// Only `list`, `resolve` (and an omitted action, which executes as `list`)
    /// are read-only. Unknown actions count as mutating so a typo never runs free
    /// through a gate that errs closed.
    public static boolean isMutating(@Nullable JsonObject args) {
        return switch (actionOf(args)) {
            case "", "list", "resolve" -> false;
            default -> true;
        };
    }

    /// Uninstalling and bulk cleanup are never covered by a previous "approve
    /// for this session" choice: the user sees the exact version and who uses it.
    public static boolean sessionApprovalAllowed(@Nullable JsonObject args) {
        return switch (actionOf(args)) {
            case "uninstall", "cleanup" -> false;
            default -> true;
        };
    }

    /// The developer scope a call requires, or `null` for read-only actions.
    public static @Nullable String requiredScope(@Nullable JsonObject args) {
        return isMutating(args) ? MANAGE_SCOPE : null;
    }

    /// Whether this call must ask the user even in `yolo` (完全自动) mode.
    ///
    /// `uninstall` and `cleanup` remove root-owned directories that cannot be
    /// restored from git; the user's rule is explicit — in 完全自动 they run
    /// (the model must state what it is doing), in other modes they always wait
    /// on an approval card, and the card names every consumer of that runtime.
    public static boolean mustAsk(@Nullable JsonObject args, PermissionMode mode) {
        return isMutating(args) && mode != PermissionMode.YOLO;
    }
}
