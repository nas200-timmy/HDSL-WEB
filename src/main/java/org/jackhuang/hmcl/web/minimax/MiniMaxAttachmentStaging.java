/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.minimax;

import org.jackhuang.hmcl.util.logging.Logger;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Base64;
import java.util.EnumSet;
import java.util.Set;

/// Stages browser-uploaded attachment bytes (images and non-images) into an app-owned directory
/// under the instance's `.minimax/staged-attachments/`, mirroring official Electron
/// `stageAttachment`: per-upload random subdirectory, sanitized basename, 0700 dirs
/// and 0600 file handed to the agent uid. The upstream runtime copies the file into
/// its own `v2/assets` store via `assets.register` when the prompt is sent.
public final class MiniMaxAttachmentStaging {

    public static final long MAX_FILE_BYTES = 16L * 1024 * 1024;
    public static final long STALE_AGE_MS = 24L * 60 * 60 * 1000;
    private static final Set<PosixFilePermission> FILE_MODE = EnumSet.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

    public record StagedAttachment(String filePath, String fileName, String mimeType, long sizeBytes) {}

    private MiniMaxAttachmentStaging() {}

    public static StagedAttachment stage(Path dataDir, @Nullable String rawFileName,
                                         @Nullable String rawMimeType, @Nullable String dataBase64)
            throws IOException {
        return stage(dataDir, rawFileName, rawMimeType, dataBase64, System.currentTimeMillis());
    }

    static StagedAttachment stage(Path dataDir, @Nullable String rawFileName, @Nullable String rawMimeType,
                                  @Nullable String dataBase64, long nowMs) throws IOException {
        String safeName = safeFileName(rawFileName);
        if (dataBase64 == null || dataBase64.isEmpty()) {
            throw new IllegalArgumentException("附件内容为空");
        }
        if (dataBase64.length() > MAX_FILE_BYTES * 2) {
            throw new IllegalArgumentException("附件超过 16MB 大小上限");
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(dataBase64);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("附件编码无效，请重新选择文件");
        }
        if (bytes.length == 0) {
            throw new IllegalArgumentException("不能上传空文件");
        }
        if (bytes.length > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("附件超过 16MB 大小上限");
        }

        Path root = dataDir.toAbsolutePath().normalize().resolve("staged-attachments");
        Privileges.prepareAgentDirectory(root, Privileges.AGENT_PRIVATE_DIRECTORY);
        cleanupStale(root, nowMs, STALE_AGE_MS);

        Path dir = Files.createTempDirectory(root, "attachment-");
        Privileges.prepareAgentDirectory(dir, Privileges.AGENT_PRIVATE_DIRECTORY);
        Path target = dir.resolve("file-" + safeName).normalize();
        if (!dir.equals(target.getParent())) {
            throw new IllegalArgumentException("非法附件文件名");
        }
        Files.write(target, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        try {
            Files.setPosixFilePermissions(target, FILE_MODE);
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystem (e.g. Windows): inherited ACL applies.
        }
        Privileges.handTreeToAgent(dir);

        String mime = rawMimeType == null ? "" : rawMimeType.replaceAll("[\\x00-\\x1f\\x7f]", "").trim();
        if (mime.isEmpty() || mime.length() > 120) mime = "application/octet-stream";
        return new StagedAttachment(target.toAbsolutePath().toString(), safeName, mime, bytes.length);
    }

    static String safeFileName(@Nullable String rawFileName) {
        String base = rawFileName == null ? "" : rawFileName.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) base = base.substring(slash + 1);
        StringBuilder cleaned = new StringBuilder(base.length());
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            boolean bad = c < 0x20 || c == 0x7f || c == '<' || c == '>' || c == ':' || c == '"'
                    || c == '|' || c == '?' || c == '*';
            cleaned.append(bad ? '_' : c);
        }
        String s = cleaned.toString().trim();
        if (s.length() > 120) s = s.substring(s.length() - 120);
        if (s.isEmpty() || s.equals(".") || s.equals("..")) {
            throw new IllegalArgumentException("附件文件名无效");
        }
        return s;
    }

    static int cleanupStale(Path root, long nowMs, long maxAgeMs) {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return 0;
        int removed = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root, "attachment-*")) {
            for (Path child : stream) {
                try {
                    if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) continue;
                    long modified = Files.getLastModifiedTime(child, LinkOption.NOFOLLOW_LINKS).toMillis();
                    if (nowMs - modified < maxAgeMs) continue;
                    try (DirectoryStream<Path> files = Files.newDirectoryStream(child)) {
                        for (Path entry : files) {
                            if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                                Files.deleteIfExists(entry);
                            }
                        }
                    }
                    Files.deleteIfExists(child);
                    removed++;
                } catch (IOException e) {
                    Logger.LOG.warning("Could not clean stale MiniMax staged attachment " + child + ": " + e.getMessage());
                }
            }
        } catch (IOException e) {
            Logger.LOG.warning("Could not scan MiniMax staged attachments in " + root + ": " + e.getMessage());
        }
        return removed;
    }
}
