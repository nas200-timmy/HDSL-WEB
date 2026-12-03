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
