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

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

/// Read-before-modify guard for file tools: an existing file must have been
/// read in this session, and its on-disk fingerprint must still match the
/// fingerprint captured by that read (or by our own last successful write).
@NotNullByDefault
public final class FileGuard {

    private FileGuard() {
    }

    public static FileStamp stamp(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IOException("SHA-256 unavailable", e);
        }
        long size = 0;
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                size += n;
                digest.update(buf, 0, n);
            }
        }
        long mtime = Files.getLastModifiedTime(file).toMillis();
        return new FileStamp(mtime, size, HexFormat.of().formatHex(digest.digest()));
    }

    /// Stamps a buffer the tool already read/wrote, avoiding a second file read.
    public static FileStamp stampOf(byte[] bytes, long mtimeMs) {
        String hash;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(bytes);
            hash = HexFormat.of().formatHex(digest.digest());
        } catch (Exception e) {
            hash = "";
        }
        return new FileStamp(mtimeMs, bytes.length, hash);
    }

    /// Rejects the mutation when an existing target was never read in this
    /// session or changed since its last read/write.
    public static void requireFresh(ToolContext ctx, Path file, String displayPath) throws ToolException {
        String label = displayPath == null || displayPath.isBlank() ? file.toString() : displayPath;
        FileStamp known = ctx.fileState(file);
        if (known == null) {
            throw new ToolException("not_read: '" + label
                    + "' has NOT been read with the Read tool in this session (the file was NOT changed by someone else)."
                    + " Read the target region with Read first, then Edit/Write. If you modified it via a script, re-read it first.");
        }
        FileStamp current;
        try {
            current = stamp(file);
        } catch (IOException e) {
            throw new ToolException("could not verify '" + label + "' before modifying: " + e.getMessage());
        }
        if (!current.equals(known)) {
            throw new ToolException("stale_file: '" + label
                    + "' DID change on disk since your last Read/Edit (e.g. modified by a script, git, or external tool)."
                    + " Call Read again to refresh the file contents before Edit/Write.");
        }
    }

    public static void record(ToolContext ctx, Path file) {
        try {
            ctx.recordFileState(file, stamp(file));
        } catch (IOException ignored) {
        }
    }

    public static void record(ToolContext ctx, Path file, byte[] bytes, long mtimeMs) {
        ctx.recordFileState(file, stampOf(bytes, mtimeMs));
    }
}
