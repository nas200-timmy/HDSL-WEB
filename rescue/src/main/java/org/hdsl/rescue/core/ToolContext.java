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

import java.nio.file.Path;

/// The execution context handed to every tool.
///
/// A tool never resolves user paths itself against the process working
/// directory: it asks [resolve], which normalizes the path and refuses
/// anything that escapes the trusted workspace root. That one rule is the
/// whole filesystem boundary the agent cannot cross.
@NotNullByDefault
public interface ToolContext {

    /// The trusted workspace root for this session.
    Path workspace();

    /// Whether the current turn has been cancelled by the user.
    boolean isCancelled();

    /// Runs `hook` promptly when this tool context is cancelled. The returned
    /// runnable unregisters the hook when the tool finishes normally.
    default Runnable onCancel(Runnable hook) {
        return () -> { };
    }

    /// Resolves a (possibly relative) path against the workspace and verifies
    /// it stays inside. Symlinks are followed so a link out of the workspace
    /// is rejected too.
    ///
    /// @param path the raw path from the model
    /// @return the canonical path inside the workspace
    /// @throws ToolException when the path escapes the workspace
    Path resolve(String path) throws ToolException;

    /// Session-scoped state (todos, plan mode, tasks, sub-agents), or null in a
    /// bare context.
    default @Nullable SessionRuntime runtime() {
        return null;
    }

    /// Wraps a child-process argv so it runs with reduced privileges when the
    /// host supports it (e.g. setpriv --reuid=1000).
    default java.util.List<String> wrapCommand(java.util.List<String> argv) {
        return argv;
    }

    /// Adjusts a child environment before spawning (e.g. HOME/cache paths for
    /// the reduced uid).
    default void prepareChildEnvironment(java.util.Map<String, String> environment) {
    }

    /// Called after a file tool wrote `path`. The panel runs as root in a
    /// container while the agent acts as uid 1000, so a freshly written file
    /// would be owned by root and (outside a setgid directory) unwritable for
    /// the agent's next Edit or Write; the host hands it over here.
    default void afterFileWritten(Path path) {
    }

    /// Records the fingerprint of a file the agent just read or wrote so a
    /// later Edit/Write can detect external changes.
    default void recordFileState(Path path, FileStamp stamp) {
        SessionRuntime runtime = runtime();
        if (runtime != null) {
            runtime.recordFileState(path, stamp);
        }
    }

    /// Records the 1-based inclusive line range a Read call actually returned
    /// (null when no lines were returned, e.g. offset past EOF). Unlike the
    /// requested `limit`, this accounts for EOF and the character budget.
    default void recordReadRange(Path path, @Nullable Integer fromLine, @Nullable Integer toLineInclusive) {
    }

    default @Nullable int[] lastReadRange(Path path) {
        return null;
    }

    /// The last fingerprint recorded for a file in this session, or null.
    default @Nullable FileStamp fileState(Path path) {
        SessionRuntime runtime = runtime();
        return runtime == null ? null : runtime.fileState(path);
    }

    /// Every file fingerprint recorded in this session, keyed by normalized
    /// absolute path.
    ///
    /// A host that executes a file tool in a dropped child process (uid 1000)
    /// passes this map to the helper so its read-before-modify checks see the
    /// same state, then merges the helper's updated map back via
    /// [#recordFileState].
    default java.util.Map<String, FileStamp> fileStates() {
        return java.util.Map.of();
    }

    /// The panel's own loopback API base URL (`https://127.0.0.1:<port>`), or
    /// null when the host has no panel API (standalone TUI, tests).
    ///
    /// `http_request` compares the target URL against this before attaching
    /// the session's panel bearer token; no other host ever receives it.
    default @Nullable String panelApiBase() {
        return null;
    }

    /// The panel API bearer token granted to this session, or null when no
    /// authorization is in effect. The token is held in the panel's memory and
    /// never written to the conversation; tools only send it to [#panelApiBase].
    default @Nullable String panelToken() {
        return null;
    }

    /// The session's permission gate, or null in a bare context. Read-only
    /// pre-flight tools ([BashPreviewTool]) use it to answer "would this call
    /// be blocked / need approval?" without executing anything.
    default @Nullable PermissionGate previewGate() {
        return null;
    }

    /// The id of the tool call currently being executed, set by the loop right
    /// before [#execute] and cleared after. A tool that delegates to a
    /// sub-agent (the `Agent` tool) hands this id to the host so the sub-agent
    /// can be linked back to the tool row that spawned it.
    default @Nullable String activeCallId() {
        return null;
    }

    /// Records the tool call about to execute; a no-op for stateless contexts.
    default void setActiveCallId(@Nullable String callId) {
    }
}
