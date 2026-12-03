package org.hdsl.studio.agent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** Windows 解释器探测顺序：pwsh → powershell → cmd。 */
class ShellRuntimeTest {

    @Test
    void prefersPwshThenPowershellThenCmd() {
        var pwsh = ShellTool.detectWindows(exe -> exe.equals("pwsh") || exe.equals("powershell"));
        assertEquals("pwsh", pwsh.name());
        assertEquals("pwsh", pwsh.prefix().get(0));

        var powershell = ShellTool.detectWindows("powershell"::equals);
        assertEquals("powershell", powershell.name());

        var cmd = ShellTool.detectWindows(exe -> false);
        assertEquals("cmd", cmd.name());
        assertEquals("cmd", cmd.prefix().get(0));
    }

    @Test
    void posixAlwaysUsesSh() {
        // 当前 CI 就在 Linux 上；detectRuntime 非 Windows 一律 sh -c。
        String os = System.getProperty("os.name", "").toLowerCase();
        if (!os.startsWith("windows")) {
            var runtime = ShellTool.detectRuntime();
            assertEquals("sh", runtime.name());
            assertEquals("sh", runtime.prefix().get(0));
        }
    }
}
