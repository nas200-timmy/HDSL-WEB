/*
 * HDSL-web
 * Copyright (C) 2026 HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. See the GNU General Public License for more details.
 */
package org.jackhuang.hmcl.dsh;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/// Resolves and unpacks a self-contained musl `git` from Alpine `.apk` packages.
///
/// Unlike glibc Debian `git`, Alpine's `git` is musl-linked and expects musl `libpcre2`,
/// `libcurl`, `zlib` and their transitive shared libraries. Rather than touching the
/// system package database or running `apk` as root, this assembles the pinned bytes
/// into the same bundle layout `GitRuntimeManager` already uses:
///
/// - the real `usr/bin/git` becomes `libexec/git-core/git` (where Alpine keeps its link)
/// - libexec helpers land in `libexec/git-core/`
/// - shared libraries from dependency packages land in `lib/` (musl libc itself stays system-provided)
/// - templates land in `share/git-core/templates`
@NotNullByDefault
final class MuslGitPackages {

    static final String BRANCH = "v3.21";
    static final List<String> MIRRORS = List.of(
            "https://mirrors.tuna.tsinghua.edu.cn/alpine",
            "https://mirrors.aliyun.com/alpine",
            "https://dl-cdn.alpinelinux.org/alpine");

    private MuslGitPackages() {
    }

    record Pkg(String name, String version, long size, List<String> deps, List<String> provides) {
    }

    static final class Index {
        final Map<String, Pkg> pkgs;
        final Map<String, String> providers;

        Index(Map<String, Pkg> pkgs, Map<String, String> providers) {
            this.pkgs = pkgs;
            this.providers = providers;
        }
    }

    /// Parses an `APKINDEX` text file. Duplicate paragraphs for the same package keep the first.
    static Index parseIndex(String text) {
        Map<String, Pkg> pkgs = new LinkedHashMap<>();
        Map<String, String> providers = new LinkedHashMap<>();
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        for (String block : normalized.split("\n\n+")) {
            if (block.isBlank()) {
                continue;
            }
            String name = null;
            String version = "";
            long size = 0;
            List<String> deps = List.of();
            List<String> provides = List.of();
            for (String line : block.split("\n")) {
                int colon = line.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String key = line.substring(0, colon);
                String value = line.substring(colon + 1).trim();
                switch (key) {
                    case "P" -> name = value;
                    case "V" -> version = value;
                    case "S" -> {
                        try {
                            size = Long.parseLong(value);
                        } catch (NumberFormatException ignored) {
                            size = 0;
                        }
                    }
                    case "D" -> deps = words(value);
                    case "p" -> provides = words(value);
                    default -> {
                    }
                }
            }
            if (name != null && !pkgs.containsKey(name)) {
                pkgs.put(name, new Pkg(name, version, size, deps, provides));
                for (String p : provides) {
                    String id = beforeEquals(p);
                    if (!id.isEmpty()) {
                        providers.putIfAbsent(id, name);
                    }
                }
                providers.putIfAbsent(name, name);
            }
        }
        return new Index(pkgs, providers);
    }

    private static List<String> words(String value) {
        String t = value.trim();
        if (t.isEmpty()) {
            return List.of();
        }
        return List.of(t.split("\\s+"));
    }

    private static String beforeEquals(String token) {
        for (String sep : List.of(">=", "<=", "=", ">", "<")) {
            int i = token.indexOf(sep);
            if (i > 0) {
                return token.substring(0, i);
            }
        }
        return token;
    }

    /// Resolves `git` and every shared library / package dependency needed at runtime.
    static List<String> resolveGitSet(Index index) throws IOException {
        if (!index.pkgs.containsKey("git")) {
            throw new IOException("Alpine APKINDEX has no git package");
        }
        List<String> order = new ArrayList<>();
        List<String> queue = new ArrayList<>();
        Map<String, Boolean> seen = new LinkedHashMap<>();
        seen.put("git", Boolean.TRUE);
        queue.add("git");
        for (int qi = 0; qi < queue.size(); qi++) {
            String current = queue.get(qi);
            Pkg pkg = index.pkgs.get(current);
            if (pkg == null) {
                throw new IOException("dependency package not found in index: " + current);
            }
            for (String dep : pkg.deps()) {
                if (dep.startsWith("so:libc.musl") || dep.startsWith("cmd:")) {
                    continue;
                }
                String provider = index.providers.get(dep);
                if (provider == null) {
                    String name = beforeEquals(dep);
                    if (index.pkgs.containsKey(name)) {
                        provider = name;
                    }
                }
                if (provider == null) {
                    throw new IOException("no package provides " + dep + " (needed by " + current + ")");
                }
                if (provider.equals("musl")) {
                    continue;
                }
                if (!seen.containsKey(provider)) {
                    seen.put(provider, Boolean.TRUE);
                    queue.add(provider);
                }
            }
        }
        List<String> sorted = new ArrayList<>(seen.keySet());
        sorted.remove("git");
        sorted.sort(String::compareTo);
        order.add("git");
        order.addAll(sorted);
        return order;
    }

    static List<String> apkNames(Index index, List<String> packages) {
        List<String> names = new ArrayList<>();
        for (String p : packages) {
            Pkg pkg = index.pkgs.get(p);
            names.add(p + "-" + pkg.version() + ".apk");
        }
        return names;
    }

    /// Extracts one `.apk` (concatenated gzip-compressed tar streams) into the bundle layout.
    static void unpackApk(Path apk, boolean gitPackage, Path bundleRoot) throws IOException {
        byte[] raw = Files.readAllBytes(apk);
        byte[] data;
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(raw))) {
            data = in.readAllBytes();
        }
        Path root = bundleRoot.toAbsolutePath().normalize();
        List<SymLink> links = new ArrayList<>();
        int offset = 0;
        String pendingLongName = null;
        Map<String, String> paxHeaders = new LinkedHashMap<>();
        while (offset + 512 <= data.length) {
            if (isZeroBlock(data, offset)) {
                offset += 512;
                continue;
            }
            long size = octal(data, offset + 124, 12);
            if (size < 0 || offset + 512L + size > data.length) {
                throw new IOException("malformed tar entry in " + apk.getFileName() + " at block " + offset);
            }
            byte type = data[offset + 156];
            String name = tarName(data, offset, pendingLongName, paxHeaders);
            int mode = (int) octal(data, offset + 100, 8);
            String linkName = nulString(data, offset + 157, 100);
            pendingLongName = null;
            paxHeaders.clear();

            int contentStart = offset + 512;
            if (type == 'L' && type != 'x') {
                pendingLongName = asciiTrim(data, contentStart, (int) size);
            } else if (type == 'x' || type == 'g') {
                parsePax(data, contentStart, (int) size, paxHeaders);
            } else if (name != null) {
                mapAndWrite(root, name, type, size, data, contentStart, mode, linkName,
                        gitPackage, links);
            }
            offset = (int) (contentStart + ((size + 511) & ~511L));
        }
        for (SymLink s : links) {
            if (s.target.startsWith("/")) {
                throw new IOException("refusing absolute symlink from apk: " + s.target);
            }
            Path resolved = s.link.toAbsolutePath().normalize().resolve(s.target).normalize();
            if (!resolved.startsWith(root)) {
                throw new IOException("symlink escapes bundle: " + s.link + " -> " + s.target);
            }
            if (!Files.exists(s.link)) {
                Files.createSymbolicLink(s.link, Path.of(s.target));
            }
        }
    }

    private record SymLink(Path link, String target) {
    }

    private static void mapAndWrite(Path root, String entryName, byte type, long size,
                                    byte[] data, int contentStart, int mode, String linkName,
                                    boolean gitPackage, List<SymLink> links) throws IOException {
        String clean = entryName.startsWith("./") ? entryName.substring(2) : entryName;
        if (clean.startsWith(".") || clean.isEmpty()) {
            return;
        }
        String mapped;
        boolean forceExecutable = false;
        if (gitPackage) {
            if (clean.equals("usr/bin/git")) {
                mapped = "libexec/git-core/git";
                forceExecutable = true;
            } else if (clean.startsWith("usr/libexec/git-core/") || clean.equals("usr/libexec/git-core")) {
                String rest = clean.substring("usr/libexec/git-core/".length());
                mapped = rest.isEmpty() ? "libexec/git-core" : "libexec/git-core/" + rest;
            } else if (clean.startsWith("usr/share/git-core/")) {
                mapped = "share/git-core/" + clean.substring("usr/share/git-core/".length());
            } else {
                return;
            }
        } else {
            if (clean.startsWith("usr/lib/") && clean.contains(".so")) {
                mapped = "lib/" + clean.substring("usr/lib/".length());
            } else {
                return;
            }
        }
        Path target = root.resolve(mapped).normalize();
        if (!target.startsWith(root)) {
            return;
        }
        Files.createDirectories(target.getParent());
        if (type == '5') {
            Files.createDirectories(target);
        } else if (type == '2') {
            String targetLink = linkName;
            if (targetLink != null && (targetLink.endsWith("/bin/git") || targetLink.equals("../../bin/git"))) {
                targetLink = "git";
            }
            links.add(new SymLink(target, targetLink));
        } else if (type == '0' || type == 0 || type == '7') {
            if (Files.exists(target)) {
                return;
            }
            Files.write(target, slice(data, contentStart, (int) size));
            if (forceExecutable || (mode & 0111) != 0) {
                target.toFile().setExecutable(true, false);
            } else {
                target.toFile().setReadable(true, false);
            }
        }
    }

    private static boolean isZeroBlock(byte[] data, int offset) {
        for (int i = 0; i < 512; i++) {
            if (data[offset + i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static long octal(byte[] data, int off, int len) {
        long v = 0;
        boolean started = false;
        for (int i = 0; i < len; i++) {
            int c = data[off + i] & 0xff;
            if (c == 0 || c == ' ') {
                if (started) {
                    break;
                }
                continue;
            }
            if (c < '0' || c > '7') {
                return -1;
            }
            started = true;
            v = (v << 3) + (c - '0');
        }
        return v;
    }

    private static String tarName(byte[] data, int offset, @Nullable String longName,
                                  Map<String, String> pax) {
        if (pax.containsKey("path")) {
            return pax.get("path");
        }
        if (longName != null && !longName.isEmpty()) {
            return longName;
        }
        String name = nulString(data, offset, 100);
        String prefix = nulString(data, offset + 345, 155);
        return prefix.isEmpty() ? name : prefix + "/" + name;
    }

    private static String nulString(byte[] data, int off, int max) {
        int end = off;
        int limit = Math.min(off + max, data.length);
        while (end < limit && data[end] != 0) {
            end++;
        }
        return new String(data, off, end - off, StandardCharsets.UTF_8).trim();
    }

    private static String asciiTrim(byte[] data, int off, int len) {
        int end = off + Math.min(len, data.length - off);
        while (end > off && (data[end - 1] == 0 || data[end - 1] == '\n')) {
            end--;
        }
        return new String(data, off, Math.max(0, end - off), StandardCharsets.UTF_8);
    }

    private static void parsePax(byte[] data, int off, int len,
                                 Map<String, String> headers) {
        int pos = off;
        int endPos = Math.min(off + len, data.length);
        while (pos < endPos) {
            int sp = pos;
            while (sp < endPos && data[sp] != ' ') {
                sp++;
            }
            if (sp == endPos) {
                break;
            }
            int recLen;
            try {
                recLen = Integer.parseInt(new String(data, pos, sp - pos, StandardCharsets.US_ASCII));
            } catch (NumberFormatException e) {
                break;
            }
            if (recLen <= 0 || pos + recLen > endPos) {
                break;
            }
            int kvStart = sp + 1;
            int kvEnd = pos + recLen - 1;
            int eq = kvStart;
            while (eq < kvEnd && data[eq] != '=') {
                eq++;
            }
            if (eq < kvEnd) {
                String key = new String(data, kvStart, eq - kvStart, StandardCharsets.UTF_8);
                headers.put(key, new String(data, eq + 1, kvEnd - eq - 1, StandardCharsets.UTF_8));
            }
            pos += recLen;
        }
    }

    private static byte[] slice(byte[] data, int off, int len) {
        byte[] out = new byte[len];
        System.arraycopy(data, off, out, 0, len);
        return out;
    }
}
