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

import java.util.regex.Pattern;

/// Cleaning for text that came from the open web (search snippets, fetched
/// pages): it is untrusted data that ends up in the conversation, the UI and
/// the model's context, so two classes of characters are handled before it
/// gets there.
///
/// - **Junk characters that should never be shown**: NUL and other C0/C1
///   control codes (ESC/ANSI sequences make a terminal or a page render
///   garbage), DEL, zero-width characters, bidi embedding/override/isolate
///   characters (which make text display in a different order than it is
///   stored), lone UTF-16 surrogates (invalid text that turns into replacement
///   characters), CRLF/CR line endings, NBSP, and the Unicode line/paragraph
///   separators.
/// - **Pseudo tool-call markup that untrusted text must not be able to
///   forge**: DSML markers (`<|DSML|invoke …>`) and the `<search>`/`<query>`
///   pseudo-XML. The model is asked to quote page content faithfully, so a page
///   that contains DSML markup could otherwise end up quoted in an assistant
///   message and be mistaken for a real tool call. A single space after `<`
///   defuses the marker while staying readable.
@NotNullByDefault
public final class UntrustedContent {

    private UntrustedContent() {
    }

    /// A visible, harmless mark used to defang a marker's `<`: `<|DSML|…>`
    /// becomes `< |DSML|…>`, `<search>` becomes `< search>`.
    private static final Pattern DSML_START = Pattern.compile("(?i)<(?=[|｜]{1,2}\\s*DSML)");
    private static final Pattern SEARCH_TAG = Pattern.compile(
            "(?i)<(?=(?:/\\s*)?(?:search|search_web|websearch)(?=[\\s/>]|$))");

    /// Whole ANSI escape sequences: CSI (`ESC [ … letter`), OSC
    /// (`ESC ] … BEL | ESC \`) and the two-byte `ESC x` forms. Removed as a
    /// unit so terminal color codes do not leave their `[31m` remains behind.
    private static final Pattern ANSI_SEQUENCE = Pattern.compile(
            "\\u001B(?:\\[[0-?]*[ -/]*[@-~]|\\][^\\u0007\\u001B]*(?:\\u0007|\\u001B\\\\)?|[@-Z\\\\-_])");

    /// Removes characters that must never reach the chat, the terminal or the
    /// model, normalizes line endings, and replaces broken UTF-16 surrogates.
    /// Never returns null.
    public static String sanitize(@Nullable String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        text = ANSI_SEQUENCE.matcher(text).replaceAll("");
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                    out.append(c).append(text.charAt(i + 1));
                    i++;
                } else {
                    out.append('\uFFFD');
                }
                continue;
            }
            if (Character.isLowSurrogate(c)) {
                out.append('\uFFFD');
                continue;
            }
            switch (c) {
                case '\n', '\t' -> {
                    out.append(c);
                    continue;
                }
                case '\r' -> {
                    // CRLF collapses to the LF of the pair; a lone CR is a newline.
                    if (i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                        continue;
                    }
                    out.append('\n');
                    continue;
                }
                case '\u00A0' -> {
                    out.append(' ');
                    continue;
                }
                case '\u2028', '\u2029' -> {
                    out.append('\n');
                    continue;
                }
                default -> {
                }
            }
            if (c < 0x20 || c == 0x7F || (c >= 0x80 && c <= 0x9F)) {
                continue; // C0 controls (NUL, BEL, ESC …), DEL, C1 controls
            }
            if (c == '\u200B' || c == '\u200C' || c == '\u200D' || c == '\u200E' || c == '\u200F'
                    || c == '\u2060' || c == '\u2061' || c == '\u2062' || c == '\u2063' || c == '\u2064'
                    || c == '\uFEFF' || c == '\u061C') {
                continue; // zero-width and invisible formatting characters
            }
            if ((c >= '\u202A' && c <= '\u202E') || (c >= '\u2066' && c <= '\u2069')) {
                continue; // bidi embeddings/overrides/isolates
            }
            out.append(c);
        }
        return out.toString();
    }

    /// [sanitize] plus defanging of pseudo tool-call markup, so quoting the
    /// text in an assistant reply can never look like a call instruction.
    /// Normal text (including ordinary `<tag>`, `a < b`, `x > y`) is untouched.
    public static String defang(@Nullable String text) {
        String clean = sanitize(text);
        if (clean.isEmpty()) {
            return clean;
        }
        String out = DSML_START.matcher(clean).replaceAll("< ");
        return SEARCH_TAG.matcher(out).replaceAll("< ");
    }

    /// A [StreamHandler] whose text and thinking deltas pass through
    /// [sanitize], so stray control characters (ESC/ANSI, zero-width, bidi
    /// overrides, lone surrogates) never reach the transcript, the stored
    /// session or a terminal — from the model itself or from web text it
    /// quoted. Everything else is forwarded unchanged.
    public static StreamHandler sanitizing(StreamHandler delegate) {
        return new StreamHandler() {
            @Override
            public void onTextDelta(String text) {
                String clean = sanitize(text);
                if (!clean.isEmpty()) {
                    delegate.onTextDelta(clean);
                }
            }

            @Override
            public void onThinkingDelta(String text) {
                String clean = sanitize(text);
                if (!clean.isEmpty()) {
                    delegate.onThinkingDelta(clean);
                }
            }

            @Override
            public void onThinkingUsage(long tokens) {
                delegate.onThinkingUsage(tokens);
            }

            @Override
            public void onToolPrepare(String name) {
                delegate.onToolPrepare(name);
            }

            @Override
            public void onToolCall(ToolCall call) {
                delegate.onToolCall(call);
            }

            @Override
            public void onDone(@Nullable Long inputTokens, @Nullable Long outputTokens) {
                delegate.onDone(inputTokens, outputTokens);
            }

            @Override
            public void onError(String message) {
                delegate.onError(message);
            }
        };
    }
}
