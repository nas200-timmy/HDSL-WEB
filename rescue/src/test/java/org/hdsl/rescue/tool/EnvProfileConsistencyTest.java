package org.hdsl.rescue.tool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class EnvProfileConsistencyTest {

    @TempDir
    Path tempDir;

    @Test
    void nonRootIdentityNoteDoesNotClaimPanelRunsAsRoot() {
        String rootNote = EnvProfile.identityAndWindowsNote(false, 0);
        assertTrue(rootNote.contains("面板进程以 root 运行"));
        assertTrue(rootNote.contains("Operation not permitted"));

        String userNote = EnvProfile.identityAndWindowsNote(false, 1000);
        assertFalse(userNote.contains("面板进程以 root 运行"));
        assertTrue(userNote.contains("uid=1000"));

        String winNote = EnvProfile.identityAndWindowsNote(true, -1);
        assertFalse(winNote.contains("面板进程以 root 运行"));
        assertTrue(winNote.contains("python3"));
        assertTrue(winNote.contains("微软商店"));
    }

    @Test
    void posixShellReportMatchesActualRunCommandToolResolution() {
        String shell = RunCommandTool.describeResolvedPosixShell();
        String summary = EnvProfile.summary(tempDir);
        // Must never advertise zsh since RunCommandTool never invokes zsh
        assertFalse(summary.contains("zsh"), summary);
        if (shell != null) {
            assertTrue(summary.contains("shell=" + shell), summary);
        }
        // Tool probe uses HostPlatform.defaultPath (includes /usr/local/bin etc.)
        assertTrue(summary.contains("Bash 子进程 PATH 可用工具（与运行时实际 PATH 一致）"));
    }

    @Test
    void windowsToolMatchingChecksExeAndCmdAndSkipsStoreStubs() throws Exception {
        Path binDir = tempDir.resolve("real-bin");
        Path storeDir = tempDir.resolve("Microsoft").resolve("WindowsApps");
        Files.createDirectories(binDir);
        Files.createDirectories(storeDir);

        // Real python.exe in real dir, dummy python3.exe zero-byte stub in WindowsApps, npm.cmd shim
        Path realPython = binDir.resolve("python.exe");
        Files.writeString(realPython, "MZ");
        Files.setPosixFilePermissions(realPython, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));

        Path stubPython3 = storeDir.resolve("python3.exe");
        Files.writeString(stubPython3, "");
        Files.setPosixFilePermissions(stubPython3, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));

        Path npmCmd = binDir.resolve("npm.cmd");
        Files.writeString(npmCmd, "@echo off");
        Files.setPosixFilePermissions(npmCmd, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));

        // Windows path separator on real test PATH is File.pathSeparator (';' on Windows, ':' here)
        String sep = java.io.File.pathSeparator;
        // Put store dir FIRST to verify stub is skipped in favor of nothing (python3) or real
        String path = storeDir + sep + binDir;

        assertEquals("python.exe", EnvProfile.findToolOnEffectivePath("python", true, path));
        assertNull(EnvProfile.findToolOnEffectivePath("python3", true, path),
                "WindowsApps store stub must NOT be reported as available python3");
        assertEquals("npm.cmd", EnvProfile.findToolOnEffectivePath("npm", true, path),
                "npm must match npm.cmd on Windows");
        assertEquals("git.exe", orNullCreateGit(binDir, path));
    }

    private static String orNullCreateGit(Path binDir, String path) throws Exception {
        Path git = binDir.resolve("git.exe");
        Files.writeString(git, "MZ");
        Files.setPosixFilePermissions(git, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        return EnvProfile.findToolOnEffectivePath("git", true, path);
    }
}
