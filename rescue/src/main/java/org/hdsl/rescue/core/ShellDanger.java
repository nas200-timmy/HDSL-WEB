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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/// The built-in "dangerous command" guard, ported from kimi code's
/// `dangerous-command-ask` permission policy.
///
/// kimi code's "Ask When Needed" mode only asks about a narrow, statically
/// provable set of destructive commands — `shutdown`/`reboot`/`mkfs`/`wipefs`,
/// `dd` writing a real device, `systemctl poweroff|reboot|halt|kexec`,
/// `init 0|6`, `rm -rf` whose operands are not all under `/tmp` or `/temp` —
/// unwrapping `sudo`/`doas`, `env`/`command`/`exec`/`nohup`/`builtin`/`nice`,
/// nested shells (`sh -c`), `eval` and `busybox` applets, and walking command
/// substitutions `$(...)` / backticks. Everything else (the vast majority of
/// ordinary commands, including `chmod`, `kill`, `mv`, `git push`, `curl`,
/// `systemctl restart`, output redirection, `base64 | sh` …) is approved.
///
/// A command that cannot be analysed (`$CMD`, unbalanced quotes …) is NOT
/// flagged here: in kimi code's Ask When Needed mode an unanalyzable command
/// falls through to approval, and only Always Ask asks about it.
@NotNullByDefault
public final class ShellDanger {

    /// The three verdicts the analyzer can reach.
    public enum Kind {SAFE, DANGEROUS, UNANALYZABLE}

    /// The analyzer's answer, with the matched dangerous command's label.
    public record Verdict(Kind kind, @Nullable String label) {
        static final Verdict SAFE = new Verdict(Kind.SAFE, null);
        static final Verdict UNANALYZABLE = new Verdict(Kind.UNANALYZABLE, null);

        static Verdict dangerous(String label) {
            return new Verdict(Kind.DANGEROUS, label);
        }
    }

    private static final int MAX_NESTED_DEPTH = 4;

    private static final Set<String> SIMPLE_DANGEROUS = Set.of(
            "shutdown", "halt", "poweroff", "reboot", "bcdedit", "diskpart", "format",
            "restart-computer", "stop-computer", "mkfs", "wipefs");

    private static final Set<String> PRIVILEGE_WRAPPERS = Set.of("sudo", "doas");

    private static final Set<String> PRIVILEGE_VALUE_OPTIONS = Set.of(
            "-u", "--user", "-g", "--group", "-h", "--host", "-p", "--prompt",
            "-C", "--close-from", "-T", "--command-timeout", "-U", "--other-user",
            "-r", "--role", "-t", "--type");

    private static final Set<String> NESTED_SHELLS = Set.of(
            "sh", "bash", "dash", "zsh", "ksh", "ash");

    private static final Set<String> LAUNCH_WRAPPERS = Set.of(
            "env", "command", "exec", "nohup", "builtin", "nice");

    private static final Set<String> WRAPPER_VALUE_OPTIONS = Set.of(
            "-u", "--unset", "-C", "--chdir", "-S", "--split-string",
            "-a", "-n", "--adjustment");

    private static final Set<String> SYSTEMCTL_DANGEROUS_SUBCOMMANDS = Set.of(
            "poweroff", "reboot", "halt", "kexec");

    private static final Set<String> SYSTEMCTL_VALUE_OPTIONS = Set.of(
            "-H", "--host", "-M", "--machine");

    private static final Set<String> DD_SAFE_DEVICE_TARGETS = Set.of(
            "/dev/null", "/dev/zero", "/dev/full", "/dev/random",
            "/dev/urandom", "/dev/stdin", "/dev/stdout", "/dev/stderr");

    // Shell keywords that are not command names, and clause terminators whose
    // whole segment is nothing to analyse.
    private static final Set<String> KEYWORDS = Set.of(
            "if", "then", "elif", "else", "do", "while", "until", "!", "time", "{", "}");
    private static final Set<String> TERMINATORS = Set.of("fi", "done", "esac", "}");

    /// An operand (or any word) containing one of these is not statically
    /// known: expansions, globs and tilde mean the argument cannot be checked.
    private static final Pattern UNSAFE_OPERAND = Pattern.compile("[$`*?\\[\\]~]");
    private static final Pattern ASSIGNMENT = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*=.*");
    private static final Pattern SHORT_FLAGS = Pattern.compile("^-[a-zA-Z]+$");

    private ShellDanger() {
    }

    /// Whether this command is one the built-in guard must still ask about in
    /// "Ask When Needed" mode. Unanalyzable commands are not dangerous.
    public static boolean isDangerousCommand(@Nullable String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        return analyzeSource(command, 0).kind() == Kind.DANGEROUS;
    }

    /// The detailed verdict (used by tests and, if ever needed, for a reason).
    public static Verdict verdict(@Nullable String command) {
        if (command == null || command.isBlank()) {
            return Verdict.SAFE;
        }
        return analyzeSource(command, 0);
    }

    // ------------------------------------------------------------------ analysis

    private static Verdict analyzeSource(String source, int depth) {
        Parsed parsed = parse(source);
        boolean unanalyzable = false;
        // Command substitutions run too: `echo $(reboot)` is a reboot.
        for (String inner : parsed.nested) {
            Verdict v = analyzeSource(inner, depth);
            if (v.kind() == Kind.DANGEROUS) {
                return v;
            }
        }
        for (List<String> rawTokens : parsed.commands) {
            List<String> tokens = stripKeywords(rawTokens);
            if (tokens.isEmpty()) {
                continue;
            }
            if (tokens.get(0) == null) {
                unanalyzable = true;
                continue;
            }
            Verdict v = analyzeTokens(tokens, depth);
            if (v.kind() == Kind.DANGEROUS) {
                return v;
            }
            if (v.kind() == Kind.UNANALYZABLE) {
                unanalyzable = true;
            }
        }
        return unanalyzable ? Verdict.UNANALYZABLE : Verdict.SAFE;
    }

    /// Drops `if`/`then`/`do` … prefixes, `fi`/`done` … tails and leading
    /// `VAR=value` assignments, so the command name is what actually runs.
    private static List<String> stripKeywords(List<String> rawTokens) {
        List<String> tokens = new ArrayList<>(rawTokens);
        while (!tokens.isEmpty()) {
            String first = tokens.get(0);
            if (first == null) {
                break;
            }
            if (KEYWORDS.contains(first)) {
                tokens.remove(0);
                continue;
            }
            if (TERMINATORS.contains(first)) {
                tokens.clear();
                break;
            }
            if (ASSIGNMENT.matcher(first).matches()) {
                tokens.remove(0);
                continue;
            }
            break;
        }
        while (!tokens.isEmpty()) {
            String last = tokens.get(tokens.size() - 1);
            if (last != null && TERMINATORS.contains(last)) {
                tokens.remove(tokens.size() - 1);
            } else {
                break;
            }
        }
        return tokens;
    }

    private static Verdict analyzeTokens(List<String> tokens, int depth) {
        String name = normalize(tokens.get(0));
        List<String> args = new ArrayList<>();
        boolean dropped = false;
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (token == null) {
                dropped = true;
            } else {
                args.add(token);
            }
        }
        return analyzeInvocation(name, args, dropped, depth);
    }

    private static Verdict analyzeInvocation(String name, List<String> args, boolean dropped, int depth) {
        if (PRIVILEGE_WRAPPERS.contains(name)) {
            List<String> rest = dropLeadingOptions(args, PRIVILEGE_VALUE_OPTIONS);
            if (rest.isEmpty()) {
                return dropped ? Verdict.UNANALYZABLE : Verdict.SAFE;
            }
            return analyzeInvocation(normalize(rest.get(0)), tail(rest), dropped, depth);
        }
        if (LAUNCH_WRAPPERS.contains(name)) {
            if ("command".equals(name)) {
                // `command -v rm` only looks the program up.
                for (String arg : args) {
                    if ("--".equals(arg)) {
                        break;
                    }
                    if ("-".equals(arg)) {
                        continue;
                    }
                    if (!arg.startsWith("-")) {
                        break;
                    }
                    if (arg.indexOf('v') >= 0 || arg.indexOf('V') >= 0) {
                        return Verdict.SAFE;
                    }
                }
            }
            List<String> rest = dropLaunchWrapperOperands(name, args);
            if (rest.isEmpty()) {
                return dropped ? Verdict.UNANALYZABLE : Verdict.SAFE;
            }
            return analyzeInvocation(normalize(rest.get(0)), tail(rest), dropped, depth);
        }
        if (NESTED_SHELLS.contains(name)) {
            int payloadIndex = -1;
            for (int i = 0; i < args.size(); i++) {
                String arg = args.get(i);
                if ("--".equals(arg)) {
                    break;
                }
                if (SHORT_FLAGS.matcher(arg).matches()) {
                    if (arg.indexOf('c') >= 0) {
                        payloadIndex = i + 1;
                    }
                } else {
                    break;
                }
            }
            if (payloadIndex < 0 || payloadIndex >= args.size()) {
                return dropped ? Verdict.UNANALYZABLE : Verdict.SAFE;
            }
            if (depth >= MAX_NESTED_DEPTH) {
                return Verdict.UNANALYZABLE;
            }
            return analyzeSource(args.get(payloadIndex), depth + 1);
        }
        if ("eval".equals(name)) {
            if (args.isEmpty()) {
                return dropped ? Verdict.UNANALYZABLE : Verdict.SAFE;
            }
            if (dropped || depth >= MAX_NESTED_DEPTH) {
                return Verdict.UNANALYZABLE;
            }
            return analyzeSource(String.join(" ", args), depth + 1);
        }
        if ("busybox".equals(name)) {
            if (args.isEmpty() || args.get(0).startsWith("-")) {
                return dropped ? Verdict.UNANALYZABLE : Verdict.SAFE;
            }
            return analyzeInvocation(normalize(args.get(0)), tail(args), dropped, depth);
        }
        if (SIMPLE_DANGEROUS.contains(name)) {
            return Verdict.dangerous(name);
        }
        if (name.startsWith("mkfs.")) {
            return Verdict.dangerous("mkfs");
        }
        if ("init".equals(name) || "telinit".equals(name)) {
            if (args.contains("0") || args.contains("6")) {
                return Verdict.dangerous(name);
            }
            return dropped ? Verdict.UNANALYZABLE : Verdict.SAFE;
        }
        if ("systemctl".equals(name)) {
            List<String> rest = dropLeadingOptions(args, SYSTEMCTL_VALUE_OPTIONS);
            if (!rest.isEmpty() && SYSTEMCTL_DANGEROUS_SUBCOMMANDS.contains(rest.get(0))) {
                return Verdict.dangerous("systemctl " + rest.get(0));
            }
            return dropped ? Verdict.UNANALYZABLE : Verdict.SAFE;
        }
        if ("dd".equals(name)) {
            for (String arg : args) {
                if (!arg.startsWith("of=")) {
                    continue;
                }
                String target = arg.substring(3);
                if (target.startsWith("/dev/") && !DD_SAFE_DEVICE_TARGETS.contains(target)) {
                    return Verdict.dangerous("dd");
                }
            }
            return dropped ? Verdict.UNANALYZABLE : Verdict.SAFE;
        }
        if ("rm".equals(name)) {
            return analyzeRm(args, dropped);
        }
        return Verdict.SAFE;
    }

    /// `rm` only counts as dangerous with BOTH recursive and force set, and
    /// then only when some operand is not statically under /tmp or /temp (or
    /// cannot be resolved at all).
    private static Verdict analyzeRm(List<String> args, boolean dropped) {
        boolean recursive = false;
        boolean force = false;
        boolean optionsEnded = false;
        List<String> operands = new ArrayList<>();
        for (String arg : args) {
            if (!optionsEnded && "--".equals(arg)) {
                optionsEnded = true;
                continue;
            }
            if (optionsEnded) {
                operands.add(arg);
                continue;
            }
            if ("--recursive".equals(arg)) {
                recursive = true;
            } else if ("--force".equals(arg)) {
                force = true;
            } else if (SHORT_FLAGS.matcher(arg).matches()) {
                if (arg.indexOf('r') >= 0 || arg.indexOf('R') >= 0) {
                    recursive = true;
                }
                if (arg.indexOf('f') >= 0) {
                    force = true;
                }
            } else {
                operands.add(arg);
            }
        }
        if (recursive && force) {
            boolean allSafe = !dropped && !operands.isEmpty();
            for (String operand : operands) {
                allSafe &= isSafeTempRmOperand(operand);
            }
            return allSafe ? Verdict.SAFE : Verdict.dangerous("rm -rf");
        }
        return dropped ? Verdict.UNANALYZABLE : Verdict.SAFE;
    }

    private static boolean isSafeTempRmOperand(String operand) {
        for (String segment : operand.split("/")) {
            if ("..".equals(segment)) {
                return false;
            }
        }
        return operand.equals("/tmp") || operand.startsWith("/tmp/")
                || operand.equals("/temp") || operand.startsWith("/temp/");
    }

    private static List<String> dropLeadingOptions(List<String> args, Set<String> valueOptions) {
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if ("--".equals(arg)) {
                return new ArrayList<>(args.subList(i + 1, args.size()));
            }
            if ("-".equals(arg) || !arg.startsWith("-")) {
                return new ArrayList<>(args.subList(i, args.size()));
            }
            if (!arg.contains("=") && valueOptions.contains(arg)) {
                i++;
            }
        }
        return new ArrayList<>();
    }

    private static List<String> dropLaunchWrapperOperands(String name, List<String> args) {
        List<String> rest = dropLeadingOptions(args, WRAPPER_VALUE_OPTIONS);
        if ("env".equals(name)) {
            int i = !rest.isEmpty() && "-".equals(rest.get(0)) ? 1 : 0;
            while (i < rest.size() && ASSIGNMENT.matcher(rest.get(i)).matches()) {
                i++;
            }
            rest = new ArrayList<>(rest.subList(i, rest.size()));
        }
        return rest;
    }

    private static List<String> tail(List<String> list) {
        return new ArrayList<>(list.subList(1, list.size()));
    }

    private static String normalize(String raw) {
        String name = raw;
        int separator = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (separator >= 0) {
            name = name.substring(separator + 1);
        }
        name = name.toLowerCase(Locale.ROOT);
        if (name.endsWith(".exe")) {
            name = name.substring(0, name.length() - 4);
        }
        return name;
    }

    // ------------------------------------------------------------------ lexing

    /// The simple commands of a source line (each a token list whose entries
    /// are the literal word text, or null when the word cannot be resolved),
    /// plus the bodies of any `$(...)` / backtick / process substitutions.
    private static final class Parsed {
        final List<List<String>> commands = new ArrayList<>();
        final List<String> nested = new ArrayList<>();
    }

    private static final class Builder {
        final Parsed out = new Parsed();
        final List<String> tokens = new ArrayList<>();
        final StringBuilder word = new StringBuilder();
        boolean started;
        boolean skipNextWord;
        String heredocDelimiter;
        boolean heredocStripTabs;

        void appendChar(char c) {
            word.append(c);
            started = true;
        }

        void flushWord() {
            if (!started) {
                return;
            }
            String text = word.toString();
            word.setLength(0);
            started = false;
            if (skipNextWord) {
                skipNextWord = false;
                return;
            }
            // kimi's UNSAFE_OPERAND: an expansion, glob or tilde cannot be
            // statically checked, so the word is dropped from the arguments.
            tokens.add(UNSAFE_OPERAND.matcher(text).find() ? null : text);
        }

        void endCommand() {
            flushWord();
            if (!tokens.isEmpty()) {
                out.commands.add(new ArrayList<>(tokens));
                tokens.clear();
            }
            skipNextWord = false;
        }
    }

    private static Parsed parse(String source) {
        Builder b = new Builder();
        int i = 0;
        int n = source.length();
        while (i < n) {
            char c = source.charAt(i);
            if (c == '\\') {
                if (i + 1 < n) {
                    char next = source.charAt(i + 1);
                    if (next != '\n') {
                        b.appendChar(next);
                    }
                    i += 2;
                } else {
                    i++;
                }
                continue;
            }
            if (c == '\'') {
                int close = source.indexOf('\'', i + 1);
                if (close < 0) {
                    b.appendChar('$');
                    i = n;
                    continue;
                }
                b.started = true;
                b.word.append(source, i + 1, close);
                i = close + 1;
                continue;
            }
            if (c == '"') {
                i = readDoubleQuoted(source, i, b);
                continue;
            }
            if (c == '`') {
                int close = findBacktick(source, i + 1);
                if (close < 0) {
                    b.appendChar('$');
                    i = n;
                    continue;
                }
                b.out.nested.add(source.substring(i + 1, close));
                b.appendChar('$');
                i = close + 1;
                continue;
            }
            if (c == '$' && i + 1 < n && source.charAt(i + 1) == '(') {
                boolean arithmetic = i + 2 < n && source.charAt(i + 2) == '(';
                int close = findClosingParen(source, i + 1);
                if (close < 0) {
                    b.appendChar('$');
                    i = n;
                    continue;
                }
                if (!arithmetic) {
                    b.out.nested.add(source.substring(i + 2, close));
                }
                b.appendChar('$');
                i = close + 1;
                continue;
            }
            if ((c == '<' || c == '>') && i + 1 < n && source.charAt(i + 1) == '(') {
                int close = findClosingParen(source, i + 1);
                if (close >= 0) {
                    b.out.nested.add(source.substring(i + 2, close));
                    b.appendChar('$');
                    i = close + 1;
                    continue;
                }
            }
            if (c == '>' || c == '<') {
                if (b.started) {
                    String prefix = b.word.toString();
                    if (!prefix.isEmpty() && isDigits(prefix)) {
                        b.word.setLength(0);
                        b.started = false;
                    } else {
                        b.flushWord();
                    }
                }
                if (c == '<' && i + 1 < n && source.charAt(i + 1) == '<') {
                    if (i + 2 < n && source.charAt(i + 2) == '<') {
                        // here-string: the next word is its payload
                        b.skipNextWord = true;
                        i += 3;
                        continue;
                    }
                    int j = i + 2;
                    boolean strip = j < n && source.charAt(j) == '-';
                    if (strip) {
                        j++;
                    }
                    while (j < n && (source.charAt(j) == ' ' || source.charAt(j) == '\t')) {
                        j++;
                    }
                    StringBuilder delimiter = new StringBuilder();
                    char quote = 0;
                    while (j < n) {
                        char d = source.charAt(j);
                        if (quote != 0) {
                            if (d == quote) {
                                quote = 0;
                                j++;
                            } else {
                                delimiter.append(d);
                                j++;
                            }
                        } else if (d == '\'' || d == '"') {
                            quote = d;
                            j++;
                        } else if (d == '\\' && j + 1 < n) {
                            delimiter.append(source.charAt(j + 1));
                            j += 2;
                        } else if (d == ' ' || d == '\t' || d == '\n' || d == ';' || d == '&'
                                || d == '|' || d == ')' || d == '>' || d == '<') {
                            break;
                        } else {
                            delimiter.append(d);
                            j++;
                        }
                    }
                    b.heredocDelimiter = delimiter.toString();
                    b.heredocStripTabs = strip;
                    i = j;
                    continue;
                }
                int j = i + 1;
                if (j < n && source.charAt(j) == '&') {
                    // 2>&1 / >&-: a descriptor duplicate, not a file
                    int k = j + 1;
                    boolean dup = k < n && (Character.isDigit(source.charAt(k)) || source.charAt(k) == '-');
                    while (k < n && (Character.isDigit(source.charAt(k)) || source.charAt(k) == '-')) {
                        k++;
                    }
                    if (dup) {
                        i = k;
                        continue;
                    }
                    b.skipNextWord = true;
                    i = k;
                    continue;
                }
                if (j < n && (source.charAt(j) == '>' || source.charAt(j) == '|' || source.charAt(j) == '<')) {
                    j++;
                }
                b.skipNextWord = true;
                i = j;
                continue;
            }
            if (c == '&') {
                if (i + 1 < n && source.charAt(i + 1) == '&') {
                    b.endCommand();
                    i += 2;
                    continue;
                }
                if (i + 1 < n && source.charAt(i + 1) == '>') {
                    if (b.started) {
                        b.flushWord();
                    }
                    int j = i + 2;
                    if (j < n && source.charAt(j) == '>') {
                        j++;
                    }
                    b.skipNextWord = true;
                    i = j;
                    continue;
                }
                b.endCommand();
                i++;
                continue;
            }
            if (c == '|') {
                if (i + 1 < n && (source.charAt(i + 1) == '|' || source.charAt(i + 1) == '&')) {
                    i += 2;
                } else {
                    i++;
                }
                b.endCommand();
                continue;
            }
            if (c == ';' || c == '(' || c == ')') {
                i++;
                b.endCommand();
                continue;
            }
            if (c == ' ' || c == '\t' || c == '\r') {
                b.flushWord();
                i++;
                continue;
            }
            if (c == '#' && !b.started) {
                while (i < n && source.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            if (c == '\n') {
                b.endCommand();
                i++;
                if (b.heredocDelimiter != null) {
                    String delimiter = b.heredocDelimiter;
                    boolean strip = b.heredocStripTabs;
                    b.heredocDelimiter = null;
                    while (i < n) {
                        int end = source.indexOf('\n', i);
                        String line = end < 0 ? source.substring(i) : source.substring(i, end);
                        i = end < 0 ? n : end + 1;
                        String comparable = strip ? line.replaceFirst("^\\t+", "") : line;
                        if (comparable.equals(delimiter)) {
                            break;
                        }
                    }
                }
                continue;
            }
            b.appendChar(c);
            i++;
        }
        b.endCommand();
        return b.out;
    }

    /// Reads a double-quoted string starting at `start` (which points at the
    /// opening quote), extracting any `$(...)` / backtick substitutions.
    private static int readDoubleQuoted(String s, int start, Builder b) {
        b.started = true;
        int i = start + 1;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '"') {
                return i + 1;
            }
            if (c == '\\' && i + 1 < n) {
                char next = s.charAt(i + 1);
                if (next == '"' || next == '\\' || next == '$' || next == '`') {
                    b.word.append(next);
                    i += 2;
                    continue;
                }
                if (next == '\n') {
                    i += 2;
                    continue;
                }
                b.word.append(c);
                i++;
                continue;
            }
            if (c == '$' && i + 1 < n && s.charAt(i + 1) == '(') {
                boolean arithmetic = i + 2 < n && s.charAt(i + 2) == '(';
                int close = findClosingParen(s, i + 1);
                if (close >= 0) {
                    if (!arithmetic) {
                        b.out.nested.add(s.substring(i + 2, close));
                    }
                    b.word.append('$');
                    i = close + 1;
                    continue;
                }
            }
            if (c == '`') {
                int close = findBacktick(s, i + 1);
                if (close >= 0) {
                    b.out.nested.add(s.substring(i + 1, close));
                    b.word.append('$');
                    i = close + 1;
                    continue;
                }
            }
            b.word.append(c);
            i++;
        }
        // Unterminated quote: keep the word, but unresolvable.
        b.word.append('$');
        return n;
    }

    private static int findClosingParen(String s, int openIndex) {
        int depth = 0;
        int i = openIndex;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\'') {
                int close = s.indexOf('\'', i + 1);
                if (close < 0) {
                    return -1;
                }
                i = close + 1;
                continue;
            }
            if (c == '"') {
                i++;
                while (i < n) {
                    char d = s.charAt(i);
                    if (d == '\\' && i + 1 < n) {
                        i += 2;
                        continue;
                    }
                    if (d == '"') {
                        i++;
                        break;
                    }
                    i++;
                }
                continue;
            }
            if (c == '\\' && i + 1 < n) {
                i += 2;
                continue;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
            i++;
        }
        return -1;
    }

    private static int findBacktick(String s, int from) {
        int i = from;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < n) {
                i += 2;
                continue;
            }
            if (c == '`') {
                return i;
            }
            i++;
        }
        return -1;
    }

    private static boolean isDigits(String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }
}
