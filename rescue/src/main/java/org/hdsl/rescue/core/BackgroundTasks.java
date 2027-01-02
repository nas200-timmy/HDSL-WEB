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

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/// Background shell tasks owned by one rescue session.
@NotNullByDefault
public final class BackgroundTasks {

    public static final class Task {
        public final String id;
        public final String command;
        public final String kind;
        public final @Nullable String description;
        public final @Nullable String agentId;
        public final @Nullable String subagentType;
        public final @Nullable String parentToolCallId;
        /// Owner sub-agent id when a shell background task was started BY a
        /// sub-agent (so cancelling/handover of that sub-agent can clean up its
        /// own background processes without touching the parent's tasks).
        public volatile @Nullable String ownerAgentId;
        public volatile boolean detached;
        public volatile long startedAt = System.currentTimeMillis();
        public volatile long finishedAt;
        public volatile String status = "running";
        public volatile int exitCode = 0;
        public final StringBuffer output = new StringBuffer(256 * 1024);
        /// Rolling tail buffer so late build errors survive even when output
        /// exceeds the head buffer's 240K limit.
        public final StringBuffer tailOutput = new StringBuffer(64 * 1024);
        public static final int TAIL_BUFFER_CHARS = 64_000;
        /// True once the in-memory 240K output buffer filled up (the complete
        /// log is still in outputFile). TaskOutput surfaces this so the model
        /// knows the head buffer is incomplete while a task is running.
        public volatile boolean outputClipped;
        public volatile @org.jetbrains.annotations.Nullable Path outputFile;
        public volatile Process process;
        /// The child process's stdin pipe, so TaskInput can answer an
        /// interactive prompt / feed a long-running command.
        public volatile @org.jetbrains.annotations.Nullable java.io.OutputStream stdin;
        public volatile boolean cancelled;
        /// Set when TaskOutput/WaitFor already delivered this task's terminal state
        /// to the model, so the asynchronous completion callback must not wake
        /// the model again with the same finished result.
        public volatile boolean reportedToModel;
        private volatile @Nullable Runnable stopHook;

        Task(String id, String command) {
            this(id, command, "process", null, null, null, null, true, null);
        }

        Task(String id, String command, String kind, @Nullable String description,
             @Nullable String agentId, @Nullable String subagentType,
             @Nullable String parentToolCallId, boolean detached, @Nullable Runnable stopHook) {
            this.id = id;
            this.command = command;
            this.kind = kind;
            this.description = description;
            this.agentId = agentId;
            this.subagentType = subagentType;
            this.parentToolCallId = parentToolCallId;
            this.detached = detached;
            this.stopHook = stopHook;
        }
    }

    private final Map<String, Task> tasks = new ConcurrentHashMap<>();
    private final AtomicInteger seq = new AtomicInteger();
    private volatile java.util.function.Consumer<Task> onFinished;

    public void setOnFinished(@Nullable java.util.function.Consumer<Task> listener) {
        this.onFinished = listener;
    }

    public Task start(String command, Path cwd, long timeoutSeconds) throws IOException {
        return start(command, cwd, timeoutSeconds, null);
    }

    public Task start(String command, Path cwd, long timeoutSeconds, @Nullable ToolContext ctx) throws IOException {
        String id = nextId();
        Task task = new Task(id, command);
        List<String> argv = shellArgv(command);
        if (ctx != null) argv = ctx.wrapCommand(argv);
        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.directory(cwd.toFile());
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        org.hdsl.rescue.tool.RunCommandTool.applyShellEnvironment(env, cwd.toString(), cwd.toString());
        if (ctx != null) ctx.prepareChildEnvironment(env);
        task.process = pb.start();
        task.stdin = task.process.getOutputStream();
        // Persist complete stdout/stderr to a workspace log so neither the head
        // nor the final build error is ever lost. Written to a temp file by the
        // reader and moved into <workspace>/.rescue/tool-output/ on completion.
        Path logTmp = null;
        try {
            Path dir = cwd.resolve(".rescue").resolve("tool-output");
            Files.createDirectories(dir);
            logTmp = Files.createTempFile(dir, "." + task.id + "-", ".tmp");
            task.outputFile = dir.resolve(task.id + "-" + System.currentTimeMillis() + ".log");
        } catch (IOException ignored) {
            logTmp = null;
        }
        final Path finalLogTmp = logTmp;
        tasks.put(id, task);
        Thread reader = new Thread(() -> {
            java.io.Writer fileOut = null;
            try {
                if (finalLogTmp != null) {
                    fileOut = Files.newBufferedWriter(finalLogTmp, StandardCharsets.UTF_8);
                }
                // 按字符流解码（InputStreamReader 内部保留跨块的半个多字节字符），避免乱码。
                try (java.io.Reader charsIn = new java.io.InputStreamReader(
                        task.process.getInputStream(), StandardCharsets.UTF_8)) {
                    char[] cbuf = new char[4096];
                    int n;
                    while ((n = charsIn.read(cbuf)) >= 0) {
                        if (fileOut != null) {
                            fileOut.write(cbuf, 0, n);
                        }
                        synchronized (task.output) {
                            if (task.output.length() < 240_000) {
                                int room = 240_000 - task.output.length();
                                task.output.append(cbuf, 0, Math.min(n, room));
                                if (n > room) {
                                    task.outputClipped = true;
                                }
                            } else {
                                task.outputClipped = true;
                            }
                            task.tailOutput.append(cbuf, 0, n);
                            if (task.tailOutput.length() > Task.TAIL_BUFFER_CHARS) {
                                task.tailOutput.delete(0,
                                        task.tailOutput.length() - Task.TAIL_BUFFER_CHARS);
                            }
                        }
                    }
                }
            } catch (IOException ignored) {
            } finally {
                if (fileOut != null) {
                    try { fileOut.close(); } catch (IOException ignored) { }
                }
            }
        }, "rescue-task-" + id);
        reader.setDaemon(true);
        reader.start();
        Thread waiter = new Thread(() -> {
            try {
                // `waitFor()` returns the exit code, not "is done": with no
                // timeout a script that exits non-zero (a failed build/test) is
                // finished, not timed out — its exit code decides done/failed.
                boolean finished;
                if (timeoutSeconds <= 0) {
                    task.process.waitFor();
                    finished = true;
                } else {
                    finished = task.process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
                }
                if (!finished) {
                    destroy(task);
                    task.status = "timeout";
                } else if (task.cancelled) {
                    task.status = "stopped";
                } else {
                    task.exitCode = task.process.exitValue();
                    task.status = task.exitCode == 0 ? "done" : "failed";
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                destroy(task);
                task.status = "stopped";
            } finally {
                // Drain the reader AFTER the process has exited (or been killed),
                // so the log is complete before the task is marked finished.
                try { reader.join(15_000); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (finalLogTmp != null && task.outputFile != null) {
                    try {
                        if (Files.exists(finalLogTmp)) {
                            try {
                                Files.move(finalLogTmp, task.outputFile,
                                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                                Files.move(finalLogTmp, task.outputFile,
                                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                            }
                            if (ctx != null) {
                                try { ctx.afterFileWritten(task.outputFile); } catch (RuntimeException ignored) { }
                            }
                        }
                    } catch (IOException ignored) {
                    }
                }
                task.finishedAt = System.currentTimeMillis();
                java.util.function.Consumer<Task> cb = onFinished;
                if (cb != null && !"stopped".equals(task.status)) {
                    try { cb.accept(task); } catch (RuntimeException ignored) { }
                }
            }
        }, "rescue-task-wait-" + id);
        waiter.setDaemon(true);
        waiter.start();
        return task;
    }

    /// Registers an in-JVM background worker (e.g. a managed download) in the
    /// same task namespace as shell/agent tasks so TaskList, TaskOutput and
    /// TaskStop all work on it. `stopHook` runs on TaskStop to close blocking IO
    /// immediately. `detached=false` suppresses completion wake-up notifications
    /// when a foreground call awaits it synchronously.
    public Task startManagedWorker(String command, long timeoutSeconds, boolean detached,
                                   Runnable body, Runnable stopHook) {
        String id = nextId();
        Task task = new Task(id, command, "worker", command, null, null, null, detached, stopHook);
        tasks.put(id, task);
        Thread runner = new Thread(() -> {
            boolean finished = true;
            try {
                if (timeoutSeconds > 0) {
                    final boolean[] doneFlag = {false};
                    // Timeout handled by a simple watcher thread so the worker
                    // itself can finish its cleanup/abort and write its summary.
                    Thread workerThread = new Thread(() -> {
                        try { body.run(); } finally { doneFlag[0] = true; }
                    }, "rescue-worker-body-" + id);
                    workerThread.setDaemon(true);
                    workerThread.start();
                    long deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000L;
                    while (!doneFlag[0] && System.nanoTime() < deadline) {
                        if (task.cancelled) break;
                        Thread.sleep(100);
                    }
                    if (!doneFlag[0] && !task.cancelled) {
                        finished = false;
                    }
                    if (task.cancelled || !finished) {
                        try { if (stopHook != null) stopHook.run(); } catch (RuntimeException ignored) { }
                        workerThread.join(3000);
                    }
                    if (!task.cancelled && !finished) {
                        task.status = "timeout";
                        task.exitCode = 1;
                        task.finishedAt = System.currentTimeMillis();
                        java.util.function.Consumer<Task> cb = onFinished;
                        if (cb != null && task.detached) {
                            try { cb.accept(task); } catch (RuntimeException ignored) { }
                        }
                    }
                } else {
                    body.run();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                synchronized (task.output) {
                    if (task.output.length() < 50_000) {
                        task.output.append("\nworker exception: ").append(String.valueOf(e.getMessage()));
                    }
                }
            } finally {
                if (!task.cancelled && finished) {
                    // body itself reports exitCode and status via finishManaged.
                }
            }
        }, "rescue-worker-" + id);
        runner.setDaemon(true);
        runner.start();
        return task;
    }

    public void finishManaged(String id, String status, String summaryLine) {
        Task task = find(id);
        if (task == null || task.cancelled || !"running".equals(task.status)) return;
        if (summaryLine != null) {
            synchronized (task.output) {
                task.output.append(summaryLine).append('\n');
            }
        }
        task.status = status;
        task.exitCode = "done".equals(status) ? 0 : 1;
        task.finishedAt = System.currentTimeMillis();
        java.util.function.Consumer<Task> cb = onFinished;
        if (cb != null && task.detached && !"stopped".equals(status)) {
            try { cb.accept(task); } catch (RuntimeException ignored) { }
        }
    }

    public void appendProgress(String id, String line) {
        Task task = find(id);
        if (task == null) return;
        synchronized (task.output) {
            if (task.output.length() < 100_000) task.output.append(line).append('\n');
        }
        synchronized (task.tailOutput) {
            task.tailOutput.append(line).append('\n');
            if (task.tailOutput.length() > Task.TAIL_BUFFER_CHARS) {
                task.tailOutput.delete(0, task.tailOutput.length() - Task.TAIL_BUFFER_CHARS);
            }
        }
    }

    /// Registers a sub-agent run in the same task namespace as background
    /// shells. Foreground agents are listed and stoppable too, but only detached
    /// runs send an automatic completion notification to the parent.
    public Task startAgent(String description, String agentId, String subagentType,
                           @Nullable String parentToolCallId, boolean detached, Runnable stopHook) {
        String id = nextId();
        Task task = new Task(id, "Agent: " + description, "agent", description,
                agentId, subagentType, parentToolCallId, detached, stopHook);
        tasks.put(id, task);
        return task;
    }

    /// Recreates the task view of a persisted sub-agent after a panel restart.
    /// No process survives that restart, so a formerly running record is shown
    /// as lost and can be resumed by agent_id.
    public Task restoreAgent(String taskId, String description, String agentId, String subagentType,
                             @Nullable String parentToolCallId, boolean detached, String status,
                             long startedAt, long finishedAt, @Nullable String output) {
        String id = taskId == null || taskId.isBlank() ? "task-" + (seq.incrementAndGet()) : taskId;
        if (id.startsWith("task-")) {
            try {
                String num = id.substring(5).split("-")[0];
                seq.accumulateAndGet(Integer.parseInt(num), Math::max);
            } catch (NumberFormatException ignored) {
            }
        }
        Task task = new Task(id, "Agent: " + description, "agent", description,
                agentId, subagentType, parentToolCallId, detached, null);
        task.status = status == null || status.isBlank() ? "lost" : status;
        task.startedAt = startedAt;
        task.finishedAt = finishedAt;
        if (output != null) {
            synchronized (task.output) {
                task.output.append(output);
            }
        }
        tasks.put(id, task);
        return task;
    }

    /// Completes a managed agent task. A user stop wins over the worker's later
    /// exit, and stopped tasks never wake the parent with a spurious completion.
    public void finishAgent(String id, String status, @Nullable String output) {
        Task task = find(id);
        if (task == null) return;
        if (output != null) {
            synchronized (task.output) {
                task.output.setLength(0);
                task.output.append(output);
            }
        }
        if (!"running".equals(task.status)) return;
        task.status = status;
        task.exitCode = "done".equals(status) ? 0 : 1;
        task.finishedAt = System.currentTimeMillis();
        java.util.function.Consumer<Task> cb = onFinished;
        if (cb != null && task.detached && !"stopped".equals(status)) {
            try { cb.accept(task); } catch (RuntimeException ignored) { }
        }
    }

    public @Nullable Task find(String id) {
        return id == null ? null : tasks.get(id);
    }

    private synchronized String nextId() {
        // 单调递增并叠加毫秒时间：重启恢复历史记录（restoreAgent 带入旧 task-N）时，
        // 再也不会和新的 task-N 撞号或顺序混淆。
        int n = seq.incrementAndGet();
        String id = "task-" + n;
        while (tasks.containsKey(id)) {
            id = "task-" + (++n) + "-" + (System.currentTimeMillis() % 100000);
        }
        seq.accumulateAndGet(n, Math::max);
        return id;
    }

    /// Tasks sorted newest-first by startedAt so listings show what the model is
    /// actually working on instead of stale history from hours ago.
    public List<Task> all() {
        List<Task> list = new ArrayList<>(tasks.values());
        list.sort((x, y) -> Long.compare(y.startedAt, x.startedAt));
        return list;
    }

    /// Compact summary for tool results: only id/kind/status/description/exitCode,
    /// never dumps the full task records or internal fields.
    public JsonArray summaryJson(boolean activeOnly, int limit) {
        JsonArray arr = new JsonArray();
        int added = 0;
        for (Task t : all()) {
            if (activeOnly && !"running".equals(t.status)) continue;
            if (added++ >= limit) break;
            JsonObject o = new JsonObject();
            o.addProperty("id", t.id);
            o.addProperty("kind", t.kind);
            o.addProperty("status", t.status);
            if (t.description != null) o.addProperty("description", t.description);
            else if (t.command != null) o.addProperty("command",
                    t.command.length() > 120 ? t.command.substring(0, 120) + "…" : t.command);
            if (t.agentId != null) o.addProperty("agentId", t.agentId);
            if (t.ownerAgentId != null) o.addProperty("ownerAgentId", t.ownerAgentId);
            if (!"running".equals(t.status)) o.addProperty("exitCode", t.exitCode);
            arr.add(o);
        }
        return arr;
    }

    public JsonArray toJson() {
        JsonArray arr = new JsonArray();
        for (Task t : tasks.values()) {
            JsonObject o = new JsonObject();
            o.addProperty("id", t.id);
            o.addProperty("kind", t.kind);
            o.addProperty("command", t.command);
            if (t.description != null) o.addProperty("description", t.description);
            if (t.agentId != null) o.addProperty("agentId", t.agentId);
            if (t.ownerAgentId != null) o.addProperty("ownerAgentId", t.ownerAgentId);
            if (t.subagentType != null) o.addProperty("subagentType", t.subagentType);
            if (t.parentToolCallId != null) o.addProperty("callId", t.parentToolCallId);
            o.addProperty("detached", t.detached);
            o.addProperty("status", t.status);
            o.addProperty("exitCode", t.exitCode);
            o.addProperty("startedAt", t.startedAt);
            o.addProperty("finishedAt", t.finishedAt);
            arr.add(o);
        }
        return arr;
    }

    public String output(String id) {
        Task t = find(id);
        if (t == null) {
            return "(unknown task " + id + ")";
        }
        synchronized (t.output) {
            return t.output.toString();
        }
    }

    /// Returns status plus the tail of a background task, reading the full log
    /// file when the in-memory head buffer overflowed so final errors survive.
    public String tailOutput(String id, int maxChars) {
        Task t = find(id);
        if (t == null) return "(unknown task " + id + ")";
        synchronized (t.output) {
            if (t.tailOutput.length() > 0) {
                String tail = t.tailOutput.toString();
                return tail.length() <= maxChars ? tail
                        : tail.substring(tail.length() - maxChars);
            }
            return t.output.length() <= maxChars ? t.output.toString()
                    : t.output.substring(t.output.length() - maxChars);
        }
    }

    public boolean stop(String id) {
        Task t = find(id);
        if (t == null || !"running".equals(t.status)) {
            return false;
        }
        t.cancelled = true;
        t.status = "stopped";
        t.finishedAt = System.currentTimeMillis();
        Runnable hook = t.stopHook;
        if (hook != null) {
            try { hook.run(); } catch (RuntimeException ignored) { }
        } else {
            destroy(t);
        }
        return true;
    }

    /// Writes raw text to a running task's stdin (answers an interactive
    /// prompt, or feeds a watcher). Returns false when the task is not running
    /// or has no stdin pipe. The caller decides about appending a newline.
    public boolean sendInput(String id, String text) {
        Task t = find(id);
        if (t == null || !"running".equals(t.status) || text == null) {
            return false;
        }
        java.io.OutputStream stdin = t.stdin;
        if (stdin == null) {
            return false;
        }
        try {
            synchronized (stdin) {
                stdin.write(text.getBytes(StandardCharsets.UTF_8));
                stdin.flush();
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public void stopAll() {
        for (Task t : tasks.values()) {
            if ("running".equals(t.status)) {
                stop(t.id);
            }
        }
    }

    /// Stops every still-running shell/worker task started by one sub-agent.
    /// Returns the ids that were stopped.
    public List<String> stopOwnedBy(String ownerAgentId) {
        List<String> stopped = new ArrayList<>();
        if (ownerAgentId == null || ownerAgentId.isBlank()) return stopped;
        for (Task t : tasks.values()) {
            if ("running".equals(t.status) && !"agent".equals(t.kind)
                    && ownerAgentId.equals(t.ownerAgentId)) {
                if (stop(t.id)) stopped.add(t.id);
            }
        }
        return stopped;
    }

    private static void destroy(Task t) {
        Process p = t.process;
        if (p == null) {
            return;
        }
        try {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
        } catch (RuntimeException ignored) {
        }
        try {
            p.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static List<String> shellArgv(String command) {
        // Reuse RunCommandTool's shell resolution (POSIX bash/sh/busybox, Windows pwsh/powershell/cmd)
        // instead of splitting on whitespace when /bin/bash is absent on Windows.
        return org.hdsl.rescue.tool.RunCommandTool.shellCommandArgv(command);
    }
}
