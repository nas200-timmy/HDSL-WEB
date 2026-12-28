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
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

/// Persistent allow/ask/deny rules with Kimi-Code-compatible `Tool` / `Tool(arg:*)`
/// glob patterns. Priority (mirroring Kimi Code's DECISION_ORDER deny → ask → allow,
/// with Rescue hard blocks and developer-scope gates always above every rule):
///   hardBlock / scope gate → matching DENY rule → matching ASK rule
///   → matching ALLOW rule → session mode default.
@NotNullByDefault
public final class PermissionRules {

    public record Rule(String decision, String pattern, @Nullable String reason) {
        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("decision", decision);
            o.addProperty("pattern", pattern);
            if (reason != null && !reason.isBlank()) o.addProperty("reason", reason);
            return o;
        }

        public static @Nullable Rule fromJson(JsonObject o) {
            if (!o.has("decision") || !o.has("pattern")) return null;
            String d = o.get("decision").getAsString().trim().toLowerCase(Locale.ROOT);
            if (!d.equals("allow") && !d.equals("ask") && !d.equals("deny")) return null;
            String p = o.get("pattern").getAsString().trim();
            if (p.isEmpty() || p.length() > 300) return null;
            String r = o.has("reason") && !o.get("reason").isJsonNull() ? o.get("reason").getAsString() : null;
            try {
                parse(p);
            } catch (IllegalArgumentException e) {
                return null;
            }
            return new Rule(d, p, r);
        }
    }

    public record Parsed(String toolName, @Nullable String argPattern) {
    }

    /// Parses Kimi-Code-style `ToolName` or `ToolName(pattern)` (empty inner pattern
    /// equals bare tool name). Rejects unbalanced parens and empty tool names.
    public static Parsed parse(String pattern) {
        String trimmed = pattern == null ? "" : pattern.trim();
        if (trimmed.isEmpty()) throw new IllegalArgumentException("permission pattern must not be empty");
        int open = trimmed.indexOf('(');
        if (open < 0) {
            if (trimmed.contains(")")) throw new IllegalArgumentException("unexpected ')' in pattern: " + trimmed);
            return new Parsed(trimmed, null);
        }
        if (!trimmed.endsWith(")")) throw new IllegalArgumentException("missing closing ')' in pattern: " + trimmed);
        String tool = trimmed.substring(0, open).trim();
        String arg = trimmed.substring(open + 1, trimmed.length() - 1).trim();
        if (tool.isEmpty()) throw new IllegalArgumentException("empty tool name in pattern: " + trimmed);
        if (arg.contains("(") || arg.contains(")")) {
            throw new IllegalArgumentException("nested parentheses are not supported in pattern: " + trimmed);
        }
        return new Parsed(tool, arg.isEmpty() ? null : arg);
    }

    private final CopyOnWriteArrayList<Rule> rules = new CopyOnWriteArrayList<>();
    private final @Nullable Path persistFile;

    public PermissionRules(@Nullable Path persistFile) {
        this.persistFile = persistFile;
        reload();
    }

    public synchronized void reload() {
        rules.clear();
        if (persistFile == null || !Files.isRegularFile(persistFile)) return;
        try {
            JsonElement root = JsonParser.parseString(Files.readString(persistFile, StandardCharsets.UTF_8));
            if (root.isJsonObject()) {
                JsonObject obj = root.getAsJsonObject();
                if (obj.has("rules") && obj.get("rules").isJsonArray()) {
                    for (JsonElement el : obj.getAsJsonArray("rules")) {
                        if (el.isJsonObject()) {
                            Rule r = Rule.fromJson(el.getAsJsonObject());
                            if (r != null && !rules.contains(r)) rules.add(r);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // Corrupt file never bricks permission decisions: empty rules fallback.
        }
    }

    public List<Rule> list() {
        return List.copyOf(rules);
    }

    public synchronized Rule add(String decision, String pattern, @Nullable String reason) throws IOException {
        String d = decision == null ? "" : decision.trim().toLowerCase(Locale.ROOT);
        if (!d.equals("allow") && !d.equals("ask") && !d.equals("deny")) {
            throw new IllegalArgumentException("decision must be allow, ask or deny");
        }
        Parsed parsed = parse(pattern);
        String cleanPattern = parsed.argPattern() == null ? parsed.toolName : parsed.toolName + "(" + parsed.argPattern() + ")";
        // Security guard: a persistent ALLOW rule must never grant blanket arbitrary code
        // execution (interpreters like python3 -c, bash -c, ssh, sudo). Wildcard tool '*'
        // is also forbidden for allow — scope it to a concrete safe tool name.
        if (d.equals("allow")) {
            if ("*".equals(parsed.toolName()) || parsed.toolName().contains("*")) {
                throw new IllegalArgumentException("allow rule requires a concrete tool name (no '*' in tool name)");
            }
            if ("Bash".equals(parsed.toolName())) {
                String arg = parsed.argPattern();
                if (arg == null || arg.trim().equals("*")) {
                    throw new IllegalArgumentException("refusing to add allow rule Bash(*) — it grants arbitrary shell execution");
                }
                String prefix = arg.split("\\*")[0].trim();
                if (prefix.isEmpty() || !ShellPolicy.sessionApprovalAllowed("Bash", commandArgs(prefix))) {
                    throw new IllegalArgumentException(
                            "refusing to persistently allow high-risk interpreter/network command prefix: " + prefix);
                }
            }
        }
        Rule rule = new Rule(d, cleanPattern, reason == null || reason.isBlank() ? null : reason.trim());
        rules.remove(rule);
        rules.add(rule);
        persist();
        return rule;
    }

    public synchronized boolean remove(String decision, String pattern) throws IOException {
        String d = decision.trim().toLowerCase(Locale.ROOT);
        boolean removed = rules.removeIf(r -> r.decision().equals(d) && r.pattern().equals(pattern.trim()));
        if (removed) persist();
        return removed;
    }

    /// Derives a safe persistent ALLOW rule pattern for a tool call the user approved
    /// with "always allow". Returns null when the call is not eligible for persistence
    /// (caller should degrade to session-scoped approval instead).
    public static @Nullable String ruleForAlwaysAllow(Tool tool, @Nullable JsonObject args) {
        String name = tool.name();
        if ("Bash".equals(name)) {
            if (!ShellPolicy.sessionApprovalAllowed("Bash", args)) return null;
            String command = stringArg(args, "command");
            if (command == null || command.isBlank()) return null;
            // Persist the exact full command (and common prefix before first `&&`/`|`) so
            // subsequent build/test invocations with same shape are covered without being
            // overly broad. Use exact command as the safest non-wildcard persistent rule.
            String trimmedCmd = command.trim();
            if (trimmedCmd.length() > 220) return null;
            String prefix = trimmedCmd;
            int sep = indexOfShellSeparator(trimmedCmd);
            if (sep > 8) prefix = trimmedCmd.substring(0, sep).trim() + ":*";
            else prefix = trimmedCmd + ":*";
            try {
                addSafetyProbe(name, args, prefix);
            } catch (IllegalArgumentException e) {
                return null;
            }
            return "Bash(" + prefix + ")";
        }
        if ("Git".equals(name)) {
            String action = GitPolicy.actionOf(args);
            if (action != null && !action.isBlank()) return "Git(" + action + ")";
            return "Git";
        }
        if (name.startsWith("panel_") || name.equals("Read") || name.equals("Glob") || name.equals("Grep")) {
            return name;
        }
        return null;
    }

    private static void addSafetyProbe(String toolName, @Nullable JsonObject args, String candidatePattern) {
        parse(candidatePattern);
        String arg = parse(candidatePattern).argPattern();
        if (arg != null) {
            String prefix = arg.split("\\*")[0].trim();
            if (!ShellPolicy.sessionApprovalAllowed("Bash", commandArgs(prefix))) {
                throw new IllegalArgumentException("unsafe prefix");
            }
        }
    }

    private static int indexOfShellSeparator(String s) {
        int a = s.indexOf(" && ");
        int b = s.indexOf(" | ");
        int c = s.indexOf(" ; ");
        int best = Integer.MAX_VALUE;
        if (a >= 0) best = Math.min(best, a);
        if (b >= 0) best = Math.min(best, b);
        if (c >= 0) best = Math.min(best, c);
        return best == Integer.MAX_VALUE ? -1 : best;
    }

    private static JsonObject commandArgs(String command) {
        JsonObject o = new JsonObject();
        o.addProperty("command", command);
        return o;
    }

    /// Evaluates matching rules in Kimi Code order: DENY first, then ASK, then ALLOW.
    public synchronized @Nullable Rule match(String toolName, @Nullable JsonObject args) {
        for (String decision : List.of("deny", "ask", "allow")) {
            for (Rule r : rules) {
                if (r.decision().equals(decision) && matches(r.pattern(), toolName, args)) return r;
            }
        }
        return null;
    }

    public static boolean matches(String pattern, String toolName, @Nullable JsonObject args) {
        Parsed p;
        try {
            p = parse(pattern);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (!globMatch(p.toolName(), toolName)) return false;
        if (p.argPattern() == null) return true;
        String target = targetArgFor(p.toolName(), toolName, args);
        if (target == null) return false;
        return globMatch(p.argPattern(), target);
    }

    private static @Nullable String targetArgFor(String ruleTool, String actualTool, @Nullable JsonObject args) {
        if (args == null) return null;
        if (ruleTool.equals("Git") || actualTool.equals("Git")) {
            String action = GitPolicy.actionOf(args);
            return action != null ? action : stringArg(args, "action");
        }
        if (ruleTool.startsWith("Read") || ruleTool.startsWith("Write") || ruleTool.startsWith("Edit")) {
            return stringArg(args, "path");
        }
        String cmd = stringArg(args, "command");
        if (cmd != null) return cmd;
        String path = stringArg(args, "path");
        if (path != null) return path;
        return args.toString();
    }

    /// Glob matcher where `*` matches any run of characters (including spaces and `/`),
    /// `?` matches one character, and every other character is literal.
    static boolean globMatch(String glob, String text) {
        StringBuilder re = new StringBuilder();
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') re.append(".*");
            else if (c == '?') re.append('.');
            else if ("\\.[]{}()<>|?^$+*-&".indexOf(c) >= 0) re.append('\\').append(c);
            else re.append(c);
        }
        return text.matches(re.toString());
    }

    private static @Nullable String stringArg(@Nullable JsonObject args, String key) {
        return args != null && args.has(key) && args.get(key).isJsonPrimitive() ? args.get(key).getAsString() : null;
    }

    private void persist() throws IOException {
        if (persistFile == null) return;
        Files.createDirectories(persistFile.getParent());
        JsonObject obj = new JsonObject();
        JsonArray arr = new JsonArray();
        for (Rule r : rules) arr.add(r.toJson());
        obj.add("rules", arr);
        Path tmp = persistFile.resolveSibling(persistFile.getFileName() + ".tmp");
        Files.writeString(tmp, obj.toString(), StandardCharsets.UTF_8);
        Files.move(tmp, persistFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
