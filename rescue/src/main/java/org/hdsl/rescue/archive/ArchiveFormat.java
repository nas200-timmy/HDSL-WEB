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
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream;
import org.tukaani.xz.XZInputStream;
import org.tukaani.xz.XZOutputStream;
import java.io.OutputStream;

/** Supported container/compression families and content-based format detection. */
public enum ArchiveFormat {
    ZIP, SEVENZ, TAR, TAR_GZ, TAR_XZ, TAR_BZ2, GZ, XZ, BZ2, DEB, RPM, AR;

    private static final byte[] GZ_MAGIC = {0x1f, (byte) 0x8b};
    private static final byte[] XZ_MAGIC = {(byte) 0xfd, '7', 'z', 'X', 'Z', 0x00};
    private static final byte[] BZ_MAGIC = {'B', 'Z', 'h'};
    private static final byte[] SEVENZ_MAGIC = {'7', 'z', (byte) 0xbc, (byte) 0xaf, '\'', 0x1c};
    private static final byte[] ZIP_MAGIC = {'P', 'K', 3, 4};

    public static ArchiveFormat detect(Path file) throws IOException {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        byte[] head = new byte[512];
        int n;
        try (InputStream in = Files.newInputStream(file)) {
            n = in.readNBytes(head, 0, 512);
        }
        if (n >= 6 && startsWith(head, SEVENZ_MAGIC)) return SEVENZ;
        if (n >= 4 && (startsWith(head, ZIP_MAGIC) || (head[0] == 'P' && head[1] == 'K'))) return ZIP;
        if (name.endsWith(".deb")) return DEB;
        if (n >= 8 && head[0] == '!' && head[1] == '<' && head[2] == 'a' && head[3] == 'r' && head[4] == 'c' && head[5] == 'h') {
            return name.endsWith(".deb") ? DEB : AR;
        }
        if (name.endsWith(".rpm") || (n >= 4 && head[0] == (byte) 0xed && head[1] == (byte) 0xab && head[2] == (byte) 0xee && head[3] == (byte) 0xdb)) {
            return RPM;
        }
        if (n >= 2 && head[0] == GZ_MAGIC[0] && head[1] == GZ_MAGIC[1]) {
            return (name.endsWith(".tar.gz") || name.endsWith(".tgz")) ? TAR_GZ : sniffInnerTar(new java.util.zip.GZIPInputStream(
                    new java.io.ByteArrayInputStream(java.util.Arrays.copyOf(head, n))), name, ArchiveFormat.TAR_GZ, ArchiveFormat.GZ);
        }
        if (n >= 6 && startsWith(head, XZ_MAGIC)) {
            if (name.endsWith(".tar.xz") || name.endsWith(".txz")) return TAR_XZ;
            return name.endsWith(".xz") && !name.endsWith(".tar.xz") ? XZ : TAR_XZ;
        }
        if (n >= 3 && head[0] == 'B' && head[1] == 'Z' && head[2] == 'h') {
            if (name.endsWith(".tar.bz2") || name.endsWith(".tbz2") || name.endsWith(".tbz")) return TAR_BZ2;
            return name.endsWith(".bz2") && !name.endsWith(".tar.bz2") ? BZ2 : TAR_BZ2;
        }
        if (n >= 265 && tarChecksumLooksValid(head)) return TAR;
        // 兜底按文件名后缀判断
        if (name.endsWith(".tgz")) return TAR_GZ;
        if (name.endsWith(".txz")) return TAR_XZ;
        if (name.endsWith(".tbz") || name.endsWith(".tbz2")) return TAR_BZ2;
        if (name.endsWith(".7z")) return SEVENZ;
        if (name.endsWith(".zip") || name.endsWith(".jar") || name.endsWith(".apk") || name.endsWith(".whl")) return ZIP;
        if (name.endsWith(".tar")) return TAR;
        if (name.endsWith(".gz")) return GZ;
        if (name.endsWith(".xz")) return XZ;
        if (name.endsWith(".bz2")) return BZ2;
        throw new IOException("无法识别的归档或压缩格式: " + name);
    }

    private static ArchiveFormat sniffInnerTar(InputStream probeStream, String name, ArchiveFormat tarKind, ArchiveFormat plainKind) {
        try (InputStream in = new BufferedInputStream(probeStream)) {
            byte[] inner = in.readNBytes(512);
            if (inner.length >= 265 && tarChecksumLooksValid(inner)) return tarKind;
        } catch (Exception ignored) {
        }
        return plainKind;
    }

    private static boolean startsWith(byte[] buf, byte[] magic) {
        if (buf.length < magic.length) return false;
        for (int i = 0; i < magic.length; i++) if (buf[i] != magic[i]) return false;
        return true;
    }

    static boolean tarChecksumLooksValid(byte[] block) {
        if (block.length < 265) return false;
        if (block[257] != 'u' && block[148] == 0) return false;
        long stored = 0;
        for (int i = 148; i < 156; i++) {
            byte b = block[i];
            if (b == 0 || b == ' ') continue;
            if (b < '0' || b > '7') return false;
            stored = (stored << 3) + (b - '0');
        }
        long sum = 0;
        for (int i = 0; i < 512; i++) {
            sum += (i >= 148 && i < 156) ? 32 : (block[i] & 0xff);
        }
        return stored == sum;
    }

    /** Wraps a raw stream with its compressor encoding (non-tar layer only). */
    public static InputStream openCompressorStream(ArchiveFormat fmt, InputStream in) throws IOException {
        BufferedInputStream buffered = in instanceof BufferedInputStream bis ? bis : new BufferedInputStream(in);
        return switch (fmt) {
            case GZ, TAR_GZ -> new java.util.zip.GZIPInputStream(buffered);
            case XZ, TAR_XZ -> new XZInputStream(buffered);
            case BZ2, TAR_BZ2 -> new BZip2CompressorInputStream(buffered);
            default -> buffered;
        };
    }

    public static boolean isTarContainer(ArchiveFormat fmt) {
        return fmt == TAR || fmt == TAR_GZ || fmt == TAR_XZ || fmt == TAR_BZ2;
    }

    public static OutputStream openCompressorOutput(ArchiveFormat fmt, OutputStream out) throws IOException {
        OutputStream buffered = out instanceof java.io.BufferedOutputStream ? out : new java.io.BufferedOutputStream(out);
        return switch (fmt) {
            case GZ, TAR_GZ -> new java.util.zip.GZIPOutputStream(buffered);
            case XZ, TAR_XZ -> new XZOutputStream(buffered, new org.tukaani.xz.LZMA2Options(6));
            case BZ2, TAR_BZ2 -> new BZip2CompressorOutputStream(buffered);
            default -> buffered;
        };
    }
}
