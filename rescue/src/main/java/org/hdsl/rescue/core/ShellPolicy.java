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
    /// programs they run (so approving `cat` does not approve `rm`, and a
    /// compound `cd x && grep ...` is keyed by `grep`, not by `cd`); other
    /// tools are keyed by their name.
    public static String scopeKey(@Nullable String toolName, @Nullable JsonObject args) {
        String name = toolName == null ? "" : toolName;
        if ("Bash".equals(name)) {
            if (!isValidBashArguments(args)) {
                return "Bash:invalid";
            }
            String script = scriptArg(args);
            if (script != null) {
                // Script text is arbitrary multi-line code, so it is never keyed
                // into a shared program bucket that a later script could reuse.
                return "Bash:script:" + sha256Hex(script);
            }
            String command = commandArg(args);
            String programs = programSetOf(command);
            return "Bash:" + (programs.isBlank() ? "?" : programs);
        }
        if ("SshSession".equals(name)) {
            String sid = args != null && args.has("sessionId") && args.get("sessionId").isJsonPrimitive()
                    ? args.get("sessionId").getAsString() : "?";
            String act = args != null && args.has("action") && args.get("action").isJsonPrimitive()
                    ? args.get("action").getAsString() : "?";
            return "SshSession:" + act + ":" + sid;
        }
        if ("Git".equals(name)) {
            // Approving `git commit` must not also approve `git push`/`reset`.
            String action = GitPolicy.actionOf(args);
            return "Git:" + (action == null ? "?" : action);
        }
        return name;
    }

    private static @Nullable String commandArg(@Nullable JsonObject args) {
        String value = args != null && args.has("command") && args.get("command").isJsonPrimitive()
                ? args.get("command").getAsString() : null;
        return value == null || value.isBlank() ? null : value;
    }

    private static @Nullable String scriptArg(@Nullable JsonObject args) {
        String value = args != null && args.has("script") && args.get("script").isJsonPrimitive()
                ? args.get("script").getAsString() : null;
        return value == null || value.isBlank() ? null : value;
    }

    /// Mirrors RunCommandTool's argument contract: exactly one non-blank
    /// `command` or `script`. Policies must never approve one field and execute
    /// another (or share an approval across scripts).
    public static boolean isValidBashArguments(@Nullable JsonObject args) {
        String command = commandArg(args);
        String script = scriptArg(args);
        return (command != null) ^ (script != null);
    }

    /// The text a valid Bash call will execute, or null when the arguments are
    /// missing/conflicting (in which case read-only and approval checks fail safe).
    public static @Nullable String bashCommand(@Nullable JsonObject args) {
        if (!isValidBashArguments(args)) {
            return null;
        }
        String command = commandArg(args);
        return command != null ? command : scriptArg(args);
    }

    private static String sha256Hex(String text) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest).substring(0, 32);
        } catch (java.security.NoSuchAlgorithmException e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    /// Every program a shell line runs, in order and de-duplicated, joined with
    /// `+` (e.g. `cd /data && grep x f | head` → `grep+head`). `cd` is dropped
    /// because keying on it would let one approval cover every `cd ... && ...`
    /// command; a line that only changes directory keeps `cd`.
    public static String programSetOf(@Nullable String command) {
        if (command == null || command.isBlank()) {
            return "";
        }
        java.util.LinkedHashSet<String> programs = new java.util.LinkedHashSet<>();
        for (String segment : splitSegments(command)) {
            String program = programOf(segment);
            if (program.isBlank() || "cd".equals(program)) {
                continue;
            }
            programs.add(program);
        }
        if (programs.isEmpty()) {
            return programOf(command);
        }
        return String.join("+", programs);
    }

    /// Splits a shell line into the simple commands it composes, honouring
    /// single/double quotes so a `;` or `|` inside a quoted argument does not
    /// split the command.
    static List<String> splitSegments(@Nullable String command) {
        List<String> out = new ArrayList<>();
        if (command == null || command.isBlank()) {
            return out;
        }
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (quote != 0) {
                current.append(c);
                if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
                current.append(c);
                continue;
            }
            boolean separator = c == ';' || c == '\n' || c == '|'
                    || (c == '&' && (i + 1 >= command.length() || command.charAt(i + 1) != '>'));
            if (separator) {
                out.add(current.toString());
                current.setLength(0);
                // Skip the second half of && / || so it does not become an empty segment.
                if ((c == '&' || c == '|') && i + 1 < command.length()
                        && command.charAt(i + 1) == c) {
                    i++;
                }
                continue;
            }
            current.append(c);
        }
        out.add(current.toString());
        return out;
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
            "grep", "rg", "egrep", "fgrep", "find", "git", "sed", "sort", "cut",
            "cd", "echo", "printf", "printenv", "unzip", "sha256sum", "md5sum",
            "jq", "javap", "zipinfo", "tar");

    private static final java.util.Set<String> READ_ONLY_GIT = java.util.Set.of(
            "status", "diff", "log", "show", "rev-parse", "describe", "blame", "ls-files",
            "branch", "tag", "remote");

    /// Programs whose "approve for this session" would hand the session an
    /// arbitrary-code-execution primitive: an interpreter takes the code on its
    /// command line or in a script file, so approving `python3` once would let
    /// every later `python3 -c …` run without a card. `ssh`/`su`/`sudo`/`env`
    /// reach other machines or other identities. These always ask.
    private static final java.util.Set<String> HIGH_RISK_SESSION_PROGRAMS = java.util.Set.of(
            "python", "python2", "python3", "pypy", "pypy3", "node", "nodejs", "deno", "bun",
            "bash", "sh", "zsh", "dash", "ksh", "ash", "fish", "csh", "tcsh",
            "perl", "ruby", "php", "lua", "luajit", "tclsh", "wish",
            "ssh", "scp", "sftp", "rsync", "nc", "ncat", "netcat", "socat", "telnet",
            "sudo", "doas", "su", "env", "xargs", "eval", "exec", "source", ".");

    /// Whether "approve for this session" may cover this call. Interpreters and
    /// other high-risk programs are excluded: it is always a single-call
    /// approval they take, whatever the card's second button says.
    public static boolean sessionApprovalAllowed(@Nullable String toolName, @Nullable JsonObject args) {
        if (!"Bash".equals(toolName == null ? "" : toolName)) {
            return true;
        }
        if (!isValidBashArguments(args)) {
            return false;
        }
        // A whole multi-line script is arbitrary code; approving "this script
        // once" for the session would let later scripts run without a card.
        if (scriptArg(args) != null) {
            return false;
        }
        String command = commandArg(args);
        for (String program : programSetOf(command).split("\\+")) {
            if (HIGH_RISK_SESSION_PROGRAMS.contains(program.toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        return true;
    }

    /// Redirections that discard output or duplicate a descriptor (`2>&1`,
    /// `>/dev/null`, `&>/dev/null`). They are not writes, so they do not stop
    /// a command from counting as read-only.
    private static final Pattern SAFE_REDIRECT = Pattern.compile(
            "\\d?>&\\d|\\d?>>?\\s*/dev/(?:null|stdout|stderr|tty)\\b|&>\\s*/dev/null\\b");

    /// Conservative read-only command check used by plan mode and by the
    /// permission gate so simple inspection commands (ls/cat/git status) do not
    /// need approval in "always ask"/plan mode. A compound line (`cd x && grep
    /// ... | head`) is read-only when every part is; `2>&1` / `>/dev/null`
    /// redirections are allowed because they do not write a file. Anything with
    /// output redirection to a file, substitution, background `&`, or a
    /// mutating flag is treated as not read-only.
    public static boolean isReadOnlyCommand(@Nullable String command) {
        if (command == null) return false;
        String c = command.trim();
        if (c.isEmpty()) return false;
        for (String bad : List.of("`", "$", "(", ")", "{", "}", "<", "\r")) {
            if (c.contains(bad)) return false;
        }
        String cleaned = SAFE_REDIRECT.matcher(c).replaceAll(" ");
        if (cleaned.contains(">") || cleaned.contains("&>")) return false;
        boolean any = false;
        for (String segment : splitSegments(cleaned)) {
            String seg = segment.trim();
            if (seg.isEmpty()) continue;
            // A lone `&` backgrounds the command; treat it as a mutation.
            if (seg.contains("&")) return false;
            if (!isReadOnlySegment(seg)) return false;
            any = true;
        }
        return any;
    }

    private static boolean isReadOnlySegment(String segment) {
        String[] tokens = segment.split("\\s+");
        if (tokens.length == 0) return false;
        for (String token : tokens) {
            if (token.equals("sudo") || token.equals("su") || token.equals("doas")) return false;
        }
        String program = programOf(segment).toLowerCase(Locale.ROOT);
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
                    if (arg.equals("-o") || arg.startsWith("--output")) return false;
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
            case "unzip" -> {
                // Listing / testing is read-only; extracting writes files.
                boolean listing = false;
                for (String arg : args) {
                    if (arg.equals("-l") || arg.equals("-t") || arg.equals("-v")
                            || arg.equals("-p") || arg.equals("-Z") || arg.equals("--list")) {
                        listing = true;
                    }
                    if (arg.equals("-d") || arg.equals("-o")) return false;
                }
                if (!listing) return false;
            }
            case "tar" -> {
                // Only listing (-t/--list) is read-only; extract/create/append/update write files.
                boolean listing = false;
                for (String arg : args) {
                    if (arg.startsWith("--")) {
                        if (arg.equals("--list")) {
                            listing = true;
                        } else if (arg.equals("--extract") || arg.equals("--get")
                                || arg.equals("--create") || arg.equals("--append")
                                || arg.equals("--update") || arg.equals("--concatenate")
                                || arg.equals("--delete") || arg.startsWith("--extract-to")) {
                            return false;
                        }
                        continue;
                    }
                    if (arg.startsWith("-")) {
                        String flags = arg.substring(1);
                        if (flags.contains("x") || flags.contains("c") || flags.contains("r")
                                || flags.contains("u") || flags.contains("A")) {
                            return false;
                        }
                        if (flags.contains("t")) listing = true;
                    }
                }
                if (!listing) return false;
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
