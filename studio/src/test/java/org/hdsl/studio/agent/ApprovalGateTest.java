package org.hdsl.studio.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

/// 审批门：免问的键怎么算、「本会话同意」记在哪、超时算什么。
class ApprovalGateTest {

    private static JsonObject context(String command, String scopeKey) {
        JsonObject context = new JsonObject();
        context.addProperty("command", command);
        if (scopeKey != null) context.addProperty("scopeKey", scopeKey);
        return context;
    }

    @Test
    void theScopeKeyPrefersTheProgramNameOverTheWholeCall() {
        // 有 scopeKey：同类命令共用一个键，批准 cat /etc/hosts 之后 cat foo 也免问。
        assertEquals(ApprovalGate.Registry.scopeKey("shell_exec", context("cat a", "cat")),
                ApprovalGate.Registry.scopeKey("shell_exec", context("cat b", "cat")));
        // 没有 scopeKey：退回整个 context，等于「一模一样的调用才免问」。
        assertFalse(ApprovalGate.Registry.scopeKey("shell_exec", context("cat a", null))
                .equals(ApprovalGate.Registry.scopeKey("shell_exec", context("cat b", null))));
        // 不同工具即使 scopeKey 相同也不是一回事。
        assertFalse(ApprovalGate.Registry.scopeKey("shell_exec", context("cat a", "cat"))
                .equals(ApprovalGate.Registry.scopeKey("asset_view", context("cat a", "cat"))));
    }

    @Test
    void sessionScopeIsRememberedAndTurnScopeIsNot() {
        ApprovalGate.Registry registry = new ApprovalGate.Registry();
        JsonObject context = context("cat /etc/hosts", "cat");

        ApprovalGate.Registry.Pending once = registry.open("shell_exec", "执行命令", context);
        assertTrue(registry.resolve(once.id(), true, "", "session"));
        assertTrue(registry.isSessionApproved("shell_exec", context("cat foo", "cat")),
                "本会话同意要覆盖同类命令");

        ApprovalGate.Registry.Pending turn = registry.open("shell_exec", "执行命令",
                context("rm -rf /tmp/x", "rm"));
        assertTrue(registry.resolve(turn.id(), true, "", "turn"));
        assertFalse(registry.isSessionApproved("shell_exec", context("rm -rf /tmp/y", "rm")),
                "本轮同意不该写进会话级的免问集合——那是 Gate 自己这一轮的事");
    }

    @Test
    void anUnknownOrExpiredApprovalResolvesAsATimeoutRatherThanARejection() {
        ApprovalGate.Registry registry = new ApprovalGate.Registry();
        ApprovalGate.Decision decision = registry.await("no-such-id", 1);
        assertFalse(decision.approved());
        assertEquals("timeout", decision.scope());
    }

    @Test
    void aResolvedApprovalCarriesTheFeedbackBackToTheTool() throws Exception {
        ApprovalGate.Registry registry = new ApprovalGate.Registry();
        ApprovalGate.Registry.Pending pending = registry.open("shell_exec", "执行命令",
                context("rm -rf /", "rm"));
        Thread resolver = new Thread(() ->
                registry.resolve(pending.id(), false, "别动生产数据", ""));
        resolver.start();
        ApprovalGate.Decision decision = registry.await(pending.id(), 5_000);
        resolver.join();
        assertFalse(decision.approved());
        assertEquals("别动生产数据", decision.feedback());
    }
}
