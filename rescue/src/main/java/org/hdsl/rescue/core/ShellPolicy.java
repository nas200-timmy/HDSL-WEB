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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// Shell-related policy shared by the agent loop, the permission gate and the
/// command tool: which program a command runs, whether it touches paths outside
/// the workspace, and which commands count as high-impact.
@NotNullByDefault
public final class ShellPolicy {

    private static final Pattern ABSOLUTE = Pattern.compile("(?<![\\w:/~])/(?:[^\\s'\";|&<>)]+)");
    private static final Pattern WINDOWS_ABSOLUTE = Pattern.compile(
            "(?i)(?<![\\w])([A-Z]:[\\\\/][^\\s'\";|&<>)]+)");

    private ShellPolicy() {
    }

    /// Free-approval granularity for a call: shell calls are keyed by the
    /// program they run (so approving `cat` does not approve `rm`); other tools
    /// are keyed by their name.
    public static String scopeKey(@Nullable String toolName, @Nullable JsonObject args) {
        String name = toolName == null ? "" : toolName;
        if ("Bash".equals(name)) {
            String command = args != null && args.has("command") && args.get("command").isJsonPrimitive()
                    ? args.get("command").getAsString() : "";
            String program = programOf(command);
            return "Bash:" + (program.isBlank() ? "?" : program);
        }
        return name;
    }

    /// The command's program name, skipping wrappers like `sudo`/`env`/`nice`
    /// and keeping only the last path segment.
    public static String programOf(@Nullable String command) {
        if (command == null) {
            return "";
        }
        String[] tokens = command.trim().split("\\s+");
        int index = 0;
        while (index < tokens.length - 1) {
            String token = tokens[index];
            if ("sudo".equals(token) || "env".equals(token)
                    || "command".equals(token) || "nice".equals(token)
                    || token.matches("^[A-Za-z_][A-Za-z0-9_]*=.*")) {
                index++;
                continue;
            }
            break;
        }
        String program = tokens.length == 0 ? "" : tokens[index];
        int slash = Math.max(program.lastIndexOf('/'), program.lastIndexOf('\\'));
        if (slash >= 0 && slash < program.length() - 1) {
            program = program.substring(slash + 1);
        }
        return program;
    }

    /// High-impact commands that still need approval in "ask when needed" mode.
    public static boolean isSensitive(@Nullable String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        String c = command.toLowerCase(Locale.ROOT);
        return c.matches("(?s).*(^|[\\s;&|(`])(rm|rmdir|del|mv|sudo|su|doas|chmod|chown|chgrp|chattr"
                + "|mkfs\\w*|dd|shutdown|reboot|poweroff|halt|kill|pkill|killall|systemctl|service"
                + "|mount|umount|crontab|passwd|usermod|useradd|userdel|truncate|tee)([\\s;&|)`]|$).*")
                || c.matches("(?s).*(^|[\\s;&|(`])(env|printenv|export|set)([\\s;&|)`]|$).*")
                || c.matches("(?s).*\\.(env|pem|key)|_key|_token|secret|passw|credential|id_rsa|\\.ssh|/etc/.*")
                || c.matches("(?s).*(curl|wget|scp|rsync).*(-f|--data|--upload|-t|@).*")
                || c.matches("(?s).*>\\s*/.*")
                || c.matches("(?s).*\\bgit\\s+(reset|clean|push|checkout|rebase)\\b.*")
                || c.matches("(?s).*\\bfind\\b.*\\s-delete\\b.*")
                || c.matches("(?s).*\\bxargs\\b.*\\brm\\b.*");
    }

    /// Whether a command may touch paths outside the workspace. This is a
    /// policy hint for the approval card, not an OS sandbox: the host still
    /// enforces uid dropping and hard blocks.
    public static boolean leavesWorkspace(@Nullable String command, @Nullable Path workspace) {
        if (command == null || workspace == null) {
            return false;
        }
        Path root = workspace.toAbsolutePath().normalize();
        for (String raw : command.split("[\\s;|&<>()]+")) {
            String token = stripQuotes(raw);
            if (token.isEmpty()) continue;
            if (token.startsWith("http://") || token.startsWith("https://")) continue;
            if (token.contains("../") && (token.contains("$(") || token.contains("`"))) {
                return true;
            }
            if (token.contains("$OLDPWD") || token.contains("${OLDPWD}")) {
                return true;
            }
            String expanded = token
                    .replace("${PWD}", root.toString()).replace("$PWD", root.toString())
                    .replace("${HOME}", root.toString()).replace("$HOME", root.toString());
            if (expanded.equals("..") || expanded.contains("../")
                    || expanded.contains("..\\")) {
                if (outsideRoot(root, expanded)) return true;
                continue;
            }
            if (expanded.startsWith("~")) {
                if (!expanded.equals("~") && !expanded.startsWith("~/")
                        && !expanded.startsWith("~\\")) {
                    return true;
                }
                continue;
            }
            int eq = expanded.indexOf('=');
            String value = eq > 0 ? stripQuotes(expanded.substring(eq + 1)) : expanded;
            if (looksAbsolute(value) && !isHarmlessDevice(value) && outsideRoot(root, value)) {
                return true;
            }
        }
        Matcher absolute = ABSOLUTE.matcher(command);
        while (absolute.find()) {
            String value = absolute.group();
            if (!isHarmlessDevice(value) && outsideRoot(root, value)) return true;
        }
        Matcher windows = WINDOWS_ABSOLUTE.matcher(command);
        while (windows.find()) {
            if (outsideRoot(root, windows.group(1))) return true;
        }
        String lower = command.toLowerCase(Locale.ROOT);
        return lower.matches("(?s).*(^|[\\s;&|])(npm|pnpm|yarn)\\s+.*(-g|--global)([\\s;&|]|$).*")
                || lower.matches("(?s).*(^|[\\s;&|])(apt|apt-get|dnf|yum|apk|pacman|brew|"
                + "systemctl|service|mount|umount|chroot|docker|podman)([\\s;&|]|$).*");
    }


    private static final java.util.Set<String> READ_ONLY_PROGRAMS = java.util.Set.of(
            "ls", "pwd", "cat", "head", "tail", "wc", "stat", "file", "du", "df",
            "free", "uptime", "hostname", "uname", "id", "whoami", "which", "readlink",
            "realpath", "basename", "dirname", "nl", "diff", "cmp", "date", "ps",
            "grep", "rg", "egrep", "fgrep", "find", "git", "sed", "sort", "cut");

    private static final java.util.Set<String> READ_ONLY_GIT = java.util.Set.of(
            "status", "diff", "log", "show", "rev-parse", "describe", "blame", "ls-files",
            "branch", "tag", "remote");

    /// Conservative read-only command check used by plan mode and by the
    /// permission gate so simple inspection commands (ls/cat/git status) do not
    /// need approval in "always ask"/plan mode. Anything with shell composition,
    /// redirection, substitution, or a mutating flag is treated as not read-only.
    public static boolean isReadOnlyCommand(@Nullable String command) {
        if (command == null) return false;
        String c = command.trim();
        if (c.isEmpty()) return false;
        for (String bad : List.of(";", "\n", "\r", "|", "&", ">", "<", "`", "$", "(", ")", "{", "}")) {
            if (c.contains(bad)) return false;
        }
        String[] tokens = c.split("\\s+");
        if (tokens.length == 0) return false;
        for (String token : tokens) {
            if (token.equals("sudo") || token.equals("su") || token.equals("doas")) return false;
        }
        String program = programOf(c).toLowerCase(Locale.ROOT);
        if (!READ_ONLY_PROGRAMS.contains(program)) return false;
        // Collect arguments after the program token.
        int progIndex = 0;
        while (progIndex < tokens.length
                && (tokens[progIndex].equals("env") || tokens[progIndex].equals("command")
                || tokens[progIndex].equals("nice") || tokens[progIndex].contains("="))) {
            progIndex++;
        }
        if (progIndex >= tokens.length) return false;
        List<String> args = new ArrayList<>();
        for (int i = progIndex + 1; i < tokens.length; i++) args.add(tokens[i]);
        switch (program) {
            case "find" -> {
                for (String arg : args) {
                    if (arg.equals("-delete") || arg.startsWith("-exec") || arg.startsWith("-ok")
                            || arg.equals("-fls") || arg.equals("-fprint") || arg.equals("-fprint0")
                            || arg.equals("-fprintf")) {
                        return false;
                    }
                }
            }
            case "git" -> {
                String sub = args.isEmpty() ? "" : args.get(0);
                if (!READ_ONLY_GIT.contains(sub)) return false;
                if ("branch".equals(sub)) {
                    for (String arg : args) {
                        if (arg.startsWith("-d") || arg.startsWith("-D") || arg.startsWith("-m")
                                || arg.startsWith("-M") || arg.startsWith("-c") || arg.startsWith("-C")) {
                            return false;
                        }
                    }
                }
                if ("remote".equals(sub) && args.size() > 1) {
                    for (String action : List.of("add", "remove", "rm", "rename", "set-url", "set-head")) {
                        if (args.contains(action)) return false;
                    }
                }
                if ("tag".equals(sub)) {
                    for (String arg : args) {
                        if (arg.startsWith("-d") || arg.startsWith("-a") || arg.startsWith("-s")) return false;
                    }
                }
            }
            case "sed" -> {
                boolean printing = false;
                for (String arg : args) {
                    if (arg.equals("-i") || arg.startsWith("--in-place")) return false;
                    if (arg.equals("-n")) printing = true;
                }
                if (!printing) return false;
                boolean scriptChecked = false;
                for (String arg : args) {
                    if (arg.startsWith("-")) continue;
                    if (!scriptChecked) {
                        if (!arg.matches("^[0-9,$p=n; ]+$")) return false;
                        scriptChecked = true;
                    }
                }
            }
            case "sort" -> {
                for (String arg : args) {
                    if (arg.equals("-o") || arg.startsWith("--output") || arg.startsWith("-o")) return false;
                }
            }
            case "date" -> {
                for (String arg : args) {
                    if (arg.equals("-s") || arg.startsWith("--set")) return false;
                }
            }
            case "hostname" -> {
                if (!args.isEmpty() && !args.get(0).startsWith("-")) return false;
            }
            default -> { }
        }
        return true;
    }

    private static String stripQuotes(String value) {
        String v = value.strip();
        while (v.length() >= 2
                && ((v.startsWith("\"") && v.endsWith("\""))
                || (v.startsWith("'") && v.endsWith("'")))) {
            v = v.substring(1, v.length() - 1).strip();
        }
        return v;
    }

    private static boolean looksAbsolute(String value) {
        return value.startsWith("/") || value.startsWith("\\")
                || value.matches("^[A-Za-z]:([\\\\/].*)?$");
    }

    private static boolean isHarmlessDevice(String value) {
        return "/dev/null".equals(value) || "/dev/stdout".equals(value)
                || "/dev/stderr".equals(value) || value.startsWith("/dev/fd/")
                || "NUL".equalsIgnoreCase(value) || "CON".equalsIgnoreCase(value);
    }

    private static boolean outsideRoot(Path root, String raw) {
        String value = raw.strip();
        if (value.isEmpty()) return false;
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT)
                .startsWith("windows");
        if (!windows && (value.matches("^[A-Za-z]:.*") || value.startsWith("\\\\"))) {
            return true;
        }
        try {
            Path candidate = Path.of(value);
            if (!candidate.isAbsolute()) candidate = root.resolve(candidate);
            return !candidate.toAbsolutePath().normalize().startsWith(root);
        } catch (Exception e) {
            return true;
        }
    }
}
