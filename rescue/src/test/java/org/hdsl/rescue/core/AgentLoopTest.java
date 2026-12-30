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
import org.hdsl.rescue.tool.CommonTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/// The agent loop, driven by a scripted client instead of a network: a plain
/// answer, a read-only tool round, an approval round, and a hard-blocked call.
class AgentLoopTest {

    @TempDir
    Path workspace;

    /// A scripted model client: each queued entry is one assistant turn's tool
    /// calls (an empty entry means "just text, no tools").
    private static final class FakeClient implements ModelClient {
        final Queue<List<ToolCall>> script = new ArrayDeque<>();
        final StringBuilder text = new StringBuilder();
        List<Message> lastMessages = List.of();
        String thinking = "";
        int calls;

        @Override
        public void streamChat(ModelConnection connection, List<Message> messages,
                               List<Tool> tools, StreamHandler handler) {
            calls++;
            lastMessages = messages;
            if (!thinking.isEmpty()) {
                handler.onThinkingDelta(thinking);
            }
            handler.onTextDelta("ok");
            List<ToolCall> turn = script.poll();
            if (turn != null) {
                for (ToolCall call : turn) {
                    handler.onToolCall(call);
                }
            }
            handler.onDone(10L, 5L);
        }
    }

    private static final class RecordingEvents implements LoopEvents {
        final List<String> assistant = new ArrayList<>();
        final List<String> thinking = new ArrayList<>();
        final List<String> tools = new ArrayList<>();
        final List<String> rejected = new ArrayList<>();
        final List<String> approvals = new ArrayList<>();
        final List<Long> stepInputs = new ArrayList<>();
        final AtomicBoolean finished = new AtomicBoolean();
        java.util.function.Consumer<Approval> onApproval;

        @Override
        public void assistantText(String delta) {
            assistant.add(delta);
        }

        @Override
        public void thinkingText(String delta) {
            thinking.add(delta);
        }

        @Override
        public void stepUsage(Long inputTokens, Long outputTokens) {
            if (inputTokens != null) {
                stepInputs.add(inputTokens);
            }
        }

        @Override
        public void toolCallRequested(ToolCall call) {
            tools.add(call.name());
        }

        @Override
        public void approvalRequested(Approval approval) {
            approvals.add(approval.approvalId());
            if (onApproval != null) {
                onApproval.accept(approval);
            }
        }

        @Override
        public void toolExecuted(String toolCallId, String name, String result, boolean isError) {
        }

        @Override
        public void toolRejected(String toolCallId, String name, String reason) {
            rejected.add(name + ":" + reason);
        }

        @Override
        public void turnFinished(Long inputTokens, Long outputTokens, String stopReason) {
            finished.set(true);
        }

        @Override
        public void error(String message) {
        }
    }

    private AgentLoop loop(PermissionMode mode, ApprovalBroker approvals) {
        ToolContext ctx = new DefaultToolContext(workspace, () -> false);
        PermissionGate gate = new PermissionGate(mode, Set.of(), null, 0);
        return new AgentLoop(CommonTools.registry(), ctx, gate, approvals, () -> false);
    }

    private ModelConnection conn() {
        return new ModelConnection("openai", "https://example.invalid", null, "test");
    }

    @Test
    void aPlainAnswerFinishesInOneModelCall() {
        FakeClient client = new FakeClient();
        client.script.add(List.of()); // no tools
        RecordingEvents events = new RecordingEvents();
        List<Message> history = new ArrayList<>(List.of(Message.user("你好")));

        String stop = loop(PermissionMode.ASK, new ApprovalBroker())
                .runTurn(history, conn(), events, client);

        assertEquals("stop", stop);
        assertEquals(1, client.calls);
        assertEquals(2, history.size());
        assertEquals(Message.Role.ASSISTANT, history.get(1).role());
        assertTrue(events.finished.get());
    }

    /// Every model step reports its billed usage, including the intermediate
    /// tool rounds — the context meter must move during a long turn, not only
    /// when the whole turn ends.
    @Test
    void usageIsReportedOncePerModelStep() throws IOException {
        Files.writeString(workspace.resolve("note.txt"), "面板状态正常");
        FakeClient client = new FakeClient();
        client.script.add(List.of(new ToolCall("c1", "Read", "{\"path\":\"note.txt\"}")));
        client.script.add(List.of());
        RecordingEvents events = new RecordingEvents();
        List<Message> history = new ArrayList<>(List.of(Message.user("看下 note.txt")));

        loop(PermissionMode.ASK, new ApprovalBroker()).runTurn(history, conn(), events, client);

        assertEquals(2, client.calls);
        assertEquals(List.of(10L, 10L), events.stepInputs,
                "one usage report per model step, in order");
    }

    @Test
    void aReadOnlyToolRunsWithoutApproval() throws IOException {
        Files.writeString(workspace.resolve("note.txt"), "面板状态正常");
        FakeClient client = new FakeClient();
        client.script.add(List.of(new ToolCall("c1", "Read", "{\"path\":\"note.txt\"}")));
        client.script.add(List.of());
        RecordingEvents events = new RecordingEvents();
        List<Message> history = new ArrayList<>(List.of(Message.user("看下 note.txt")));

        String stop = loop(PermissionMode.ASK, new ApprovalBroker())
                .runTurn(history, conn(), events, client);

        assertEquals("stop", stop);
        assertEquals(2, client.calls, "one tool round, then a text answer");
        assertEquals(List.of("Read"), events.tools);
        assertTrue(events.approvals.isEmpty(), "read-only must not ask");
        // history: user, assistant(tool_call), tool(result), assistant(text)
        assertEquals(4, history.size());
        assertEquals(Message.Role.TOOL, history.get(2).role());
        assertTrue(history.get(2).content().contains("面板状态正常"));
    }

    @Test
    void aMutatingToolAsksAndRunsOnApproval() {
        FakeClient client = new FakeClient();
        client.script.add(List.of(new ToolCall("c1", "Write",
                "{\"path\":\"out.txt\",\"content\":\"written\"}")));
        client.script.add(List.of());
        RecordingEvents events = new RecordingEvents();
        // The broker auto-approves once, as if the user pressed "1".
        ApprovalBroker approvals = new ApprovalBroker();
        events.onApproval = approval -> approvals.preanswer(ApprovalBroker.Answer.once());
        List<Message> history = new ArrayList<>(List.of(Message.user("写个文件")));

        String stop = loop(PermissionMode.ASK, approvals)
                .runTurn(history, conn(), events, client);

        assertEquals("stop", stop);
        assertEquals(1, events.approvals.size(), "a write in ASK mode must ask once");
        assertTrue(java.nio.file.Files.exists(workspace.resolve("out.txt")));
    }

    @Test
    void aRejectionIsRecordedAsAToolError() {
        FakeClient client = new FakeClient();
        client.script.add(List.of(new ToolCall("c1", "Write",
                "{\"path\":\"out.txt\",\"content\":\"x\"}")));
        client.script.add(List.of());
        RecordingEvents events = new RecordingEvents();
        ApprovalBroker approvals = new ApprovalBroker();
        events.onApproval = approval -> approvals.preanswer(ApprovalBroker.Answer.reject("不允许写"));
        List<Message> history = new ArrayList<>(List.of(Message.user("写文件")));

        String stop = loop(PermissionMode.ASK, approvals)
                .runTurn(history, conn(), events, client);

        assertEquals("stop", stop);
        assertEquals(1, events.rejected.size());
        assertEquals(Message.Role.TOOL, history.get(2).role());
        assertTrue(history.get(2).isError());
        assertTrue(history.get(2).content().contains("不允许写"));
    }

    @Test
    void aDestructiveCommandIsHardBlockedBeforeApproval() {
        FakeClient client = new FakeClient();
        client.script.add(List.of(new ToolCall("c1", "Bash", "{\"command\":\"rm -rf /\"}")));
        client.script.add(List.of());
        RecordingEvents events = new RecordingEvents();
        ApprovalBroker approvals = new ApprovalBroker();
        List<Message> history = new ArrayList<>(List.of(Message.user("删库")));

        String stop = loop(PermissionMode.YOLO, approvals)
                .runTurn(history, conn(), events, client);

        assertEquals("stop", stop);
        assertEquals(1, events.rejected.size());
        assertTrue(events.rejected.get(0).contains("self-destructive"));
        assertEquals(Message.Role.TOOL, history.get(2).role());
        assertTrue(history.get(2).isError());
        assertTrue(history.get(2).content().contains("\"error\":\"hard_block\""));
    }

    @Test
    void missingScopeDenialIsDistinguishedFromHardBlock() {
        FakeClient client = new FakeClient();
        client.script.add(List.of(new ToolCall("c1", "panel_instance_action", "{\"action\":\"start\",\"id\":\"abc\"}")));
        client.script.add(List.of());
        RecordingEvents events = new RecordingEvents();
        ToolContext ctx = new DefaultToolContext(workspace, () -> false);
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0);
        ToolRegistry reg = new ToolRegistry().register(CommonTools.registry().all().get(0));
        reg.register(new Tool() {
            public String name() { return "panel_instance_action"; }
            public String description() { return "i"; }
            public JsonObject parametersSchema() { return new JsonObject(); }
            public boolean mutates() { return true; }
            public String execute(JsonObject a, ToolContext c) { return "ok"; }
        });
        List<Message> history = new ArrayList<>(List.of(Message.user("start")));
        new AgentLoop(reg, ctx, gate, new ApprovalBroker(), () -> false)
                .runTurn(history, conn(), events, client);
        assertTrue(history.get(2).content().contains("\"error\":\"missing_scope\""), history.get(2).content());
    }

    @Test
    void unexpectedExceptionsCarryClassNameWhileToolExceptionsKeepExactMessage() throws Exception {
        ToolException explicit = new ToolException("这不是裸异常，是面向模型的明确指引");
        RuntimeException broken = new IllegalStateException("boom");
        ToolRegistry reg = new ToolRegistry().register(new Tool() {
            public String name() { return "Boom"; }
            public String description() { return "test failure formatting"; }
            public JsonObject parametersSchema() { return new JsonObject(); }
            public boolean mutates() { return false; }
            public String execute(JsonObject a, ToolContext c) throws Exception {
                if ("explicit".equals(a.get("mode").getAsString())) throw explicit;
                throw broken;
            }
        });

        for (String mode : List.of("explicit", "runtime")) {
            FakeClient client = new FakeClient();
            client.script.add(List.of(new ToolCall("cx-" + mode, "Boom", "{\"mode\":\"" + mode + "\"}")));
            client.script.add(List.of());
            List<Message> history = new ArrayList<>(List.of(Message.user("start")));
            new AgentLoop(reg, new DefaultToolContext(workspace, () -> false),
                    new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0), new ApprovalBroker(), () -> false)
                    .runTurn(history, conn(), new RecordingEvents(), client);

            assertTrue(history.get(2).isError());
            JsonObject body = com.google.gson.JsonParser.parseString(history.get(2).content()).getAsJsonObject();
            assertEquals("tool_failed", body.get("error").getAsString());
            String message = body.get("message").getAsString();
            if ("explicit".equals(mode)) {
                assertEquals("这不是裸异常，是面向模型的明确指引", message);
            } else {
                assertTrue(message.startsWith("IllegalStateException:"), "unexpected exception names class: " + message);
            }
        }
    }

    @Test
    void nonUtf8EditFailureDoesNotRewriteOriginalBytesAndReportsClass() throws Exception {
        Path textFile = workspace.resolve("gbk.txt");
        byte[] original = "中文 abc".getBytes(java.nio.charset.Charset.forName("GBK"));
        Files.write(textFile, original);
        // Simulate a prior Read stamp via the package-visible FileGuard entry:
        // run through AgentLoop so any failure surfaces as a tool message.
        ToolRegistry reg = new ToolRegistry().register(new org.hdsl.rescue.tool.EditFileTool());
        FakeClient client = new FakeClient();
        client.script.add(List.of(new ToolCall("c-edit", "Edit",
                "{\"path\":\"gbk.txt\",\"old_string\":\"abc\",\"new_string\":\"xyz\"}")));
        client.script.add(List.of());
        List<Message> history = new ArrayList<>(List.of(Message.user("edit gbk")));
        new AgentLoop(reg, new DefaultToolContext(workspace, () -> false),
                new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0), new ApprovalBroker(), () -> false)
                .runTurn(history, conn(), new RecordingEvents(), client);
        assertEquals("tool_failed", com.google.gson.JsonParser.parseString(history.get(2).content()).getAsJsonObject().get("error").getAsString());
        org.junit.jupiter.api.Assertions.assertArrayEquals(original, Files.readAllBytes(textFile),
                "non-UTF-8 file bytes must never be rewritten with U+FFFD");
    }

    @Test
    void sessionApprovalSurvivesIntoTheNextTurn() throws IOException {
        ToolContext ctx = new DefaultToolContext(workspace, () -> false);
        PermissionGate gate = new PermissionGate(PermissionMode.ASK, Set.of(), null, 0);
        ApprovalBroker approvals = new ApprovalBroker();
        Set<String> sessionAllowed = new java.util.HashSet<>();
        List<Message> history = new ArrayList<>(List.of(Message.user("写文件")));

        FakeClient first = new FakeClient();
        first.script.add(List.of(new ToolCall("c1", "Write",
                "{\"path\":\"a.txt\",\"content\":\"one\"}")));
        first.script.add(List.of());
        RecordingEvents firstEvents = new RecordingEvents();
        firstEvents.onApproval = approval -> approvals.preanswer(ApprovalBroker.Answer.session());
        new AgentLoop(CommonTools.registry(), ctx, gate, approvals, () -> false, sessionAllowed, "sys")
                .runTurn(history, conn(), firstEvents, first);
        assertEquals(1, firstEvents.approvals.size());

        FakeClient second = new FakeClient();
        second.script.add(List.of(new ToolCall("c2", "Write",
                "{\"path\":\"b.txt\",\"content\":\"two\"}")));
        second.script.add(List.of());
        RecordingEvents secondEvents = new RecordingEvents();
        new AgentLoop(CommonTools.registry(), ctx, gate, approvals, () -> false, sessionAllowed, "sys")
                .runTurn(history, conn(), secondEvents, second);
        assertTrue(secondEvents.approvals.isEmpty(), "session approval must not ask again next turn");
        assertEquals("two", Files.readString(workspace.resolve("b.txt")));
    }

    @Test
    void sanitizeHistoryRepairsMissingToolResults() {
        ToolCall call = new ToolCall("c1", "Bash", "{\"command\":\"ls\"}");
        List<Message> history = new ArrayList<>();
        history.add(Message.user("run"));
        history.add(Message.assistant("", List.of(call)));
        history.add(Message.user("next"));
        assertTrue(AgentLoop.sanitizeHistory(history));
        assertEquals(Message.Role.TOOL, history.get(2).role());
        assertEquals("c1", history.get(2).toolCallId());
        assertTrue(history.get(2).isError());
        assertEquals(Message.Role.USER, history.get(3).role());
    }

    @Test
    void sanitizeHistoryMatchesByOrderWhenIdsAreBlankOrMismatched() {
        ToolCall first = new ToolCall("", "Bash", "{\"command\":\"ls\"}");
        ToolCall second = new ToolCall("c2", "Read", "{\"path\":\"a.txt\"}");
        List<Message> history = new ArrayList<>();
        history.add(Message.user("run"));
        history.add(Message.assistant("", List.of(first, second)));
        history.add(Message.toolResult("other-id", "Bash", "one", false));
        history.add(Message.toolResult("", "Read", "two", false));
        history.add(Message.user("next"));

        assertTrue(AgentLoop.sanitizeHistory(history));
        assertEquals(5, history.size());
        Message assistant = history.get(1);
        assertEquals(2, assistant.calls().size());
        assertFalse(assistant.calls().get(0).id().isBlank());
        assertEquals(assistant.calls().get(0).id(), history.get(2).toolCallId());
        assertEquals("one", history.get(2).content());
        assertFalse(history.get(2).isError());
        assertEquals(assistant.calls().get(1).id(), history.get(3).toolCallId());
        assertEquals("two", history.get(3).content());
        assertEquals(Message.Role.USER, history.get(4).role());
        assertFalse(AgentLoop.sanitizeHistory(history), "a repaired history is already stable");
    }

    @Test
    void duplicateIdenticalCallsAreRefusedAfterTwo() {
        FakeClient client = new FakeClient();
        for (int i = 0; i < 3; i++) {
            client.script.add(List.of(new ToolCall("c" + i, "Write",
                    "{\"path\":\"d.txt\",\"content\":\"x\"}")));
        }
        client.script.add(List.of());
        List<Message> history = new ArrayList<>(List.of(Message.user("写三次")));
        loop(PermissionMode.YOLO, new ApprovalBroker()).runTurn(history, conn(), new RecordingEvents(), client);

        long duplicate = history.stream()
                .filter((m) -> m.role() == Message.Role.TOOL)
                .filter((m) -> m.content() != null && m.content().contains("duplicate_call"))
                .count();
        assertEquals(1, duplicate);
        assertEquals(4, client.calls);
    }

    @Test
    void echoSpamWithVaryingPurposeIsStillRefused() {
        FakeClient client = new FakeClient();
        for (int i = 0; i < 3; i++) {
            client.script.add(List.of(new ToolCall("c" + i, "Bash",
                    "{\"command\":\"echo same-probe\",\"purpose\":\"第" + i + "次\"}")));
        }
        client.script.add(List.of());
        List<Message> history = new ArrayList<>(List.of(Message.user("echo 三次")));
        loop(PermissionMode.YOLO, new ApprovalBroker()).runTurn(history, conn(), new RecordingEvents(), client);

        long duplicate = history.stream()
                .filter((m) -> m.role() == Message.Role.TOOL)
                .filter((m) -> m.content() != null && m.content().contains("duplicate_call"))
                .count();
        assertEquals(1, duplicate,
                "a pure echo command whose purpose changes every call must still hit the duplicate budget");
    }

    @Test
    void aLongTurnIsNotCutAtAnArbitraryStepCount() {
        ToolRegistry registry = new ToolRegistry().register(new Tool() {
            @Override public String name() { return "Noop"; }
            @Override public String description() { return "noop"; }
            @Override public JsonObject parametersSchema() { return new JsonObject(); }
            @Override public boolean mutates() { return false; }
            @Override public String execute(JsonObject args, ToolContext ctx) { return "ok"; }
        });
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        ModelClient client = (connection, messages, tools, handler) -> {
            int n = calls.getAndIncrement();
            handler.onTextDelta("ok");
            if (n < 45) {
                handler.onToolCall(new ToolCall("c" + n, "Noop", "{\"n\":" + n + "}"));
            }
            handler.onDone(1L, 1L);
        };
        List<Message> history = new ArrayList<>(List.of(Message.user("长任务")));
        String stop = new AgentLoop(registry, new DefaultToolContext(workspace, () -> false),
                new PermissionGate(PermissionMode.ASK, Set.of(), null, 0),
                new ApprovalBroker(), () -> false)
                .runTurn(history, conn(), new RecordingEvents(), client);
        assertEquals("stop", stop);
        assertEquals(46, calls.get());
        // The turn is never cut off; the only extra messages are the idle-loop
        // nudges (one per 15 read-only calls, so three across 45 calls).
        long reminders = history.stream()
                .filter(m -> m.role() == Message.Role.USER)
                .filter(m -> m.content() != null && m.content().contains("<system-reminder>"))
                .count();
        assertEquals(3, reminders);
        assertEquals(1 + 45 * 2 + 1 + 3, history.size());
    }

    @Test
    void bashSessionApprovalIsScopedToTheProgram() {
        ToolRegistry registry = new ToolRegistry().register(new Tool() {
            @Override public String name() { return "Bash"; }
            @Override public String description() { return "stub shell"; }
            @Override public JsonObject parametersSchema() { return new JsonObject(); }
            @Override public boolean mutates() { return true; }
            @Override public String execute(JsonObject args, ToolContext ctx) { return "ok"; }
        });
        PermissionGate gate = new PermissionGate(PermissionMode.ASK, Set.of(), null, 0);
        ApprovalBroker approvals = new ApprovalBroker();
        Set<String> sessionAllowed = new java.util.HashSet<>();
        List<Message> history = new ArrayList<>(List.of(Message.user("开始")));

        FakeClient first = new FakeClient();
        first.script.add(List.of(new ToolCall("c1", "Bash", "{\"command\":\"touch a.txt\"}")));
        first.script.add(List.of());
        RecordingEvents firstEvents = new RecordingEvents();
        firstEvents.onApproval = approval -> approvals.preanswer(ApprovalBroker.Answer.session());
        new AgentLoop(registry, new DefaultToolContext(workspace, () -> false), gate, approvals,
                () -> false, sessionAllowed, "sys")
                .runTurn(history, conn(), firstEvents, first);
        assertEquals(1, firstEvents.approvals.size());

        FakeClient sameProgram = new FakeClient();
        sameProgram.script.add(List.of(new ToolCall("c2", "Bash", "{\"command\":\"touch b.txt\"}")));
        sameProgram.script.add(List.of());
        RecordingEvents sameEvents = new RecordingEvents();
        new AgentLoop(registry, new DefaultToolContext(workspace, () -> false), gate, approvals,
                () -> false, sessionAllowed, "sys")
                .runTurn(history, conn(), sameEvents, sameProgram);
        assertTrue(sameEvents.approvals.isEmpty(), "approving touch covers another touch invocation");

        FakeClient otherProgram = new FakeClient();
        otherProgram.script.add(List.of(new ToolCall("c3", "Bash", "{\"command\":\"mkdir sub\"}")));
        otherProgram.script.add(List.of());
        RecordingEvents otherEvents = new RecordingEvents();
        otherEvents.onApproval = approval -> approvals.preanswer(ApprovalBroker.Answer.once());
        new AgentLoop(registry, new DefaultToolContext(workspace, () -> false), gate, approvals,
                () -> false, sessionAllowed, "sys")
                .runTurn(history, conn(), otherEvents, otherProgram);
        assertEquals(1, otherEvents.approvals.size(), "a different program must still ask");
    }

    /// Interpreters never get a session-level pass: answering SESSION to
    /// `python3 -c` must not approve the next `python3 -c` (and the card itself
    /// is marked not session-approvable).
    @Test
    void interpreterCommandsAlwaysAskEvenIfSessionWasApproved() {
        ToolRegistry registry = new ToolRegistry().register(new Tool() {
            @Override public String name() { return "Bash"; }
            @Override public String description() { return "stub shell"; }
            @Override public JsonObject parametersSchema() { return new JsonObject(); }
            @Override public boolean mutates() { return true; }
            @Override public String execute(JsonObject args, ToolContext ctx) { return "ok"; }
        });
        PermissionGate gate = new PermissionGate(PermissionMode.ASK, Set.of(), null, 0);
        ApprovalBroker approvals = new ApprovalBroker();
        Set<String> sessionAllowed = new java.util.HashSet<>();
        List<Message> history = new ArrayList<>(List.of(Message.user("开始")));

        FakeClient first = new FakeClient();
        first.script.add(List.of(new ToolCall("c1", "Bash", "{\"command\":\"python3 -c 'print(1)'\"}")));
        first.script.add(List.of());
        RecordingEvents firstEvents = new RecordingEvents();
        firstEvents.onApproval = approval -> {
            assertFalse(approval.sessionApprovable(), "interpreter card must not offer 本会话同意");
            approvals.preanswer(ApprovalBroker.Answer.session());
        };
        new AgentLoop(registry, new DefaultToolContext(workspace, () -> false), gate, approvals,
                () -> false, sessionAllowed, "sys")
                .runTurn(history, conn(), firstEvents, first);
        assertEquals(1, firstEvents.approvals.size());
        assertTrue(sessionAllowed.isEmpty(), "SESSION answer for an interpreter must not be remembered: " + sessionAllowed);

        FakeClient second = new FakeClient();
        second.script.add(List.of(new ToolCall("c2", "Bash", "{\"command\":\"python3 -c 'print(2)'\"}")));
        second.script.add(List.of());
        RecordingEvents secondEvents = new RecordingEvents();
        secondEvents.onApproval = approval -> approvals.preanswer(ApprovalBroker.Answer.once());
        new AgentLoop(registry, new DefaultToolContext(workspace, () -> false), gate, approvals,
                () -> false, sessionAllowed, "sys")
                .runTurn(history, conn(), secondEvents, second);
        assertEquals(1, secondEvents.approvals.size(), "the next interpreter call must ask again");
    }

    @Test
    void planModeBlocksMutatingToolsButAllowsPlanFileAndReadOnlyBash() throws IOException {
        SessionRuntime runtime = new SessionRuntime();
        runtime.setPlanMode(true);
        ToolContext ctx = new DefaultToolContext(workspace, () -> false, runtime);
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0);

        FakeClient client = new FakeClient();
        client.script.add(List.of(
                new ToolCall("c1", "Write", "{\"path\":\"blocked.txt\",\"content\":\"x\"}"),
                new ToolCall("c2", "Write", "{\"path\":\".rescue/plan.md\",\"content\":\"# plan\"}"),
                new ToolCall("c3", "Bash", "{\"command\":\"touch should-not-exist.txt\"}")
        ));
        client.script.add(List.of());
        RecordingEvents events = new RecordingEvents();
        List<Message> history = new ArrayList<>(List.of(Message.user("规划一下")));
        String stop = new AgentLoop(CommonTools.registry(), ctx, gate, new ApprovalBroker(),
                () -> false, new java.util.HashSet<>(), "sys")
                .runTurn(history, conn(), events, client);

        assertEquals("stop", stop);
        assertFalse(Files.exists(workspace.resolve("blocked.txt")));
        assertFalse(Files.exists(workspace.resolve("should-not-exist.txt")));
        assertTrue(Files.exists(workspace.resolve(".rescue/plan.md")));
        assertTrue(events.rejected.stream().anyMatch((r) -> r.startsWith("Write:") && r.contains("Plan 模式")));
        assertTrue(events.rejected.stream().anyMatch((r) -> r.startsWith("Bash:") && r.contains("Plan 模式")));
    }

    /// The old substring check let a path that merely *contained* `.rescue/plan`
    /// through while the writer normalised it to a different file — a traversal
    /// escaped the read-only plan mode. Only the resolved `.rescue/plan.md` may
    /// be written; the traversal and a look-alike path are refused.
    @Test
    void planModeRefusesPlanPathLookalikesAndTraversal() throws IOException {
        SessionRuntime runtime = new SessionRuntime();
        runtime.setPlanMode(true);
        ToolContext ctx = new DefaultToolContext(workspace, () -> false, runtime);
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0);
        Files.createDirectories(workspace.resolve(".rescue"));

        FakeClient client = new FakeClient();
        client.script.add(List.of(
                new ToolCall("c1", "Write",
                        "{\"path\":\".rescue/plan/../../src/Main.java\",\"content\":\"x\"}"),
                new ToolCall("c2", "Write",
                        "{\"path\":\".rescue/plan-notes.md\",\"content\":\"x\"}"),
                new ToolCall("c3", "Write",
                        "{\"path\":\"/tmp/elsewhere/.rescue/plan.md\",\"content\":\"x\"}"),
                new ToolCall("c4", "Write",
                        "{\"path\":\".rescue/plan.md\",\"content\":\"# plan\"}")
        ));
        client.script.add(List.of());
        RecordingEvents events = new RecordingEvents();
        List<Message> history = new ArrayList<>(List.of(Message.user("规划一下")));
        String stop = new AgentLoop(CommonTools.registry(), ctx, gate, new ApprovalBroker(),
                () -> false, new java.util.HashSet<>(), "sys")
                .runTurn(history, conn(), events, client);

        assertEquals("stop", stop);
        assertFalse(Files.exists(workspace.resolve("src/Main.java")), "traversal must not write");
        assertFalse(Files.exists(workspace.resolve(".rescue/plan-notes.md")));
        assertTrue(Files.exists(workspace.resolve(".rescue/plan.md")));
        assertTrue(events.rejected.stream().filter((r) -> r.startsWith("Write:")).count() >= 3,
                "three look-alike/traversal writes must be rejected: " + events.rejected);
    }

    /// Plan mode allows reading git history but not changing it: `status` is a
    /// read, `commit` is a mutation. The tool's static `mutates()` flag is true
    /// for both, so plan mode has to ask the per-action policy.
    @Test
    void planModeAllowsReadOnlyGitAndBlocksCommit() throws IOException {
        SessionRuntime runtime = new SessionRuntime();
        runtime.setPlanMode(true);
        ToolContext ctx = new DefaultToolContext(workspace, () -> false, runtime);
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0);

        FakeClient client = new FakeClient();
        client.script.add(List.of(
                new ToolCall("c1", "Git", "{\"action\":\"status\"}"),
                new ToolCall("c2", "Git", "{\"action\":\"commit\",\"message\":\"x\"}")
        ));
        client.script.add(List.of());
        RecordingEvents events = new RecordingEvents();
        List<Message> history = new ArrayList<>(List.of(Message.user("规划一下")));
        String stop = new AgentLoop(CommonTools.registry(), ctx, gate, new ApprovalBroker(),
                () -> false, new java.util.HashSet<>(), "sys")
                .runTurn(history, conn(), events, client);

        assertEquals("stop", stop);
        assertTrue(events.rejected.stream().anyMatch((r) -> r.startsWith("Git:") && r.contains("Plan 模式")),
                "commit must be rejected in plan mode: " + events.rejected);
        assertFalse(events.rejected.stream().anyMatch((r) -> r.contains("status")),
                "status is a read and must not be rejected: " + events.rejected);
    }

    @Test
    void fullAutoModeRefusesAskUserQuestion() {
        FakeClient client = new FakeClient();
        client.script.add(List.of(new ToolCall("c1", "AskUserQuestion",
                "{\"questions\":[{\"question\":\"pick?\",\"options\":[{\"label\":\"a\"}]}]}")));
        client.script.add(List.of());
        RecordingEvents events = new RecordingEvents();
        List<Message> history = new ArrayList<>(List.of(Message.user("做")));
        String stop = loop(PermissionMode.YOLO, new ApprovalBroker())
                .runTurn(history, conn(), events, client);
        assertEquals("stop", stop);
        assertTrue(events.rejected.stream().anyMatch((r) -> r.contains("AskUserQuestion")));
        assertTrue(history.stream().anyMatch((m) -> m.role() == Message.Role.TOOL
                && m.content() != null && m.content().contains("auto_mode")));
    }

    @Test
    void systemPromptIsSentButNotPersistedIntoHistory() {
        FakeClient client = new FakeClient();
        client.script.add(List.of());
        List<Message> history = new ArrayList<>(List.of(Message.user("你好")));
        new AgentLoop(CommonTools.registry(), new DefaultToolContext(workspace, () -> false),
                new PermissionGate(PermissionMode.ASK, Set.of(), null, 0),
                new ApprovalBroker(), () -> false, new java.util.HashSet<>(), "RESCUE-SYSTEM")
                .runTurn(history, conn(), new RecordingEvents(), client);
        assertEquals(2, client.lastMessages.size());
        assertEquals(Message.Role.SYSTEM, client.lastMessages.get(0).role());
        assertEquals("RESCUE-SYSTEM", client.lastMessages.get(0).content());
        assertEquals(2, history.size(), "the system message must not enter persisted history");
    }

    @Test
    void aTransientStreamFailureIsRetriedBeforeGivingUp() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        ModelClient client = (connection, messages, tools, handler) -> {
            if (calls.incrementAndGet() <= 2) {
                throw new IOException("java.net.ConnectException: connection refused");
            }
            handler.onTextDelta("ok");
            handler.onDone(1L, 1L);
        };
        List<Message> history = new ArrayList<>(List.of(Message.user("你好")));
        String stop = loop(PermissionMode.ASK, new ApprovalBroker())
                .runTurn(history, conn(), new RecordingEvents(), client);
        assertEquals("stop", stop);
        assertEquals(3, calls.get(), "two transport failures then a success");
        assertEquals(2, history.size());
    }

    @Test
    void aPersistentStreamFailureStopsAfterThreeRetries() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        ModelClient client = (connection, messages, tools, handler) -> {
            calls.incrementAndGet();
            throw new IOException("connection reset");
        };
        List<Message> history = new ArrayList<>(List.of(Message.user("你好")));
        String stop = loop(PermissionMode.ASK, new ApprovalBroker())
                .runTurn(history, conn(), new RecordingEvents(), client);
        assertEquals("error", stop);
        assertEquals(4, calls.get(), "one attempt plus three retries");
    }

    @Test
    void aRequestErrorIsNotRetried() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        ModelClient client = (connection, messages, tools, handler) -> {
            calls.incrementAndGet();
            throw new IOException("model endpoint answered HTTP 401: invalid key");
        };
        List<Message> history = new ArrayList<>(List.of(Message.user("你好")));
        String stop = loop(PermissionMode.ASK, new ApprovalBroker())
                .runTurn(history, conn(), new RecordingEvents(), client);
        assertEquals("error", stop);
        assertEquals(1, calls.get());
    }

    @Test
    void aFailureAfterTextWasStreamedIsNotRetried() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        ModelClient client = (connection, messages, tools, handler) -> {
            calls.incrementAndGet();
            handler.onTextDelta("partial");
            throw new IOException("connection reset");
        };
        List<Message> history = new ArrayList<>(List.of(Message.user("你好")));
        String stop = loop(PermissionMode.ASK, new ApprovalBroker())
                .runTurn(history, conn(), new RecordingEvents(), client);
        assertEquals("error", stop);
        assertEquals(1, calls.get(), "retrying would duplicate the streamed text");
    }

    /// A tool blocked on a pending question must not pin the turn thread when
    /// the turn is interrupted: AskUserQuestion drops its broker entry on
    /// InterruptedException and fails the call, and the loop's cancellation
    /// path releases every remaining pending approval/question.
    @Test
    void anInterruptedTurnReleasesPendingQuestions() throws Exception {
        SessionRuntime runtime = new SessionRuntime();
        ToolContext ctx = new DefaultToolContext(workspace, () -> false, runtime);
        ToolRegistry registry = new ToolRegistry();
        registry.register(new org.hdsl.rescue.tool.RuntimeTools.AskUserQuestionTool());
        FakeClient client = new FakeClient();
        client.script.add(List.of(new ToolCall("c1", "AskUserQuestion",
                "{\"questions\":[{\"question\":\"继续吗?\",\"options\":[{\"label\":\"继续\"},{\"label\":\"停止\"}]}]}")));
        client.script.add(List.of());

        Thread turn = new Thread(() -> new AgentLoop(registry, ctx,
                new PermissionGate(PermissionMode.ASK, Set.of(), null, 0),
                new ApprovalBroker(), () -> false)
                .runTurn(new ArrayList<>(List.of(Message.user("go"))), conn(), new RecordingEvents(), client));
        turn.start();
        // Wait until the question is pending, then interrupt the turn.
        for (int i = 0; i < 200 && runtime.questions().pendingId() == null; i++) {
            Thread.sleep(10);
        }
        assertNotNull(runtime.questions().pendingId(), "the tool should have registered a question");
        turn.interrupt();
        turn.join(10_000);
        assertFalse(turn.isAlive(), "the turn thread must not stay blocked on the question");
        assertNull(runtime.questions().pendingId(), "the pending question must be released");
    }

    /// The model asks for context compaction (the user said "you can compact
    /// now, keep X"): the tool only records the request, the loop calls the
    /// host's compactor at the next step boundary, and the following request is
    /// built from the compacted history — never mid tool round.
    @Test
    void theModelCanRequestCompactionAndItRunsAtTheStepBoundary() {
        SessionRuntime runtime = new SessionRuntime();
        List<Message> history = new ArrayList<>(List.of(Message.user("开始长任务")));
        List<SessionRuntime.CompactionRequest> requests = new ArrayList<>();
        List<Integer> historyAtCompaction = new ArrayList<>();
        runtime.setContextCompactor(request -> {
            requests.add(request);
            synchronized (history) {
                historyAtCompaction.add(history.size());
                history.clear();
                history.add(Message.user("[历史上下文压缩摘要]\n摘要"));
            }
        });
        FakeClient client = new FakeClient();
        client.script.add(List.of(new ToolCall("c1", "CompactContext",
                "{\"keep\":\"最终要提交到 host 的 web-shell 分支，不要加 AI 署名\","
                        + "\"handover\":\"正在改 SessionRuntime；下一步跑测试\"}")));
        client.script.add(List.of());

        ToolContext ctx = new DefaultToolContext(workspace, () -> false, runtime);
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0);
        String stop = new AgentLoop(CommonTools.registry(), ctx, gate, new ApprovalBroker(),
                () -> false, new java.util.HashSet<>(), "SYS")
                .runTurn(history, conn(), new RecordingEvents(), client);

        assertEquals("stop", stop);
        assertEquals(2, client.calls, "one tool round, then a text answer");
        assertEquals(1, requests.size());
        // Both halves reach the host: the instruction for the summariser and the
        // model's own words, which the host keeps verbatim.
        assertEquals("最终要提交到 host 的 web-shell 分支，不要加 AI 署名", requests.get(0).keep());
        assertEquals("正在改 SessionRuntime；下一步跑测试", requests.get(0).handover());
        // The compactor ran after the tool result was in history (3 messages:
        // user, assistant(tool_call), tool result), not in the middle of it.
        assertEquals(List.of(3), historyAtCompaction);
        // The second request was built from the compacted history: [system,
        // summary, ...] — the pre-compaction user turn is gone.
        assertEquals(Message.Role.SYSTEM, client.lastMessages.get(0).role());
        assertEquals("[历史上下文压缩摘要]\n摘要", client.lastMessages.get(1).content());
        assertTrue(client.lastMessages.stream().noneMatch(m -> "开始长任务".equals(m.content())));
        // The turn finished normally: the answer is appended to the compacted history.
        assertEquals(Message.Role.ASSISTANT, history.get(history.size() - 1).role());
    }

    /// A hand-over alone is enough: the model may write what it was doing
    /// without restating requirements for the summariser.
    @Test
    void aHandoverAloneIsAcceptedAndKeepIsOptional() throws Exception {
        SessionRuntime runtime = new SessionRuntime();
        runtime.setContextCompactor(request -> { });
        ToolCall call = new ToolCall("c1", "CompactContext", "{\"handover\":\"只写交接\"}");
        Tool tool = CommonTools.registry().find("CompactContext");
        assertNotNull(tool);
        tool.execute(com.google.gson.JsonParser.parseString(call.argumentsJson()).getAsJsonObject(),
                new DefaultToolContext(workspace, () -> false, runtime));
        // The tool only records the request; the loop drains it at a boundary.
        SessionRuntime.CompactionRequest request = runtime.takeContextCompaction();
        assertNotNull(request);
        assertEquals("只写交接", request.handover());
        assertTrue(request.keep() == null || request.keep().isBlank());
    }

    /// Neither field: refused with an explanation, and nothing is scheduled —
    /// an empty request would rewrite the history for no reason.
    @Test
    void aCompactionRequestWithNeitherFieldIsRefused() {
        SessionRuntime runtime = new SessionRuntime();
        runtime.setContextCompactor(request -> { });
        Tool tool = CommonTools.registry().find("CompactContext");
        assertNotNull(tool);
        try {
            tool.execute(new com.google.gson.JsonObject(),
                    new DefaultToolContext(workspace, () -> false, runtime));
            fail("expected the tool to refuse an empty request");
        } catch (Exception e) {
            assertTrue(e.getMessage() != null && e.getMessage().contains("handover"));
        }
        assertTrue(runtime.takeContextCompaction() == null);
    }

    /// Without a compactor the tool refuses instead of promising something the
    /// host will not do, and the turn carries on.
    @Test
    void compactionIsRefusedWhenTheHostHasNone() {
        SessionRuntime runtime = new SessionRuntime();
        List<Message> history = new ArrayList<>(List.of(Message.user("开始")));
        FakeClient client = new FakeClient();
        client.script.add(List.of(new ToolCall("c1", "CompactContext", "{\"keep\":\"x\"}")));
        client.script.add(List.of());
        RecordingEvents events = new RecordingEvents();
        String stop = new AgentLoop(CommonTools.registry(),
                new DefaultToolContext(workspace, () -> false, runtime),
                new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0),
                new ApprovalBroker(), () -> false, new java.util.HashSet<>(), "SYS")
                .runTurn(history, conn(), events, client);
        assertEquals("stop", stop);
        assertEquals(2, client.calls);
        assertTrue(history.stream().anyMatch(m -> m.role() == Message.Role.TOOL
                && m.content() != null && m.content().contains("not available")), history.toString());
    }

    /// 思考过程随助手消息一起保存在 history 里（供刷新/重开后审查），
    /// 并且实时事件照常发给前端。
    @Test
    void thinkingTextIsKeptOnTheAssistantMessageForReview() {
        FakeClient client = new FakeClient();
        client.thinking = "先看日志再决定";
        client.script.add(List.of());
        RecordingEvents events = new RecordingEvents();
        List<Message> history = new ArrayList<>(List.of(Message.user("查一下")));
        String stop = loop(PermissionMode.ASK, new ApprovalBroker())
                .runTurn(history, conn(), events, client);
        assertEquals("stop", stop);
        assertEquals(List.of("先看日志再决定"), events.thinking);
        Message assistant = history.get(history.size() - 1);
        assertEquals(Message.Role.ASSISTANT, assistant.role());
        assertEquals("先看日志再决定", assistant.thinking());
        // 思考只给人和审查看；下一次请求的输入消息里不带 thinking 的文本。
        assertTrue(client.lastMessages.stream().allMatch(m -> m.thinking() == null));
    }

    /// 没有思考增量的响应（非思考模型）thinking 为 null，不产生空字段。
    @Test
    void aResponseWithoutThinkingLeavesThinkingNull() {
        FakeClient client = new FakeClient();
        client.script.add(List.of());
        List<Message> history = new ArrayList<>(List.of(Message.user("你好")));
        loop(PermissionMode.ASK, new ApprovalBroker())
                .runTurn(history, conn(), new RecordingEvents(), client);
        assertNull(history.get(history.size() - 1).thinking());
    }

    /// A step with several read-only tool calls runs them concurrently, yet
    /// the tool results are appended to history in call order (so tool_call
    /// ids stay paired) and every call still reports its own active call id.
    @Test
    void parallelBashOnVirtualPoolAndForcedPlatformPoolBothPreserveOrder() {
        for (boolean forcePlatform : new boolean[] {false, true}) {
            VirtualThreadSupport.setForcePlatformForTests(forcePlatform);
            try {
                FakeClient client = new FakeClient();
                List<ToolCall> batch = new ArrayList<>();
                for (int i = 0; i < 6; i++) {
                    batch.add(new ToolCall("vt-" + forcePlatform + "-" + i, "Bash",
                            "{\"command\":\"sleep 0." + (10 + i) + "; echo marker-" + i + "\"}"));
                }
                client.script.add(batch);
                client.script.add(List.of());
                List<Message> history = new ArrayList<>(List.of(Message.user("parallel bash")));
                loop(PermissionMode.YOLO, new ApprovalBroker()).runTurn(history, conn(), new RecordingEvents(), client);
                for (int i = 0; i < 6; i++) {
                    assertTrue(history.get(2 + i).content().contains("marker-" + i),
                            "order preserved (forcePlatform=" + forcePlatform + "): " + history.get(2 + i).content());
                }
            } finally {
                VirtualThreadSupport.setForcePlatformForTests(false);
            }
        }
    }

    @Test
    void readOnlyCallsInOneStepRunInParallelAndKeepResultOrder() {
        java.util.concurrent.atomic.AtomicInteger active = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger peak = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.ConcurrentLinkedQueue<String> seenCallIds =
                new java.util.concurrent.ConcurrentLinkedQueue<>();
        ToolRegistry registry = new ToolRegistry();
        for (String name : List.of("EchoA", "EchoB", "EchoC")) {
            registry.register(new Tool() {
                @Override public String name() { return name; }
                @Override public String description() { return "test"; }
                @Override public JsonObject parametersSchema() { return new JsonObject(); }
                @Override public boolean mutates() { return false; }
                @Override public String execute(JsonObject args, ToolContext ctx) throws Exception {
                    int now = active.incrementAndGet();
                    peak.accumulateAndGet(now, Math::max);
                    if (ctx.activeCallId() != null) seenCallIds.add(name + "=" + ctx.activeCallId());
                    try {
                        Thread.sleep(180);
                    } finally {
                        active.decrementAndGet();
                    }
                    return name + "-done";
                }
            });
        }
        registry.register(new Tool() {
            @Override public String name() { return "Mutate"; }
            @Override public String description() { return "test"; }
            @Override public JsonObject parametersSchema() { return new JsonObject(); }
            @Override public boolean mutates() { return true; }
            @Override public String execute(JsonObject args, ToolContext ctx) { return "mutated"; }
        });
        FakeClient client = new FakeClient();
        client.script.add(List.of(
                new ToolCall("c1", "EchoA", "{}"),
                new ToolCall("c2", "EchoB", "{}"),
                new ToolCall("c3", "EchoC", "{}")));
        client.script.add(List.of());
        ToolContext ctx = new DefaultToolContext(workspace, () -> false);
        PermissionGate gate = new PermissionGate(PermissionMode.ASK, Set.of(), null, 0);
        List<Message> history = new ArrayList<>(List.of(Message.user("并行读")));
        String stop = new AgentLoop(registry, ctx, gate, new ApprovalBroker(), () -> false)
                .runTurn(history, conn(), new RecordingEvents(), client);

        assertEquals("stop", stop);
        assertEquals(2, client.calls);
        assertTrue(peak.get() >= 2, "read-only calls must run concurrently, peak=" + peak.get());
        // history: user, assistant(3 calls), tool c1, tool c2, tool c3, assistant(text)
        assertEquals(6, history.size());
        assertEquals("c1", history.get(2).toolCallId());
        assertEquals("EchoA-done", history.get(2).content());
        assertEquals("c2", history.get(3).toolCallId());
        assertEquals("EchoB-done", history.get(3).content());
        assertEquals("c3", history.get(4).toolCallId());
        assertEquals("EchoC-done", history.get(4).content());
        assertEquals(3, seenCallIds.size(), "each worker sees its own call id: " + seenCallIds);
        assertTrue(seenCallIds.contains("EchoA=c1") && seenCallIds.contains("EchoB=c2")
                && seenCallIds.contains("EchoC=c3"), seenCallIds.toString());
    }

    /// A mutating call breaks the parallel batch: it runs alone (and is never
    /// started before the earlier batch finished).
    @Test
    void aMutatingCallIsNeverLaunchedInParallelWithReadOnlyOnes() {
        java.util.concurrent.atomic.AtomicInteger active = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger peak = new java.util.concurrent.atomic.AtomicInteger();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool() {
            @Override public String name() { return "EchoA"; }
            @Override public String description() { return "test"; }
            @Override public JsonObject parametersSchema() { return new JsonObject(); }
            @Override public boolean mutates() { return false; }
            @Override public String execute(JsonObject args, ToolContext ctx) throws Exception {
                peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                Thread.sleep(120);
                active.decrementAndGet();
                return "a";
            }
        });
        registry.register(new Tool() {
            @Override public String name() { return "Mutate"; }
            @Override public String description() { return "test"; }
            @Override public JsonObject parametersSchema() { return new JsonObject(); }
            @Override public boolean mutates() { return true; }
            @Override public String execute(JsonObject args, ToolContext ctx) throws Exception {
                peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                Thread.sleep(120);
                active.decrementAndGet();
                return "m";
            }
        });
        FakeClient client = new FakeClient();
        client.script.add(List.of(
                new ToolCall("c1", "EchoA", "{}"),
                new ToolCall("c2", "Mutate", "{}")));
        client.script.add(List.of());
        ToolContext ctx = new DefaultToolContext(workspace, () -> false);
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0);
        List<Message> history = new ArrayList<>(List.of(Message.user("混合")));
        String stop = new AgentLoop(registry, ctx, gate, new ApprovalBroker(), () -> false)
                .runTurn(history, conn(), new RecordingEvents(), client);

        assertEquals("stop", stop);
        assertEquals(1, peak.get(), "a mutating call must run alone");
        assertEquals("m", history.get(3).content());
    }

    /// A sub-agent loop shares its parent's approval broker but must not reset
    /// it: the parent may be waiting on an approval card while the sub-agent
    /// starts (or two sub-agents run in parallel).
    @Test
    void aSubagentLoopDoesNotClearTheParentsPendingApprovals() {
        ApprovalBroker broker = new ApprovalBroker();
        Approval parentPending = new Approval("ap-parent",
                new ToolCall("c1", "Write", "{\"path\":\"a.txt\"}"), "写入文件", "edit", null);
        var future = broker.await(parentPending.approvalId(), parentPending);
        assertTrue(broker.hasPending());

        FakeClient client = new FakeClient();
        client.script.add(List.of());
        ToolContext ctx = new DefaultToolContext(workspace, () -> false);
        PermissionGate gate = new PermissionGate(PermissionMode.ASK, Set.of(), null, 0);
        List<Message> history = new ArrayList<>(List.of(Message.user("子任务")));
        String stop = new AgentLoop(CommonTools.registry(), ctx, gate, broker, () -> false,
                new java.util.HashSet<>(), "SYS", null, false)
                .runTurn(history, conn(), new RecordingEvents(), client);

        assertEquals("stop", stop);
        assertTrue(broker.hasPending(), "the parent's pending approval must survive the sub-agent start");
        assertEquals("ap-parent", broker.pendingApproval().approvalId());
        assertTrue(broker.resolve("ap-parent", ApprovalBroker.Answer.once()));
        assertEquals(Approval.Choice.ONCE, future.join().choice());
    }

    /// The paging-loop signature: the model re-reads overlapping ranges of an
    /// unchanged file with a different offset each time, so the exact call-key
    /// check never fires. The semantic range guard must refuse the fourth
    /// overlapping read while disjoint paging stays free.
    @Test
    void reReadingTheSameRangeWithNewOffsetsIsRefused() throws IOException {
        StringBuilder big = new StringBuilder();
        for (int i = 1; i <= 500; i++) {
            big.append("line ").append(i).append('\n');
        }
        Files.writeString(workspace.resolve("big.txt"), big.toString());
        FakeClient client = new FakeClient();
        int[] offsets = {1, 11, 21, 31, 401};
        for (int i = 0; i < offsets.length; i++) {
            client.script.add(List.of(new ToolCall("c" + i, "Read",
                    "{\"path\":\"big.txt\",\"offset\":" + offsets[i] + ",\"limit\":100}")));
        }
        client.script.add(List.of());
        List<Message> history = new ArrayList<>(List.of(Message.user("读大文件")));
        loop(PermissionMode.YOLO, new ApprovalBroker())
                .runTurn(history, conn(), new RecordingEvents(), client);

        List<Message> results = history.stream()
                .filter(m -> m.role() == Message.Role.TOOL).toList();
        assertEquals(5, results.size());
        assertFalse(results.get(2).content().contains("duplicate_read"));
        assertTrue(results.get(3).content().contains("duplicate_read"),
                "the fourth overlapping read must be refused: " + results.get(3).content());
        assertFalse(results.get(4).content().contains("duplicate"),
                "a disjoint range is fresh information, not a loop");
    }

    /// After a successful edit the file's fingerprint changes, so re-reading
    /// the same range is legitimate again — the guard must start fresh.
    @Test
    void reReadingAfterAnEditIsAllowedAgain() throws IOException {
        StringBuilder big = new StringBuilder();
        for (int i = 1; i <= 500; i++) {
            big.append("line ").append(i).append('\n');
        }
        Files.writeString(workspace.resolve("big.txt"), big.toString());
        FakeClient client = new FakeClient();
        for (int i = 0; i < 3; i++) {
            client.script.add(List.of(new ToolCall("r" + i, "Read",
                    "{\"path\":\"big.txt\",\"offset\":1,\"limit\":100}")));
        }
        client.script.add(List.of(new ToolCall("w1", "Write",
                "{\"path\":\"big.txt\",\"content\":\"rewritten\"}")));
        client.script.add(List.of(new ToolCall("r3", "Read",
                "{\"path\":\"big.txt\",\"offset\":1,\"limit\":100}")));
        client.script.add(List.of());
        List<Message> history = new ArrayList<>(List.of(Message.user("改完再读")));
        loop(PermissionMode.YOLO, new ApprovalBroker())
                .runTurn(history, conn(), new RecordingEvents(), client);

        List<Message> results = history.stream()
                .filter(m -> m.role() == Message.Role.TOOL).toList();
        assertEquals(5, results.size());
        assertTrue(results.stream().noneMatch(m -> m.content().contains("duplicate")),
                "three identical reads are within the repeat budget, and the edit resets the ranges");
        assertTrue(results.get(4).content().contains("rewritten"));
    }

    /// The echo-banner dodge: the same read-only command wrapped in a
    /// differently-worded `echo "step N"` still counts as the same call.
    @Test
    void bashCommandsDifferingOnlyInEchoBannersAreDuplicates() {
        ToolRegistry registry = new ToolRegistry().register(new Tool() {
            @Override public String name() { return "Bash"; }
            @Override public String description() { return "stub shell"; }
            @Override public JsonObject parametersSchema() { return new JsonObject(); }
            @Override public boolean mutates() { return true; }
            @Override public String execute(JsonObject args, ToolContext ctx) { return "ok"; }
        });
        FakeClient client = new FakeClient();
        for (int i = 0; i < 3; i++) {
            client.script.add(List.of(new ToolCall("c" + i, "Bash",
                    "{\"command\":\"echo step-" + i + "; ls -la /data\"}")));
        }
        client.script.add(List.of());
        ToolContext ctx = new DefaultToolContext(workspace, () -> false);
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0);
        List<Message> history = new ArrayList<>(List.of(Message.user("查目录")));
        new AgentLoop(registry, ctx, gate, new ApprovalBroker(), () -> false)
                .runTurn(history, conn(), new RecordingEvents(), client);

        long duplicate = history.stream()
                .filter(m -> m.role() == Message.Role.TOOL)
                .filter(m -> m.content() != null && m.content().contains("duplicate_call"))
                .count();
        assertEquals(1, duplicate, "the third banner-only variant must be refused");
    }

    /// The banner-stripped key must not keep the separator the stripped
    /// segment left behind: `echo x; grep y` and a bare `grep y` are the same
    /// query, so their keys collide and the third occurrence is refused.
    @Test
    void aBareCommandAndItsEchoWrappedVariantAreDuplicates() {
        ToolRegistry registry = new ToolRegistry().register(new Tool() {
            @Override public String name() { return "Bash"; }
            @Override public String description() { return "stub shell"; }
            @Override public JsonObject parametersSchema() { return new JsonObject(); }
            @Override public boolean mutates() { return true; }
            @Override public String execute(JsonObject args, ToolContext ctx) { return "ok"; }
        });
        FakeClient client = new FakeClient();
        client.script.add(List.of(new ToolCall("c0", "Bash",
                "{\"command\":\"grep foo /data/sessions\"}")));
        client.script.add(List.of(new ToolCall("c1", "Bash",
                "{\"command\":\"echo step-1; grep foo /data/sessions\"}")));
        client.script.add(List.of(new ToolCall("c2", "Bash",
                "{\"command\":\"echo another banner; grep foo /data/sessions\"}")));
        client.script.add(List.of());
        ToolContext ctx = new DefaultToolContext(workspace, () -> false);
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0);
        List<Message> history = new ArrayList<>(List.of(Message.user("同一查询")));
        new AgentLoop(registry, ctx, gate, new ApprovalBroker(), () -> false)
                .runTurn(history, conn(), new RecordingEvents(), client);

        long duplicate = history.stream()
                .filter(m -> m.role() == Message.Role.TOOL)
                .filter(m -> m.content() != null && m.content().contains("duplicate_call"))
                .count();
        assertEquals(1, duplicate, "the echo-wrapped variants must collide with the bare command");
    }

    /// Fifteen consecutive read-only calls with no mutation inject exactly one
    /// system-reminder at the next step boundary; a successful write resets
    /// the streak so normal investigate-then-edit work is never nudged.
    @Test
    void aReadOnlyStreakInjectsAReminderAndAWritingTurnStaysQuiet() throws IOException {
        Files.writeString(workspace.resolve("note.txt"), "内容");
        FakeClient client = new FakeClient();
        for (int i = 0; i < 15; i++) {
            client.script.add(List.of(new ToolCall("g" + i, "Glob", "{\"pattern\":\"*.txt\"}")));
        }
        client.script.add(List.of());
        RecordingEvents events = new RecordingEvents();
        List<Message> history = new ArrayList<>(List.of(Message.user("一直只读")));
        loop(PermissionMode.YOLO, new ApprovalBroker()).runTurn(history, conn(), events, client);

        List<Message> reminders = history.stream()
                .filter(m -> m.role() == Message.Role.USER)
                .filter(m -> m.content() != null && m.content().contains("<system-reminder>"))
                .toList();
        assertEquals(1, reminders.size(), "one nudge after 15 read-only calls");
        assertTrue(reminders.get(0).content().contains("15"));

        FakeClient writer = new FakeClient();
        for (int i = 0; i < 14; i++) {
            writer.script.add(List.of(new ToolCall("h" + i, "Glob", "{\"pattern\":\"*.txt\"}")));
        }
        writer.script.add(List.of(new ToolCall("w1", "Write",
                "{\"path\":\"out.txt\",\"content\":\"done\"}")));
        writer.script.add(List.of());
        List<Message> history2 = new ArrayList<>(List.of(Message.user("查完就写")));
        loop(PermissionMode.YOLO, new ApprovalBroker())
                .runTurn(history2, conn(), new RecordingEvents(), writer);
        assertTrue(history2.stream().noneMatch(m -> m.role() == Message.Role.USER
                        && m.content() != null && m.content().contains("<system-reminder>")),
                "a productive turn must not be nudged");
    }

    /// Ten consecutive tool-calling steps with neither thinking nor text inject
    /// one narration reminder at the next step boundary.
    @Test
    void silentToolStepsTriggerANarrationReminder() {
        ToolRegistry registry = new ToolRegistry().register(new Tool() {
            @Override public String name() { return "Noop"; }
            @Override public String description() { return "noop"; }
            @Override public JsonObject parametersSchema() { return new JsonObject(); }
            @Override public boolean mutates() { return true; }
            @Override public String execute(JsonObject args, ToolContext ctx) { return "ok"; }
        });
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        ModelClient client = (connection, messages, tools, handler) -> {
            int n = calls.getAndIncrement();
            if (n < 11) {
                handler.onToolCall(new ToolCall("c" + n, "Noop", "{\"n\":" + n + "}"));
            }
            handler.onDone(1L, 1L);
        };
        List<Message> history = new ArrayList<>(List.of(Message.user("静默工作")));
        new AgentLoop(registry, new DefaultToolContext(workspace, () -> false),
                new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0),
                new ApprovalBroker(), () -> false)
                .runTurn(history, conn(), new RecordingEvents(), client);

        long reminders = history.stream()
                .filter(m -> m.role() == Message.Role.USER)
                .filter(m -> m.content() != null && m.content().contains("没有输出任何思考或文字说明"))
                .count();
        assertEquals(1, reminders, "one narration reminder after 10 silent tool steps");
    }

    /// 思考档位被端点拒绝（400）时不静默丢掉思考：降级到 medium 重试一次。
    @Test
    void rejectedThinkingLevelDowngradesToMediumAndRetries() {
        java.util.List<String> levelsSeen = new ArrayList<>();
        ModelClient client = (connection, messages, tools, handler) -> {
            levelsSeen.add(connection.level());
            if (!"medium".equals(connection.level())) {
                throw new org.hdsl.rescue.model.ModelHttpException(400,
                        "unsupported reasoning_effort", null);
            }
            handler.onTextDelta("ok");
            handler.onDone(10L, 5L);
        };
        ModelConnection conn = new ModelConnection("openai", "https://example.invalid", null,
                "test", "xhigh", null);
        List<Message> history = new ArrayList<>(List.of(Message.user("你好")));
        String stop = loop(PermissionMode.YOLO, new ApprovalBroker())
                .runTurn(history, conn, new RecordingEvents(), client);
        assertEquals("stop", stop);
        assertEquals(List.of("xhigh", "medium"), levelsSeen);
    }

    @Test
    void modelStreamIsClosedByCancellationAndPartialOutputIsKept() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger cancelCalls = new java.util.concurrent.atomic.AtomicInteger();
        ModelClient client = new ModelClient() {
            @Override
            public void streamChat(ModelConnection connection, List<Message> messages,
                                   List<Tool> tools, StreamHandler handler) {
                handler.onThinkingDelta("部分思考");
                handler.onTextDelta("部分正文");
                entered.countDown();
                while (true) {
                    try {
                        release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                        return;
                    } catch (InterruptedException ignored) {
                        // Simulate a blocking client that ignores thread interrupts.
                    }
                }
            }

            @Override
            public void cancelCurrent() {
                cancelCalls.incrementAndGet();
                release.countDown();
            }
        };
        ToolContext ctx = new DefaultToolContext(workspace, cancelled::get);
        AgentLoop loop = new AgentLoop(CommonTools.registry(), ctx,
                new PermissionGate(PermissionMode.ASK, Set.of(), null, 0),
                new ApprovalBroker(), cancelled::get);
        List<Message> history = new ArrayList<>(List.of(Message.user("开始")));
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            java.util.concurrent.Future<String> result = pool.submit(
                    () -> loop.runTurn(history, conn(), new RecordingEvents(), client));
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            cancelled.set(true);
            assertEquals("cancelled", result.get(2, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(cancelCalls.get() > 0);
            assertEquals(1, history.stream().filter(m -> m.role() == Message.Role.ASSISTANT).count());
            assertEquals("部分正文", history.get(history.size() - 1).content());
            assertEquals("部分思考", history.get(history.size() - 1).thinking());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void blockingSerialToolDoesNotHoldTurnPastCancellation() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Tool slow = new Tool() {
            @Override public String name() { return "SlowTool"; }
            @Override public String description() { return "ignores interrupt"; }
            @Override public JsonObject parametersSchema() { return new JsonObject(); }
            @Override public boolean mutates() { return false; }
            @Override public String execute(JsonObject args, ToolContext ctx) {
                entered.countDown();
                while (true) {
                    try {
                        release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                        return "late";
                    } catch (InterruptedException ignored) {
                    }
                }
            }
        };
        ModelClient client = (connection, messages, tools, handler) -> {
            handler.onToolCall(new ToolCall("slow-1", "SlowTool", "{}"));
            handler.onDone(1L, 1L);
        };
        ToolRegistry registry = new ToolRegistry().register(slow);
        DefaultToolContext ctx = new DefaultToolContext(workspace, cancelled::get);
        AgentLoop loop = new AgentLoop(registry, ctx,
                new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0),
                new ApprovalBroker(), cancelled::get);
        List<Message> history = new ArrayList<>(List.of(Message.user("运行")));
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            java.util.concurrent.Future<String> result = pool.submit(
                    () -> loop.runTurn(history, conn(), new RecordingEvents(), client));
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            long start = System.nanoTime();
            cancelled.set(true);
            assertEquals("cancelled", result.get(2, java.util.concurrent.TimeUnit.SECONDS));
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertTrue(elapsedMs < 1500, "turn waited for tool: " + elapsedMs + "ms");
            assertFalse(AgentLoop.sanitizeHistory(history), "tool call must keep a matching tool result");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }
}
