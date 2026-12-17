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

import java.util.ArrayList;
import java.util.List;

/// Small line-based unified diff for tool results and the change viewer.
public final class DiffUtil {
    private DiffUtil() {
    }

    public static String unified(String path, String oldText, String newText) {
        String a = oldText == null ? "" : oldText;
        String b = newText == null ? "" : newText;
        if (a.equals(b)) return "";
        List<String> la = truncate(a.split("\n", -1));
        List<String> lb = truncate(b.split("\n", -1));
        int n = la.size(), m = lb.size();
        int[][] dp = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                dp[i][j] = la.get(i).equals(lb.get(j)) ? dp[i + 1][j + 1] + 1
                        : Math.max(dp[i + 1][j], dp[i][j + 1]);
            }
        }
        StringBuilder body = new StringBuilder();
        int i = 0, j = 0;
        while (i < n && j < m) {
            if (la.get(i).equals(lb.get(j))) {
                body.append(' ').append(la.get(i)).append('\n');
                i++;
                j++;
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                body.append('-').append(la.get(i++)).append('\n');
            } else {
                body.append('+').append(lb.get(j++)).append('\n');
            }
        }
        while (i < n) body.append('-').append(la.get(i++)).append('\n');
        while (j < m) body.append('+').append(lb.get(j++)).append('\n');
        String text = body.toString();
        if (text.length() > 16000) text = text.substring(0, 16000) + "\n… (diff truncated)";
        return "--- a/" + path + "\n+++ b/" + path + "\n@@ -1," + n + " +1," + m + " @@\n" + text;
    }

    private static List<String> truncate(String[] lines) {
        List<String> out = new ArrayList<>();
        for (String l : lines) {
            if (out.size() >= 800) { out.add("… (file too large)"); break; }
            out.add(l);
        }
        return out;
    }
}
