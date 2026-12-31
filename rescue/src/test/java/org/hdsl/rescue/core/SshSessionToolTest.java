/*
 * HDSL Rescue — SshSession permission, forced disconnect approval and secret redaction tests.
 */
package org.hdsl.rescue.core;

import com.google.gson.JsonObject;
import org.hdsl.rescue.tool.SshSessionTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SshSessionToolTest {

    @TempDir
    Path workspace;

    @Test
    void disconnectForcesHumanApprovalEvenInYoloWithAllowRules() throws Exception {
        PermissionRules rules = new PermissionRules(null);
        rules.add("allow", "SshSession", null);
        Tool tool = new SshSessionTool(stubBridge());
        PermissionGate gate = new PermissionGate(PermissionMode.YOLO, java.util.Set.of(), null, 0, workspace, false);
        gate.setPermissionRules(rules);

        JsonObject disc = new JsonObject();
        disc.addProperty("action", "disconnect");
        disc.addProperty("sessionId", "sshs-1");
        assertEquals(Decision.ASK, gate.decide(tool, disc), "disconnect must force ASK even in YOLO with allow rule");
        assertFalse(PermissionRules.matches(PermissionRules.ruleForAlwaysAllow(tool, disc) == null ? "Bash(noop)" : PermissionRules.ruleForAlwaysAllow(tool, disc), "SshSession", disc));

        // YOLO loop with preanswer SESSION must NOT be downgraded into free disconnect.
        List<String> results = new ArrayList<>();
        final boolean[] sawSessionApprovable = {true};
        ApprovalBroker broker = new ApprovalBroker();
        LoopEvents events = new LoopEvents() {
            @Override public void assistantText(String delta) {}
            @Override public void thinkingText(String delta) {}
            @Override public void toolCallRequested(ToolCall call) {}
            @Override public void approvalRequested(Approval a) {
                assertFalse(a.sessionApprovable(), "disconnect must not offer 'approve for session'");
                broker.preanswer(ApprovalBroker.Answer.reject("human said no to disconnect"));
            }
            @Override public void toolExecuted(String id, String name, String r, boolean err) { results.add(r); }
            @Override public void toolRejected(String id, String name, String r) { results.add("rejected:" + r); }
            @Override public void turnFinished(Long i, Long o, String s) {}
            @Override public void error(String m) {}
        };
        List<Message> history = new ArrayList<>();
        history.add(Message.user("帮我断开"));
        ModelClient client = new ModelClient() {
            int step;
            @Override public void streamChat(ModelConnection c, List<Message> m, List<Tool> t, StreamHandler h) {
                if (step++ == 0) {
                    h.onToolCall(new ToolCall("d1", "SshSession", "{\"action\":\"disconnect\",\"sessionId\":\"sshs-1\"}"));
                }
                h.onDone(1L, 1L);
            }
        };
        ToolRegistry reg = new ToolRegistry().register(tool);
        String stop = new AgentLoop(reg, new DefaultToolContext(workspace, () -> false), gate, broker, () -> false)
                .runTurn(history, new ModelConnection("openai", "https://x.invalid", null, "m"), events, client);
        assertEquals("stop", stop);
        assertTrue(results.isEmpty() || results.stream().noneMatch(r -> r.contains("\"closed\":true")),
                "disconnect rejected by human must not close the connection: " + results);
    }

    @Test
    void passwordsAreRedactedInHistoryEventsAndApprovalsButReachExecutor() {
        final String[] receivedPassword = new String[1];
        SshSessionBridge bridge = new SshSessionBridge() {
            @Override public String listForModel() { return "{}"; }
            @Override public String connectForModel(JsonObject args) {
                receivedPassword[0] = args.get("password").getAsString();
                return "{\"connected\":true,\"sessionId\":\"sshs-ok\",\"cardVisible\":true}";
            }
            @Override public String exec(String s, String c, long t) { return "{}"; }
            @Override public String read(String s, int m) { return "{}"; }
            @Override public String send(String s, String i) { return "{}"; }
            @Override public String interrupt(String s) { return "{}"; }
            @Override public String disconnectByModel(String s, String r) { return "{}"; }
        };
        List<String> eventArgs = new ArrayList<>();
        LoopEvents events = new LoopEvents() {
            @Override public void assistantText(String delta) {}
            @Override public void thinkingText(String delta) {}
            @Override public void toolCallRequested(ToolCall call) { eventArgs.add(call.argumentsJson()); }
            @Override public void approvalRequested(Approval a) { eventArgs.add(a.call().argumentsJson() + " " + a.preview()); }
            @Override public void toolExecuted(String id, String name, String r, boolean err) {}
            @Override public void toolRejected(String id, String name, String r) {}
            @Override public void turnFinished(Long i, Long o, String s) {}
            @Override public void error(String m) {}
        };
        ToolRegistry reg = new ToolRegistry().register(new SshSessionTool(bridge));
        List<Message> history = new ArrayList<>(List.of(Message.user("连接服务器")));
        ModelClient client = (c, m, t, h) -> {
            if (m.stream().noneMatch(x -> x.role() == Message.Role.TOOL)) {
                h.onToolCall(new ToolCall("c1", "SshSession", "{\"action\":\"connect\",\"host\":\"1.2.3.4\",\"username\":\"root\",\"password\":\"plain-secret-99\"}"));
            }
            h.onDone(1L, 1L);
        };
        new AgentLoop(reg, new DefaultToolContext(workspace, () -> false),
                new PermissionGate(PermissionMode.YOLO, java.util.Set.of(), null, 0),
                new ApprovalBroker(), () -> false).runTurn(history,
                new ModelConnection("openai", "https://x.invalid", null, "m"), events, client);

        assertEquals("plain-secret-99", receivedPassword[0], "executor must receive the real password once in memory");
        String allHistory = history.toString() + history.stream().map(m -> m.calls().stream().map(ToolCall::argumentsJson).reduce("", (a, b) -> a + " " + b)).reduce("", String::concat);
        assertFalse(history.toString().contains("plain-secret-99"));
        assertTrue(history.stream().noneMatch(m -> m.calls().stream().anyMatch(tc -> tc.argumentsJson().contains("plain-secret-99"))),
                "history sent back to the model must be redacted");
        assertTrue(eventArgs.stream().noneMatch(e -> e.contains("plain-secret-99")), "SSE/audit/approval args must be redacted: " + eventArgs);
    }

    @Test
    void connectAsksInAutoEditButRunsInYoloAndNeverLeaksPasswordInPreview() {
        Tool tool = new SshSessionTool(stubBridge());
        PermissionGate autoEdit = new PermissionGate(PermissionMode.AUTO_EDIT, java.util.Set.of(), null, 0, workspace, false);
        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, java.util.Set.of(), null, 0, workspace, false);
        JsonObject conn = new JsonObject();
        conn.addProperty("action", "connect");
        conn.addProperty("host", "10.8.8.8");
        conn.addProperty("username", "root");
        conn.addProperty("password", "TopSecretPass!42");

        assertEquals(Decision.ASK, autoEdit.decide(tool, conn), "定稿：AUTO_EDIT 下模型 connect 也需人确认");
        assertEquals(Decision.ALLOW, yolo.decide(tool, conn), "定稿：YOLO 下模型 connect 直接代连");
        assertFalse(autoEdit.preview(tool, conn).contains("TopSecretPass!42"));
    }

    @Test
    void disconnectDenyRuleWinsAndApprovalPreviewShowsTargetCommandAndDangerRisk() throws Exception {
        PermissionRules rules = new PermissionRules(null);
        rules.add("deny", "SshSession", null);
        Tool tool = new SshSessionTool(stubBridge());
        PermissionGate yolo = new PermissionGate(PermissionMode.YOLO, java.util.Set.of(), null, 0, workspace, false);
        yolo.setPermissionRules(rules);
        JsonObject disc = new JsonObject();
        disc.addProperty("action", "disconnect");
        disc.addProperty("sessionId", "sshs-1");
        assertEquals(Decision.DENY, yolo.decide(tool, disc), "deny 规则仍可拦截断开");

        // 无 deny 规则时 YOLO 强制单次审批，卡片文案带目标与当前命令、风险 danger。
        SshSessionBridge bridge = new SshSessionBridge() {
            @Override public String describeCard(String sessionId) { return "root@10.0.0.5:22（当前正在执行: make build）"; }
            @Override public String listForModel() { return "{}"; }
            @Override public String connectForModel(JsonObject a) { return "{}"; }
            @Override public String exec(String s, String c, long t) { return "{}"; }
            @Override public String read(String s, int m) { return "{}"; }
            @Override public String send(String s, String i) { return "{}"; }
            @Override public String interrupt(String s) { return "{}"; }
            @Override public String disconnectByModel(String s, String r) { return "{\"closed\":true}"; }
        };
        ApprovalBroker broker = new ApprovalBroker();
        List<String> approvalMeta = new ArrayList<>();
        List<String> results = new ArrayList<>();
        LoopEvents events = new LoopEvents() {
            @Override public void assistantText(String delta) {}
            @Override public void thinkingText(String delta) {}
            @Override public void toolCallRequested(ToolCall call) {}
            @Override public void approvalRequested(Approval a) {
                approvalMeta.add(a.preview() + "|" + a.risk() + "|" + a.sessionApprovable());
                broker.preanswer(ApprovalBroker.Answer.reject("no"));
            }
            @Override public void toolExecuted(String id, String name, String r, boolean err) { results.add(r); }
            @Override public void toolRejected(String id, String name, String r) { results.add("rejected"); }
            @Override public void turnFinished(Long i, Long o, String s) {}
            @Override public void error(String m) {}
        };
        ToolRegistry reg = new ToolRegistry().register(new SshSessionTool(bridge));
        List<Message> history = new ArrayList<>(List.of(Message.user("断开")));
        ModelClient client = new ModelClient() {
            int step;
            @Override public void streamChat(ModelConnection c, List<Message> m, List<Tool> t, StreamHandler h) {
                if (step++ == 0) h.onToolCall(new ToolCall("d1", "SshSession", "{\"action\":\"disconnect\",\"sessionId\":\"sshs-1\"}"));
                h.onDone(1L, 1L);
            }
        };
        PermissionGate cleanYolo = new PermissionGate(PermissionMode.YOLO, java.util.Set.of(), null, 0, workspace, false);
        new AgentLoop(reg, new DefaultToolContext(workspace, () -> false), cleanYolo, broker, () -> false)
                .runTurn(history, new ModelConnection("openai", "https://x.invalid", null, "m"), events, client);
        assertEquals(1, approvalMeta.size());
        assertTrue(approvalMeta.get(0).contains("root@10.0.0.5:22"), approvalMeta.get(0));
        assertTrue(approvalMeta.get(0).contains("make build"), approvalMeta.get(0));
        assertTrue(approvalMeta.get(0).endsWith("|danger|false"), approvalMeta.get(0));
    }

    @Test
    void sanitizeArgsRedactsPassphraseAndKeyPasswordToo() {
        JsonObject args = new JsonObject();
        args.addProperty("action", "connect");
        args.addProperty("password", "pw-secret");
        args.addProperty("passphrase", "dummy-passphrase-abcdef99");
        args.addProperty("keyPassword", "kp-secret");
        String s = org.hdsl.rescue.core.SshSessionBridge.sanitizeArgs(args).toString();
        assertFalse(s.contains("pw-secret") || s.contains("abc125478") || s.contains("kp-secret"), s);
        assertEquals("connect", org.hdsl.rescue.core.SshSessionBridge.sanitizeArgs(args).get("action").getAsString());
    }

    private static SshSessionBridge stubBridge() {
        return new SshSessionBridge() {
            @Override public String listForModel() { return "[]"; }
            @Override public String connectForModel(JsonObject a) { return "{\"closed\":true}"; }
            @Override public String exec(String s, String c, long t) { return "{}"; }
            @Override public String read(String s, int m) { return "{}"; }
            @Override public String send(String s, String i) { return "{}"; }
            @Override public String interrupt(String s) { return "{}"; }
            @Override public String disconnectByModel(String s, String r) { return "{\"closed\":true}"; }
        };
    }
}
