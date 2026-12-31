/*
 * HDSL Rescue — regression tests for Agent UX/permission review findings.
 */
package org.hdsl.rescue.core;

import com.google.gson.JsonObject;
import org.hdsl.rescue.tool.CommonTools;
import org.hdsl.rescue.tool.RunCommandTool;
import org.hdsl.rescue.tool.RuntimeTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ReviewRegressionTest {

    @TempDir
    Path workspace;

    @Test
    void scriptScopeIsContentSpecificAndNeverSessionApprovable() {
        JsonObject s1 = new JsonObject();
        s1.addProperty("script", "printf one\n");
        JsonObject s2 = new JsonObject();
        s2.addProperty("script", "python3 arbitrary.py\n");

        String k1 = ShellPolicy.scopeKey("Bash", s1);
        String k2 = ShellPolicy.scopeKey("Bash", s2);
        assertNotEquals(k1, k2, "two different scripts must not share a session bucket");
        assertTrue(k1.startsWith("Bash:script:"));
        assertFalse(ShellPolicy.sessionApprovalAllowed("Bash", s1));
        assertFalse(ShellPolicy.sessionApprovalAllowed("Bash", s2));

        JsonObject both = new JsonObject();
        both.addProperty("command", "pwd");
        both.addProperty("script", "echo write > file");
        assertFalse(ShellPolicy.isValidBashArguments(both));
        assertEquals("Bash:invalid", ShellPolicy.scopeKey("Bash", both));
        assertFalse(ShellPolicy.sessionApprovalAllowed("Bash", both));
        assertNull(PermissionRules.ruleForAlwaysAllow(new RunCommandTool(), both));
    }

    @Test
    void gateAndPlanUseSameScriptSemantics() {
        Tool bash = CommonTools.registry().find("Bash");
        PermissionGate gate = new PermissionGate(PermissionMode.ASK, Set.of(), null, 0, workspace, false);
        JsonObject writeScript = new JsonObject();
        writeScript.addProperty("script", "printf x > output.txt\n");
        assertEquals(Decision.ASK, gate.decide(bash, writeScript));
        assertFalse(ShellPolicy.isReadOnlyCommand(ShellPolicy.bashCommand(writeScript)));

        JsonObject readScript = new JsonObject();
        readScript.addProperty("script", "ls -la\n");
        assertEquals(Decision.ALLOW, gate.decide(bash, readScript),
                "a genuinely read-only script runs without approval in ASK mode");
    }

    @Test
    void alwaysAllowRuleMatchesTheExactCommandJustApproved() throws Exception {
        PermissionRules rules = new PermissionRules(workspace.resolve("rules.json"));
        JsonObject args = new JsonObject();
        args.addProperty("command", "./gradlew test");
        String pattern = PermissionRules.ruleForAlwaysAllow(new RunCommandTool(), args);
        assertNotNull(pattern);
        assertTrue(PermissionRules.matches(pattern, "Bash", args),
                "generated always-allow rule must match the command it came from");
        rules.add("allow", pattern, "test");
        PermissionGate gated = new PermissionGate(PermissionMode.ASK, Set.of(), null, 0, workspace, false);
        gated.setPermissionRules(rules);
        assertEquals(Decision.ALLOW, gated.decide(CommonTools.registry().find("Bash"), args));
    }

    @Test
    void shortFileReadDoesNotMasqueradeAs400ReadLines() throws Exception {
        Path shortFile = workspace.resolve("short.txt");
        Files.writeString(shortFile, "a\nb\nc\n");
        FakeClient client = new FakeClient();
        for (int i = 0; i < 5; i++) {
            // Different offsets within the 3-line file; old code assumed 1-400 each time.
            client.script.add(List.of(new ToolCall("c" + i, "Read",
                    "{\"path\":\"short.txt\",\"offset\":" + (i % 3 + 1) + ",\"limit\":400}")));
        }
        client.script.add(List.of());
        ToolRegistry registry = CommonTools.registry();
        SessionRuntime runtime = new SessionRuntime();
        DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false, runtime);
        List<Message> history = new ArrayList<>(List.of(Message.user("读小文件")));
        new AgentLoop(registry, ctx, new PermissionGate(PermissionMode.YOLO, Set.of(), null, 0),
                new ApprovalBroker(), () -> false).runTurn(history,
                new ModelConnection("openai", "https://example.invalid", null, "m"), quietEvents(), client);

        long duplicateErrors = history.stream().filter(m -> m.role() == Message.Role.TOOL)
                .filter(m -> m.content() != null && m.content().contains("duplicate_read")).count();
        assertEquals(0, duplicateErrors, "small-file reads must be deduped by actual returned lines");
    }

    @Test
    void backgroundTaskLogPreservesFinalErrorBeyondHeadBuffer() throws Exception {
        SessionRuntime runtime = new SessionRuntime();
        DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false, runtime);
        BackgroundTasks tasks = runtime.tasks();
        BackgroundTasks.Task task = tasks.start(
                "python3 -c \"import sys; sys.stdout.write('x'*300000 + 'FINAL_TAIL_SENTINEL\\n')\"",
                workspace, 30, ctx);
        long deadline = System.currentTimeMillis() + 10_000;
        while ("running".equals(task.status) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertEquals("done", task.status);
        assertNotNull(task.outputFile);
        assertTrue(Files.exists(task.outputFile), "full background log must exist");
        String full = Files.readString(task.outputFile);
        assertTrue(full.contains("FINAL_TAIL_SENTINEL"), "tail marker must survive past 240K head cap");

        JsonObject args = new JsonObject();
        args.addProperty("task_id", task.id);
        String out = new RuntimeTools.TaskOutputTool().execute(args, ctx);
        assertTrue(out.contains("FINAL_TAIL_SENTINEL"), "TaskOutput must include final tail: " + out);
        assertTrue(out.contains("outputFile"));
    }

    private static LoopEvents quietEvents() {
        return new LoopEvents() {
            @Override public void assistantText(String delta) { }
            @Override public void thinkingText(String delta) { }
            @Override public void toolCallRequested(ToolCall call) { }
            @Override public void approvalRequested(Approval approval) { }
            @Override public void toolExecuted(String id, String name, String result, boolean isError) { }
            @Override public void toolRejected(String id, String name, String reason) { }
            @Override public void turnFinished(Long inputTokens, Long outputTokens, String stopReason) { }
            @Override public void error(String message) { }
        };
    }

    private static final class FakeClient implements ModelClient {
        final Queue<List<ToolCall>> script = new java.util.ArrayDeque<>();
        @Override public void streamChat(ModelConnection connection, List<Message> messages,
                                         List<Tool> tools, StreamHandler handler) {
            List<ToolCall> turn = script.poll();
            if (turn != null) for (ToolCall c : turn) handler.onToolCall(c);
            handler.onDone(1L, 1L);
        }
    }

    @Test
    void commandSessionApprovalNeverCoversLaterScripts() {
        FakeClient client = new FakeClient();
        // Use a harmless non-interpreter command for session approval, then two different scripts.
        client.script.add(List.of(new ToolCall("a1", "Bash", "{\"command\":\"touch session-marker\"}")));
        client.script.add(List.of(new ToolCall("s1", "Bash", "{\"script\":\"ls > s1.txt\"}")));
        client.script.add(List.of(new ToolCall("s2", "Bash", "{\"script\":\"ls > s2.txt\"}")));
        client.script.add(List.of());
        ToolRegistry registry = new ToolRegistry().register(CommonTools.registry().find("Bash"));
        DefaultToolContext ctx = new DefaultToolContext(workspace, () -> false);
        ApprovalBroker broker = new ApprovalBroker();
        List<String> approvalIds = new ArrayList<>();
        LoopEvents events = new LoopEvents() {
            @Override public void assistantText(String delta) { }
            @Override public void thinkingText(String delta) { }
            @Override public void toolCallRequested(ToolCall call) { }
            @Override public void approvalRequested(Approval a) {
                approvalIds.add(a.approvalId());
                broker.preanswer(approvalIds.size() == 1
                        ? ApprovalBroker.Answer.session() : ApprovalBroker.Answer.reject("script must still ask"));
            }
            @Override public void toolExecuted(String id, String name, String result, boolean isError) { }
            @Override public void toolRejected(String id, String name, String reason) { }
            @Override public void turnFinished(Long i, Long o, String r) { }
            @Override public void error(String m) { }
        };
        List<Message> history = new ArrayList<>(List.of(Message.user("test")));
        new AgentLoop(registry, ctx, new PermissionGate(PermissionMode.ASK, Set.of(), null, 0),
                broker, () -> false, new java.util.HashSet<>(), null).runTurn(history,
                new ModelConnection("openai", "https://example.invalid", null, "m"), events, client);
        assertEquals(3, approvalIds.size(), "script calls must each ask, even after command SESSION approval");
        assertFalse(Files.exists(workspace.resolve("s1.txt")));
    }
}
