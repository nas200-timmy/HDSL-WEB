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
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// Recognises the pseudo-XML a model writes instead of calling the search tool:
/// `<search><query>…</query></search>` (also `search_web` / `websearch` tag
/// spellings). The panel chat taught models this markup, and it caused two bugs
/// there that the rules below exist to prevent:
///
/// - A reply that merely *mentions* `<search>` (writing about the markup, no
///   parseable `<query>`) was cut off from `<search` to the end. So the text
///   is left exactly as it is unless at least one non-empty `<query>` was
///   actually parsed.
/// - The markup leaked into the visible reply. When it really is a call it is
///   removed from the text (only the matched blocks), and while streaming a
///   possible marker is held back — but only as long as it can still be a
///   call: an opening tag that is not followed by a `<query` body is released
///   at once, and an unclosed block is released after [MAX_HOLD_CHARS]. Whatever
///   is held is always emitted as plain text when it turns out not to be a
///   call, so no text is ever lost.
///
/// Only a search tool that was actually declared for the request is invoked.
@NotNullByDefault
public final class PseudoSearchCalls {

    private PseudoSearchCalls() {
    }

    private static final List<String> TAG_NAMES = List.of("search", "search_web", "websearch");
    private static final Pattern BLOCK = Pattern.compile(
            "(?is)<(search|search_web|websearch)(?:\\s[^>]*)?>.*?</\\1\\s*>");
    private static final Pattern OPEN = Pattern.compile(
            "(?is)<(?:search|search_web|websearch)(?=[\\s>])");
    private static final Pattern CLOSE = Pattern.compile(
            "(?is)</(?:search|search_web|websearch)\\s*>");
    private static final Pattern QUERY = Pattern.compile(
            "(?is)<query(?:\\s[^>]*)?>(.*?)</query\\s*>");

    private static final int MAX_CALLS = 4;
    private static final int MAX_QUERY_CHARS = 128;
    /// How long a `<search …>` block may stay open without `</search>` before it
    /// is treated as prose and streamed immediately. A real pseudo call is short.
    private static final int MAX_HOLD_CHARS = 2_000;
    /// An opening `<search …` tag that is still missing its `>` is only held
    /// while it can plausibly still be a tag.
    private static final int MAX_OPEN_TAG_CHARS = 64;

    /// How much of `buffer` is safe to emit to the client right now: the
    /// smallest of the DSML hold, the `<search …>` hold, and the hold of a
    /// possibly split character at the very tail.
    ///
    /// A high surrogate at the tail may be the first half of a surrogate pair
    /// that arrives in the next delta, and a `\r` may be the first half of a
    /// `\r\n`. Emitting them now would make the sanitizer turn the pair into
    /// replacement characters or produce a doubled newline.
    public static int safeEmitLength(CharSequence buffer) {
        String text = buffer.toString();
        int hold = Math.min(DsmlToolCalls.safeEmitLength(text), holdStart(text));
        if (!text.isEmpty()) {
            char last = text.charAt(text.length() - 1);
            if (Character.isHighSurrogate(last) || last == '\r') {
                hold = Math.min(hold, text.length() - 1);
            }
        }
        return hold;
    }

    /// The index from which the buffer has to be held, or `text.length()` when
    /// everything may be emitted.
    static int holdStart(String text) {
        if (text.isEmpty()) {
            return 0;
        }
        int hold = text.length();

        // A tag name still being typed at the very tail: "<", "<s", "<sea", …
        for (int lt = text.lastIndexOf('<'); lt >= 0; lt = text.lastIndexOf('<', lt - 1)) {
            if (isTagNamePrefix(text.substring(lt).toLowerCase(Locale.ROOT))) {
                hold = Math.min(hold, lt);
                break;
            }
        }

        Matcher open = OPEN.matcher(text);
        if (open.find()) {
            int start = open.start();
            int gt = text.indexOf('>', start);
            if (gt < 0) {
                String rest = text.substring(start);
                if (rest.length() <= MAX_OPEN_TAG_CHARS && isOpenTagIncomplete(rest.toLowerCase(Locale.ROOT))) {
                    hold = Math.min(hold, start);
                }
            } else {
                Matcher close = CLOSE.matcher(text);
                int closeEnd = close.find(gt + 1) ? close.end() : -1;
                String body = text.substring(gt + 1, closeEnd >= 0 ? closeEnd : text.length());
                if (looksLikeCallBody(body)) {
                    if (closeEnd >= 0 || text.length() - start <= MAX_HOLD_CHARS) {
                        hold = Math.min(hold, start);
                    }
                }
            }
        }
        return hold;
    }

    /// Extracts the searches the model wrote as markup, mapped to the search
    /// tool declared for this request. Empty when the text is not a call — in
    /// particular when it only talks about `<search>` without a `<query>`.
    public static List<DsmlToolCalls.Call> parse(String text, @Nullable Set<String> declaredNames) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        String toolName = searchToolName(declaredNames);
        if (toolName == null) {
            return List.of();
        }
        List<DsmlToolCalls.Call> calls = new ArrayList<>();
        Matcher block = BLOCK.matcher(text);
        boolean matched = false;
        while (block.find()) {
            matched = true;
            collectQueries(block.group(), toolName, calls);
        }
        if (!matched) {
            Matcher open = OPEN.matcher(text);
            if (open.find()) {
                // Truncated stream: parse what is there, from the opening tag on.
                collectQueries(text.substring(open.start()), toolName, calls);
            }
        }
        return calls;
    }

    /// Removes the pseudo-call markup from the visible text. Only removes
    /// anything when [parse] found a real call; otherwise the text is returned
    /// unchanged (a prose mention must never truncate the answer).
    public static String strip(String text, @Nullable Set<String> declaredNames) {
        if (text == null || parse(text, declaredNames).isEmpty()) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        Matcher block = BLOCK.matcher(text);
        int last = 0;
        boolean removed = false;
        while (block.find()) {
            out.append(text, last, block.start());
            last = block.end();
            removed = true;
        }
        if (removed) {
            out.append(text.substring(last));
            return out.toString().strip();
        }
        // A truncated block that did yield a query: the markup runs to the end.
        Matcher open = OPEN.matcher(text);
        return open.find() ? text.substring(0, open.start()).strip() : text;
    }

    private static void collectQueries(String block, String toolName, List<DsmlToolCalls.Call> out) {
        Matcher query = QUERY.matcher(block);
        while (query.find() && out.size() < MAX_CALLS) {
            String value = query.group(1).trim();
            if (value.isEmpty()) {
                continue;
            }
            if (value.length() > MAX_QUERY_CHARS) {
                value = value.substring(0, MAX_QUERY_CHARS);
            }
            JsonObject arguments = new JsonObject();
            arguments.addProperty("query", value);
            out.add(new DsmlToolCalls.Call(toolName, arguments.toString()));
        }
    }

    private static @Nullable String searchToolName(@Nullable Set<String> declaredNames) {
        if (declaredNames == null || declaredNames.isEmpty()) {
            return null;
        }
        for (String name : declaredNames) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.equals("websearch") || lower.equals("search_web") || lower.equals("web_search")) {
                return name;
            }
        }
        return null;
    }

    private static boolean isTagNamePrefix(String lowerRest) {
        if (lowerRest.equals("<")) {
            return true;
        }
        if (!lowerRest.startsWith("<")) {
            return false;
        }
        String name = lowerRest.substring(1);
        if (name.isEmpty() || !isAsciiLetters(name)) {
            return false;
        }
        for (String tag : TAG_NAMES) {
            if (tag.startsWith(name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isOpenTagIncomplete(String lowerRest) {
        for (String tag : TAG_NAMES) {
            String open = "<" + tag;
            if (!lowerRest.startsWith(open)) {
                continue;
            }
            if (lowerRest.length() == open.length()) {
                return true;
            }
            char next = lowerRest.charAt(open.length());
            if (next == '>' || Character.isWhitespace(next)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAsciiLetters(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c < 'a' || c > 'z') && c != '_') {
                return false;
            }
        }
        return true;
    }

    /// Whether the body after `<search …>` can still become a pseudo call: only
    /// whitespace, or a `<query` tag (complete or being typed) right away.
    /// Anything else is prose, so streaming continues without delay.
    private static boolean looksLikeCallBody(String body) {
        int i = 0;
        while (i < body.length() && Character.isWhitespace(body.charAt(i))) {
            i++;
        }
        if (i == body.length()) {
            return true; // nothing yet; the next delta decides
        }
        String rest = body.substring(i).toLowerCase(Locale.ROOT);
        if (rest.startsWith("<query")) {
            return true;
        }
        return rest.charAt(0) == '<' && "<query".startsWith(rest);
    }
}
