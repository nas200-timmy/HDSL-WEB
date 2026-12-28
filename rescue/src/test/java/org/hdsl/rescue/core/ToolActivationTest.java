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

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/// On-demand tool loading (`LoadTools`): deferred tools stay out of the request
/// schema list until loaded, survive session restart, and self-heal if the model
/// calls them without loading first.
class ToolActivationTest {

    @TempDir
    Path workspace;

    private static Tool fakeTool(String name) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return "Fake description for " + name + ". More detail here."; }
            @Override public JsonObject parametersSchema() {
                JsonObject o = new JsonObject();
                o.addProperty("type", "object");
                return o;
            }
            @Override public boolean mutates() { return false; }
            @Override public String execute(JsonObject args, ToolContext ctx) { return "ok-" + name; }
        };
    }

    @Test
    void coreAndUnknownCustomToolsStayVisibleWhileDeferredStayHidden() {
        ToolRegistry full = new ToolRegistry();
        for (String n : List.of("Read", "Bash", "Git", "MyCustomTool", "Archive", "transcode_manage")) {
            full.register(fakeTool(n));
        }
        ToolActivation act = new ToolActivation(ToolActivation.defaultDeferredCandidates(full), null);
        List<Tool> visible = act.visibleTools(full.all());
        List<String> names = visible.stream().map(Tool::name).toList();
        assertTrue(names.contains("Read"));
        assertTrue(names.contains("Bash"));
        assertTrue(names.contains("Git"));
        assertTrue(names.contains("MyCustomTool"), "non-candidate custom tools are never hidden");
        assertTrue(names.contains(ToolActivation.TOOL_NAME));
        assertFalse(names.contains("Archive"));
        assertFalse(names.contains("transcode_manage"));

        String desc1 = findTool(visible, ToolActivation.TOOL_NAME).description();
        assertTrue(desc1.contains("Archive"), "catalog lists deferred names in LoadTools description");

        Tool loadTool = findTool(visible, ToolActivation.TOOL_NAME);
        JsonObject args = new JsonObject();
        com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
        arr.add("Archive");
        args.add("names", arr);
        try {
            String out = loadTool.execute(args, null);
            assertTrue(out.contains("Loaded: Archive"));
        } catch (Exception e) {
            fail(e);
        }
        String descAfter = findTool(act.visibleTools(full.all()), ToolActivation.TOOL_NAME).description();
        assertEquals(desc1, descAfter, "LoadTools description must stay byte-identical to preserve prompt cache");
        assertTrue(act.visibleTools(full.all()).stream().anyMatch(t -> t.name().equals("Archive")));
    }

    private static Tool findTool(List<Tool> tools, String name) {
        return tools.stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    private static final class ScriptedClient implements ModelClient {
        final Queue<List<ToolCall>> script = new ArrayDeque<>();
        final List<List<String>> seenToolSchemas = new ArrayList<>();

        @Override public void streamChat(ModelConnection connection, List<Message> messages,
                                         List<Tool> tools, StreamHandler handler) {
            seenToolSchemas.add(tools.stream().map(Tool::name).toList());
            handler.onTextDelta(".");
            for (ToolCall c : script.poll()) handler.onToolCall(c);
            handler.onDone(1L, 1L);
        }
    }

    private static final class QuietEvents implements LoopEvents {
        final List<String> results = new ArrayList<>();
        @Override public void assistantText(String delta) {}
        @Override public void thinkingText(String delta) {}
        @Override public void stepUsage(Long inputTokens, Long outputTokens) {}
        @Override public void toolCallRequested(ToolCall call) {}
        @Override public void approvalRequested(Approval approval) {}
        @Override public void toolExecuted(String id, String name, String result, boolean isError) { results.add(name + "=" + result); }
        @Override public void toolRejected(String id, String name, String reason) { results.add(name + ":rejected=" + reason); }
        @Override public void turnFinished(Long in, Long out, String stop) {}
        @Override public void error(String message) {}
    }

    @Test
    void endToEndModelLoadsThenCallsAndDirectCallBeforeLoadGetsActionableGuidance() throws Exception {
        SessionRuntime runtime = new SessionRuntime();
        runtime.setContextCompactor(r -> {});
        runtime.setContextArchive((q, from, count) -> new SessionRuntime.ArchivePage(0, 0, 0, List.of()));

        AtomicInteger actualExecutions = new AtomicInteger();
        Tool counted = new Tool() {
            @Override public String name() { return "heavy_tool"; }
            @Override public String description() { return "Heavy tool"; }
            @Override public JsonObject parametersSchema() { return new JsonObject(); }
            @Override public boolean mutates() { return false; }
            @Override public String execute(JsonObject args, ToolContext ctx) {
                actualExecutions.incrementAndGet();
                return "executed-ok";
            }
        };
        ToolRegistry registry = new ToolRegistry();
        registry.register(fakeTool("Read")).register(counted);
        ToolActivation activation = ToolActivation.fromRegistry(registry, null);
        activation.attachTo(registry);
        runtime.setToolActivation(activation);

        ScriptedClient client = new ScriptedClient();
        // 1) Model tries calling deferred tool without loading -> blocked with guidance
        // 2) Model calls LoadTools -> tool becomes visible
        // 3) Model calls heavy_tool -> executes -> then stops
        client.script.add(List.of(new ToolCall("c1", "heavy_tool", "{\"first\":1}")));
        client.script.add(List.of(new ToolCall("c2", ToolActivation.TOOL_NAME, "{\"names\":[\"heavy_tool\"]}")));
        client.script.add(List.of(new ToolCall("c3", "heavy_tool", "{\"second\":2}")));
        client.script.add(List.of());

        DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false, runtime);
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0);
        AgentLoop loop = new AgentLoop(registry, ctx, gate, new ApprovalBroker(), () -> false);
        List<Message> history = new ArrayList<>(List.of(Message.user("go")));
        String stop = loop.runTurn(history, new ModelConnection("openai", "https://x.invalid", null, "m"), new QuietEvents(), client);

        assertEquals("stop", stop);
        assertEquals(1, actualExecutions.get(), "unloaded direct call must NOT execute the underlying tool");

        List<String> step1Tools = client.seenToolSchemas.get(0);
        assertTrue(step1Tools.contains(ToolActivation.TOOL_NAME));
        assertFalse(step1Tools.contains("heavy_tool"), "step 1 does not advertise deferred tool schema");
        List<String> step3Tools = client.seenToolSchemas.get(2);
        assertTrue(step3Tools.contains("heavy_tool"), "after LoadTools, next step advertises deferred tool schema");

        String allHistoryText = history.stream()
                .map(m -> (m.content() == null ? "" : m.content())).reduce("", (a, b) -> a + "\n" + b);
        assertTrue(allHistoryText.contains("LoadTools"), "direct pre-load attempt tells model to use LoadTools");
    }

    @Test
    void markAlreadyLoadedRestoresAfterSessionRestartWithoutPersistLoop() {
        ToolRegistry full = new ToolRegistry();
        full.register(fakeTool("Read")).register(fakeTool("Archive"));
        List<List<String>> persisted = new ArrayList<>();
        ToolActivation first = new ToolActivation(ToolActivation.defaultDeferredCandidates(full), l -> persisted.add(List.copyOf(l)));
        first.markAlreadyLoaded(List.of("Archive"));
        assertEquals(List.of(), persisted, "restoring persisted names must not re-persist");
        assertTrue(first.visibleTools(full.all()).stream().anyMatch(t -> t.name().equals("Archive")));
    }
}
