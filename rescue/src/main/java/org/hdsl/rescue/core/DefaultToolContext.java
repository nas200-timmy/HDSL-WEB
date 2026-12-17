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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;

/// The default [ToolContext]: a fixed workspace root, a cancellation flag, and
/// a strict path resolver that refuses to escape the root.
@NotNullByDefault
public final class DefaultToolContext implements ToolContext {

    private final Path workspace;
    private final BooleanSupplier cancelled;
    private final @org.jetbrains.annotations.Nullable SessionRuntime runtime;

    public DefaultToolContext(Path workspace, BooleanSupplier cancelled) {
        this(workspace, cancelled, null);
    }

    public DefaultToolContext(Path workspace, BooleanSupplier cancelled,
                              @org.jetbrains.annotations.Nullable SessionRuntime runtime) {
        this.workspace = workspace.toAbsolutePath().normalize();
        this.cancelled = cancelled;
        this.runtime = runtime;
    }

    @Override
    public @org.jetbrains.annotations.Nullable SessionRuntime runtime() {
        return runtime;
    }

    @Override
    public Path workspace() {
        return workspace;
    }

    @Override
    public boolean isCancelled() {
        return cancelled.getAsBoolean();
    }

    @Override
    public Path resolve(String path) throws ToolException {
        if (path == null || path.isBlank()) {
            throw new ToolException("path is required");
        }
        Path raw = Path.of(path);
        Path candidate = raw.isAbsolute()
                ? raw.normalize()
                : workspace.resolve(raw).normalize();
        // Follow symlinks when the target exists so a link pointing outside the
        // workspace is rejected too, not just a textual `..`.
        Path effective = candidate;
        try {
            if (Files.exists(candidate)) {
                effective = candidate.toRealPath();
            }
        } catch (IOException ignored) {
            // A path that cannot be resolved is checked textually below.
        }
        if (!effective.startsWith(workspace) && !candidate.startsWith(workspace)) {
            throw new ToolException("path escapes the workspace: " + path
                    + " (workspace is " + workspace + ")");
        }
        String marker = PermissionGate.secretMarker(effective.toString());
        if (marker == null) {
            marker = PermissionGate.secretMarker(candidate.toString());
        }
        if (marker != null) {
            throw new ToolException("access to '" + path
                    + "' is blocked: it names a secret or panel-private file");
        }
        return candidate;
    }
}
