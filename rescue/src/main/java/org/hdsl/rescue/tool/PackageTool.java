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

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.hdsl.rescue.core.PackageManager;
import org.hdsl.rescue.core.PackageSources;
import org.hdsl.rescue.core.RootAccess;
import org.hdsl.rescue.core.RootBackups;
import org.hdsl.rescue.core.RootPolicy;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/// The system package manager, as one action-based tool (`pkg`).
///
/// Only registered when the panel runs as root (see [RootAccess]): the tool
/// executes the host's package manager with the panel's own identity, which is
/// how a bare container missing Node, gcc or CA certificates gets its software
/// environment back. Managers are abstracted ([PackageManager]): apt, apk,
/// dnf/yum, zypper and pacman. Read-only actions (`detect`, `search`, `info`,
/// `status`, `verify`, `sources_list`) run free; the rest require the
/// `root:system` developer scope and go through the permission gate.
///
/// Package names and queries are validated and commands are fixed argv — the
/// model never supplies raw flags or a shell string.
@NotNullByDefault
public final class PackageTool implements Tool {

    private static final int MAX_OUTPUT = 24000;
    private static final int MAX_LINE = 1000;
    private static final long DEFAULT_READ_TIMEOUT = 60;
    private static final long DEFAULT_MUTATION_TIMEOUT = 300;
    private static final long MAX_TIMEOUT = 900;

    /// One package operation at a time: two concurrent apt/dpkg runs contend
    /// for the dpkg lock and fail with a confusing error.
    private static final ReentrantLock PKG_LOCK = new ReentrantLock();

    /// Runs one command as the panel process; overridable so tests can drive
    /// the action logic without a package manager.
    interface Runner {
        RunResult run(List<String> argv, long timeoutSeconds);
    }

    record RunResult(int exitCode, String output, boolean timedOut) {
        boolean ok() {
            return !timedOut && exitCode == 0;
        }
    }

    private final boolean forceRoot;
    private final Supplier<Optional<PackageManager>> managers;
    private final Runner runner;
    private final Path fsRoot;

    public PackageTool() {
        this(RootAccess.isRoot(), PackageManager::detect, PackageTool::defaultRun, Path.of("/"));
    }

    PackageTool(boolean forceRoot, Supplier<Optional<PackageManager>> managers, Runner runner, Path fsRoot) {
        this.forceRoot = forceRoot;
        this.managers = managers;
        this.runner = runner;
        this.fsRoot = fsRoot;
    }

    @Override
    public String name() {
        return "pkg";
    }

    @Override
    public String description() {
        return "System package manager (apt, apk, dnf/yum, zypper, pacman, FreeBSD pkg, OpenBSD pkg_add/pkg_info, "
                + "and macOS Homebrew). On Linux/FreeBSD/OpenBSD it uses the panel's root identity; on macOS brew "
                + "runs as the desktop user (Homebrew refuses root). Use it to restore a missing software environment, "
                + "inspect or change package sources, and check installation results. "
                + "Actions: detect (distro, manager, source files, suggested mirrors); search (query); "
                + "info / status / verify (packages, and optionally binaries to resolve on PATH and run --version); "
                + "update (refresh package index); install / remove (packages); "
                + "sources_list; sources_set_mirror (Linux/BSD URL-based sources only; not for Homebrew). "
                + "Read-only actions run free; update/install/remove/sources_set_mirror need the 'root:system' "
                + "developer scope (and approval in non-auto modes). Package names must be plain names; flags are "
                + "fixed. Packages installed in a container live in the writable layer and are lost on recreation.";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("action", ToolSupport.prop("string",
                "detect | search | info | status | update | install | remove | verify | sources_list | sources_set_mirror"));
        props.add("packages", ToolSupport.prop("array", "Package names (for info/status/verify/install/remove)"));
        props.add("query", ToolSupport.prop("string", "Search text (for search)"));
        props.add("binaries", ToolSupport.prop("array", "Executable names to check after install / in verify (e.g. node, gcc)"));
        props.add("mirror", ToolSupport.prop("string", "Mirror host for sources_set_mirror (e.g. mirrors.tuna.tsinghua.edu.cn)"));
        props.add("timeoutSeconds", ToolSupport.prop("integer", "Timeout in seconds (default 60 read / 300 mutate, max 900)"));
        return ToolSupport.objectSchema(props, "action");
    }

    @Override
    public boolean mutates() {
        return true;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        Optional<PackageManager> pre = managers.get();
        boolean brew = pre.isPresent() && pre.get().runsAsNonRootUser();
        // macOS Homebrew 必须以桌面用户身份运行；其余包管理器沿用面板 root 身份。
        if (!brew) {
            RootAccess.requireRoot(forceRoot);
        } else if (forceRoot) {
            throw new ToolException("Homebrew (brew) 拒绝以 root 身份运行；当前面板以 root 启动，"
                    + "请改用普通 macOS 桌面用户身份启动面板后再用 brew。");
        }
        String action = ToolSupport.requireStr(args, "action",
                new ToolException("action is required (detect/search/info/status/update/install/remove/verify/sources_list/sources_set_mirror)"))
                .trim().toLowerCase(Locale.ROOT);
        long timeout = Math.max(10, Math.min(MAX_TIMEOUT,
                ToolSupport.intOr(args, "timeoutSeconds", (int) DEFAULT_READ_TIMEOUT)));
        return switch (action) {
            case "detect" -> detect();
            case "search" -> search(args, timeout);
            case "info" -> info(args, timeout);
            case "status" -> status(args, timeout);
            case "verify" -> verify(args, timeout);
            case "update" -> update(timeout);
            case "install" -> install(args, ctx, timeout);
            case "remove" -> remove(args, timeout);
            case "sources_list" -> sourcesList();
            case "sources_set_mirror" -> sourcesSetMirror(args, ctx, timeout);
            default -> throw new ToolException("unknown action '" + action
                    + "' (supported: detect, search, info, status, update, install, remove, verify, sources_list, sources_set_mirror)");
        };
    }

    // ------------------------------------------------------------ actions

    private PackageManager requireManager() throws ToolException {
        Optional<PackageManager> found = managers.get();
        if (found.isEmpty()) {
            PackageManager.Distro distro = PackageManager.readOsRelease(fsRoot.resolve("etc/os-release"));
            throw new ToolException("未检测到受支持的包管理器（apt/apk/dnf/yum/zypper/pacman、FreeBSD pkg、OpenBSD pkg_add、macOS brew）。发行版: "
                    + distro.label() + "（id=" + distro.id() + ", os.name=" + System.getProperty("os.name", "?")
                    + "）；当前环境可能只有 busybox、未安装对应管理器或 PATH 被裁剪。可用 Bash 检查 /usr/local/sbin/pkg 或 /opt/homebrew/bin/brew。");
        }
        return found.get();
    }

    private String detect() throws ToolException {
        PackageManager pm = requireManager();
        StringBuilder out = new StringBuilder();
        out.append("发行版: ").append(pm.distro().label())
                .append("  [id=").append(pm.distro().id())
                .append(" version=").append(pm.distro().versionId()).append("]\n");
        out.append("包管理器: ").append(pm.kind().id()).append(" (").append(pm.kind().displayName())
                .append(") — ").append(pm.executable()).append('\n');
        RunResult version = runner.run(List.of(pm.executable(), "--version"), 10);
        String versionLine = firstLine(version.output());
        if (!versionLine.isBlank()) {
            out.append("版本: ").append(versionLine).append('\n');
        }
        List<Path> files = pm.sourceFiles(fsRoot);
        out.append("源文件: ");
        if (files.isEmpty()) {
            out.append("(未找到)\n");
        } else {
            out.append('\n');
            for (Path f : files) {
                out.append("  - ").append(f).append('\n');
            }
        }
        out.append("可用镜像: ").append(String.join(", ", PackageSources.suggestedMirrors(pm.distro()))).append('\n');
        out.append("提示: install/remove/update/sources_set_mirror 需要 root:system 开发者授权；"
                + "容器内安装的软件在容器重建后会丢失。");
        return out.toString();
    }

    private String search(JsonObject args, long timeout) throws ToolException {
        PackageManager pm = requireManager();
        String query = PackageManager.validateQuery(ToolSupport.str(args, "query"));
        RunResult r = runner.run(pm.searchCommand(query), timeout);
        StringBuilder out = new StringBuilder(formatRun(pm.searchCommand(query), r));
        if (r.output().isBlank()) {
            out.append("\n(无结果；若包索引未刷新，先调用 pkg action=update)");
        }
        return out.toString();
    }

    private String info(JsonObject args, long timeout) throws ToolException {
        PackageManager pm = requireManager();
        List<String> pkgs = requirePackages(args);
        StringBuilder out = new StringBuilder();
        for (String pkg : pkgs) {
            List<String> cmd = pm.infoCommand(pkg);
            RunResult r = runner.run(cmd, timeout);
            if (out.length() > 0) {
                out.append("\n\n");
            }
            out.append(formatRun(cmd, r));
        }
        return out.toString();
    }

    private String status(JsonObject args, long timeout) throws ToolException {
        PackageManager pm = requireManager();
        List<String> pkgs = requirePackages(args);
        List<String> cmd = pm.statusCommand(pkgs);
        RunResult r = runner.run(cmd, timeout);
        return formatRun(cmd, r);
    }

    private String verify(JsonObject args, long timeout) throws ToolException {
        PackageManager pm = requireManager();
        List<String> pkgs = packageList(args, false);
        List<String> binaries = binaryList(args);
        if (pkgs.isEmpty() && binaries.isEmpty()) {
            throw new ToolException("verify needs at least one package in `packages` or one executable in `binaries`");
        }
        StringBuilder out = new StringBuilder();
        if (!pkgs.isEmpty()) {
            out.append("包状态:\n");
            for (String pkg : pkgs) {
                out.append(verifyPackage(pm, pkg, timeout)).append('\n');
            }
        }
        if (!binaries.isEmpty()) {
            out.append("可执行文件:\n");
            for (String bin : binaries) {
                out.append(verifyBinary(bin, timeout)).append('\n');
            }
        }
        return out.toString().stripTrailing();
    }

    private String update(long timeout) throws ToolException {
        PackageManager pm = requireManager();
        return withLock(() -> {
            List<String> cmd = pm.updateCommand();
            RunResult r = runner.run(cmd, Math.max(timeout, 180));
            return formatRun(cmd, r);
        });
    }

    private String install(JsonObject args, ToolContext ctx, long timeout) throws ToolException {
        PackageManager pm = requireManager();
        List<String> pkgs = requirePackages(args);
        List<String> binaries = binaryList(args);
        long effectiveTimeout = Math.max(timeout, DEFAULT_MUTATION_TIMEOUT);
        return withLock(() -> {
            StringBuilder out = new StringBuilder();
            if (needsIndexRefresh(pm)) {
                List<String> refresh = pm.updateCommand();
                out.append("（软件源索引为空，先自动刷新）\n");
                RunResult r0 = runner.run(refresh, effectiveTimeout);
                out.append(formatRun(refresh, r0)).append('\n');
                if (!r0.ok()) {
                    out.append("自动刷新软件源索引失败，安装已中止；请检查网络或软件源（pkg action=sources_list）。");
                    return out.toString();
                }
            }
            List<String> cmd = pm.installCommand(pkgs);
            RunResult r = runner.run(cmd, effectiveTimeout);
            out.append(formatRun(cmd, r));
            if (!r.ok()) {
                out.append("\n安装未成功。若输出提到 Unable to locate package / no such package / 找不到包，"
                        + "先调用 pkg action=update 刷新索引，或用 pkg action=search 确认包名。");
                return out.toString();
            }
            out.append("\n\n安装后检查:\n");
            for (String pkg : pkgs) {
                out.append(verifyPackage(pm, pkg, 30)).append('\n');
            }
            for (String bin : binaries) {
                out.append(verifyBinary(bin, 10)).append('\n');
            }
            out.append("\n提示: 容器内安装的软件位于容器可写层，容器重建后会丢失；"
                    + "需要长期保留的运行时请使用面板自己的运行时管理。");
            return out.toString().stripTrailing();
        });
    }

    private String remove(JsonObject args, long timeout) throws ToolException {
        PackageManager pm = requireManager();
        List<String> pkgs = requirePackages(args);
        long effectiveTimeout = Math.max(timeout, DEFAULT_MUTATION_TIMEOUT);
        return withLock(() -> {
            List<String> cmd = pm.removeCommand(pkgs);
            RunResult r = runner.run(cmd, effectiveTimeout);
            StringBuilder out = new StringBuilder(formatRun(cmd, r));
            if (r.ok()) {
                out.append("\n\n卸载后检查:\n");
                for (String pkg : pkgs) {
                    out.append(verifyPackage(pm, pkg, 30)).append('\n');
                }
            }
            return out.toString().stripTrailing();
        });
    }

    private String sourcesList() throws ToolException {
        PackageManager pm = requireManager();
        List<Path> files = pm.sourceFiles(fsRoot);
        StringBuilder out = new StringBuilder();
        out.append("包管理器: ").append(pm.kind().id()).append(" — ").append(pm.distro().label()).append('\n');
        if (files.isEmpty()) {
            out.append("源文件: (未找到；/etc 下没有该管理器已知的源文件)\n");
        } else {
            for (Path file : files) {
                out.append("\n== ").append(file).append(" ==\n");
                try {
                    String content = Files.readString(file, StandardCharsets.UTF_8);
                    out.append(ToolSupport.bound(content, 8000)).append('\n');
                } catch (IOException | RuntimeException e) {
                    out.append("(无法读取: ").append(e.getMessage()).append(")\n");
                }
            }
        }
        out.append("\n可用镜像: ").append(String.join(", ", PackageSources.suggestedMirrors(pm.distro())));
        return out.toString();
    }

    private String sourcesSetMirror(JsonObject args, ToolContext ctx, long timeout) throws ToolException {
        PackageManager pm = requireManager();
        if (pm.kind() == PackageManager.Kind.BREW) {
            throw new ToolException("Homebrew 不支持 sources_set_mirror：brew 的镜像通过环境变量 "
                    + "HOMEBREW_API_DOMAIN / HOMEBREW_BOTTLE_DOMAIN 或 git tap remote 配置，"
                    + "请用普通 Bash 在用户会话中设置并告知用户持久化位置。");
        }
        String host = PackageSources.normalizeHost(ToolSupport.str(args, "mirror"));
        if (host == null) {
            throw new ToolException("mirror is required: pass a mirror host such as mirrors.tuna.tsinghua.edu.cn "
                    + "(scheme optional; no path/port)");
        }
        List<Path> files = pm.sourceFiles(fsRoot);
        if (files.isEmpty()) {
            throw new ToolException("未找到该包管理器的源文件，无法切换镜像");
        }
        return withLock(() -> {
            List<Path> changed = new ArrayList<>();
            List<String> backups = new ArrayList<>();
            List<String> after = new ArrayList<>();
            for (Path file : files) {
                try {
                    if (!Files.isRegularFile(file)) {
                        continue;
                    }
                    String content = Files.readString(file, StandardCharsets.UTF_8);
                    String rewritten = PackageSources.rewriteHost(file.getFileName().toString(), content, host);
                    if (rewritten == null) {
                        continue;
                    }
                    changed.add(file);
                    after.add(rewritten);
                } catch (IOException ignored) {
                }
            }
            if (changed.isEmpty()) {
                throw new ToolException("没有可改写的源文件：可能源已经指向 " + host
                        + "，或这些源使用 mirrorlist=/metalink= 或未知格式。"
                        + "请先用 pkg action=sources_list 查看，再用 root_file write 精确修改。");
            }
            // Back up and rewrite.
            for (int i = 0; i < changed.size(); i++) {
                Path file = changed.get(i);
                backups.add(RootBackups.backup(ctx.workspace(), file));
                writeSource(file, after.get(i));
            }
            List<String> refresh = pm.updateCommand();
            RunResult r = runner.run(refresh, Math.max(timeout, 180));
            StringBuilder out = new StringBuilder();
            out.append("已将 ").append(changed.size()).append(" 个源文件的镜像主机改为 ").append(host).append(":\n");
            for (int i = 0; i < changed.size(); i++) {
                out.append("  - ").append(changed.get(i)).append(" (备份: ").append(backups.get(i)).append(")\n");
            }
            out.append('\n').append(formatRun(refresh, r));
            if (!r.ok()) {
                // Roll back every rewritten file from its backup.
                for (int i = 0; i < changed.size(); i++) {
                    String backupName = backups.get(i);
                    if (backupName == null) {
                        continue;
                    }
                    try {
                        byte[] original = RootBackups.read(ctx.workspace(), backupName);
                        RootBackups.writeAtomically(changed.get(i), original, null, -1, -1);
                    } catch (IOException ignored) {
                    }
                }
                out.append("\n\n刷新软件源失败，已自动还原全部源文件。请检查网络/镜像地址，或先用 pkg action=sources_list 确认当前配置。");
            } else {
                out.append("\n\n软件源刷新成功。");
            }
            return out.toString().stripTrailing();
        });
    }

    private static void writeSource(Path file, String content) throws ToolException {
        try {
            String mode = null;
            int uid = -1;
            int gid = -1;
            try {
                PosixFileAttributes attrs = Files.readAttributes(file, PosixFileAttributes.class);
                mode = PosixFilePermissions.toString(attrs.permissions());
                uid = (Integer) Files.getAttribute(file, "unix:uid");
                gid = (Integer) Files.getAttribute(file, "unix:gid");
            } catch (IOException | RuntimeException ignored) {
            }
            RootBackups.writeAtomically(file, content.getBytes(StandardCharsets.UTF_8), mode, uid, gid);
        } catch (IOException e) {
            throw new ToolException("写入源文件失败 " + file + ": " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------ verify helpers

    private String verifyPackage(PackageManager pm, String pkg, long timeout) {
        List<String> cmd = pm.singleStatusCommand(pkg);
        RunResult r = runner.run(cmd, timeout);
        String first = firstLine(r.output());
        boolean installed;
        if (r.timedOut()) {
            return "  " + pkg + ": 检查超时";
        }
        if (pm.kind() == PackageManager.Kind.APT) {
            installed = r.exitCode() == 0 && r.output().contains("install ok installed");
        } else {
            installed = r.exitCode() == 0 && !r.output().isBlank();
        }
        if (installed) {
            return "  " + pkg + ": 已安装" + (first.isBlank() ? "" : " — " + first);
        }
        return "  " + pkg + ": 未安装" + (first.isBlank() ? "" : " — " + first);
    }

    private String verifyBinary(String binary, long timeout) {
        List<String> matches = PackageManager.resolveInPath(binary, System.getenv("PATH"));
        if (matches.isEmpty()) {
            return "  " + binary + ": 未找到（当前 PATH 中没有可执行文件）";
        }
        String resolved = matches.get(0);
        StringBuilder out = new StringBuilder("  ").append(binary).append(": ").append(resolved);
        RunResult r = runner.run(List.of(resolved, "--version"), Math.min(timeout, 10));
        String version = firstLine(r.output());
        if (!version.isBlank()) {
            out.append(" — ").append(version);
        } else if (r.exitCode() != 0) {
            out.append(" — (--version 返回 ").append(r.exitCode()).append(')');
        }
        if (matches.size() > 1) {
            out.append("；被遮蔽的其它副本: ").append(String.join(", ", matches.subList(1, matches.size())));
        }
        return out.toString();
    }

    // ------------------------------------------------------------ utilities

    private boolean needsIndexRefresh(PackageManager pm) {
        try {
            return switch (pm.kind()) {
                case APT -> directoryHasNoFiles(fsRoot.resolve("var/lib/apt/lists"));
                case PACMAN -> directoryHasNoFiles(fsRoot.resolve("var/lib/pacman/sync"));
                default -> false;
            };
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean directoryHasNoFiles(Path dir) {
        if (!Files.isDirectory(dir)) {
            return true;
        }
        try (var stream = Files.list(dir)) {
            return stream.noneMatch(Files::isRegularFile);
        } catch (IOException e) {
            return false;
        }
    }

    private List<String> packageList(JsonObject args, boolean required) throws ToolException {
        List<String> raw = RootPolicy.stringList(args, "packages");
        List<String> out = new ArrayList<>();
        for (String name : raw) {
            out.add(PackageManager.validatePackage(name));
        }
        if (required && out.isEmpty()) {
            throw new ToolException("packages is required (an array of package names)");
        }
        return out;
    }

    private List<String> requirePackages(JsonObject args) throws ToolException {
        return packageList(args, true);
    }

    private List<String> binaryList(JsonObject args) throws ToolException {
        List<String> out = new ArrayList<>();
        for (String name : RootPolicy.stringList(args, "binaries")) {
            out.add(PackageManager.validateBinary(name));
        }
        return out;
    }

    private interface LockedBody {
        String run() throws ToolException;
    }

    private static String withLock(LockedBody body) throws ToolException {
        boolean locked;
        try {
            locked = PKG_LOCK.tryLock(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ToolException("等待包管理操作锁时被中断");
        }
        if (!locked) {
            throw new ToolException("另一个包管理操作正在进行，请稍后再试");
        }
        try {
            return body.run();
        } finally {
            PKG_LOCK.unlock();
        }
    }

    private static String formatRun(List<String> argv, RunResult r) {
        StringBuilder out = new StringBuilder();
        out.append("$ ").append(joinArgv(argv)).append('\n');
        if (r.timedOut()) {
            out.append("(超时)\n");
        } else {
            out.append("(exit ").append(r.exitCode()).append(")\n");
        }
        String body = r.output() == null ? "" : r.output().stripTrailing();
        if (!body.isEmpty()) {
            out.append(trimOutput(body)).append('\n');
        }
        return out.toString().stripTrailing();
    }

    private static String trimOutput(String text) {
        if (text.length() <= MAX_OUTPUT) {
            return text;
        }
        int head = MAX_OUTPUT * 2 / 3;
        int tail = MAX_OUTPUT - head - 80;
        return text.substring(0, head) + "\n…（中间省略 " + (text.length() - head - tail)
                + " 字符）…\n" + text.substring(text.length() - tail);
    }

    private static String joinArgv(List<String> argv) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < argv.size(); i++) {
            if (i > 0) {
                out.append(' ');
            }
            String a = argv.get(i);
            if (a.contains(" ") || a.contains("\t")) {
                out.append('"').append(a).append('"');
            } else {
                out.append(a);
            }
        }
        return out.toString();
    }

    private static String firstLine(String text) {
        if (text == null) {
            return "";
        }
        for (String line : text.split("\\R")) {
            if (!line.isBlank()) {
                String t = line.trim();
                return t.length() > MAX_LINE ? t.substring(0, MAX_LINE) : t;
            }
        }
        return "";
    }

    // ------------------------------------------------------------ process runner

    private static RunResult defaultRun(List<String> argv, long timeoutSeconds) {
        try {
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.directory(Path.of("/").toFile());
            pb.redirectErrorStream(true);
            applyEnvironment(pb.environment());
            Process process = pb.start();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try (InputStream in = process.getInputStream()) {
                    byte[] b = new byte[8192];
                    int n;
                    while ((n = in.read(b)) >= 0) {
                        synchronized (buf) {
                            if (buf.size() < 4 * 1024 * 1024) {
                                buf.write(b, 0, n);
                            }
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "rescue-pkg-out");
            reader.setDaemon(true);
            reader.start();
            boolean done;
            try {
                done = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                killTree(process);
                return new RunResult(-1, "（被中断）", true);
            }
            if (!done) {
                killTree(process);
                try {
                    reader.join(1000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                String out;
                synchronized (buf) {
                    out = buf.toString(StandardCharsets.UTF_8);
                }
                return new RunResult(-1, out + "\n…（超时 " + timeoutSeconds + " 秒，已终止进程）", true);
            }
            try {
                reader.join(2000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            String out;
            synchronized (buf) {
                out = buf.toString(StandardCharsets.UTF_8);
            }
            return new RunResult(process.exitValue(), out, false);
        } catch (IOException e) {
            return new RunResult(-1, "无法执行 " + argv.get(0) + ": " + e.getMessage(), false);
        }
    }

    private static void killTree(Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (RuntimeException ignored) {
        }
        process.destroyForcibly();
    }

    /// The child environment: only what a package manager needs (PATH, HOME,
    /// proxy and TLS settings) — panel secrets are not passed — plus the
    /// non-interactive flags every manager honours.
    static void applyEnvironment(Map<String, String> env) {
        Map<String, String> inherited = System.getenv();
        env.clear();
        for (String key : List.of("PATH", "HOME", "USER", "LOGNAME", "SHELL", "TMPDIR",
                "http_proxy", "https_proxy", "HTTP_PROXY", "HTTPS_PROXY", "no_proxy", "NO_PROXY",
                "ALL_PROXY", "SSL_CERT_FILE", "SSL_CERT_DIR")) {
            String value = inherited.get(key);
            if (value != null && !value.isBlank()) {
                env.put(key, value);
            }
        }
        if (!env.containsKey("PATH")) {
            env.put("PATH", org.hdsl.rescue.core.HostPlatform.POSIX_DEFAULT_PATH);
        }
        env.put("LC_ALL", "C");
        env.put("LANG", "C");
        env.put("TERM", "dumb");
        env.put("DEBIAN_FRONTEND", "noninteractive");
        env.put("APT_LISTCHANGES_FRONTEND", "none");
        env.put("NEEDRESTART_MODE", "a");
    }
}
