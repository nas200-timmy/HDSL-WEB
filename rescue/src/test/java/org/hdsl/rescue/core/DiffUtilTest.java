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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiffUtilTest {

    @Test
    void identicalTextHasNoDiff() {
        assertEquals("", DiffUtil.unified("a.txt", "one\ntwo\n", "one\ntwo\n"));
        assertEquals("", DiffUtil.unified("a.txt", "", ""));
    }

    @Test
    void aSingleChangeKeepsOnlyNearbyContext() {
        StringBuilder before = new StringBuilder();
        for (int i = 1; i <= 40; i++) {
            before.append("line ").append(i).append('\n');
        }
        String oldText = before.toString();
        String newText = oldText.replace("line 20\n", "line 20 changed\n");

        String diff = DiffUtil.unified("a.txt", oldText, newText);

        assertTrue(diff.startsWith("--- a/a.txt\n+++ b/a.txt\n@@ "), diff);
        // The change itself, with the old line removed before the new one.
        assertTrue(diff.contains("\n-line 20\n"), diff);
        assertTrue(diff.contains("\n+line 20 changed\n"), diff);
        // Three lines of context on each side...
        assertTrue(diff.contains(" line 17\n"), diff);
        assertTrue(diff.contains(" line 23\n"), diff);
        // ...and nothing from far away.
        assertFalse(diff.contains("line 10\n"), diff);
        assertFalse(diff.contains("line 30\n"), diff);
        // Hunk header: 7 lines of context/changed text on each side, starts at 17.
        assertTrue(diff.contains("@@ -17,7 +17,7 @@"), diff);
    }

    /// The diff body after the `@@` header, i.e. without the `---`/`+++` file
    /// headers that would otherwise match a naive `"\n-"` / `"\n+"` search.
    private static String body(String diff) {
        int hunk = diff.indexOf("@@ ");
        assertTrue(hunk > 0, diff);
        int newline = diff.indexOf('\n', hunk);
        return diff.substring(newline + 1);
    }

    @Test
    void aNewFileIsAllAdditions() {
        String diff = DiffUtil.unified("new.txt", "", "one\ntwo\n");

        assertTrue(diff.contains("@@ -0,0 +1,2 @@"), diff);
        assertTrue(diff.contains("\n+one\n"), diff);
        assertTrue(diff.contains("\n+two\n"), diff);
        assertFalse(body(diff).contains("\n-"), diff);
    }

    @Test
    void anEmptiedFileIsAllDeletions() {
        String diff = DiffUtil.unified("old.txt", "one\ntwo\n", "");

        assertTrue(diff.contains("@@ -1,2 +0,0 @@"), diff);
        assertTrue(diff.contains("\n-one\n"), diff);
        assertTrue(diff.contains("\n-two\n"), diff);
        assertFalse(body(diff).contains("\n+"), diff);
    }

    @Test
    void distantChangesBecomeSeparateHunks() {
        StringBuilder before = new StringBuilder();
        for (int i = 1; i <= 30; i++) {
            before.append("line ").append(i).append('\n');
        }
        String oldText = before.toString();
        String newText = oldText.replace("line 3\n", "line 3 x\n").replace("line 27\n", "line 27 y\n");

        String diff = DiffUtil.unified("a.txt", oldText, newText);

        assertEquals(2, diff.split("\\n@@ ").length - 1, diff);
        assertTrue(diff.contains("@@ -1,6 +1,6 @@"), diff);
        assertTrue(diff.contains("\n+line 3 x\n"), diff);
        assertTrue(diff.contains("\n+line 27 y\n"), diff);
        assertFalse(diff.contains("line 15"), diff);
    }

    @Test
    void appendingLinesOnlyShowsTheTail() {
        String diff = DiffUtil.unified("a.txt", "a\nb\n", "a\nb\nc\n");

        assertTrue(diff.contains("\n+c\n"), diff);
        assertTrue(diff.contains(" a\n"), diff);
        assertTrue(diff.contains(" b\n"), diff);
        assertFalse(diff.contains("\n-"), diff);
    }

    @Test
    void largeFileTailIsNotReportedAsDeleted() {
        StringBuilder a = new StringBuilder();
        StringBuilder b = new StringBuilder();
        for (int i = 1; i <= 1300; i++) {
            String line = "line-" + i;
            a.append(line).append('\n');
            b.append(i == 50 ? "line-50-edited" : line).append('\n');
        }
        String diff = DiffUtil.unified("big.java", a.toString(), b.toString());
        // 只应包含第 50 行的 hunk，绝不能出现文件末尾 line-1298 被删的假 hunk
        org.junit.jupiter.api.Assertions.assertFalse(diff.contains("line-1298"),
                "1200 行后的未改动尾部不得出现在 diff 里:\n" + diff);
        org.junit.jupiter.api.Assertions.assertTrue(diff.contains("@@ -47,"), diff);
        org.junit.jupiter.api.Assertions.assertTrue(diff.contains("-line-50\n+line-50-edited"), diff);
    }
}
