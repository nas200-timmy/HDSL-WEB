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

    private static final java.util.concurrent.ScheduledExecutorService CANCEL_POLL =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "rescue-tool-cancel");
                thread.setDaemon(true);
                return thread;
            });

    private final Path workspace;
    private final BooleanSupplier cancelled;
    private final @org.jetbrains.annotations.Nullable SessionRuntime runtime;
    private final java.util.function.UnaryOperator<java.util.List<String>> commandWrapper;
    private final java.util.function.Consumer<java.util.Map<String, String>> environmentPreparer;
    private final java.util.function.Consumer<Path> fileWritten;
    private final java.util.Map<String, FileStamp> localFileStates =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, int[]> localReadRanges =
            new java.util.concurrent.ConcurrentHashMap<>();
    private volatile @org.jetbrains.annotations.Nullable String panelApiBase;
    private volatile @org.jetbrains.annotations.Nullable java.util.function.Supplier<String> panelToken;
    private volatile @org.jetbrains.annotations.Nullable PermissionGate previewGate;
    private volatile @org.jetbrains.annotations.Nullable String activeCallId;

    public DefaultToolContext(Path workspace, BooleanSupplier cancelled) {
        this(workspace, cancelled, null);
    }

    public DefaultToolContext(Path workspace, BooleanSupplier cancelled,
                              @org.jetbrains.annotations.Nullable SessionRuntime runtime) {
        this(workspace, cancelled, runtime, argv -> argv, env -> { }, path -> { });
    }

    public DefaultToolContext(Path workspace, BooleanSupplier cancelled,
                              @org.jetbrains.annotations.Nullable SessionRuntime runtime,
                              java.util.function.UnaryOperator<java.util.List<String>> commandWrapper,
                              java.util.function.Consumer<java.util.Map<String, String>> environmentPreparer) {
        this(workspace, cancelled, runtime, commandWrapper, environmentPreparer, path -> { });
    }

    public DefaultToolContext(Path workspace, BooleanSupplier cancelled,
                              @org.jetbrains.annotations.Nullable SessionRuntime runtime,
                              java.util.function.UnaryOperator<java.util.List<String>> commandWrapper,
                              java.util.function.Consumer<java.util.Map<String, String>> environmentPreparer,
                              java.util.function.Consumer<Path> fileWritten) {
        this.workspace = workspace.toAbsolutePath().normalize();
        this.cancelled = cancelled;
        this.runtime = runtime;
        this.commandWrapper = commandWrapper;
        this.environmentPreparer = environmentPreparer;
        this.fileWritten = fileWritten;
    }

    @Override
    public void afterFileWritten(Path path) {
        if (path != null) {
            fileWritten.accept(path);
        }
    }

    @Override
    public java.util.List<String> wrapCommand(java.util.List<String> argv) {
        return commandWrapper.apply(argv);
    }

    @Override
    public void prepareChildEnvironment(java.util.Map<String, String> environment) {
        environmentPreparer.accept(environment);
    }

    @Override
    public void recordFileState(Path path, FileStamp stamp) {
        if (runtime != null) {
            runtime.recordFileState(path, stamp);
        } else if (path != null && stamp != null) {
            localFileStates.put(path.toAbsolutePath().normalize().toString(), stamp);
        }
    }

    @Override
    public void recordReadRange(Path path, @org.jetbrains.annotations.Nullable Integer fromLine,
                                @org.jetbrains.annotations.Nullable Integer toLineInclusive) {
        if (path == null) return;
        String key = path.toAbsolutePath().normalize().toString();
        if (fromLine == null || toLineInclusive == null || fromLine > toLineInclusive) {
            localReadRanges.remove(key);
        } else {
            localReadRanges.put(key, new int[]{fromLine, toLineInclusive});
        }
    }

    @Override
    public @org.jetbrains.annotations.Nullable int[] lastReadRange(Path path) {
        if (path == null) return null;
        int[] own = localReadRanges.get(path.toAbsolutePath().normalize().toString());
        return own == null ? null : new int[]{own[0], own[1]};
    }

    @Override
    public @org.jetbrains.annotations.Nullable FileStamp fileState(Path path) {
        if (path == null) return null;
        if (runtime != null) return runtime.fileState(path);
        return localFileStates.get(path.toAbsolutePath().normalize().toString());
    }

    @Override
    public java.util.Map<String, FileStamp> fileStates() {
        if (runtime != null) {
            return runtime.fileStates();
        }
        return java.util.Map.copyOf(localFileStates);
    }

    @Override
    public @org.jetbrains.annotations.Nullable String panelApiBase() {
        return panelApiBase;
    }

    @Override
    public @org.jetbrains.annotations.Nullable String panelToken() {
        java.util.function.Supplier<String> supplier = panelToken;
        return supplier == null ? null : supplier.get();
    }

    /// Registers the panel's loopback API base and the (dynamic) bearer token
    /// supplier used by `http_request`. Called by the host once per turn.
    public void setPanelApi(@org.jetbrains.annotations.Nullable String base,
                            @org.jetbrains.annotations.Nullable java.util.function.Supplier<String> tokenSupplier) {
        this.panelApiBase = base;
        this.panelToken = tokenSupplier;
    }

    /// Registers the session's permission gate so read-only pre-flight tools
    /// can answer "would this be blocked?" without executing anything.
    public void setPreviewGate(@org.jetbrains.annotations.Nullable PermissionGate gate) {
        this.previewGate = gate;
    }

    @Override
    public @org.jetbrains.annotations.Nullable PermissionGate previewGate() {
        return previewGate;
    }

    @Override
    public @org.jetbrains.annotations.Nullable String activeCallId() {
        return activeCallId;
    }

    @Override
    public void setActiveCallId(@org.jetbrains.annotations.Nullable String callId) {
        this.activeCallId = callId;
    }

    @Override
    public @org.jetbrains.annotations.Nullable SessionRuntime runtime() {
        return runtime;
    }

    @Override
    public Path workspace() {
        return workspace;
    }

    /// The workspace with symlinks resolved, for comparing against
    /// `toRealPath()` results. Falls back to the normalized workspace when it
    /// does not exist yet.
    private Path realWorkspace() {
        try {
            if (Files.exists(workspace)) {
                return workspace.toRealPath();
            }
        } catch (IOException ignored) {
        }
        return workspace;
    }

    @Override
    public boolean isCancelled() {
        return cancelled.getAsBoolean();
    }

    @Override
    public Runnable onCancel(Runnable hook) {
        if (isCancelled()) {
            runHook(hook);
            return () -> { };
        }
        java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.ScheduledFuture<?> future = CANCEL_POLL.scheduleAtFixedRate(() -> {
            if (closed.get()) return;
            if (isCancelled() && closed.compareAndSet(false, true)) {
                runHook(hook);
            }
        }, 25, 75, java.util.concurrent.TimeUnit.MILLISECONDS);
        return () -> {
            if (closed.compareAndSet(false, true)) future.cancel(false);
        };
    }

    private static void runHook(Runnable hook) {
        try { hook.run(); } catch (RuntimeException ignored) { }
    }

    /// Real location a read or a brand-new write will land on. For a target
    /// that does not exist yet, resolves the nearest existing ancestor through
    /// any symlinks and appends the remaining names — otherwise `ws/link/new.txt`
    /// with `link -> /outside` passes a purely lexical check.
    private static Path realTarget(Path candidate) throws IOException {
        java.util.List<Path> tail = new java.util.ArrayList<>();
        Path current = candidate;
        int links = 0;
        while (current != null && !Files.exists(current)) {
            if (Files.isSymbolicLink(current)) {
                if (++links > 32) throw new IOException("too many symbolic links");
                Path link = Files.readSymbolicLink(current);
                Path parent = current.getParent();
                current = (parent == null ? link : parent.resolve(link)).normalize();
                continue;
            }
            Path name = current.getFileName();
            if (name != null) tail.add(0, name);
            current = current.getParent();
        }
        Path base = current == null ? candidate.getRoot() : current.toRealPath();
        if (base == null) throw new IOException("path has no filesystem root");
        for (Path segment : tail) base = base.resolve(segment);
        return base.normalize();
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
        // workspace is rejected too, not just a textual `..`. Both the textual
        // path AND the real target must stay inside the workspace — an `&&` here
        // used to accept a link inside the workspace whose target was outside
        // (the link itself passed, so the real escape went through).
        Path effective;
        try {
            effective = realTarget(candidate);
        } catch (IOException | RuntimeException e) {
            throw new ToolException("cannot resolve path safely: " + path);
        }
        if (!candidate.startsWith(workspace) || !effective.startsWith(realWorkspace())) {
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
