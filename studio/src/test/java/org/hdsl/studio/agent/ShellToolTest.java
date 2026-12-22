package org.hdsl.studio.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import org.hdsl.studio.Identity;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.db.SettingsStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** shell 工具的权限闸与执行：off / 白名单 / 超时 / 审计。 */
class ShellToolTest {

    @TempDir
    Path dir;

    Db db;
    SettingsStore settings;
    ShellTool tool;
    final Tool.ToolContext ctx = new Tool.ToolContext(new Identity("u1", "admin"), null);

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        settings = new SettingsStore(db);
        tool = new ShellTool(db, settings, dir.resolve("workspace"));
    }

    @AfterEach
    void tearDown() throws Exception {
        db.close();
    }

    private JsonObject run(String command) throws Exception {
        JsonObject args = new JsonObject();
        args.addProperty("command", command);
        return tool.execute(ctx, args);
    }

    @Test
    void defaultIsOff() throws Exception {
        assertEquals("permission_denied", run("echo hi").get("error").getAsString());
    }

    @Test
    void allowlistAdmitsPrefixesOnly() throws Exception {
        settings.put(ShellTool.MODE_KEY, "allowlist");
        settings.put(ShellTool.ALLOW_KEY, "echo\nprintf");
        assertEquals(0, run("echo hello").get("exitCode").getAsInt());
        assertEquals("permission_denied", run("rm -rf /tmp/x").get("error").getAsString());
        // 前缀绕过：`echo hi; rm -rf /` 不能因为以 echo 开头就放行
        assertEquals("permission_denied", run("echo hi; rm -rf /tmp/x").get("error").getAsString());
        assertEquals("permission_denied", run("echo $(cat /etc/passwd)").get("error").getAsString());
        assertEquals("permission_denied", run("echo hi | sh").get("error").getAsString());
    }

    @Test
    void executionCapturesOutputAndAudits() throws Exception {
        settings.put(ShellTool.MODE_KEY, "all");
        JsonObject out = run("echo 你好 && pwd");
        assertEquals(0, out.get("exitCode").getAsInt());
        assertTrue(out.get("output").getAsString().contains("你好"));
        try (var ps = db.conn().prepareStatement(
                "SELECT COUNT(*) FROM audit WHERE action = 'agent.shell'");
                var rs = ps.executeQuery()) {
            assertTrue(rs.next());
            assertEquals(1, rs.getInt(1));
        }
    }

    @Test
    void leavingWorkspaceAsksEvenWhenApprovalIsNever() throws Exception {
        settings.put(ShellTool.MODE_KEY, "all");
        settings.put("agent.shell.approval", "never");
        settings.put(ShellTool.SANDBOX_KEY, ShellTool.SANDBOX_WORKSPACE);
        java.util.List<JsonObject> contexts = new java.util.ArrayList<>();
        java.util.List<String> summaries = new java.util.ArrayList<>();
        Tool.ToolContext deny = new Tool.ToolContext(ctx.identity(), null,
                (tool, summary, context) -> {
                    summaries.add(summary);
                    contexts.add(context);
                    return new ApprovalGate.Decision(false, "");
                });
        JsonObject denied = tool.execute(deny, argsOf("ls /tmp"));
        assertEquals("denied_by_user", denied.get("error").getAsString());
        assertEquals(1, contexts.size());
        assertTrue(contexts.get(0).get("outsideWorkspace").getAsBoolean());
        assertTrue(summaries.get(0).contains("离开工作区"));
    }

    @Test
    void sandboxAllSkipsTheWorkspaceBoundary() throws Exception {
        settings.put(ShellTool.MODE_KEY, "all");
        settings.put("agent.shell.approval", "never");
        settings.put(ShellTool.SANDBOX_KEY, ShellTool.SANDBOX_ALL);
        Tool.ToolContext noGate = new Tool.ToolContext(ctx.identity(), null,
                (tool, summary, context) -> {
                    throw new AssertionError("sandbox=all 不应再为越界命令弹授权");
                });
        JsonObject ran = tool.execute(noGate, argsOf("ls /tmp"));
        assertEquals(0, ran.get("exitCode").getAsInt());
    }

    @Test
    void largeOutputIsDrainedToEofAndTruncatedNotKilledBySigpipe() throws Exception {
        settings.put(ShellTool.MODE_KEY, "all");
        settings.put("agent.shell.approval", "never");
        settings.put(ShellTool.SANDBOX_KEY, ShellTool.SANDBOX_WORKSPACE);
        JsonObject result = tool.execute(ctx, argsOf(
                "i=0; while [ $i -lt 5000 ]; do printf '0123456789\\n'; i=$((i+1)); done"));
        assertEquals(0, result.get("exitCode").getAsInt(), result.toString());
        assertTrue(result.get("truncated").getAsBoolean(), result.toString());
    }

    @Test
    void sensitiveCommandsWaitForApproval() throws Exception {
        settings.put(ShellTool.MODE_KEY, "all");
        java.util.List<String> asked = new java.util.ArrayList<>();
        Tool.ToolContext deny = new Tool.ToolContext(ctx.identity(), null,
                (tool, summary, context) -> {
                    asked.add(summary);
                    return new ApprovalGate.Decision(false, "不要在这里跑");
                });
        JsonObject denied = tool.execute(deny, argsOf("env"));
        assertEquals("denied_by_user", denied.get("error").getAsString());
        assertTrue(denied.get("message").getAsString().contains("不要在这里跑"));
        assertEquals(1, asked.size());

        Tool.ToolContext allow = new Tool.ToolContext(ctx.identity(), null,
                (tool, summary, context) -> new ApprovalGate.Decision(true, ""));
        JsonObject ran = tool.execute(allow, argsOf("env"));
        assertTrue(ran.get("output").getAsString().contains("PATH"));
    }

    @Test
    void theApprovalContextCarriesTheProgramAsItsScopeKey() throws Exception {
        // 「本会话同意」的免问粒度是程序名：批准过 cat 不该连带放行 rm。
        settings.put(ShellTool.MODE_KEY, "all");
        // always 模式让每条命令都过门，否则 cat/head 这类只读命令根本走不到审批。
        settings.put("agent.shell.approval", "always");
        java.util.List<String> keys = new java.util.ArrayList<>();
        Tool.ToolContext gated = new Tool.ToolContext(ctx.identity(), null,
                (tool, summary, context) -> {
                    keys.add(context.get("scopeKey").getAsString());
                    return new ApprovalGate.Decision(false, "");
                });
        tool.execute(gated, argsOf("cat /etc/hosts"));
        tool.execute(gated, argsOf("sudo rm -rf /tmp/x"));
        tool.execute(gated, argsOf("/usr/bin/head -n 1 f"));
        assertEquals(java.util.List.of("cat", "rm", "head"), keys);
    }

    @Test
    void anApprovalTimeoutIsNotReportedAsAUserRejection() throws Exception {
        // 超时说成「用户拒绝」会让模型以为这条路走不通，直接放弃。
        settings.put(ShellTool.MODE_KEY, "all");
        Tool.ToolContext gated = new Tool.ToolContext(ctx.identity(), null,
                (tool, summary, context) -> new ApprovalGate.Decision(false, "", "timeout"));
        JsonObject result = tool.execute(gated, argsOf("env"));
        assertEquals("approval_timeout", result.get("error").getAsString());
    }

    @Test
    void plainCommandsSkipApproval() throws Exception {
        settings.put(ShellTool.MODE_KEY, "all");
        Tool.ToolContext gated = new Tool.ToolContext(ctx.identity(), null,
                (tool, summary, context) -> {
                    throw new AssertionError("echo 不该触发审批: " + summary);
                });
        assertEquals(0, tool.execute(gated, argsOf("echo hi")).get("exitCode").getAsInt());
    }

    @Test
    void alwaysModeAsksForEverything() throws Exception {
        settings.put(ShellTool.MODE_KEY, "all");
        settings.put("agent.shell.approval", "always");
        java.util.List<String> asked = new java.util.ArrayList<>();
        Tool.ToolContext gated = new Tool.ToolContext(ctx.identity(), null,
                (tool, summary, context) -> {
                    asked.add(summary);
                    return new ApprovalGate.Decision(true, "");
                });
        assertEquals(0, tool.execute(gated, argsOf("echo hi")).get("exitCode").getAsInt());
        assertEquals(1, asked.size());
    }

    private static JsonObject argsOf(String command) {
        JsonObject args = new JsonObject();
        args.addProperty("command", command);
        return args;
    }

    @Test
    void timeoutKillsLongCommands() throws Exception {
        settings.put(ShellTool.MODE_KEY, "all");
        JsonObject args = new JsonObject();
        args.addProperty("command", "sleep 5");
        args.addProperty("timeoutSeconds", 1);
        JsonObject out = tool.execute(ctx, args);
        assertEquals("timeout", out.get("error").getAsString());
    }
}
