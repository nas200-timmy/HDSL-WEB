package org.hdsl.studio.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// 工作区沙箱的路径判定：这是策略边界，不是内核隔离——但绝对路径、`..` 穿越、
/// 其他用户的家目录和引号里的绝对路径都要能识别出来。
class ShellToolSandboxTest {

    @TempDir
    Path workspace;

    @Test
    void relativeCommandsStayInside() {
        assertFalse(ShellTool.leavesWorkspace("ls", workspace));
        assertFalse(ShellTool.leavesWorkspace("cat notes.txt", workspace));
        assertFalse(ShellTool.leavesWorkspace("git status", workspace));
        assertFalse(ShellTool.leavesWorkspace("echo ok > out.txt", workspace));
        assertFalse(ShellTool.leavesWorkspace("pnpm install", workspace));
    }

    @Test
    void absolutePathsOutsideNeedApproval() {
        assertTrue(ShellTool.leavesWorkspace("cat /etc/passwd", workspace));
        assertTrue(ShellTool.leavesWorkspace("cp a /tmp/b", workspace));
        assertTrue(ShellTool.leavesWorkspace("cd /", workspace));
        assertTrue(ShellTool.leavesWorkspace("git -C /repo status", workspace));
    }

    @Test
    void parentTraversalNeedsApproval() {
        assertTrue(ShellTool.leavesWorkspace("cd ..", workspace));
        assertTrue(ShellTool.leavesWorkspace("cat ../../etc/passwd", workspace));
        assertTrue(ShellTool.leavesWorkspace("cd ../other", workspace));
    }

    @Test
    void otherUsersHomeNeedsApprovalButOwnHomeDoesNot() {
        assertFalse(ShellTool.leavesWorkspace("cat ~/notes.txt", workspace));
        assertTrue(ShellTool.leavesWorkspace("cat ~root/secret", workspace));
    }

    @Test
    void shellVariablesThatPointOutsideNeedApproval() {
        assertTrue(ShellTool.leavesWorkspace("cat $OLDPWD/x", workspace));
        assertTrue(ShellTool.leavesWorkspace("cat $PWD/../x", workspace));
        assertFalse(ShellTool.leavesWorkspace("cat $HOME/notes.txt", workspace));
        assertFalse(ShellTool.leavesWorkspace("cat $PWD/notes.txt", workspace));
    }

    @Test
    void quotedAbsolutePathsInsideCodeAreSeen() {
        assertTrue(ShellTool.leavesWorkspace(
                "python -c \"open('/etc/passwd').read()\"", workspace));
        assertFalse(ShellTool.leavesWorkspace(
                "python -c \"print('hello')\"", workspace));
    }

    @Test
    void globalAndSystemCommandsNeedApprovalButLocalInstallsDoNot() {
        assertTrue(ShellTool.leavesWorkspace("npm install -g typescript", workspace));
        assertTrue(ShellTool.leavesWorkspace("apt-get install jq", workspace));
        assertFalse(ShellTool.leavesWorkspace("pnpm install", workspace));
    }

    @Test
    void harmlessDevicesAndUrlsDoNotTrigger() {
        assertFalse(ShellTool.leavesWorkspace("echo ok > /dev/null", workspace));
        assertFalse(ShellTool.leavesWorkspace("git clone https://example.com/a.git", workspace));
    }

    @Test
    void pathsInsideWorkspaceAreAllowed() {
        Path inside = workspace.resolve("sub/file.txt");
        assertFalse(ShellTool.leavesWorkspace("cat " + inside, workspace));
    }
}
