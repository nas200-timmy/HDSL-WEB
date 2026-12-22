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
}
