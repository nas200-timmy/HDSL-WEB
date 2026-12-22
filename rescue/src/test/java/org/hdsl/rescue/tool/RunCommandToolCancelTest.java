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
import org.hdsl.rescue.core.DefaultToolContext;
import org.hdsl.rescue.core.ToolException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Cancelling/stopping the rescue instance must kill a running shell command
/// immediately, not leave it alive until its timeout expires.
class RunCommandToolCancelTest {

    @TempDir
    Path workspace;

    @Test
    void cancelledCommandIsKilledPromptly() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        JsonObject args = new JsonObject();
        args.addProperty("command", "sleep 30");
        args.addProperty("timeoutSeconds", 60);

        Thread canceller = new Thread(() -> {
            try {
                Thread.sleep(400);
            } catch (InterruptedException ignored) {
            }
            cancelled.set(true);
        });
        canceller.start();

        long start = System.nanoTime();
        ToolException e = assertThrows(ToolException.class, () ->
                new RunCommandTool().execute(args, new DefaultToolContext(workspace, cancelled::get)));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        canceller.join();

        assertTrue(e.getMessage().contains("cancelled"), e.getMessage());
        assertTrue(elapsedMs < 5000, "command must stop on cancel, not run to its 60s timeout (took " + elapsedMs + "ms)");
    }

    @Test
    void interruptWithoutCancelFlagAlsoKillsChildProcessTree() throws Exception {
        Path pidFile = workspace.resolve("shell.pid");
        JsonObject args = new JsonObject();
        args.addProperty("command", "echo $$ > shell.pid; exec sleep 30");
        args.addProperty("timeoutSeconds", 60);
        Thread holder = new Thread(() -> {
            try {
                new RunCommandTool().execute(args, new DefaultToolContext(workspace, () -> false));
            } catch (Exception expected) {
                // Interrupted worker thread; the process must still be killed.
            }
        }, "run-command-interrupt-test");
        holder.start();
        long deadline = System.currentTimeMillis() + 3000;
        while (!java.nio.file.Files.isRegularFile(pidFile) && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        assertTrue(java.nio.file.Files.isRegularFile(pidFile), "child pid file was not written");
        long pid = Long.parseLong(java.nio.file.Files.readString(pidFile).trim());

        long start = System.nanoTime();
        holder.interrupt();
        holder.join(3000);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(!holder.isAlive(), "command thread did not exit promptly after interrupt");
        assertTrue(elapsedMs < 2000, "interrupt cleanup took " + elapsedMs + "ms");
        assertTrue(ProcessHandle.of(pid).map(handle -> !handle.isAlive()).orElse(true),
                "shell/child process survived thread interrupt: pid=" + pid);
    }
}
