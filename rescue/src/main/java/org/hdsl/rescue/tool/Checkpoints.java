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

import org.hdsl.rescue.core.PermissionGate;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;

/// File-edit backups, kept beside the workspace so an undo can restore the
/// exact bytes an edit replaced.
///
/// Each backup is a timestamped copy of a file under
/// `<workspace>/.rescue/checkpoints/`. The panel's `/undo` and the TUI read the
/// newest matching backup and copy it back.
@NotNullByDefault
public final class Checkpoints {

    private static final String DIR = ".rescue/checkpoints";

    private Checkpoints() {
    }

    /// Backs up a file before it is overwritten or edited, recording the
    /// workspace-relative original path beside it (`<backup>.orig`) so the
    /// management page can restore it to the exact file it came from.
    ///
    /// @return the backup path, or null when the file does not exist or could
    ///         not be copied
    public static @Nullable Path backup(Path workspace, Path file) {
        try {
            if (!Files.isRegularFile(file)) {
                return null;
            }
            Path dir = workspace.resolve(DIR);
            Files.createDirectories(dir);
            String base = Instant.now().toEpochMilli() + "-" + file.getFileName().toString()
                    .replaceAll("[^A-Za-z0-9._-]", "_");
            // Two backups of the same file inside one millisecond (e.g. a restore
            // right after an edit) must not overwrite each other.
            String stamp = base;
            int seq = 0;
            while (Files.exists(dir.resolve(stamp))) {
                stamp = base + "-" + String.format(java.util.Locale.ROOT, "%03d", ++seq);
            }
            Path target = dir.resolve(stamp);
            Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
            String relative = workspace.toAbsolutePath().normalize()
                    .relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
            Files.writeString(dir.resolve(stamp + ".orig"), relative,
                    java.nio.charset.StandardCharsets.UTF_8);
            return target;
        } catch (IOException e) {
            return null;
        }
    }

    /// One checkpoint entry for the management page's list.
    public record Entry(String backupName, @Nullable String originalPath, long size, long modifiedAt) {
    }

    /// Lists every checkpoint backup, newest first.
    public static java.util.List<Entry> list(Path workspace) {
        Path dir = workspace.resolve(DIR);
        if (!Files.isDirectory(dir)) {
            return java.util.List.of();
        }
        try (var stream = Files.list(dir)) {
            return stream.filter(p -> !p.getFileName().toString().endsWith(".orig"))
                    .sorted((a, b) -> b.getFileName().toString().compareTo(a.getFileName().toString()))
                    .map(p -> new Entry(
                            p.getFileName().toString(),
                            readOriginalPath(dir, p.getFileName().toString()),
                            sizeOrZero(p),
                            modifiedOrZero(p)))
                    .toList();
        } catch (IOException e) {
            return java.util.List.of();
        }
    }

    /// Restores a checkpoint backup to its recorded original path.
    ///
    /// The backup name must be a bare file name inside `.rescue/checkpoints`
    /// (no separators), and the recorded original path is resolved through the
    /// workspace guard so neither can escape. The file's current content is
    /// backed up again before restoring, so a restore is itself undoable.
    public static Path restore(Path workspace, String backupName) throws IOException {
        if (backupName == null || backupName.isBlank()
                || backupName.contains("/") || backupName.contains("\\")
                || backupName.equals(".") || backupName.equals("..")) {
            throw new IOException("invalid checkpoint name");
        }
        Path dir = workspace.resolve(DIR);
        Path backup = dir.resolve(backupName);
        if (Files.isSymbolicLink(backup) || !Files.isRegularFile(backup, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("checkpoint not found: " + backupName);
        }
        String original = readOriginalPath(dir, backupName);
        if (original == null || original.isBlank()) {
            throw new IOException("checkpoint has no recorded original path (created by an older build)");
        }
        Path ws = workspace.toAbsolutePath().normalize();
        Path target = ws.resolve(original).normalize();
        if (!target.startsWith(ws) || PermissionGate.secretMarker(target.toString()) != null
                || Files.isSymbolicLink(target)) {
            throw new IOException("checkpoint original path is unsafe or outside the workspace");
        }
        Path wsReal = ws.toRealPath();
        Path ancestor = target.getParent();
        while (ancestor != null && !Files.exists(ancestor)) {
            ancestor = ancestor.getParent();
        }
        if (ancestor == null || !ancestor.toRealPath().startsWith(wsReal)) {
            throw new IOException("checkpoint original path resolves outside the workspace");
        }
        if (Files.exists(target)) {
            Path real = target.toRealPath();
            if (!real.startsWith(wsReal) || PermissionGate.secretMarker(real.toString()) != null) {
                throw new IOException("checkpoint original path resolves to an unsafe target");
            }
        }
        backup(ws, target);
        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        Files.copy(backup, target, StandardCopyOption.REPLACE_EXISTING);
        return target;
    }

    private static @Nullable String readOriginalPath(Path dir, String backupName) {
        try {
            Path meta = dir.resolve(backupName + ".orig");
            return !Files.isSymbolicLink(meta) && Files.isRegularFile(meta, LinkOption.NOFOLLOW_LINKS)
                    ? Files.readString(meta, java.nio.charset.StandardCharsets.UTF_8).trim() : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static long sizeOrZero(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0;
        }
    }

    private static long modifiedOrZero(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    /// The newest backup of a file's basename, or null.
    public static @Nullable Path latestFor(Path workspace, String basename) {
        Path dir = workspace.resolve(DIR);
        if (!Files.isDirectory(dir)) {
            return null;
        }
        String suffix = "-" + basename.replaceAll("[^A-Za-z0-9._-]", "_");
        try (var stream = Files.list(dir)) {
            return stream.filter(p -> p.getFileName().toString().endsWith(suffix))
                    .max(java.util.Comparator.comparing(p -> p.getFileName().toString()))
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }
}
