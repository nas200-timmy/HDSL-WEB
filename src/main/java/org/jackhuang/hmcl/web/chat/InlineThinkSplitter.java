/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.chat;

import java.util.Locale;
import java.util.function.Consumer;

/// Splits inline `<mm:think>...</mm:think>` segments out of a provider's text stream.
/// MiniMax coding-plan endpoints occasionally emit `<mm:think>` inside `text` deltas
/// (or leave an unclosed / stray closing tag) instead of reasoning deltas. Inner text
/// is routed to `reasoning`, tags and stray closing tags never reach answer content.
/// Partial tag prefixes split across chunks are buffered until unambiguous.
final class InlineThinkSplitter {

    private static final String OPEN = "<mm:think>";
    private static final String CLOSE = "</mm:think>";

    private final StringBuilder pending = new StringBuilder();
    private boolean inThink;

    synchronized void reset() {
        pending.setLength(0);
        inThink = false;
    }

    synchronized void feed(String delta, Consumer<String> onContent, Consumer<String> onReasoning) {
        if (delta != null && !delta.isEmpty()) {
            pending.append(delta);
        }
        drain(false, onContent, onReasoning);
    }

    synchronized void finish(Consumer<String> onContent, Consumer<String> onReasoning) {
        drain(true, onContent, onReasoning);
        pending.setLength(0);
        inThink = false;
    }

    private void drain(boolean endOfStream, Consumer<String> onContent, Consumer<String> onReasoning) {
        String s = pending.toString();
        int pos = 0;
        while (pos < s.length()) {
            int lt = s.indexOf('<', pos);
            if (lt < 0) {
                emit(s.substring(pos), onContent, onReasoning);
                pos = s.length();
                break;
            }
            if (lt > pos) {
                emit(s.substring(pos, lt), onContent, onReasoning);
            }
            pos = lt;
            String tail = s.substring(lt);
            if (startsWithIgnoreCase(tail, OPEN)) {
                // Swallow even a stray open tag cleanly; switch into think mode.
                inThink = true;
                pos = lt + OPEN.length();
                continue;
            }
            if (startsWithIgnoreCase(tail, CLOSE)) {
                inThink = false;
                pos = lt + CLOSE.length();
                continue;
            }
            if (isTagPrefixIgnoreCase(tail)) {
                if (!endOfStream) {
                    break; // keep partial tag tail in pending for next chunk
                }
                // End of stream with unfinished partial tag: drop longer tag fragments
                // (`<mm:th`), but preserve a bare `<` which is ordinary text.
                if (tail.length() > 1) {
                    pos = s.length();
                    break;
                }
            }
            emit("<", onContent, onReasoning);
            pos = lt + 1;
        }
        pending.setLength(0);
        if (pos < s.length()) {
            pending.append(s, pos, s.length());
        }
    }

    private void emit(String text, Consumer<String> onContent, Consumer<String> onReasoning) {
        if (text.isEmpty()) return;
        if (inThink) onReasoning.accept(text);
        else onContent.accept(text);
    }

    private static boolean startsWithIgnoreCase(String tail, String tag) {
        return tail.length() >= tag.length()
                && tail.regionMatches(true, 0, tag, 0, tag.length());
    }

    private static boolean isTagPrefixIgnoreCase(String tail) {
        String t = tail.length() > OPEN.length() ? tail.substring(0, OPEN.length()) : tail;
        String lower = t.toLowerCase(Locale.ROOT);
        return OPEN.startsWith(lower) || CLOSE.startsWith(lower);
    }
}
