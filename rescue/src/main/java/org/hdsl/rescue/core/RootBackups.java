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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/// Backups of files the root-only tools changed (`root_file write`, package
/// source rewrites), kept under `<workspace>/.rescue/root-backups/`.
///
/// Each backup is a copy of the previous bytes plus a `<name>.meta` JSON sidecar
/// recording the original absolute path, mode and owner, so a restore puts the
/// file back as it was. The directory lives beside the agent's ordinary check
/// points; the model can list and restore through `root_file`.
@NotNullByDefault
public final class RootBackups {

    public static final String DIR = ".rescue/root-backups";
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private RootBackups() {
    }

    /// One backup entry: the stored copy plus what its sidecar remembers.
    public record Entry(String backupName, String originalPath, long size, long modifiedAt,
                        @Nullable String mode, int uid, int gid) {
    }

    /// Copies `file` into the backup directory and writes the metadata sidecar.
    ///
    /// @param workspace the session workspace (backups live inside it)
    /// @param file      the existing file to back up
    /// @return the backup name (a bare file name), or `null` when the file
    ///         does not exist or could not be copied
    public static @Nullable String backup(Path workspace, Path file) {
        try {
            if (!Files.isRegularFile(file)) {
                return null;
            }
            Path dir = workspace.resolve(DIR);
            Files.createDirectories(dir);
            String sanitized = file.getFileName().toString().replaceAll("[^A-Za-z0-9._-]", "_");
            if (sanitized.isBlank()) {
                sanitized = "file";
            }
            long now = System.currentTimeMillis();
            String base = now + "-" + sanitized;
            String name = base;
            int seq = 0;
            while (Files.exists(dir.resolve(name))) {
                name = base + "-" + String.format(java.util.Locale.ROOT, "%03d", ++seq);
            }
            Path target = dir.resolve(name);
            Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);

            JsonObject meta = new JsonObject();
            meta.addProperty("path", file.toAbsolutePath().normalize().toString());
            meta.addProperty("createdAt", Instant.now().toString());
            PosixFileAttributes attrs = posixAttributes(file);
            if (attrs != null) {
                meta.addProperty("mode", PosixFilePermissions.toString(attrs.permissions()));
                meta.addProperty("uid", uidOf(file));
                meta.addProperty("gid", gidOf(file));
            }
            Files.writeString(dir.resolve(name + ".meta"), GSON.toJson(meta), StandardCharsets.UTF_8);
            return name;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /// Lists the backups, newest first.
    public static List<Entry> list(Path workspace) {
        Path dir = workspace.resolve(DIR);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        List<Entry> out = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            for (Path p : stream.toList()) {
                String name = p.getFileName().toString();
                if (name.endsWith(".meta") || !Files.isRegularFile(p)) {
                    continue;
                }
                Entry e = readEntry(dir, name);
                if (e != null) {
                    out.add(e);
                }
            }
        } catch (IOException e) {
            return List.of();
        }
        out.sort(Comparator.comparingLong(Entry::modifiedAt).reversed());
        return out;
    }

    /// Reads the sidecar for one backup, or `null` when it is missing or
    /// malformed. `backupName` must be a bare file name.
    public static @Nullable Entry entry(Path workspace, String backupName) {
        if (!validName(backupName)) {
            return null;
        }
        Path dir = workspace.resolve(DIR);
        return readEntry(dir, backupName);
    }

    private static @Nullable Entry readEntry(Path dir, String name) {
        Path file = dir.resolve(name);
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            Path metaFile = dir.resolve(name + ".meta");
            if (Files.isSymbolicLink(metaFile) || !Files.isRegularFile(metaFile, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            JsonObject meta = JsonParser.parseString(Files.readString(metaFile, StandardCharsets.UTF_8))
                    .getAsJsonObject();
            String original = meta.has("path") && meta.get("path").isJsonPrimitive()
                    ? meta.get("path").getAsString() : null;
            if (original == null || original.isBlank()) {
                return null;
            }
            return new Entry(name, original, Files.size(file),
                    Files.getLastModifiedTime(file).toMillis(),
                    meta.has("mode") && meta.get("mode").isJsonPrimitive() ? meta.get("mode").getAsString() : null,
                    meta.has("uid") ? meta.get("uid").getAsInt() : -1,
                    meta.has("gid") ? meta.get("gid").getAsInt() : -1);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /// Bytes of a backup file.
    public static byte[] read(Path workspace, String backupName) throws IOException {
        if (!validName(backupName)) {
            throw new IOException("invalid backup name: " + backupName);
        }
        Path file = workspace.resolve(DIR).resolve(backupName);
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("backup not found: " + backupName);
        }
        return Files.readAllBytes(file);
    }

    /// Writes `content` to `target` atomically (temp file in the same directory
    /// + rename), restoring the recorded mode and owner when given.
    ///
    /// @param target  the destination file (created when missing)
    /// @param content the bytes to write
    /// @param mode    a POSIX mode string such as `rw-r--r--`, or `null`
    /// @param uid     owner uid, or `-1` to leave alone
    /// @param gid     owner gid, or `-1` to leave alone
    /// @throws IOException when the write fails
    public static void writeAtomically(Path target, byte[] content,
                                       @Nullable String mode, int uid, int gid) throws IOException {
        Path parent = target.toAbsolutePath().normalize().getParent();
        if (parent == null) {
            throw new IOException("target has no parent directory: " + target);
        }
        Files.createDirectories(parent);
        Path temp = Files.createTempFile(parent, "." + target.getFileName() + ".", ".tmp");
        try {
            Files.write(temp, content);
            applyModeAndOwner(temp, mode, uid, gid);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
            }
        }
    }

    /// Applies a mode string (when non-null) and owner (when non-negative) to
    /// `path`, ignoring platforms or callers that cannot. `chown` clears the
    /// setuid/setgid bits, so the mode goes on afterwards.
    public static void applyModeAndOwner(Path path, @Nullable String mode, int uid, int gid) {
        try {
            if (uid >= 0) {
                Files.setAttribute(path, "unix:uid", uid, LinkOption.NOFOLLOW_LINKS);
            }
            if (gid >= 0) {
                Files.setAttribute(path, "unix:gid", gid, LinkOption.NOFOLLOW_LINKS);
            }
        } catch (IOException | RuntimeException ignored) {
        }
        try {
            if (mode != null && !mode.isBlank()) {
                Set<PosixFilePermission> perms = PosixFilePermissions.fromString(mode);
                Files.setPosixFilePermissions(path, perms);
            }
        } catch (IOException | RuntimeException ignored) {
        }
    }

    /// Whether `name` is a bare file name (no separators, not `.`/`..`).
    public static boolean validName(@Nullable String name) {
        return name != null && !name.isBlank()
                && !name.contains("/") && !name.contains("\\")
                && !name.equals(".") && !name.equals("..");
    }

    private static @Nullable PosixFileAttributes posixAttributes(Path file) {
        try {
            if (!Files.getFileStore(file).supportsFileAttributeView("posix")) {
                return null;
            }
            return Files.readAttributes(file, PosixFileAttributes.class);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static int uidOf(Path file) {
        try {
            Object uid = Files.getAttribute(file, "unix:uid", LinkOption.NOFOLLOW_LINKS);
            return uid instanceof Integer value ? value : -1;
        } catch (IOException | RuntimeException e) {
            return -1;
        }
    }

    private static int gidOf(Path file) {
        try {
            Object gid = Files.getAttribute(file, "unix:gid", LinkOption.NOFOLLOW_LINKS);
            return gid instanceof Integer value ? value : -1;
        } catch (IOException | RuntimeException e) {
            return -1;
        }
    }
}
