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
        public final long startedAt = System.currentTimeMillis();
        public volatile long finishedAt;
        public volatile String status = "running";
        public volatile int exitCode = 0;
        public final StringBuffer output = new StringBuffer(256 * 1024);
        public volatile Process process;
        public volatile boolean cancelled;

        Task(String id, String command) {
            this.id = id;
            this.command = command;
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
        String id = "task-" + (seq.incrementAndGet());
        Task task = new Task(id, command);
        List<String> argv = shellArgv(command);
        if (ctx != null) argv = ctx.wrapCommand(argv);
        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.directory(cwd.toFile());
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.clear();
        env.put("PATH", System.getenv("PATH") == null
                ? "/usr/local/bin:/usr/bin:/bin" : System.getenv("PATH"));
        env.put("HOME", cwd.toString());
        env.put("LANG", "C.UTF-8");
        env.put("HDSL_DATA", cwd.toString());
        if (ctx != null) ctx.prepareChildEnvironment(env);
        task.process = pb.start();
        tasks.put(id, task);
        Thread reader = new Thread(() -> {
            try (InputStream in = task.process.getInputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    synchronized (task.output) {
                        if (task.output.length() < 240_000) {
                            task.output.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }, "rescue-task-" + id);
        reader.setDaemon(true);
        reader.start();
        Thread waiter = new Thread(() -> {
            try {
                long wait = timeoutSeconds <= 0 ? Long.MAX_VALUE : timeoutSeconds;
                boolean done = timeoutSeconds <= 0
                        ? task.process.waitFor() == 0
                        : task.process.waitFor(wait, TimeUnit.SECONDS);
                if (!done) {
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

    public @Nullable Task find(String id) {
        return id == null ? null : tasks.get(id);
    }

    public List<Task> all() {
        return new ArrayList<>(tasks.values());
    }

    public JsonArray toJson() {
        JsonArray arr = new JsonArray();
        for (Task t : tasks.values()) {
            JsonObject o = new JsonObject();
            o.addProperty("id", t.id);
            o.addProperty("command", t.command);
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

    public boolean stop(String id) {
        Task t = find(id);
        if (t == null) {
            return false;
        }
        t.cancelled = true;
        destroy(t);
        t.status = "stopped";
        t.finishedAt = System.currentTimeMillis();
        return true;
    }

    public void stopAll() {
        for (Task t : tasks.values()) {
            if ("running".equals(t.status)) {
                t.cancelled = true;
                destroy(t);
                t.status = "stopped";
                t.finishedAt = System.currentTimeMillis();
            }
        }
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
        for (String candidate : List.of("/bin/bash", "/usr/bin/bash", "/bin/sh", "/usr/bin/sh")) {
            if (Files.isExecutable(Path.of(candidate))) {
                return List.of(candidate, "-c", command);
            }
        }
        for (String candidate : List.of("/bin/busybox", "/usr/bin/busybox")) {
            if (Files.isExecutable(Path.of(candidate))) {
                return List.of(candidate, "sh", "-c", command);
            }
        }
        return List.of(command.trim().split("\\s+"));
    }
}
