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
import java.util.regex.Pattern;

/// Rewrites the mirror host inside package-source files, keeping every scheme,
/// path, component and option intact.
///
/// The rule is deliberately blunt: only the host part of URLs is replaced, so
/// the model cannot use `sources_set_mirror` to inject options or point at an
/// arbitrary file. All layouts are handled as plain text:
///
/// - Debian/Ubuntu deb822 (`.sources`): `URIs: http://deb.debian.org/debian …`
/// - Debian/Ubuntu one-line (`.list`): `deb [arch=amd64] http://… bookworm main`
/// - Alpine (`repositories`): one URL per line
/// - Fedora/RHEL/zypper (`.repo`): `baseurl=http://…`
/// - Arch (`mirrorlist`): `Server = https://…`
///
/// Files without a recognised URL line answer `null` (nothing rewritten), so a
/// manager whose repos only use `mirrorlist=`/`metalink=` is reported instead
/// of being silently mangled.
@NotNullByDefault
public final class PackageSources {

    private static final Pattern HOST = Pattern.compile(
            "^[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*$");

    private PackageSources() {
    }

    /// Normalises a mirror argument to a bare host name.
    ///
    /// Accepts `mirrors.tuna.tsinghua.edu.cn` or `https://mirrors.tuna.tsinghua.edu.cn/`
    /// (scheme and trailing slash stripped); refuses anything with a path,
    /// port, whitespace, userinfo or empty labels.
    ///
    /// @param input the raw mirror argument
    /// @return the host, or `null` when invalid
    public static @Nullable String normalizeHost(@Nullable String input) {
        if (input == null) {
            return null;
        }
        String value = input.trim();
        if (value.isEmpty()) {
            return null;
        }
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://")) {
            value = value.substring("http://".length());
        } else if (lower.startsWith("https://")) {
            value = value.substring("https://".length());
        }
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        if (value.isEmpty() || value.length() > 253 || value.contains("/") || value.contains(":")
                || value.contains("@") || value.contains("?") || value.contains("#")) {
            return null;
        }
        if (value.contains("..") || !HOST.matcher(value).matches()) {
            return null;
        }
        return value.toLowerCase(Locale.ROOT);
    }

    /// Suggested mirror hosts for a distribution (the first entry is the
    /// distro's own default and is usually not worth "switching" to).
    public static List<String> suggestedMirrors(@Nullable PackageManager.Distro distro) {
        String id = distro == null || distro.id() == null ? "" : distro.id().toLowerCase(Locale.ROOT);
        return switch (id) {
            case "debian" -> List.of("deb.debian.org", "mirrors.tuna.tsinghua.edu.cn",
                    "mirrors.ustc.edu.cn", "mirrors.aliyun.com");
            case "ubuntu" -> List.of("archive.ubuntu.com", "mirrors.tuna.tsinghua.edu.cn",
                    "mirrors.aliyun.com", "mirrors.ustc.edu.cn");
            case "alpine" -> List.of("dl-cdn.alpinelinux.org", "mirrors.aliyun.com",
                    "mirrors.tuna.tsinghua.edu.cn", "mirrors.ustc.edu.cn");
            case "fedora" -> List.of("dl.fedoraproject.org", "mirrors.aliyun.com",
                    "mirrors.tuna.tsinghua.edu.cn");
            case "arch", "archlinux", "manjaro" -> List.of("geo.mirror.pkgbuild.com",
                    "mirrors.tuna.tsinghua.edu.cn", "mirrors.ustc.edu.cn", "mirrors.aliyun.com");
            case "opensuse", "opensuse-leap", "opensuse-tumbleweed", "sles", "sled" ->
                    List.of("download.opensuse.org", "mirrors.tuna.tsinghua.edu.cn", "mirrors.ustc.edu.cn");
            default -> List.of("mirrors.tuna.tsinghua.edu.cn", "mirrors.ustc.edu.cn", "mirrors.aliyun.com");
        };
    }

    /// Rewrites every recognised URL host in `content` to `newHost`.
    ///
    /// @param fileName the source file's name (the layout is chosen from it)
    /// @param content  the file's current text
    /// @param newHost  the host from [#normalizeHost]
    /// @return the rewritten text, or `null` when the file has no URL lines
    ///         this class knows how to rewrite (or nothing changed)
    public static @Nullable String rewriteHost(String fileName, String content, String newHost) {
        if (fileName == null || content == null || newHost == null) {
            return null;
        }
        String rewritten;
        if (fileName.endsWith(".sources")) {
            rewritten = rewriteDeb822(content, newHost);
        } else if (fileName.endsWith(".list")) {
            rewritten = rewriteAptList(content, newHost);
        } else if (fileName.equals("repositories")) {
            rewritten = rewriteApkRepositories(content, newHost);
        } else if (fileName.endsWith(".repo")) {
            rewritten = rewriteRepoFile(content, newHost);
        } else if (fileName.equals("mirrorlist")) {
            rewritten = rewritePacmanMirrorlist(content, newHost);
        } else {
            return null;
        }
        if (rewritten == null || rewritten.equals(content)) {
            return null;
        }
        return rewritten;
    }

    /// Replaces the host of one URL; returns `null` when the token is not an
    /// http(s) URL.
    static @Nullable String replaceUrlHost(String url, String newHost) {
        int schemeEnd = url.indexOf("://");
        if (schemeEnd <= 0) {
            return null;
        }
        String scheme = url.substring(0, schemeEnd + 3);
        if (!scheme.equalsIgnoreCase("http://") && !scheme.equalsIgnoreCase("https://")) {
            return null;
        }
        String rest = url.substring(schemeEnd + 3);
        int slash = rest.indexOf('/');
        String path = slash < 0 ? "" : rest.substring(slash);
        return scheme + newHost + path;
    }

    private static @Nullable String rewriteDeb822(String content, String newHost) {
        String[] lines = content.split("\n", -1);
        boolean changed = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.stripLeading();
            if (!trimmed.startsWith("URIs:")) {
                continue;
            }
            String prefix = line.substring(0, line.length() - trimmed.length()) + "URIs:";
            String value = trimmed.substring("URIs:".length());
            String[] tokens = value.trim().split("\\s+");
            List<String> replaced = new ArrayList<>();
            boolean lineChanged = false;
            for (String token : tokens) {
                if (token.isEmpty()) {
                    continue;
                }
                String next = replaceUrlHost(token, newHost);
                if (next != null && !next.equals(token)) {
                    lineChanged = true;
                }
                replaced.add(next == null ? token : next);
            }
            if (lineChanged) {
                lines[i] = prefix + " " + String.join(" ", replaced);
                changed = true;
            }
        }
        return changed ? String.join("\n", lines) : null;
    }

    private static @Nullable String rewriteAptList(String content, String newHost) {
        String[] lines = content.split("\n", -1);
        boolean changed = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            String[] tokens = trimmed.split("\\s+");
            if (tokens.length < 2 || (!"deb".equals(tokens[0]) && !"deb-src".equals(tokens[0]))) {
                continue;
            }
            int urlIndex = 1;
            if (tokens[1].startsWith("[")) {
                // Options block: [arch=amd64 signed-by=…] possibly spanning tokens.
                while (urlIndex < tokens.length && !tokens[urlIndex].contains("]")) {
                    urlIndex++;
                }
                urlIndex++;
            }
            if (urlIndex >= tokens.length) {
                continue;
            }
            String next = replaceUrlHost(tokens[urlIndex], newHost);
            if (next != null && !next.equals(tokens[urlIndex])) {
                tokens[urlIndex] = next;
                lines[i] = String.join(" ", tokens);
                changed = true;
            }
        }
        return changed ? String.join("\n", lines) : null;
    }

    private static @Nullable String rewriteApkRepositories(String content, String newHost) {
        String[] lines = content.split("\n", -1);
        boolean changed = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            String next = replaceUrlHost(trimmed, newHost);
            if (next != null && !next.equals(trimmed)) {
                String indent = line.substring(0, line.length() - line.stripLeading().length());
                lines[i] = indent + next;
                changed = true;
            }
        }
        return changed ? String.join("\n", lines) : null;
    }

    private static @Nullable String rewriteRepoFile(String content, String newHost) {
        String[] lines = content.split("\n", -1);
        boolean changed = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.strip();
            if (!trimmed.toLowerCase(Locale.ROOT).startsWith("baseurl=")) {
                continue;
            }
            String eq = trimmed.substring(0, trimmed.indexOf('=') + 1);
            String[] tokens = trimmed.substring(trimmed.indexOf('=') + 1).trim().split("\\s+");
            List<String> replaced = new ArrayList<>();
            boolean lineChanged = false;
            for (String token : tokens) {
                if (token.isEmpty()) {
                    continue;
                }
                String next = replaceUrlHost(token, newHost);
                if (next != null && !next.equals(token)) {
                    lineChanged = true;
                }
                replaced.add(next == null ? token : next);
            }
            if (lineChanged) {
                String indent = line.substring(0, line.length() - line.stripLeading().length());
                lines[i] = indent + eq + String.join(" ", replaced);
                changed = true;
            }
        }
        return changed ? String.join("\n", lines) : null;
    }

    private static @Nullable String rewritePacmanMirrorlist(String content, String newHost) {
        String[] lines = content.split("\n", -1);
        boolean changed = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq <= 0 || !trimmed.substring(0, eq).trim().equalsIgnoreCase("Server")) {
                continue;
            }
            String url = trimmed.substring(eq + 1).trim();
            String next = replaceUrlHost(url, newHost);
            if (next != null && !next.equals(url)) {
                String indent = line.substring(0, line.length() - line.stripLeading().length());
                lines[i] = indent + trimmed.substring(0, eq + 1) + " " + next;
                changed = true;
            }
        }
        return changed ? String.join("\n", lines) : null;
    }
}
