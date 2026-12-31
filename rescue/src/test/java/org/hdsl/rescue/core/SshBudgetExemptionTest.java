package org.hdsl.rescue.core;

import org.junit.jupiter.api.Test;
import com.google.gson.JsonObject;
import org.hdsl.rescue.tool.SshSessionTool;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class SshBudgetExemptionTest {
    @Test
    void sshSessionIsExemptFromDuplicateBudgetAndOtherToolsStillGuarded() {
        assertTrue(AgentLoop.duplicateBudget("SshSession") > 1000, "SshSession must not hit the 2-call duplicate budget");
        assertEquals(2, AgentLoop.duplicateBudget("Bash"), "Bash keeps default repeat guard");
        assertTrue(AgentLoop.duplicateBudget("TaskOutput") >= 20, "TaskOutput keeps polling budget");
        assertTrue(AgentLoop.duplicateBudget("WaitFor") >= 20, "WaitFor is a legitimate repeated long-task wait");
    }

    @Test
    void differentSshCardsCanShareABatchButOneCardStaysOrdered() {
        assertNull(AgentLoop.sshBatchCard(new ToolCall("r", "Read", "{\"path\":\"x\"}")));
        assertEquals("sshs-a", AgentLoop.sshBatchCard(new ToolCall("a", "SshSession",
                "{\"action\":\"exec\",\"sessionId\":\"sshs-a\",\"command\":\"sleep 1\"}")));
        assertEquals("sshs-b", AgentLoop.sshBatchCard(new ToolCall("b", "SshSession",
                "{\"action\":\"read\",\"sessionId\":\"sshs-b\"}")));
        assertNull(AgentLoop.sshBatchCard(new ToolCall("l", "SshSession", "{\"action\":\"list\"}")));
    }

    @Test
    void crossCardExecRunsConcurrentlyWhileSameCardStaysSerial() throws Exception {
        var active = new java.util.concurrent.atomic.AtomicInteger();
        var maxActive = new java.util.concurrent.atomic.AtomicInteger();
        var sameCardActive = new java.util.concurrent.atomic.AtomicInteger();
        var maxSameCard = new java.util.concurrent.atomic.AtomicInteger();
        SshSessionBridge bridge = new SshSessionBridge() {
            @Override public String listForModel() { return "[]"; }
            @Override public String connectForModel(JsonObject a) { return "{}"; }
            @Override public String exec(String s, String c, long t) {
                int now = active.incrementAndGet();
                maxActive.accumulateAndGet(now, Math::max);
                int same = "sshs-a".equals(s) ? sameCardActive.incrementAndGet() : 0;
                if (same > 0) maxSameCard.accumulateAndGet(same, Math::max);
                try { Thread.sleep(350); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                if (same > 0) sameCardActive.decrementAndGet();
                active.decrementAndGet();
                return "{\"output\":\"" + c + "\"}";
            }
            @Override public String read(String s, int m) { return "{}"; }
            @Override public String send(String s, String i) { return "{}"; }
            @Override public String interrupt(String s) { return "{}"; }
            @Override public String disconnectByModel(String s, String r) { return "{}"; }
        };
        ToolRegistry registry = new ToolRegistry().register(new SshSessionTool(bridge));
        DefaultToolContext ctx = new DefaultToolContext(java.nio.file.Files.createTempDirectory("ssh-loop"), () -> false);
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, java.util.Set.of(), null, 0);
        AgentLoop loop = new AgentLoop(registry, ctx, gate, new ApprovalBroker(), () -> false);
        List<Message> history = new ArrayList<>(List.of(Message.user("test")));
        ScriptedClient client = new ScriptedClient(List.of(
                new ToolCall("a1", "SshSession", "{\"action\":\"exec\",\"sessionId\":\"sshs-a\",\"command\":\"echo A1\"}"),
                new ToolCall("b1", "SshSession", "{\"action\":\"exec\",\"sessionId\":\"sshs-b\",\"command\":\"echo B1\"}"),
                new ToolCall("a2", "SshSession", "{\"action\":\"exec\",\"sessionId\":\"sshs-a\",\"command\":\"echo A2\"}")));
        loop.runTurn(history, new ModelConnection("openai", "https://example.invalid", null, "test"), new NoopEvents(), client);
        assertTrue(maxActive.get() >= 2, "different cards must execute concurrently");
        assertEquals(1, maxSameCard.get(), "same card must never run overlapping commands");
    }

    private static final class ScriptedClient implements ModelClient {
        private final List<ToolCall> calls;
        private int step;
        ScriptedClient(List<ToolCall> calls) { this.calls = calls; }
        @Override public void streamChat(ModelConnection c, List<Message> m, List<Tool> t, StreamHandler h) {
            if (step++ == 0) for (ToolCall call : calls) h.onToolCall(call);
            h.onDone(1L, 1L);
        }
    }

    private static final class NoopEvents implements LoopEvents {
        @Override public void assistantText(String d) {}
        @Override public void thinkingText(String d) {}
        @Override public void toolCallRequested(ToolCall c) {}
        @Override public void approvalRequested(Approval a) {}
        @Override public void toolExecuted(String id, String n, String r, boolean e) {}
        @Override public void toolRejected(String id, String n, String r) {}
        @Override public void turnFinished(Long i, Long o, String r) {}
        @Override public void error(String m) {}
    }
}
