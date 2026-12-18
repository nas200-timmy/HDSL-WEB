/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.model;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNullByDefault;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// Some OpenAI-compatible models occasionally emit tool calls as DSML text
/// instead of structured `tool_calls`. This recognizes those blocks, converts
/// them back into tool calls, and removes them from the visible reply.
///
/// Streaming is append-only, so the tail that might be the start of a DSML tag
/// is held back until it can be ruled out (or until the stream ends).
@NotNullByDefault
public final class DsmlToolCalls {

    private DsmlToolCalls() {
    }

    public record Call(String name, String argumentsJson) {
    }

    private static final Pattern BLOCK = Pattern.compile(
            "(?s)<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*(?:tool_)?calls>.*?"
                    + "</\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*(?:tool_)?calls>");
    private static final Pattern INVOKE = Pattern.compile(
            "(?s)<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*invoke\\s+name=\"([^\"]+)\"[^>]*>(.*?)"
                    + "</\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*invoke>");
    private static final Pattern PARAM = Pattern.compile(
            "(?s)<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*parameter\\s+name=\"([^\"]+)\"([^>]*)>(.*?)"
                    + "</\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*parameter>");
    private static final Pattern START = Pattern.compile(
            "<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*(?:tool_)?calls>");
    private static final Pattern START_PREFIX = Pattern.compile(
            "^<\\|{0,2}\\s*"
                    + "(?:D(?:S(?:M(?:L)?)?)?)?\\s*"
                    + "\\|{0,2}\\s*"
                    + "(?:t(?:o(?:o(?:l_?)?)?)?)?"
                    + "(?:c(?:a(?:l(?:l(?:s)?)?)?)?)?"
                    + ">?$");
    private static final Pattern INVOKE_HEAD = Pattern.compile(
            "<\\|{1,2}\\s*DSML\\s*\\|{1,2}\\s*invoke\\s+name=\"([^\"]+)\"");

    /// Full-width vertical bar variants normalize to the ASCII bar.
    public static String normalize(String text) {
        return text.replace('\uFF5C', '|');
    }

    public static boolean looksLikeDsml(String text) {
        if (text == null || !text.contains("DSML")) return false;
        String normalized = normalize(text);
        return normalized.contains("||DSML||") || normalized.contains("|DSML|");
    }

    /// How much of `buffer` is safe to emit to the client right now. Everything
    /// from a possible DSML start marker (complete or partial at the tail) is held.
    public static int safeEmitLength(CharSequence buffer) {
        String normalized = normalize(buffer.toString());
        Matcher start = START.matcher(normalized);
        if (start.find()) return start.start();
        for (int i = normalized.lastIndexOf('<'); i >= 0;
             i = normalized.lastIndexOf('<', i - 1)) {
            if (START_PREFIX.matcher(normalized.substring(i)).matches()) return i;
        }
        return normalized.length();
    }

    /// Extracts DSML calls, accepting only tool names the request actually declared.
    public static List<Call> parse(String text, Set<String> allowedNames) {
        List<Call> calls = new ArrayList<>();
        Matcher block = BLOCK.matcher(normalize(text));
        if (!block.find()) return calls;
        Set<String> allowed = allowedNames == null ? Set.of() : new LinkedHashSet<>(allowedNames);
        Matcher invoke = INVOKE.matcher(block.group());
        while (invoke.find()) {
            String name = invoke.group(1);
            if (!allowed.isEmpty() && !allowed.contains(name)) continue;
            JsonObject arguments = new JsonObject();
            Matcher param = PARAM.matcher(invoke.group(2));
            while (param.find()) {
                String key = param.group(1);
                String attrs = param.group(2);
                String value = param.group(3);
                if (attrs.contains("string=\"false\"")) {
                    try {
                        arguments.add(key, JsonParser.parseString(value));
                        continue;
                    } catch (RuntimeException ignored) {
                        // Fall back to a string value; one bad parameter must not
                        // destroy the whole call.
                    }
                }
                arguments.addProperty(key, value);
            }
            calls.add(new Call(name, arguments.toString()));
        }
        return calls;
    }

    /// Removes a DSML block from visible text, but only when it actually names a
    /// declared tool. Text that merely discusses the markup is left untouched.
    public static String strip(String text, Set<String> allowedNames) {
        if (text == null || !text.contains("DSML")) return text;
        String normalized = normalize(text);
        Matcher block = BLOCK.matcher(normalized);
        if (block.find()) {
            if (parse(text, allowedNames).isEmpty()) return text;
            return (text.substring(0, block.start()) + text.substring(block.end())).strip();
        }
        Matcher start = START.matcher(normalized);
        if (start.find() && invokesDeclaredTool(normalized.substring(start.start()), allowedNames)) {
            return text.substring(0, start.start()).strip();
        }
        return text;
    }

    static boolean invokesDeclaredTool(String text, Set<String> allowedNames) {
        if (allowedNames == null || allowedNames.isEmpty()) return false;
        Matcher head = INVOKE_HEAD.matcher(normalize(text));
        while (head.find()) {
            if (allowedNames.contains(head.group(1))) return true;
        }
        return false;
    }
}
