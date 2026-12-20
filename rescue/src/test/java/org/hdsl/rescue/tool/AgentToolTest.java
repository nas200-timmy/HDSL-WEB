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
import org.hdsl.rescue.core.SessionRuntime;
import org.hdsl.rescue.core.SubagentRunner;
import org.hdsl.rescue.core.ToolException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentToolTest {

    @TempDir
    Path workspace;

    @Test
    void forwardsBackgroundModelAndResumeFields() throws Exception {
        SessionRuntime runtime = new SessionRuntime();
        AtomicReference<SubagentRunner.Request> captured = new AtomicReference<>();
        runtime.setSubagents(request -> {
            captured.set(request);
            return "agent_id: sub-1";
        });
        DefaultToolContext context = new DefaultToolContext(workspace, () -> false, runtime);
        JsonObject args = new JsonObject();
        args.addProperty("description", "后台修复");
        args.addProperty("subagent_type", "explore");
        args.addProperty("prompt", "检查当前状态");
        args.addProperty("run_in_background", true);
        args.addProperty("model", "model-x");

        assertEquals("agent_id: sub-1", new RuntimeTools.AgentTool().execute(args, context));
        SubagentRunner.Request request = captured.get();
        assertEquals("后台修复", request.description());
        assertEquals("explore", request.subagentType());
        assertEquals("检查当前状态", request.prompt());
        assertEquals("model-x", request.model());
        assertTrue(request.runInBackground());
        assertNull(request.resume());

        JsonObject resume = new JsonObject();
        resume.addProperty("description", "继续修复");
        resume.addProperty("prompt", "接着上次的上下文继续");
        resume.addProperty("resume", "sub-1");
        new RuntimeTools.AgentTool().execute(resume, context);
        assertEquals("sub-1", captured.get().resume());
        assertEquals("接着上次的上下文继续", captured.get().prompt());
    }

    @Test
    void resumeRejectsTypeAndModelOverrides() {
        SessionRuntime runtime = new SessionRuntime();
        runtime.setSubagents(request -> {
            throw new AssertionError("invalid resume must not reach the runner");
        });
        DefaultToolContext context = new DefaultToolContext(workspace, () -> false, runtime);
        JsonObject args = new JsonObject();
        args.addProperty("description", "继续");
        args.addProperty("prompt", "继续");
        args.addProperty("resume", "sub-1");
        args.addProperty("subagent_type", "coder");
        ToolException type = assertThrows(ToolException.class,
                () -> new RuntimeTools.AgentTool().execute(args, context));
        assertTrue(type.getMessage().contains("Cannot set subagent_type"));

        args.remove("subagent_type");
        args.addProperty("model", "model-y");
        ToolException model = assertThrows(ToolException.class,
                () -> new RuntimeTools.AgentTool().execute(args, context));
        assertTrue(model.getMessage().contains("Cannot set model"));
    }
}
