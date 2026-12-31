/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.rescue;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/// Shared helpers for the Rescue Minecraft tools: resolving the panel's
/// instance roots (primary + legacy) and normalizing console input.
///
/// Path resolution is pure (environment map + config string passed in) so a
/// unit test on Windows or Linux can pin both layouts without mutating globals.
@NotNullByDefault
final class McToolSupport {

    private static final Pattern ANSI = Pattern.compile("\\u001B\\[[0-?]*[ -/]*[@-~]|\\u001B\\][^\\u0007]*(?:\\u0007|\\u001B\\\\)");

    private McToolSupport() {
    }

    /// Resolves the primary MC instance directory the same way `HdslServer` does:
    /// `HDSL_MC_DIR` → `mc.dir` → `<HOME>/mc` (or `<user.home>/mc`).
    static Path resolvePrimaryRoot(Path dataDir, @Nullable String configDir,
                                   java.util.Map<String, String> env,
                                   @Nullable String userHomeProp) {
        String dir = firstNonBlank(env.get("HDSL_MC_DIR"), configDir);
        if (dir != null) {
            return Path.of(dir.trim()).toAbsolutePath().normalize();
        }
        String home = firstNonBlank(env.get("HOME"), userHomeProp);
        if (home == null) {
            home = dataDir.toAbsolutePath().getParent() == null
                    ? dataDir.toAbsolutePath().toString()
                    : dataDir.toAbsolutePath().getParent().toString();
        }
        return Path.of(home, "mc").toAbsolutePath().normalize();
    }

    static Path legacyRoot(Path dataDir) {
        return dataDir.resolve("minecraft").resolve("instances");
    }

    private static @Nullable String firstNonBlank(@Nullable String a, @Nullable String b) {
        if (a != null && !a.isBlank()) return a;
        if (b != null && !b.isBlank()) return b;
        return null;
    }

    /// Validates and normalizes one console command line:
    /// - trims surrounding whitespace and a leading `/` (vanilla console does not use `/`);
    /// - forbids newlines, carriage returns, NUL and control characters (so one tool
    ///   call can never smuggle a second command, Ctrl-C (`\x03`) or EOF (`\x04`));
    /// - forbids embedded newlines rather than silently joining multi-line scripts.
    static String normalizeConsoleLine(String raw) throws org.hdsl.rescue.core.ToolException {
        if (raw == null || raw.isBlank()) {
            throw new org.hdsl.rescue.core.ToolException("命令不能为空");
        }
        // Check the RAW string before strip(): Java strip() removes \x03 (Ctrl-C) and
        // other control characters at the ends, which would silently swallow them.
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\n' || c == '\r' || c < 0x20 || c == 0x7f) {
                throw new org.hdsl.rescue.core.ToolException(
                        "控制台命令只允许单行可打印字符（禁止换行、Ctrl-C、Esc 等控制字符）");
            }
        }
        String trimmed = raw.strip();
        if (trimmed.startsWith("/")) trimmed = trimmed.substring(1).stripLeading();
        if (trimmed.isEmpty()) {
            throw new org.hdsl.rescue.core.ToolException("命令不能为空");
        }
        if (trimmed.length() > 2048) {
            throw new org.hdsl.rescue.core.ToolException("命令过长（上限 2048 字符）");
        }
        return trimmed;
    }

    /// Commands that shut down the server or cause unrecoverable broad world damage
    /// without interactive confirmation on stdin.
    static boolean isDangerousConsoleCommand(String line) {
        String lower = line.toLowerCase(Locale.ROOT).strip();
        String verb = lower.split("\\s+", 2)[0];
        if (List.of("stop", "restart", "killall").contains(verb)) return true;
        // `kill @e` / `kill @a` / bare `kill`
        if (verb.equals("kill")) {
            String rest = lower.substring(verb.length()).strip();
            return rest.isEmpty() || rest.startsWith("@e") || rest.startsWith("@a");
        }
        return false;
    }

    /// Strips ANSI CSI/OSC sequences and carriage returns from PTY console chunks.
    static String cleanConsoleText(String text) {
        String cleaned = ANSI.matcher(text).replaceAll("");
        cleaned = cleaned.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder out = new StringBuilder(cleaned.length());
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (c == '\n' || c == '\t' || c >= 0x20 && c != 0x7f) out.append(c);
        }
        return out.toString();
    }

    /// Reads a log tail of at most `maxLines` lines from a bounded suffix of the file,
    /// avoiding loading multi-gigabyte logs fully into memory. Works regardless of `\n` or `\r\n`.
    static List<String> tailLines(Path file, int maxLines) {
        if (maxLines <= 0 || !java.nio.file.Files.isRegularFile(file)) return List.of();
        try {
            long size = java.nio.file.Files.size(file);
            int maxBytes = Math.min((int) Math.min(size, Integer.MAX_VALUE), Math.max(65536, maxLines * 400));
            byte[] bytes;
            try (var ch = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.READ)) {
                long pos = Math.max(0L, ch.size() - maxBytes);
                ch.position(pos);
                var buf = java.nio.ByteBuffer.allocate((int) Math.min(maxBytes, ch.size() - pos));
                while (buf.hasRemaining() && ch.read(buf) > 0) {
                    // continue
                }
                bytes = java.util.Arrays.copyOf(buf.array(), buf.position());
            }
            String text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            String[] parts = text.split("\\r\\n|\\n|\\r", -1);
            List<String> lines = new ArrayList<>();
            for (String p : parts) {
                if (!p.isEmpty()) lines.add(cleanConsoleText(p));
            }
            return lines.subList(Math.max(0, lines.size() - maxLines), lines.size());
        } catch (java.io.IOException | RuntimeException e) {
            return List.of();
        }
    }

    static String requireId(String raw) throws org.hdsl.rescue.core.ToolException {
        if (raw == null) throw new org.hdsl.rescue.core.ToolException("缺少实例 id");
        String id = raw.trim();
        if (id.isEmpty() || !id.matches("[A-Za-z0-9][A-Za-z0-9._-]*") || id.contains("..")) {
            throw new org.hdsl.rescue.core.ToolException("实例 id 不合法: " + raw);
        }
        return id;
    }
}
