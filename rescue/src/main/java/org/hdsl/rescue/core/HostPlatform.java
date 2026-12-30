/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.core;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/// 跨 Unix 平台（Linux / macOS / FreeBSD / OpenBSD）的统一底层探测：
/// 操作系统归类、effective uid（macOS/BSD 无 `/proc` 时降级到 POSIX `id -u`）、
/// 默认 PATH 与登录 shell 选择。
///
/// 纯 Java + JDK 自带接口，不依赖 Python/bash/lsof；所有探测结果只缓存一次。
@NotNullByDefault
public final class HostPlatform {

    public enum Kind { LINUX, MACOS, FREEBSD, OPENBSD, OTHER_UNIX, WINDOWS }

    private static final Kind CURRENT = parse(System.getProperty("os.name", ""));
    private static volatile int cachedEuid = Integer.MIN_VALUE;

    private HostPlatform() {
    }

    public static Kind current() {
        return CURRENT;
    }

    public static Kind parse(@Nullable String osName) {
        String name = osName == null ? "" : osName.trim().toLowerCase(Locale.ROOT);
        // 注意顺序：darwin 末尾含 "win"，必须先判 macOS/Darwin。
        if (name.contains("mac") || name.contains("darwin") || name.contains("osx")) return Kind.MACOS;
        if (name.startsWith("windows") || name.startsWith("win32") || name.equals("win")) return Kind.WINDOWS;
        if (name.contains("openbsd")) return Kind.OPENBSD;
        if (name.contains("freebsd")) return Kind.FREEBSD;
        if (name.contains("linux") || name.contains("android")) return Kind.LINUX;
        if (name.contains("unix") || name.contains("bsd") || name.contains("sunos") || name.contains("solaris")) {
            return Kind.OTHER_UNIX;
        }
        return Kind.OTHER_UNIX;
    }

    public static boolean isWindows() {
        return CURRENT == Kind.WINDOWS;
    }

    public static boolean isMac() {
        return CURRENT == Kind.MACOS;
    }

    public static boolean isBsd() {
        return CURRENT == Kind.FREEBSD || CURRENT == Kind.OPENBSD;
    }

    public static boolean isPosix() {
        return CURRENT != Kind.WINDOWS;
    }

    /// 统一最小环境 PATH：同时覆盖 Homebrew on Apple Silicon (`/opt/homebrew/bin`)、
    /// FreeBSD `pkg` (`/usr/local/sbin`)、标准 Linux 与 BSD 系统目录。
    public static final String POSIX_DEFAULT_PATH =
            "/opt/homebrew/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";

    public static String defaultPath() {
        if (isWindows()) {
            // Windows 系统盘不一定是 C:（可能在 G: 等盘符），必须取 %SystemRoot% / %ComSpec%，
            // 同时保留面板已有 PATH 里的 Node/git/Python 等工具链目录。
            String sysRoot = System.getenv("SystemRoot");
            String comSpec = System.getenv("ComSpec");
            return mergeWindowsPath(System.getenv("PATH"), sysRoot, comSpec);
        }
        String current = System.getenv("PATH");
        // 保留面板已有的额外工具链路径（如托管 Node），并保证系统关键目录都在。
        if (current != null && !current.isBlank()) {
            List<String> parts = new ArrayList<>();
            for (String p : current.split(java.io.File.pathSeparator)) {
                if (!p.isBlank() && !parts.contains(p)) parts.add(p);
            }
            for (String extra : POSIX_DEFAULT_PATH.split(":")) {
                if (!parts.contains(extra)) parts.add(extra);
            }
            return String.join(java.io.File.pathSeparator, parts);
        }
        return POSIX_DEFAULT_PATH;
    }

    /// 合并 Windows PATH：保留父进程 PATH（大小写不敏感去重），并补上真实的
    /// `%SystemRoot%\System32` 与 `%SystemRoot%`（或从 ComSpec 父目录推导系统目录），
    /// 绝不写死 `C:\Windows`。
    static String mergeWindowsPath(@Nullable String parentPath, @Nullable String systemRoot,
                                   @Nullable String comSpec) {
        List<String> parts = new ArrayList<>();
        if (parentPath != null) {
            for (String p : parentPath.split(";")) {
                addUniqueIgnoreCase(parts, p);
            }
        }
        String root = systemRoot;
        if ((root == null || root.isBlank()) && comSpec != null && !comSpec.isBlank()) {
            // 例如 G:\WINDOWS\system32\cmd.exe -> G:\WINDOWS（正反斜杠都兼容）
            String norm = comSpec.trim().replace('/', '\\');
            int lastSlash = norm.lastIndexOf('\\');
            if (lastSlash > 0) {
                String parent = norm.substring(0, lastSlash);
                int secondLast = parent.lastIndexOf('\\');
                if (secondLast > 0) root = parent.substring(0, secondLast);
            }
        }
        if (root != null && !root.isBlank()) {
            root = root.replaceAll("[\\\\/]+$", "");
            addUniqueIgnoreCase(parts, root + "\\System32");
            addUniqueIgnoreCase(parts, root);
        }
        return String.join(";", parts);
    }

    private static void addUniqueIgnoreCase(List<String> parts, String p) {
        if (p == null || p.isBlank()) return;
        for (String existing : parts) {
            if (existing.equalsIgnoreCase(p)) return;
        }
        parts.add(p);
    }

    /// 跨平台 effective uid：
    /// 1) Linux 优先读 `/proc/self/status`（零 fork）；
    /// 2) 无 `/proc` 的 macOS / FreeBSD / OpenBSD 执行 POSIX 标配 `id -u`（有效 uid，
    ///    比 UnixSystem.getUid() 的 real uid 在 sudo 场景下更准确）；
    /// 3) 再兜底 JDK UnixSystem 的 real uid；Windows 返回 -1。
    public static int effectiveUid() {
        if (isWindows()) return -1;
        int cached = cachedEuid;
        if (cached != Integer.MIN_VALUE) return cached;
        int resolved = probeEffectiveUid();
        cachedEuid = resolved;
        return resolved;
    }

    private static int probeEffectiveUid() {
        try {
            Path proc = Path.of("/proc/self/status");
            if (Files.isReadable(proc)) {
                for (String line : Files.readAllLines(proc, StandardCharsets.UTF_8)) {
                    if (line.startsWith("Uid:")) {
                        String[] parts = line.substring(4).trim().split("\\s+");
                        if (parts.length >= 2) return Integer.parseInt(parts[1]);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        // macOS / BSD：用 `/usr/bin/id -u`（绝对路径防 PATH 污染），限时 3 秒。
        for (String idBin : List.of("/usr/bin/id", "/bin/id", "id")) {
            try {
                Process p = new ProcessBuilder(idBin, "-u").redirectErrorStream(true).start();
                if (!p.waitFor(3, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    continue;
                }
                byte[] out;
                try (InputStream in = p.getInputStream()) {
                    out = in.readNBytes(128);
                }
                String s = new String(out, StandardCharsets.UTF_8).trim();
                if (p.exitValue() == 0 && s.matches("\\d{1,10}")) {
                    return Integer.parseInt(s);
                }
            } catch (Exception | LinkageError ignored) {
            }
        }
        try {
            return (int) new com.sun.security.auth.module.UnixSystem().getUid();
        } catch (Exception | LinkageError ignored) {
            return -1;
        }
    }

    /// Container marker check matching the panel's `Privileges.inContainer` rules
    /// (Docker/podman marker file or a cgroup naming a container runtime). The
    /// rescue module is standalone, so it checks the same facts directly.
    public static boolean inContainer() {
        return inContainer(Path.of("/.dockerenv"), Path.of("/run/.containerenv"),
                Path.of("/proc/1/cgroup"), Path.of("/proc/self/cgroup"));
    }

    static boolean inContainer(Path dockerEnv, Path containerEnv, Path initCgroup, Path selfCgroup) {
        if (Files.exists(dockerEnv) || Files.exists(containerEnv)) return true;
        for (Path f : new Path[]{initCgroup, selfCgroup}) {
            try {
                if (!Files.isReadable(f)) continue;
                String text = Files.readString(f, java.nio.charset.StandardCharsets.UTF_8).toLowerCase(java.util.Locale.ROOT);
                for (String marker : new String[]{"/docker/", "/kubepods", "containerd", "docker/containerd", "lxc", "/podman/", "libpod-"}) {
                    if (text.contains(marker)) return true;
                }
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    /// 登录 shell：优先 `$SHELL`（可执行时），macOS 回退 `/bin/zsh`，其余 POSIX 回退 `/bin/sh`。
    public static List<String> defaultLoginShellArgv() {
        if (isWindows()) return List.of("cmd.exe", "/c");
        String envShell = System.getenv("SHELL");
        if (envShell != null && envShell.startsWith("/") && Files.isExecutable(Path.of(envShell))) {
            return List.of(envShell);
        }
        if (isMac() && Files.isExecutable(Path.of("/bin/zsh"))) {
            return List.of("/bin/zsh");
        }
        for (String sh : List.of("/bin/sh", "/usr/bin/sh")) {
            if (Files.isExecutable(Path.of(sh))) return List.of(sh);
        }
        return List.of("sh");
    }

    /// 判断给定 bash 路径是否是 macOS 自带的远古 bash 3.2（仅零 fork 读取其二进制字符串或靠路径判断）。
    public static boolean isLegacyMacBash(Path bashPath) {
        return isMac() && bashPath.toString().equals("/bin/bash");
    }
}
