/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.tool;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/// Atomic file replacement with short retry for antivirus / real-time scanner locks.
///
/// Writes a sibling temp file first and moves it over the target in the same
/// directory, so a crash mid-write never leaves half a config file behind. On
/// Windows, Defender / 360 briefly lock a freshly written file for scanning:
/// moving over it can throw AccessDeniedException for ~100-300 ms. Pure Java,
/// no external processes — works on busybox-only containers, Debian/Alpine, and Windows.
final class AtomicWrites {
    private AtomicWrites() {
    }

    static void writeString(Path file, String content) throws IOException, InterruptedException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = parent != null
                ? parent.resolve(".rescue-tmp-" + file.getFileName() + "." + System.nanoTime())
                : file.resolveSibling(".rescue-tmp-" + file.getFileName() + "." + System.nanoTime());
        try {
            Files.write(tmp, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            moveWithRetry(tmp, file);
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
        }
    }

    static void moveWithRetry(Path from, Path to) throws IOException, InterruptedException {
        long[] delays = {0L, 150L, 350L, 600L};
        IOException last = null;
        for (long delay : delays) {
            if (delay > 0) {
                Thread.sleep(delay);
            }
            try {
                try {
                    Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (java.nio.file.FileSystemException e) {
                last = e;
            }
        }
        assert last != null;
        throw new IOException("文件被其它进程锁定或权限拒绝（Windows 上常见于杀毒软件实时扫描短暂占用）: "
                + to + " — " + last.getMessage(), last);
    }
}
