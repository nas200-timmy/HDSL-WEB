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

import java.util.List;
import java.util.Locale;

/// Which `Git` tool actions read and which write.
///
/// The tool is one call name with many actions, so [Tool#mutates] alone cannot
/// answer "may this call run without approval?" — `status` reads, `commit`
/// writes, `reset --hard` is high-impact. The permission gate, plan mode and
/// the approval card all ask here instead, so the three never disagree.
@NotNullByDefault
public final class GitPolicy {

    /// Every action the `Git` tool accepts, in the order the description lists.
    public static final List<String> ACTIONS = List.of(
            "status", "diff", "log", "show", "ls-files", "rev-parse", "tag", "remote",
            "ls-remote", "reflog", "rev-list", "merge-base",
            "branch", "init", "clone", "add", "commit", "checkout", "reset", "push",
            "fetch", "pull", "merge", "rebase", "cherry-pick", "stash", "rm", "mv", "which");

    private GitPolicy() {
    }

    /// The action named by the call args, lower-cased, or null when absent.
    public static @Nullable String actionOf(@Nullable JsonObject args) {
        if (args == null || !args.has("action") || !args.get("action").isJsonPrimitive()) {
            return null;
        }
        String action = args.get("action").getAsString().trim().toLowerCase(Locale.ROOT);
        return action.isEmpty() ? null : action;
    }

    /// Whether this call changes the repository or the work tree. Unknown or
    /// missing actions count as read-only here: the tool itself rejects them.
    public static boolean isMutating(@Nullable JsonObject args) {
        String action = actionOf(args);
        if (action == null) {
            return false;
        }
        return switch (action) {
            case "status", "diff", "log", "show", "ls-files", "rev-parse", "tag", "remote",
                    "ls-remote", "reflog", "rev-list", "merge-base", "which" -> false;
            // `branch` lists refs; a name creates/moves one, `delete` removes one and
            // `set_upstream` writes branch.<name>.* config.
            case "branch" -> textArg(args, "name") != null
                    || textArg(args, "set_upstream") != null
                    || boolArg(args, "delete");
            // `stash list` only reads the stash stack; every other op writes.
            case "stash" -> {
                String op = textArg(args, "op");
                yield op == null || !"list".equalsIgnoreCase(op.trim());
            }
            default -> true;
        };
    }

    /// A non-blank text argument, or null.
    public static @Nullable String textArg(@Nullable JsonObject args, String key) {
        if (args == null || !args.has(key) || !args.get(key).isJsonPrimitive()) {
            return null;
        }
        String value = args.get(key).getAsString();
        return value.isBlank() ? null : value;
    }

    /// Positional refs/ranges/remotes/branch names must never be parsed as git flags:
    /// even "read-only" subcommands accept `--output=<file>` (writes files) or
    /// `--upload-pack=<cmd>` (spawns a local shell command). Both backends call this.
    public static void requireNotOption(@Nullable String value, String label) throws ToolException {
        if (value != null && value.stripLeading().startsWith("-")) {
            throw new ToolException(label + " must not start with '-' (option-like values are refused for git safety): " + value);
        }
    }

    /// A boolean argument, or false when missing/non-boolean.
    public static boolean boolArg(@Nullable JsonObject args, String key) {
        if (args == null || !args.has(key) || !args.get(key).isJsonPrimitive()) {
            return false;
        }
        try {
            return args.get(key).getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }
}
