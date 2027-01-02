/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.tool;

import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/// Passive, zero-fork environment profile (pure Java NIO + ProcessHandle).
///
/// Never runs `which`, `sh --version`, `tasklist` or `wmic` to probe the environment:
/// those can hang, trigger Windows Store prompts, or trigger antivirus behavior
/// scoring just by enumerating security processes via shell. Everything below is
/// direct filesystem checks on PATH entries and JDK ProcessHandle inspection.
@NotNullByDefault
public final class EnvProfile {

    private EnvProfile() {
    }

    public static String summary(Path dataDir) {
        StringBuilder sb = new StringBuilder();
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        sb.append(windows ? "Windows" : System.getProperty("os.name", "Linux") + "/" + System.getProperty("os.arch"));
        if (isBusyboxShell()) {
            sb.append("（极简 POSIX，疑似 busybox-only）");
        }
        // shell 可用性：与 RunCommandTool 的实际选择顺序保持一致（Windows: pwsh → powershell → cmd）
        List<String> present = new ArrayList<>();
        String sh;
        if (windows) {
            String expected = RunCommandTool.describeExpectedWindowsShell();
            sh = switch (expected == null ? "" : expected) {
                case "pwsh" -> "pwsh";
                case "powershell" -> "powershell (Windows PowerShell，不支持 && 连用，请用 ; 分隔命令)";
                case "cmd" -> "cmd.exe";
                default -> "未找到可用 shell（Bash 工具不可用，改用纯 Java 工具）";
            };
        } else {
            sh = RunCommandTool.describeResolvedPosixShell();
        }
        sb.append("；shell=").append(sh != null ? sh : "未找到可用 shell（Bash 工具不可用，改用纯 Java 工具）");
        org.hdsl.rescue.core.HostPlatform.Kind hostKind = org.hdsl.rescue.core.HostPlatform.current();
        if (hostKind == org.hdsl.rescue.core.HostPlatform.Kind.MACOS) {
            sb.append("（macOS：自带 /bin/bash 是 3.2，勿用 declare -A/${var^^}/mapfile 等 Bash 4+ 语法；"
                    + "软件安装用非 root 的 brew，不要用 apt；访问桌面/文档目录可能受 macOS 隐私 TCC 拦截）");
        } else if (org.hdsl.rescue.core.HostPlatform.isBsd()) {
            sb.append("（BSD：包管理用 pkg（FreeBSD）或 pkg_add（OpenBSD），无 systemd/util-linux setpriv，脚本优先 POSIX sh）");
        }
        for (String tool : List.of("git", "python3", "python", "node", "npm", "pnpm", "jq", "tar", "lsof")) {
            String matched = findToolOnEffectivePath(tool, windows, org.hdsl.rescue.core.HostPlatform.defaultPath());
            if (matched != null) present.add(matched);
        }
        String defaultShellName = windows ? "pwsh/powershell/cmd" : "bash/sh";
        sb.append("；Bash 子进程 PATH 可用工具（与运行时实际 PATH 一致）: ").append(
                present.isEmpty() ? "无 git/python/node/jq 等外部工具（请使用纯 Java 兜底工具）" : String.join(",", present));
        sb.append("。纯 Java 兜底：无系统 git 用 Git(JGit)；改单字段 JSON 用 JsonEdit；解压/打包用 Archive；");
        sb.append("查端口与进程用 NetInfo；打多段补丁用 Patch；备目录用 CopyDir；文件读写优先 Read/Edit/Write。命令通过 ")
          .append(defaultShellName).append(" 执行。");
        sb.append(identityAndWindowsNote(windows, org.hdsl.rescue.core.HostPlatform.effectiveUid()));
        sb.append("线程级诊断请用 panel_logs / 审计日志 / 隔离探针，不要反复尝试 jstack。");

        // 只读磁盘与剩余空间
        try {
            var store = Files.getFileStore(dataDir);
            if (!store.isReadOnly() == false) sb.append("；数据盘只读!");
            long freeGb = store.getUsableSpace() / (1024L * 1024L * 1024L);
            sb.append("；可用磁盘 ").append(freeGb).append(" GiB");
        } catch (Exception ignored) {
        }

        String av = detectSecuritySoftware(windows);
        if (av != null) {
            sb.append("\n安全软件提醒: 检测到 ").append(av).append(" 进程在运行。")
                    .append("修改文件请优先用进程内 Read/Edit/Write/JsonEdit（不派生 cmd/sh 脚本，不易触发行为拦截）；")
                    .append("不要写 .bat/.ps1 临时脚本或用 Base64 编码混淆命令。若遇到「刚写的脚本文件立刻消失、命令无输出异常退出」，")
                    .append("立即停止重试并向用户说明疑似被安全软件拦截（请用户加白名单），严禁尝试免杀对抗。");
        }
        return sb.toString();
    }

    private static boolean isBusyboxShell() {
        Path b = Path.of("/bin/busybox");
        return Files.isExecutable(b) && !Files.exists(Path.of("/bin/bash"));
    }

    /// Finds a tool on the EXACT PATH Bash children will receive (HostPlatform.defaultPath).
    /// On Windows checks .exe and .cmd shims (e.g. npm.cmd) and filters out WindowsApps
    /// zero-byte Store stubs purely via filesystem metadata — never executes them.
    static String findToolOnEffectivePath(String tool, boolean windows, String pathEnv) {
        if (pathEnv == null) return null;
        String[] exts = windows ? new String[]{".exe", ".cmd"} : new String[]{""};
        for (String dir : pathEnv.split(java.io.File.pathSeparator)) {
            if (dir == null || dir.isBlank()) continue;
            for (String ext : exts) {
                try {
                    Path p = Path.of(dir, tool + ext);
                    if (!Files.exists(p) || Files.isDirectory(p) || !Files.isExecutable(p)) continue;
                    if (windows && isWindowsStoreStub(p)) continue;
                    return tool + ext;
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    private static boolean isWindowsStoreStub(Path p) {
        String norm = p.toString().toLowerCase(Locale.ROOT).replace('\\', '/');
        if (norm.contains("/windowsapps/")) return true;
        try {
            // Store execution aliases are reparse points or 0-byte placeholders
            if (Files.size(p) == 0) return true;
        } catch (IOException ignored) {
        }
        return false;
    }


    static String identityAndWindowsNote(boolean windows, long euid) {
        StringBuilder sb = new StringBuilder();
        if (windows) {
            sb.append("Windows 提示：不要在 cmd 里直接敲 python3（若无真实 Python 且存在商店占位 stub，可能弹微软商店）；请运行本画像列出的真实解释器名称（如 python 或完整路径）。");
            sb.append("注意：面板 JVM 与降权子进程的运行身份不同时，跨权限 jstack 可能被拒绝；");
        } else {
            if (euid == 0) {
                sb.append("注意：面板进程以 root 运行，降权身份无法 jstack/ptrace 它（Operation not permitted）；");
            } else if (euid > 0) {
                sb.append("注意：面板进程以非 root 用户运行（uid=").append(euid).append("）；root_file/pkg 等需 root 工具不可用，jstack 非面板属主进程可能被拒绝；");
            }
        }
        return sb.toString();
    }


    private static String detectSecuritySoftware(boolean windows) {
        if (!windows) return null;
        try {
            StringBuilder found = new StringBuilder();
            ProcessHandle.allProcesses().forEach(ph -> {
                String cmd = ph.info().command().orElse("");
                String lower = Path.of(cmd).getFileName() == null ? "" : Path.of(cmd).getFileName().toString().toLowerCase(Locale.ROOT);
                if (lower.contains("360tray") || lower.contains("360sd") || lower.contains("zhudongfangyu") || lower.contains("360safe")) {
                    if (found.indexOf("360") < 0) found.append(found.length() > 0 ? "、" : "").append("360");
                } else if (lower.contains("hipstray") || lower.contains("hipsdaemon") || lower.contains("hipsmain")) {
                    if (found.indexOf("火绒") < 0) found.append(found.length() > 0 ? "、" : "").append("火绒");
                } else if (lower.equals("msmpeng.exe")) {
                    if (found.indexOf("Defender") < 0) found.append(found.length() > 0 ? "、" : "").append("Windows Defender");
                }
            });
            return found.length() > 0 ? found.toString() : null;
        } catch (Exception ignored) {
            return null;
        }
    }
}
