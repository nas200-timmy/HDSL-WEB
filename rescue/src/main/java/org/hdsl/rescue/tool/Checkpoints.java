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

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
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

    /// Backs up a file before it is overwritten or edited.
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
            String stamp = Instant.now().toEpochMilli() + "-" + file.getFileName().toString()
                    .replaceAll("[^A-Za-z0-9._-]", "_");
            Path target = dir.resolve(stamp);
            Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
            return target;
        } catch (IOException e) {
            return null;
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
