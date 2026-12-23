/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.archive;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.apache.commons.compress.archivers.ar.ArArchiveEntry;
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream;
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;
import org.apache.commons.compress.archivers.sevenz.SevenZMethod;
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration;
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.jetbrains.annotations.Nullable;

/**
 * Unified, pure-Java archive and compression engine shared by the panel and Rescue.
 *
 * <p>Containers: zip/jar, 7z, tar (+ .tar.gz / .tar.xz / .tar.bz2), ar, Debian .deb,
 * RPM packages. Single-stream compression: .gz, .xz, .bz2.
 * Every extraction path runs the same Zip-Slip, symlink-pivot and size-budget checks.
 */
public final class ArchiveEngine {

    public static final long MAX_ENTRY_BYTES = 1024L * 1024 * 1024;       // 1 GiB per entry
    public static final long MAX_TOTAL_BYTES = 8L * 1024 * 1024 * 1024;   // 8 GiB per operation
    public static final int MAX_ENTRIES = 100_000;

    public enum SymlinkPolicy {
        /** Agent default: never write links to disk; report them in skippedSymlinks. */
        SKIP_LINKS,
        /** Bootstrap/rootfs mode: extract links only when their target stays inside root. */
        ALLOW_SAFE_LINKS
    }

    public static final class ArchiveException extends Exception {
        public ArchiveException(String message) { super(message); }
        public ArchiveException(String message, Throwable cause) { super(message, cause); }
    }

    public record Options(SymlinkPolicy symlinkPolicy, boolean overwrite,
                          @Nullable String stripTop, long maxTotalBytes)
    {
        public static Options agentDefault() {
            return new Options(SymlinkPolicy.SKIP_LINKS, false, null, MAX_TOTAL_BYTES);
        }
        public Options withOverwrite(boolean value) {
            return new Options(symlinkPolicy, value, stripTop, maxTotalBytes);
        }
        public Options withStripTop(@Nullable String value) {
            return new Options(symlinkPolicy, overwrite, value, maxTotalBytes);
        }
        public Options withSymlinkPolicy(SymlinkPolicy policy) {
            return new Options(policy, overwrite, stripTop, maxTotalBytes);
        }
    }

    public record EntryInfo(String name, long size, boolean directory, @Nullable String linkTarget, int mode) {}

    public record ExtractReport(String format, int filesWritten, int directoriesCreated, long bytesWritten,
                                List<String> skippedSymlinks, List<String> strippedNames) {}

    private ArchiveEngine() {
    }

    // ================================================================ LIST

    /** Lists archive entries (optionally prefix-filtered by entry names). */
    public static List<EntryInfo> list(Path archive, @Nullable List<String> entryPrefixes) throws ArchiveException {
        ArchiveFormat fmt = formatOf(archive);
        List<EntryInfo> out = new ArrayList<>();
        try {
            if (fmt == ArchiveFormat.DEB) {
                Map<String, String> info = debControl(archive);
                if (info.containsKey("package")) {
                    out.add(new EntryInfo("[deb-meta] Package=" + info.get("package")
                            + " Version=" + info.getOrDefault("version", "?")
                            + " Arch=" + info.getOrDefault("architecture", "?"), 0, false, null, 0644));
                }
                Path[] member = new Path[1];
                try (ArArchiveInputStream ar = new ArArchiveInputStream(new BufferedInputStream(Files.newInputStream(archive)))) {
                    ArArchiveEntry e;
                    while ((e = ar.getNextArEntry()) != null) {
                        String n = cleanName(e.getName());
                        if (n.startsWith("data.tar")) {
                            member[0] = Files.createTempFile("archive-deb-list", ".tar");
                            Files.copy(ar, member[0]);
                        }
                    }
                }
                if (member[0] != null) {
                    try {
                        for (EntryInfo ei : list(member[0], entryPrefixes)) {
                            out.add(ei);
                        }
                    } finally { Files.deleteIfExists(member[0]); }
                }
                return out;
            }
            if (fmt == ArchiveFormat.RPM) {
                byte[] payload = readRpmPayload(archive);
                collectTarStream(ArchiveFormat.openCompressorStream(detectCompressorByMagic(payload), new ByteArrayInputStream(payload)),
                        (name, size, dir, target, mode) -> {
                            out.add(new EntryInfo(name, size, dir, target, mode));
                            return false;
                        }, entryPrefixes);
                return out;
            }
            if (fmt == ArchiveFormat.AR) {
                try (ArArchiveInputStream ar = new ArArchiveInputStream(Files.newInputStream(archive))) {
                    ArArchiveEntry e;
                    while ((e = ar.getNextArEntry()) != null) {
                        if (!matchesPrefix(e.getName(), entryPrefixes)) continue;
                        out.add(new EntryInfo(e.getName(), e.getLength(), false, null, e.getMode()));
                    }
                }
                return out;
            }
            if (fmt == ArchiveFormat.SEVENZ) {
                try (SevenZFile sz = new SevenZFile(archive.toFile())) {
                    SevenZArchiveEntry e;
                    while ((e = sz.getNextEntry()) != null) {
                        if (!matchesPrefix(e.getName(), entryPrefixes)) continue;
                        out.add(new EntryInfo(e.getName(), e.getSize(), e.isDirectory(), null, 0644));
                    }
                }
                return out;
            }
            if (fmt == ArchiveFormat.ZIP) {
                try (ZipFile zip = new ZipFile(archive.toFile(), StandardCharsets.UTF_8.name())) {
                    java.util.Enumeration<ZipArchiveEntry> entries = zip.getEntries();
                    while (entries.hasMoreElements()) {
                        ZipArchiveEntry e = entries.nextElement();
                        if (!matchesPrefix(e.getName(), entryPrefixes)) continue;
                        int mode = e.getUnixMode();
                        boolean link = !e.isDirectory() && (mode & 0170000) == 0120000;
                        String target = null;
                        if (link) {
                            try (InputStream in = zip.getInputStream(e)) {
                                target = readLinkTarget(in);
                            }
                        }
                        out.add(new EntryInfo(e.getName(), e.getSize(), e.isDirectory(), target, mode));
                    }
                }
                return out;
            }
            if (ArchiveFormat.isTarContainer(fmt)) {
                try (InputStream tarIn = ArchiveFormat.openCompressorStream(fmt, Files.newInputStream(archive))) {
                    collectTarStream(tarIn, (name, size, dir, target, mode) -> {
                        out.add(new EntryInfo(name, size, dir, target, mode));
                        return false;
                    }, entryPrefixes);
                }
                return out;
            }
            throw new ArchiveException("这是单文件压缩流（" + fmt.name() + "）而非归档容器；请用 decompress 或 extract 解压。");
        } catch (ArchiveException e) {
            throw e;
        } catch (Exception e) {
            throw new ArchiveException("读取归档目录失败: " + e.getMessage(), e);
        }
    }

    private interface EntrySink {
        /** @return true to stop iteration early */
        boolean accept(String name, long size, boolean dir, @Nullable String linkTarget, int mode) throws Exception;
    }

    // ================================================================ EXTRACT

    /** Extracts into dest with unified path, symlink and size safety. */
    public static ExtractReport extract(Path archive, Path dest, Options opts, @Nullable List<String> entryPrefixes)
            throws ArchiveException {
        ArchiveFormat fmt = formatOf(archive);
        Stats st = new Stats();
        long maxBytes = opts.maxTotalBytes() > 0 ? opts.maxTotalBytes() : MAX_TOTAL_BYTES;
        Path realRoot;
        try {
            Files.createDirectories(dest);
            realRoot = dest.toRealPath();
            if (fmt == ArchiveFormat.DEB) {
                st = extractDebStreaming(archive, entryPrefixes, realRoot, opts, maxBytes).stats;
            } else if (fmt == ArchiveFormat.RPM) {
                byte[] payload = readRpmPayload(archive);
                InputStream stream = ArchiveFormat.openCompressorStream(detectCompressorByMagic(payload), new ByteArrayInputStream(payload));
                try (TarArchiveInputStream tis = new TarArchiveInputStream(new BufferedInputStream(stream))) {
                    streamTarEntries(tis, entryPrefixes, realRoot, opts, st, maxBytes);
                }
            } else if (ArchiveFormat.isTarContainer(fmt)) {
                try (InputStream tarIn = ArchiveFormat.openCompressorStream(fmt, Files.newInputStream(archive));
                     TarArchiveInputStream tis = new TarArchiveInputStream(new BufferedInputStream(tarIn))) {
                    streamTarEntries(tis, entryPrefixes, realRoot, opts, st, maxBytes);
                }
            } else if (fmt == ArchiveFormat.ZIP) {
                try (ZipFile zip = new ZipFile(archive.toFile(), StandardCharsets.UTF_8.name())) {
                    java.util.Enumeration<ZipArchiveEntry> entries = zip.getEntries();
                    while (entries.hasMoreElements()) {
                        ZipArchiveEntry e = entries.nextElement();
                        if (!matchesPrefix(e.getName(), entryPrefixes)) continue;
                        String mapped = applyStripTop(e.getName(), opts.stripTop());
                        if (mapped == null) continue;
                        int mode = e.getUnixMode();
                        boolean link = !e.isDirectory() && (mode & 0170000) == 0120000;
                        String linkTarget = null;
                        if (link) {
                            try (InputStream in = zip.getInputStream(e)) {
                                linkTarget = readLinkTarget(in);
                            }
                        }
                        st.curSizeBox[0] = e.getSize();
                        safeWriteOne(realRoot, mapped, e.isDirectory() ? -1L : e.getSize(), e.isDirectory(),
                                linkTarget, mode, opts, st, maxBytes, () -> zip.getInputStream(e));
                    }
                }
            } else if (fmt == ArchiveFormat.SEVENZ) {
                try (SevenZFile sz = new SevenZFile(archive.toFile())) {
                    SevenZArchiveEntry e;
                    while ((e = sz.getNextEntry()) != null) {
                        if (!matchesPrefix(e.getName(), entryPrefixes)) continue;
                        String mapped = applyStripTop(e.getName(), opts.stripTop());
                        if (mapped == null) continue;
                        final SevenZFile ref = sz;
                        final SevenZArchiveEntry entryRef = e;
                        st.curSizeBox[0] = e.getSize();
                        safeWriteOne(realRoot, mapped, e.isDirectory() ? -1L : e.getSize(), e.isDirectory(),
                                null, 0644, opts, st, maxBytes, () -> ref.getInputStream(entryRef));
                    }
                }
            } else if (fmt == ArchiveFormat.AR) {
                try (ArArchiveInputStream ar = new ArArchiveInputStream(Files.newInputStream(archive))) {
                    ArArchiveEntry e;
                    while ((e = ar.getNextArEntry()) != null) {
                        if (!matchesPrefix(e.getName(), entryPrefixes)) continue;
                        String mapped = applyStripTop(e.getName(), opts.stripTop());
                        if (mapped == null) continue;
                        st.curSizeBox[0] = e.getLength();
                        safeWriteOne(realRoot, mapped, e.getLength(), false, null, e.getMode(), opts, st, maxBytes, () -> nonClosing(ar));
                    }
                }
            } else if (fmt == ArchiveFormat.GZ || fmt == ArchiveFormat.XZ || fmt == ArchiveFormat.BZ2) {
                // 单文件压缩（如 data.sql.xz）直接解到目标目录下的同名去后缀文件（或原名）
                String outName = stripCompressionExtension(archive.getFileName().toString(), fmt);
                try (InputStream raw = ArchiveFormat.openCompressorStream(fmt, Files.newInputStream(archive))) {
                    st.curSizeBox[0] = -1;
                    safeWriteOne(realRoot, outName, -1, false, null, 0644, opts, st, maxBytes, () -> raw);
                }
            } else {
                throw new ArchiveException("不支持的归档格式: " + fmt);
            }
        } catch (ArchiveException e) {
            throw e;
        } catch (Exception e) {
            throw new ArchiveException("解压失败（已停止写入）: " + e.getMessage(), e);
        }
        return new ExtractReport(fmt.name(), st.files, st.dirs, st.bytes, st.skippedLinks, st.strippedSamples);
    }

    private static final class Stats {
        int files;
        int dirs;
        long bytes;
        long currentBudgetLeft = MAX_TOTAL_BYTES;
        final long[] curSizeBox = new long[1];
        final List<String> skippedLinks = new ArrayList<>();
        final List<String> strippedSamples = new ArrayList<>();
    }

    private static DebResult extractDebStreaming(Path archive, @Nullable List<String> prefixes,
                                                     Path realRoot, Options opts, long maxBytes) throws Exception {
        Stats st = new Stats();
        Path tmpDir = Files.createTempDirectory(realRoot, ".rescue-deb-extract-");
        try {
            try (ArArchiveInputStream ar = new ArArchiveInputStream(new BufferedInputStream(Files.newInputStream(archive)))) {
                ArArchiveEntry e;
                while ((e = ar.getNextArEntry()) != null) {
                    String name = cleanName(e.getName());
                    if (!name.startsWith("data.tar")) continue;
                    Path member = tmpDir.resolve("data-payload");
                    Files.copy(ar, member);
                    ArchiveFormat inner = formatOf(member);
                    try (InputStream rawIn = Files.newInputStream(member);
                         InputStream dec = ArchiveFormat.openCompressorStream(inner, rawIn);
                         TarArchiveInputStream tis = new TarArchiveInputStream(new BufferedInputStream(dec))) {
                        streamTarEntries(tis, prefixes, realRoot, opts, st, maxBytes);
                    }
                    break;
                }
            }
        } finally {
            deleteTreeQuietly(tmpDir);
        }
        return new DebResult(st);
    }

    private static final class DebResult {
        final Stats stats;
        DebResult(Stats stats) { this.stats = stats; }
    }



    private static void streamTarEntries(TarArchiveInputStream tis, @Nullable List<String> prefixes,
                                         Path realRoot, Options opts, Stats st, long maxBytes) throws Exception {
        TarArchiveEntry e;
        while ((e = tis.getNextTarEntry()) != null) {
            if (!matchesPrefix(e.getName(), prefixes)) continue;
            if (e.isPaxHeader() || e.isGlobalPaxHeader()) continue;
            String mapped = applyStripTop(e.getName(), opts.stripTop());
            if (mapped == null) continue;
            st.curSizeBox[0] = e.isDirectory() ? -1 : e.getSize();
            InputStream slice = e.isDirectory() ? null : boundedSlice(tis, e.getSize());
            String ln = e.getLinkName();
            boolean isLinkEntry = e.isSymbolicLink() || e.isLink() || (ln != null && !ln.isEmpty() && e.getSize() == 0);
            safeWriteOne(realRoot, mapped, e.isDirectory() ? -1L : e.getSize(), e.isDirectory(),
                    isLinkEntry ? ln : null,
                    e.getMode(), opts, st, maxBytes, slice != null ? () -> slice : () -> InputStream.nullInputStream());
        }
    }

    private static InputStream boundedSlice(InputStream src, long size) {
        return new InputStream() {
            long left = size;
            @Override public int read() throws IOException {
                if (left <= 0) return -1;
                int b = src.read();
                if (b >= 0) left--;
                return b;
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (left <= 0) return -1;
                int n = src.read(b, off, (int) Math.min(len, left));
                if (n > 0) left -= n;
                return n;
            }
        };
    }

    // ================================================================ WRITE / PACK

    private static void safeWriteOne(Path realRoot, String entryName, long size, boolean dir,
                                     @Nullable String linkTarget, int mode, Options opts, Stats st, long maxBytes,
                                     StreamOpener opener) throws Exception {
        String clean = cleanEntryName(entryName);
        if (clean.isEmpty() || clean.equals(".")) return;
        Path target = safeResolve(realRoot, clean);

        if (linkTarget != null && !dir) {
            if (linkTarget.isBlank()) {
                throw new ArchiveException("归档包含空目标的链接条目: " + clean);
            }
            if (opts.symlinkPolicy() == SymlinkPolicy.SKIP_LINKS) {
                if (st.skippedLinks.size() < 200) st.skippedLinks.add(clean + " -> " + linkTarget);
                return;
            }
            String normalizedLink = linkTarget.replace('\\', '/');
            Path linkTargetPath = target.getParent().resolve(normalizedLink).normalize();
            if (!linkTargetPath.startsWith(realRoot)) {
                throw new ArchiveException("拒绝指向根目录外的链接条目（防符号链接逃逸）: " + clean + " -> " + linkTarget);
            }
            ensureSafeParents(realRoot, target.getParent());
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(target)) {
                if (!opts.overwrite()) {
                    throw new ArchiveException("目标已存在（如需覆盖请设 overwrite=true）: " + target);
                }
                Files.deleteIfExists(target);
            }
            try {
                Files.createSymbolicLink(target, Path.of(linkTarget));
            } catch (UnsupportedOperationException | IOException e) {
                if (Files.isRegularFile(linkTargetPath)) {
                    Files.copy(linkTargetPath, target);
                }
            }
            return;
        }

        if (dir) {
            ensureSafeParents(realRoot, target);
            Files.createDirectories(target);
            st.dirs++;
            return;
        }

        ensureSafeParents(realRoot, target.getParent());
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(target)) {
            if (!opts.overwrite()) {
                throw new ArchiveException("目标文件已存在（如需覆盖请设 overwrite=true）: " + target);
            }
            Files.deleteIfExists(target);
        }
        if (st.files >= MAX_ENTRIES) {
            throw new ArchiveException("归档条目数超过上限 " + MAX_ENTRIES);
        }
        if (size > MAX_ENTRY_BYTES) {
            throw new ArchiveException("归档单条目超过 1 GiB 上限: " + clean);
        }
        long written = 0;
        try (InputStream in = opener.open(); OutputStream out = Files.newOutputStream(target)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n == 0) continue;
                written += n;
                if (size >= 0 && written > size + 65536L) {
                    throw new ArchiveException("条目实际解压字节数远超声明大小，疑似压缩炸弹: " + clean);
                }
                if (written > MAX_ENTRY_BYTES || st.bytes + written > maxBytes) {
                    throw new ArchiveException("解压总体积超过安全上限（防磁盘耗尽）: " + clean);
                }
                out.write(buf, 0, n);
            }
        }
        st.bytes += written;
        st.files++;
        applyMode(target, mode > 0 ? mode : 0644);
    }

    private interface StreamOpener { InputStream open() throws IOException; }

    /** 包装归档流供单条目读取：safeWriteOne 消费完后 close 不会提前关掉外层归档迭代流。 */
    private static InputStream nonClosing(InputStream in) {
        if (in == null) return InputStream.nullInputStream();
        return new java.io.FilterInputStream(in) {
            @Override public void close() throws IOException {
                // 消费完当前条目剩余字节（如果有界读取由上游 boundedSlice/zip 自身截断），但不关闭底层归档流
            }
        };
    }

    private static void ensureSafeParents(Path realRoot, Path parent) throws Exception {
        if (parent == null) return;
        Path rel = realRoot.relativize(parent);
        Path current = realRoot;
        for (Path seg : rel) {
            current = current.resolve(seg);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(current)) {
                    Path resolved = current.toRealPath();
                    if (!resolved.startsWith(realRoot)) {
                        throw new ArchiveException("拒绝通过符号链接目录越界写入: " + current);
                    }
                } else if (!Files.isDirectory(current)) {
                    throw new ArchiveException("路径中间存在非目录文件，无法继续写入: " + current);
                }
            } else {
                Files.createDirectory(current);
            }
        }
    }

    private static Path safeResolve(Path realRoot, String cleanName) throws ArchiveException {
        String clean = cleanName.replace('\\', '/');
        while (clean.startsWith("/")) clean = clean.substring(1);
        if (clean.matches("^[A-Za-z]:.*")) throw new ArchiveException("拒绝绝对盘符路径条目: " + cleanName);
        Path resolved = realRoot.resolve(clean).normalize();
        if (!resolved.startsWith(realRoot)) {
            throw new ArchiveException("拒绝路径穿越（Zip Slip）条目: " + cleanName);
        }
        return resolved;
    }

    /// Maps an archive entry name to its relative destination path under the
    /// extraction root, applying the same normalization and stripTop rule used
    /// during extraction. Returns null when the entry is fully stripped away.
    public static @Nullable String mapEntryName(String name, @Nullable String stripTop) {
        return applyStripTop(name, stripTop);
    }

    private static String readLinkTarget(InputStream in) throws IOException {
        byte[] data = in.readNBytes(16_384);
        return new String(data, StandardCharsets.UTF_8).trim();
    }

    private static @Nullable String applyStripTop(String name, @Nullable String stripTop) {
        if (stripTop == null || stripTop.isBlank()) return cleanEntryName(name);
        String clean = cleanEntryName(name);
        String[] parts = clean.split("/+");
        int skip;
        try {
            skip = stripTop.trim().equalsIgnoreCase("true") || stripTop.trim().equals("1")
                    ? 1 : Integer.parseInt(stripTop.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("stripTop 应为正整数层数（如 1）: " + stripTop);
        }
        if (skip < 0) skip = 0;
        if (parts.length <= skip) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = skip; i < parts.length; i++) {
            if (i > skip) sb.append('/');
            sb.append(parts[i]);
        }
        return sb.toString();
    }

    private static String cleanName(String raw) {
        String n = raw.replace('\\', '/');
        if (n.endsWith("/")) n = n.substring(0, n.length() - 1);
        return n;
    }

    private static String cleanEntryName(String raw) {
        String clean = raw.replace('\\', '/');
        String prev;
        do {
            prev = clean;
            while (clean.startsWith("./")) clean = clean.substring(2);
            while (clean.startsWith("/")) clean = clean.substring(1);
        } while (!clean.equals(prev));
        return clean.endsWith("/") ? clean.substring(0, clean.length() - 1) : clean;
    }

    private static String stripCompressionExtension(String fileName, ArchiveFormat fmt) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        String suffix = switch (fmt) {
            case GZ -> ".gz";
            case XZ -> ".xz";
            case BZ2 -> ".bz2";
            default -> "";
        };
        return !suffix.isEmpty() && lower.endsWith(suffix) ? fileName.substring(0, fileName.length() - suffix.length()) : fileName + ".out";
    }

    private static void applyMode(Path target, int mode) {
        try {
            if (!Files.getFileStore(target).supportsFileAttributeView("posix")) return;
            Set<PosixFilePermission> perms = new HashSet<>();
            if ((mode & 0400) != 0) perms.add(PosixFilePermission.OWNER_READ);
            if ((mode & 0200) != 0) perms.add(PosixFilePermission.OWNER_WRITE);
            if ((mode & 0100) != 0) perms.add(PosixFilePermission.OWNER_EXECUTE);
            if ((mode & 0040) != 0) perms.add(PosixFilePermission.GROUP_READ);
            if ((mode & 0020) != 0) perms.add(PosixFilePermission.GROUP_WRITE);
            if ((mode & 0010) != 0) perms.add(PosixFilePermission.GROUP_EXECUTE);
            if ((mode & 0004) != 0) perms.add(PosixFilePermission.OTHERS_READ);
            if ((mode & 0002) != 0) perms.add(PosixFilePermission.OTHERS_WRITE);
            if ((mode & 0001) != 0) perms.add(PosixFilePermission.OTHERS_EXECUTE);
            if (!perms.isEmpty()) Files.setPosixFilePermissions(target, perms);
        } catch (Exception ignored) {
        }
    }

    private static int modeOf(Path file) {
        try {
            if (!Files.getFileStore(file).supportsFileAttributeView("posix")) return Files.isExecutable(file) ? 0755 : 0644;
            Set<PosixFilePermission> p = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS);
            int m = 0;
            if (p.contains(PosixFilePermission.OWNER_READ)) m |= 0400;
            if (p.contains(PosixFilePermission.OWNER_WRITE)) m |= 0200;
            if (p.contains(PosixFilePermission.OWNER_EXECUTE)) m |= 0100;
            if (p.contains(PosixFilePermission.GROUP_READ)) m |= 0040;
            if (p.contains(PosixFilePermission.GROUP_WRITE)) m |= 0020;
            if (p.contains(PosixFilePermission.GROUP_EXECUTE)) m |= 0010;
            if (p.contains(PosixFilePermission.OTHERS_READ)) m |= 0004;
            if (p.contains(PosixFilePermission.OTHERS_WRITE)) m |= 0002;
            if (p.contains(PosixFilePermission.OTHERS_EXECUTE)) m |= 0001;
            return m;
        } catch (Exception e) {
            return Files.isExecutable(file) ? 0755 : 0644;
        }
    }

    private static ArchiveFormat formatOf(Path file) throws ArchiveException {
        try {
            return ArchiveFormat.detect(file);
        } catch (IOException e) {
            throw new ArchiveException(String.valueOf(e.getMessage()), e);
        }
    }

    private static boolean matchesPrefix(String name, @Nullable List<String> prefixes) {
        if (prefixes == null || prefixes.isEmpty()) return true;
        String clean = cleanName(name);
        for (String p : prefixes) {
            String cp = cleanName(p.trim());
            if (!cp.isEmpty() && (clean.startsWith(cp) || cp.equals(clean) || ("/" + clean).startsWith("/" + cp))) return true;
        }
        return false;
    }

    private static void collectTarStream(InputStream in, EntrySink sink, @Nullable List<String> prefixes) throws Exception {
        try (TarArchiveInputStream tis = new TarArchiveInputStream(new BufferedInputStream(in))) {
            TarArchiveEntry e;
            while ((e = tis.getNextTarEntry()) != null) {
                if (e.isPaxHeader() || e.isGlobalPaxHeader()) continue;
                if (!matchesPrefix(e.getName(), prefixes)) continue;
                String link = e.isSymbolicLink() || e.isLink() ? e.getLinkName() : null;
                if (sink.accept(e.getName(), e.getSize(), e.isDirectory(), link, e.getMode())) break;
            }
        }
    }

    // ================================================================ DEB & RPM METADATA / PAYLOAD

    /** Reads Debian binary control fields (Package, Version, Architecture, Depends...). */
    public static Map<String, String> debControl(Path debFile) throws ArchiveException {
        Map<String, String> result = new LinkedHashMap<>();
        try (ArArchiveInputStream ar = new ArArchiveInputStream(new BufferedInputStream(Files.newInputStream(debFile)))) {
            ArArchiveEntry e;
            while ((e = ar.getNextArEntry()) != null) {
                if (!cleanName(e.getName()).startsWith("control.tar")) continue;
                byte[] tarBytes = ar.readAllBytes();
                ArchiveFormat inner = formatOfBytes(tarBytes, e.getName());
                try (TarArchiveInputStream tis = new TarArchiveInputStream(ArchiveFormat.openCompressorStream(inner, new ByteArrayInputStream(tarBytes)))) {
                    TarArchiveEntry te;
                    while ((te = tis.getNextTarEntry()) != null) {
                        if (cleanName(te.getName()).equals("control")) {
                            String text = new String(boundedSlice(tis, te.getSize()).readAllBytes(), StandardCharsets.UTF_8);
                            parseControlFields(text, result);
                            return result;
                        }
                    }
                }
            }
        } catch (Exception ex) {
            throw new ArchiveException("无法读取 .deb control 元数据: " + ex.getMessage(), ex);
        }
        return result;
    }

    private static void parseControlFields(String text, Map<String, String> into) {
        String currentKey = null;
        for (String line : text.split("\\R")) {
            if (line.startsWith(" ") || line.startsWith("\t")) {
                if (currentKey != null) into.put(currentKey, into.get(currentKey) + " " + line.trim());
                continue;
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                currentKey = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                into.put(currentKey, line.substring(colon + 1).trim());
            }
        }
    }

    private static ArchiveFormat formatOfBytes(byte[] bytes, String fallbackName) {
        if (bytes.length >= 6 && bytes[0] == (byte) 0xfd && bytes[1] == '7') return ArchiveFormat.TAR_XZ;
        if (bytes.length >= 3 && bytes[0] == 'B' && bytes[1] == 'Z' && bytes[2] == 'h') return ArchiveFormat.TAR_BZ2;
        if (bytes.length >= 2 && (bytes[0] & 0xff) == 0x1f && (bytes[1] & 0xff) == 0x8b) return ArchiveFormat.TAR_GZ;
        if (fallbackName.toLowerCase(Locale.ROOT).endsWith(".xz")) return ArchiveFormat.TAR_XZ;
        if (fallbackName.toLowerCase(Locale.ROOT).endsWith(".gz")) return ArchiveFormat.TAR_GZ;
        if (fallbackName.toLowerCase(Locale.ROOT).endsWith(".bz2")) return ArchiveFormat.TAR_BZ2;
        return ArchiveFormat.TAR;
    }

    private static ArchiveFormat detectCompressorByMagic(byte[] payload) {
        if (payload.length >= 6 && payload[0] == (byte) 0xfd && payload[1] == '7') return ArchiveFormat.XZ;
        if (payload.length >= 3 && payload[0] == 'B' && payload[1] == 'Z' && payload[2] == 'h') return ArchiveFormat.BZ2;
        if (payload.length >= 2 && (payload[0] & 0xff) == 0x1f && (payload[1] & 0xff) == 0x8b) return ArchiveFormat.GZ;
        return ArchiveFormat.TAR;
    }

    /**
     * Pure-Java RPM parser: locates the payload offset by walking the lead (96B),
     * signature header and main header structures (rpm header tag index format),
     * and returns a readable InputStream over the compressed tar payload.
     */
    public static byte[] readRpmPayload(Path rpmFile) throws ArchiveException {
        try (InputStream raw = new BufferedInputStream(Files.newInputStream(rpmFile))) {
            // 为了精确定位偏移，全量读字节数组（RPM 包通常几十~几百 MB，受 MaxEntry 1GiB 约束，用流式 Skip 更好）
        } catch (IOException ignored) {
        }
        try (InputStream raw = new BufferedInputStream(Files.newInputStream(rpmFile))) {
            byte[] lead = raw.readNBytes(96);
            if (lead.length < 96 || (lead[0] & 0xff) != 0xed || (lead[1] & 0xff) != 0xab) {
                throw new ArchiveException("不是有效的 RPM 文件（magic 不匹配）: " + rpmFile);
            }
            // signature header 需按 8 字节边界对齐 padding
            long sigSize = skipRpmHeaderSection(raw);
            long pad = (8 - (sigSize % 8)) % 8;
            skipFully(raw, pad);
            skipRpmHeaderSection(raw); // main header，跳过即到达 payload
            byte[] rest = raw.readAllBytes();
            if (rest.length > MAX_ENTRY_BYTES) throw new ArchiveException("RPM 载荷超过 1 GiB 上限");
            return rest;
        } catch (ArchiveException e) {
            throw e;
        } catch (Exception e) {
            throw new ArchiveException("解析 RPM 包结构失败: " + e.getMessage(), e);
        }
    }

    private static long skipRpmHeaderSection(InputStream in) throws IOException {
        byte[] h = in.readNBytes(16);
        if (h.length < 16 || h[0] != (byte) 0x8e || h[1] != (byte) 0xad) {
            throw new IOException("RPM header magic 校验失败");
        }
        long indexSize = ((h[8] & 0xffL) << 24) | ((h[9] & 0xffL) << 16) | ((h[10] & 0xffL) << 8) | (h[11] & 0xffL);
        long dataSize = ((h[12] & 0xffL) << 24) | ((h[13] & 0xffL) << 16) | ((h[14] & 0xffL) << 8) | (h[15] & 0xffL);
        // 每条索引项固定 16 字节（tag, type, offset, count）
        skipFully(in, indexSize * 16L + dataSize);
        return 16L + indexSize * 16L + dataSize;
    }

    private static void skipFully(InputStream in, long bytes) throws IOException {
        long left = bytes;
        while (left > 0) {
            long s = in.skip(left);
            if (s > 0) { left -= s; continue; }
            if (in.read() < 0) throw new IOException("unexpected EOF skipping RPM header");
            left--;
        }
    }

    private static void deleteTreeQuietly(Path dir) {
        try {
            if (!Files.exists(dir)) return;
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                    Files.deleteIfExists(d);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception ignored) {
        }
    }

    // ================================================================ CREATE & SINGLE-FILE COMPRESS

    /** Creates a zip, 7z, tar, tar.gz, tar.xz or tar.bz2 archive from source paths. */
    public static int create(Path output, List<Path> sources, String formatHint) throws ArchiveException {
        String name = output.getFileName().toString().toLowerCase(Locale.ROOT);
        String hint = formatHint == null ? "" : formatHint.trim().toLowerCase(Locale.ROOT);
        try {
            if (output.getParent() != null) Files.createDirectories(output.getParent());
            if (hint.equals("7z") || name.endsWith(".7z")) return createSevenZ(output, sources);
            if (hint.equals("zip") || name.endsWith(".zip") || name.endsWith(".jar")) return createZip(output, sources);
            ArchiveFormat tfmt = switch (hint) {
                case "tar.gz", "tgz", "gz" -> ArchiveFormat.TAR_GZ;
                case "tar.xz", "txz", "xz" -> ArchiveFormat.TAR_XZ;
                case "tar.bz2", "tbz2", "bz2" -> ArchiveFormat.TAR_BZ2;
                default -> name.endsWith(".tar.gz") || name.endsWith(".tgz") ? ArchiveFormat.TAR_GZ
                        : name.endsWith(".tar.xz") || name.endsWith(".txz") ? ArchiveFormat.TAR_XZ
                        : name.endsWith(".tar.bz2") || name.endsWith(".tbz2") ? ArchiveFormat.TAR_BZ2
                        : ArchiveFormat.TAR;
            };
            return createTar(output, sources, tfmt);
        } catch (ArchiveException e) {
            throw e;
        } catch (Exception e) {
            throw new ArchiveException("创建归档失败: " + e.getMessage(), e);
        }
    }

    private static int createZip(Path output, List<Path> sources) throws Exception {
        try (ZipArchiveOutputStream zos = new ZipArchiveOutputStream(new BufferedOutputStream(Files.newOutputStream(output)))) {
            zos.setEncoding(StandardCharsets.UTF_8.name());
            int[] count = {0};
            for (Path src : sources) {
                Path root = src.toAbsolutePath().normalize();
                Path parent = root.getParent() != null ? root.getParent() : root;
                Files.walkFileTree(root, new SimpleFileVisitor<>() {
                    @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                        if (Files.isSymbolicLink(dir) && !dir.equals(root)) return FileVisitResult.SKIP_SUBTREE;
                        String rel = parent.relativize(dir).toString().replace('\\', '/') + "/";
                        if (!rel.equals("/")) {
                            ZipArchiveEntry ze = new ZipArchiveEntry(rel);
                            zos.putArchiveEntry(ze);
                            zos.closeArchiveEntry();
                        }
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        if (Files.isSymbolicLink(file)) return FileVisitResult.CONTINUE;
                        String rel = parent.relativize(file).toString().replace('\\', '/');
                        ZipArchiveEntry ze = new ZipArchiveEntry(rel);
                        ze.setUnixMode(modeOf(file));
                        ze.setSize(attrs.size());
                        zos.putArchiveEntry(ze);
                        Files.copy(file, zos);
                        zos.closeArchiveEntry();
                        count[0]++;
                        return FileVisitResult.CONTINUE;
                    }
                });
            }
            zos.finish();
            return count[0];
        }
    }

    private static int createSevenZ(Path output, List<Path> sources) throws Exception {
        try (SevenZOutputFile sof = new SevenZOutputFile(output.toFile())) {
            sof.setContentMethods(List.of(new SevenZMethodConfiguration(SevenZMethod.LZMA2)));
            int[] count = {0};
            for (Path src : sources) {
                Path root = src.toAbsolutePath().normalize();
                Path parent = root.getParent() != null ? root.getParent() : root;
                Files.walkFileTree(root, new SimpleFileVisitor<>() {
                    @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                        if (Files.isSymbolicLink(dir) && !dir.equals(root)) return FileVisitResult.SKIP_SUBTREE;
                        String rel = parent.relativize(dir).toString().replace('\\', '/') + "/";
                        if (!rel.equals("/")) {
                            SevenZArchiveEntry ze = new SevenZArchiveEntry();
                            ze.setName(rel);
                            ze.setDirectory(true);
                            sof.putArchiveEntry(ze);
                            sof.closeArchiveEntry();
                        }
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        if (Files.isSymbolicLink(file)) return FileVisitResult.CONTINUE;
                        String rel = parent.relativize(file).toString().replace('\\', '/');
                        SevenZArchiveEntry ze = new SevenZArchiveEntry();
                        ze.setName(rel);
                        ze.setSize(attrs.size());
                        sof.putArchiveEntry(ze);
                        try (InputStream in = Files.newInputStream(file)) {
                            byte[] buf = new byte[65536];
                            int n;
                            while ((n = in.read(buf)) >= 0) if (n > 0) sof.write(buf, 0, n);
                        }
                        sof.closeArchiveEntry();
                        count[0]++;
                        return FileVisitResult.CONTINUE;
                    }
                });
            }
            sof.finish();
            return count[0];
        }
    }

    private static int createTar(Path output, List<Path> sources, ArchiveFormat tfmt) throws Exception {
        OutputStream raw = ArchiveFormat.openCompressorOutput(tfmt, Files.newOutputStream(output));
        try (TarArchiveOutputStream tos = new TarArchiveOutputStream(raw, StandardCharsets.UTF_8.name())) {
            tos.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            tos.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
            int[] count = {0};
            for (Path src : sources) {
                Path root = src.toAbsolutePath().normalize();
                Path parent = root.getParent() != null ? root.getParent() : root;
                Files.walkFileTree(root, new SimpleFileVisitor<>() {
                    @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                        if (Files.isSymbolicLink(dir) && !dir.equals(root)) return FileVisitResult.SKIP_SUBTREE;
                        String rel = parent.relativize(dir).toString().replace('\\', '/') + "/";
                        if (!rel.equals("/")) {
                            TarArchiveEntry te = new TarArchiveEntry(rel);
                            te.setMode(0755);
                            tos.putArchiveEntry(te);
                            tos.closeArchiveEntry();
                        }
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        if (Files.isSymbolicLink(file)) return FileVisitResult.CONTINUE;
                        String rel = parent.relativize(file).toString().replace('\\', '/');
                        TarArchiveEntry te = new TarArchiveEntry(rel);
                        te.setMode(modeOf(file));
                        te.setSize(attrs.size());
                        tos.putArchiveEntry(te);
                        Files.copy(file, tos);
                        tos.closeArchiveEntry();
                        count[0]++;
                        return FileVisitResult.CONTINUE;
                    }
                });
            }
            tos.finish();
            return count[0];
        }
    }

    /** Decompresses a single .gz/.xz/.bz2 stream to the exact destination file. */
    public static void decompressSingleTo(Path source, Path target, boolean overwrite) throws ArchiveException {
        ArchiveFormat fmt = formatOf(source);
        if (fmt != ArchiveFormat.GZ && fmt != ArchiveFormat.XZ && fmt != ArchiveFormat.BZ2) {
            throw new ArchiveException("不是单文件压缩流（支持 .gz / .xz / .bz2）: " + source);
        }
        try {
            if (target.getParent() != null) Files.createDirectories(target.getParent());
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (!overwrite) throw new ArchiveException("目标文件已存在: " + target);
                Files.deleteIfExists(target);
            }
            long written = 0;
            try (InputStream raw = new BufferedInputStream(Files.newInputStream(source));
                 InputStream in = ArchiveFormat.openCompressorStream(fmt, raw);
                 OutputStream out = Files.newOutputStream(target)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n == 0) continue;
                    written += n;
                    if (written > MAX_ENTRY_BYTES) throw new ArchiveException("解压体积超过 1 GiB 上限");
                    out.write(buf, 0, n);
                }
            }
        } catch (ArchiveException e) {
            throw e;
        } catch (Exception e) {
            throw new ArchiveException("解压失败: " + e.getMessage(), e);
        }
    }

    /** Compresses a single file into .gz, .xz or .bz2. */
    public static long compressFile(Path source, Path dest) throws ArchiveException {
        try {
            if (dest.getParent() != null) Files.createDirectories(dest.getParent());
            String lower = dest.getFileName().toString().toLowerCase(Locale.ROOT);
            ArchiveFormat fmt = lower.endsWith(".gz") ? ArchiveFormat.GZ
                    : lower.endsWith(".xz") ? ArchiveFormat.XZ
                    : lower.endsWith(".bz2") ? ArchiveFormat.BZ2 : null;
            if (fmt == null) throw new ArchiveException("单流压缩输出扩展名须为 .gz / .xz / .bz2: " + dest);
            long before = Files.size(source);
            try (InputStream in = new BufferedInputStream(Files.newInputStream(source));
                 OutputStream out = ArchiveFormat.openCompressorOutput(fmt, Files.newOutputStream(dest))) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) >= 0) if (n > 0) out.write(buf, 0, n);
            }
            return before - Files.size(dest);
        } catch (ArchiveException e) {
            throw e;
        } catch (Exception e) {
            throw new ArchiveException("压缩失败: " + e.getMessage(), e);
        }
    }
}
