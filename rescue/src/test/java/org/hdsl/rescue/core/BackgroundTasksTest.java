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

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackgroundTasksTest {

    @Test
    void onlyDetachedAgentsNotifyWhenTheyFinish() {
        BackgroundTasks tasks = new BackgroundTasks();
        List<String> finished = new ArrayList<>();
        tasks.setOnFinished(task -> finished.add(task.id));
        BackgroundTasks.Task foreground = tasks.startAgent(
                "前台检查", "sub-foreground", "explore", "call-1", false, () -> { });
        BackgroundTasks.Task background = tasks.startAgent(
                "后台检查", "sub-background", "coder", "call-2", true, () -> { });

        tasks.finishAgent(foreground.id, "done", "前台结果");
        assertTrue(finished.isEmpty());
        tasks.finishAgent(background.id, "done", "后台结果");

        assertEquals(List.of(background.id), finished);
        assertEquals("后台结果", tasks.output(background.id));
    }

    @Test
    void stoppedAgentCannotBeOverwrittenByItsWorker() {
        BackgroundTasks tasks = new BackgroundTasks();
        List<String> finished = new ArrayList<>();
        tasks.setOnFinished(task -> finished.add(task.id));
        boolean[] stopped = {false};
        BackgroundTasks.Task task = tasks.startAgent(
                "可停止任务", "sub-stop", "coder", null, true, () -> stopped[0] = true);

        assertTrue(tasks.stop(task.id));
        tasks.finishAgent(task.id, "done", "迟到的 worker 结果");

        assertTrue(stopped[0]);
        assertEquals("stopped", task.status);
        assertTrue(task.cancelled);
        assertTrue(finished.isEmpty());
        long finishedAt = task.finishedAt;
        assertFalse(tasks.stop(task.id));
        assertEquals("stopped", task.status);
        assertEquals(finishedAt, task.finishedAt);
    }

    @Test
    void completedTaskCannotBeStopped() {
        BackgroundTasks tasks = new BackgroundTasks();
        BackgroundTasks.Task task = tasks.startAgent(
                "已完成任务", "sub-done", "explore", null, true, () -> { });
        tasks.finishAgent(task.id, "done", "结果");
        long finishedAt = task.finishedAt;

        assertFalse(tasks.stop(task.id));
        assertEquals("done", task.status);
        assertEquals("结果", tasks.output(task.id));
        assertEquals(finishedAt, task.finishedAt);
    }

    @Test
    void restoresLostAgentAndKeepsTaskIdsUnique() {
        BackgroundTasks tasks = new BackgroundTasks();
        BackgroundTasks.Task restored = tasks.restoreAgent(
                "task-41", "重启前任务", "sub-lost", "plan", "call-lost",
                true, "lost", 100L, 200L, "部分输出");

        assertNotNull(tasks.find("task-41"));
        assertEquals("agent", restored.kind);
        assertEquals("sub-lost", restored.agentId);
        assertEquals("plan", restored.subagentType);
        assertEquals("lost", restored.status);
        assertEquals("部分输出", tasks.output(restored.id));
        assertEquals("task-42", tasks.startAgent(
                "新任务", "sub-new", "coder", null, false, () -> { }).id);
    }

    @Test
    void nonZeroExitIsFailedWithItsExitCode(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        BackgroundTasks tasks = new BackgroundTasks();
        BackgroundTasks.Task task = tasks.start("exit 3", dir, 0);
        long deadline = System.currentTimeMillis() + 10_000L;
        while ("running".equals(task.status) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50L);
        }
        assertEquals("failed", task.status, "a non-zero exit with no timeout is failed, not timed out");
        assertEquals(3, task.exitCode, "the real exit code must be preserved");
    }

    @Test
    void taskExceedingTimeoutIsMarkedTimeout(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        BackgroundTasks tasks = new BackgroundTasks();
        BackgroundTasks.Task task = tasks.start("sleep 20", dir, 1);
        long deadline = System.currentTimeMillis() + 10_000L;
        while ("running".equals(task.status) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50L);
        }
        assertEquals("timeout", task.status);
    }

    @Test
    void stoppedProcessIsStoppedNotTimeout(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        BackgroundTasks tasks = new BackgroundTasks();
        BackgroundTasks.Task task = tasks.start("sleep 20", dir, 0);
        assertTrue(tasks.stop(task.id));
        long deadline = System.currentTimeMillis() + 10_000L;
        while (!"stopped".equals(task.status) && "running".equals(task.status) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50L);
        }
        assertEquals("stopped", task.status);
    }

    @Test
    void taskInputFeedsStdinOfARunningTask(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                java.nio.file.Files.isExecutable(java.nio.file.Path.of("/bin/cat"))
                        || java.nio.file.Files.isExecutable(java.nio.file.Path.of("/usr/bin/cat")),
                "cat needed");
        BackgroundTasks tasks = new BackgroundTasks();
        BackgroundTasks.Task task = tasks.start("cat", dir, 0);
        assertTrue(tasks.sendInput(task.id, "hello-stdin\n"));
        long deadline = System.currentTimeMillis() + 10_000L;
        while (!task.output.toString().contains("hello-stdin") && System.currentTimeMillis() < deadline) {
            Thread.sleep(50L);
        }
        assertTrue(task.output.toString().contains("hello-stdin"), "stdin echo: " + task.output);
        tasks.stop(task.id);
    }

    @Test
    void multiByteCharactersAcrossBufferBoundariesAreNotGarbled(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(java.nio.file.Files.isExecutable(java.nio.file.Path.of("/usr/bin/python3"))
                || java.nio.file.Files.isExecutable(java.nio.file.Path.of("/usr/local/bin/python3")), "python3 needed");
        BackgroundTasks tasks = new BackgroundTasks();
        java.nio.file.Path py = dir.resolve("emit.py");
        java.nio.file.Files.writeString(py,
                "import sys\nsys.stdout.buffer.write(b'a'*4093 + '中'.encode('utf-8') + '尾'.encode('utf-8'))\nsys.stdout.buffer.flush()\n");
        BackgroundTasks.Task task = tasks.start("python3 " + py.toString(), dir, 15);
        long deadline = System.currentTimeMillis() + 10_000L;
        while ("running".equals(task.status) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50L);
        }
        String out = task.output.toString();
        assertFalse(out.contains("\uFFFD"), "output must not contain replacement chars: tail=" +
                out.substring(Math.max(0, out.length() - 30)));
        assertTrue(out.contains("中尾"), "expected exact tail characters, got tail: " + out.substring(out.length() - 10));
    }
}
