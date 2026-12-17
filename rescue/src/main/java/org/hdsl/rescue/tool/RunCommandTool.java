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

import com.google.gson.JsonObject;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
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
import java.util.concurrent.TimeUnit;

/// Runs a shell command inside the workspace.
///
/// The shell is probed in order: `bash`, then `sh`, then `busybox sh`, then a
/// direct argv exec when the system has no shell at all. The command runs with
/// a minimal environment (no panel secrets), a hard timeout that kills the
/// whole process tree, and bounded output.
@NotNullByDefault
public final class RunCommandTool implements Tool {

    private static final int MAX_OUTPUT = 12000;
    private static final long DEFAULT_TIMEOUT_SECONDS = 120;

    @Override
    public String name() {
        return "Bash";
    }

    @Override
    public String description() {
        return "Run a shell command inside the workspace. The command executes "
                + "with the workspace as its working directory and a minimal "
                + "environment. Output is captured (stdout+stderr), bounded, and "
                + "the process tree is killed if it exceeds the timeout.";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("command", ToolSupport.prop("string", "The shell command to run"));
        props.add("timeoutSeconds", ToolSupport.prop("integer", "Timeout in seconds (default 120, max 600)"));
        props.add("run_in_background", ToolSupport.prop("boolean", "Run as a background task and return its task id"));
        return ToolSupport.objectSchema(props, "command");
    }

    @Override
    public boolean mutates() {
        return true;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String command = ToolSupport.requireStr(args, "command", new ToolException("command is required"));
        int timeoutSeconds = Math.max(1, Math.min(600,
                ToolSupport.intOr(args, "timeoutSeconds", (int) DEFAULT_TIMEOUT_SECONDS)));
        if (ToolSupport.boolOr(args, "run_in_background", false) && ctx.runtime() != null) {
            var task = ctx.runtime().tasks().start(command, ctx.workspace(), timeoutSeconds, ctx);
            return "后台任务已启动: task_id=" + task.id
                    + "\n使用 TaskOutput / TaskList / TaskStop / WaitFor 管理。";
        }

        List<String> argv = ctx.wrapCommand(buildArgv(command));
        ProcessBuilder builder = new ProcessBuilder(argv);
        builder.directory(ctx.workspace().toFile());
        builder.redirectErrorStream(true);
        // Minimal environment: keep the search path and locale, drop everything
        // that could carry a panel credential into a child process.
        Map<String, String> env = builder.environment();
        env.clear();
        env.put("PATH", System.getenv("PATH") == null
                ? "/usr/local/bin:/usr/bin:/bin" : System.getenv("PATH"));
        env.put("HOME", ctx.workspace().toString());
        env.put("LANG", "C.UTF-8");
        env.put("HDSL_DATA", ctx.workspace().toString());
        ctx.prepareChildEnvironment(env);

        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw new ToolException("could not start the command: " + e.getMessage(), e);
        }

        StringBuilder output = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    synchronized (output) {
                        if (output.length() < MAX_OUTPUT * 2) {
                            output.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }, "rescue-cmd-reader");
        reader.setDaemon(true);
        reader.start();

        // Poll in short slices so cancelling/stopping the rescue instance kills
        // the running process tree immediately instead of leaving a shell alive
        // until its timeout expires.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        boolean finished = false;
        while (System.nanoTime() < deadline) {
            if (ctx.isCancelled()) {
                destroyTree(process);
                throw new ToolException("command cancelled");
            }
            if (process.waitFor(200, TimeUnit.MILLISECONDS)) {
                finished = true;
                break;
            }
        }
        if (!finished) {
            destroyTree(process);
            throw new ToolException("command timed out after " + timeoutSeconds
                    + " seconds and was killed");
        }
        reader.join(2000);
        int exit = process.exitValue();
        String text;
        synchronized (output) {
            text = output.toString();
        }
        return "exit code: " + exit + "\n" + ToolSupport.bound(text, MAX_OUTPUT);
    }

    /// Builds the argv, choosing a shell when one exists.
    private static List<String> buildArgv(String command) {
        String shell = probeShell();
        List<String> argv = new ArrayList<>();
        if (shell != null) {
            argv.add(shell);
            argv.add("-c");
            argv.add(command);
        } else {
            // No shell at all: split on whitespace and exec directly. Pipes and
            // redirects will not work, but simple commands still run.
            for (String token : command.trim().split("\\s+")) {
                if (!token.isEmpty()) {
                    argv.add(token);
                }
            }
        }
        return argv;
    }

    /// The first usable shell on this system, or null.
    private static @Nullable String probeShell() {
        for (String candidate : List.of("/bin/bash", "/usr/bin/bash", "/bin/sh", "/usr/bin/sh")) {
            if (Files.isExecutable(Path.of(candidate))) {
                return candidate;
            }
        }
        // busybox may be the only shell: check for a busybox binary and use its
        // `sh` applet.
        for (String candidate : List.of("/bin/busybox", "/usr/bin/busybox")) {
            if (Files.isExecutable(Path.of(candidate))) {
                return candidate + " sh";
            }
        }
        return null;
    }

    private static void destroyTree(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
