/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.rescue;

import com.google.gson.JsonObject;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.hdsl.rescue.core.ToolRegistry;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/// The panel-side tools the rescue agent carries on top of the general set:
/// read-only diagnosis (status, logs, instance inspection) and the elevated
/// instance/maintenance actions.
///
/// Every diagnostic tool reads the data directory directly from disk rather
/// than asking a running manager, so the same answers are available in the
/// standalone TUI when the panel's web layer is down.
@NotNullByDefault
public final class RescuePanelTools {

    private final Path dataDir;
    private final @Nullable org.jackhuang.hmcl.web.chat.ChatStore chatStore;
    private final @Nullable org.jackhuang.hmcl.web.instance.InstanceRuntime dshRuntime;
    private final @Nullable org.jackhuang.hmcl.web.terminal.TerminalManager terminals;
    private final @Nullable org.jackhuang.hmcl.web.config.ServerConfig config;

    public RescuePanelTools(Path dataDir) {
        this(dataDir, null);
    }

    /// @param chatStore the panel's chat settings store, used by `WebSearch`
    ///                  to reuse 「聊天设置 → 联网搜索」 (providers, keys, cache);
    ///                  null hides `WebSearch` (bare deployment / tests)
    public RescuePanelTools(Path dataDir,
                            @Nullable org.jackhuang.hmcl.web.chat.ChatStore chatStore) {
        this(dataDir, chatStore, null, null, null);
    }

    /// The full form used by the panel: `dshRuntime`, `terminals` and `config`
    /// let `panel_instance_action` start/stop dsh, ZCode and brand instances
    /// in-process (the same runtime objects the HTTP servlets use), without
    /// going through HTTP or needing credentials.
    public RescuePanelTools(Path dataDir,
                            @Nullable org.jackhuang.hmcl.web.chat.ChatStore chatStore,
                            @Nullable org.jackhuang.hmcl.web.instance.InstanceRuntime dshRuntime,
                            @Nullable org.jackhuang.hmcl.web.terminal.TerminalManager terminals,
                            @Nullable org.jackhuang.hmcl.web.config.ServerConfig config) {
        this.dataDir = dataDir;
        this.chatStore = chatStore;
        this.dshRuntime = dshRuntime;
        this.terminals = terminals;
        this.config = config;
    }

    /// The registry of panel tools to merge into a session's tool set.
    public ToolRegistry registry() {
        ToolRegistry registry = new ToolRegistry()
                .register(new PanelStatusTool())
                .register(new ReadLogsTool())
                .register(new DiagnoseInstanceTool())
                .register(new InstanceActionTool());
        for (Tool tool : RescueExtraTools.registry(dataDir).all()) {
            registry.register(tool);
        }
        for (Tool tool : RescueWebTools.registry(dataDir, chatStore).all()) {
            registry.register(tool);
        }
        return registry;
    }

    /// The panel status report, shared by the `panel_status` tool and the
    /// overview API of the standalone management page.
    public String panelStatusText() {
        return new PanelStatusTool().execute(new JsonObject(), null);
    }

    /// The tail of `<data>/rescue/launch.log` (start/stop history).
    public String launchLogTail(int lines) {
        String text = tail(dataDir.resolve("rescue/launch.log"), lines, null);
        return text == null || text.isBlank() ? "(还没有启动或停止记录)" : text;
    }

    // ------------------------------------------------------------- helpers

    private static String run(String... command) {
        try {
            // 探针命令也走 agent 身份：面板在容器里是 root，不降权的 `node --version`
            // 之类会在 agent 的缓存目录里留下 root 属主文件。
            ProcessBuilder builder = org.jackhuang.hmcl.util.platform.Privileges
                    .agentProcessBuilder(List.of(command));
            builder.redirectErrorStream(true);
            Process process = builder.start();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            if (process.exitValue() != 0) {
                return null;
            }
            String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            return out.isEmpty() ? null : out.lines().findFirst().orElse("").trim();
        } catch (Exception e) {
            return null;
        }
    }

    private static String tail(Path file, int lines, @Nullable String filter) {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            List<String> all = Files.readAllLines(file, StandardCharsets.UTF_8);
            List<String> picked = new ArrayList<>();
            for (String line : all) {
                if (filter == null || filter.isBlank() || line.contains(filter)) {
                    picked.add(line);
                }
            }
            int from = Math.max(0, picked.size() - lines);
            return String.join("\n", picked.subList(from, picked.size()));
        } catch (IOException e) {
            return null;
        }
    }

    private List<Path> instanceDirs(String category) {
        Path dir = dataDir.resolve(category);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (var stream = Files.list(dir)) {
            return stream.filter(Files::isDirectory).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    // ------------------------------------------------------------- panel_status

    private final class PanelStatusTool implements Tool {
        @Override
        public String name() {
            return "panel_status";
        }

        @Override
        public String description() {
            return "Read the panel's own state: version, jar path, data directory, "
                    + "the Node/pnpm/Python/uv/git toolchain matrix, disk and memory, "
                    + "and a count of each instance category. Read-only, no approval.";
        }

        @Override
        public JsonObject parametersSchema() {
            return objectSchema(new JsonObject());
        }

        @Override
        public boolean mutates() {
            return false;
        }

        @Override
        public String execute(JsonObject args, ToolContext ctx) {
            StringBuilder out = new StringBuilder();
            out.append("面板状态\n");
            out.append("  java: ").append(System.getProperty("java.version")).append('\n');
            out.append("  os: ").append(System.getProperty("os.name")).append(" ")
                    .append(System.getProperty("os.arch")).append('\n');
            out.append("  dataDir: ").append(dataDir).append('\n');
            try {
                Path jar = Path.of(RescuePanelTools.class.getProtectionDomain()
                        .getCodeSource().getLocation().toURI());
                out.append("  jar: ").append(jar.toAbsolutePath().normalize()).append('\n');
            } catch (Exception ignored) {
            }
            out.append("\n工具链\n");
            out.append("  node:   ").append(or(run("node", "--version"))).append('\n');
            out.append("  pnpm:   ").append(or(run("pnpm", "--version"))).append('\n');
            out.append("  python: ").append(or(run("python3", "--version"))).append('\n');
            out.append("  uv:     ").append(or(run("uv", "--version"))).append('\n');
            out.append("  git:    ").append(or(run("git", "--version"))).append('\n');
            out.append("  ffmpeg: ").append(or(run("ffmpeg", "-version"))).append('\n');

            out.append("\n实例\n");
            out.append("  dsh:      ").append(instanceDirs("hdsl/instances").size()).append('\n');
            out.append("  brands:   ").append(countBrands()).append('\n');
            out.append("  minecraft:").append(instanceDirs("minecraft/instances").size()).append('\n');
            out.append("  zcode:    ").append(instanceDirs("zcode/instances").size()).append('\n');

            try {
                var store = Files.getFileStore(dataDir);
                long total = store.getTotalSpace() / (1024 * 1024);
                long usable = store.getUsableSpace() / (1024 * 1024);
                out.append("\n磁盘: ").append(usable).append(" MB 可用 / ").append(total).append(" MB\n");
            } catch (IOException ignored) {
            }
            long maxMem = Runtime.getRuntime().maxMemory() / (1024 * 1024);
            long usedMem = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory())
                    / (1024 * 1024);
            out.append("内存: ").append(usedMem).append(" MB 已用 / ").append(maxMem).append(" MB 上限\n");
            return out.toString();
        }

        private int countBrands() {
            Path brands = dataDir.resolve("brands");
            if (!Files.isDirectory(brands)) {
                return 0;
            }
            int count = 0;
            try (var stream = Files.list(brands)) {
                for (Path brand : stream.filter(Files::isDirectory).toList()) {
                    count += instanceDirs("brands/" + brand.getFileName() + "/instances").size();
                }
            } catch (IOException ignored) {
            }
            return count;
        }

        private String or(@Nullable String value) {
            return value == null ? "(未安装)" : value;
        }
    }

    // ------------------------------------------------------------- read_logs

    private final class ReadLogsTool implements Tool {
        @Override
        public String name() {
            return "panel_logs";
        }

        @Override
        public String description() {
            return "Read the tail of a panel or instance log. source can be "
                    + "'panel', an instance id, or a path relative to the data "
                    + "directory (e.g. brands/pi-web/instances/<id>/logs/pi-host.log). "
                    + "Supports tail line count and a keyword filter.";
        }

        @Override
        public JsonObject parametersSchema() {
            JsonObject props = new JsonObject();
            props.add("source", prop("string", "Log source: 'panel', an instance id, or a data-dir-relative path"));
            props.add("lines", prop("integer", "Number of tail lines (default 80, max 500)"));
            props.add("filter", prop("string", "Only lines containing this keyword (optional)"));
            return objectSchema(props, "source");
        }

        @Override
        public boolean mutates() {
            return false;
        }

        @Override
        public String execute(JsonObject args, ToolContext ctx) throws ToolException {
            String source = require(args, "source");
            int lines = Math.max(1, Math.min(500, intOr(args, "lines", 80)));
            String filter = str(args, "filter");

            List<Path> candidates = new ArrayList<>();
            if ("panel".equalsIgnoreCase(source)) {
                Path logs = dataDir.resolve("logs");
                if (Files.isDirectory(logs)) {
                    try (var stream = Files.list(logs)) {
                        List<Path> readable = stream.filter(Files::isRegularFile)
                                .filter(RescuePanelTools::isLogFile)
                                .filter(p -> org.hdsl.rescue.core.PermissionGate
                                        .secretMarker(p.toString()) == null)
                                .filter(p -> {
                                    try {
                                        Path real = p.toRealPath();
                                        return !Files.isSymbolicLink(p) && real.startsWith(logs);
                                    } catch (IOException e) {
                                        return false;
                                    }
                                })
                                .toList();
                        // Panel process logs (.log, newest first) are what "面板日志"
                        // means; the dated audit-*.jsonl files sort first by name but
                        // are served by panel_audit_log. Fall back to any log file
                        // when only jsonl is present.
                        List<Path> processLogs = readable.stream()
                                .filter(RescuePanelTools::isProcessLog)
                                .sorted(java.util.Comparator.comparingLong(
                                        RescuePanelTools::lastModifiedOrZero).reversed())
                                .limit(3)
                                .toList();
                        if (!processLogs.isEmpty()) {
                            candidates.addAll(processLogs);
                        } else {
                            readable.stream()
                                    .sorted(java.util.Comparator.comparingLong(
                                            RescuePanelTools::lastModifiedOrZero).reversed())
                                    .limit(3)
                                    .forEach(candidates::add);
                        }
                    } catch (IOException ignored) {
                    }
                }
            } else {
                // Try as a direct data-dir-relative path first, but only for a
                // real log file under the data directory: this endpoint is a
                // log reader, not a way to pull the account file or credentials
                // into model context (including through a symlink).
                Path direct = dataDir.resolve(source).normalize();
                if (direct.startsWith(dataDir) && Files.isRegularFile(direct)) {
                    Path real;
                    try {
                        real = direct.toRealPath();
                    } catch (IOException e) {
                        throw new ToolException("无法读取日志: " + source);
                    }
                    if (!real.startsWith(dataDir)
                            || org.hdsl.rescue.core.PermissionGate.secretMarker(real.toString()) != null
                            || org.hdsl.rescue.core.PermissionGate.secretMarker(direct.toString()) != null) {
                        throw new ToolException("拒绝读取敏感文件: " + source);
                    }
                    if (!isLogFile(real)) {
                        throw new ToolException("拒绝读取非日志文件（仅支持 .log / .txt / .out 或 logs/ 目录）: " + source);
                    }
                    candidates.add(real);
                } else {
                    // Treat as an instance id: gather its known log files.
                    collectInstanceLogs(source, candidates);
                }
            }
            if (candidates.isEmpty()) {
                throw new ToolException("找不到日志源 '" + source + "': 既不是可读文件，也不是已知实例");
            }
            StringBuilder out = new StringBuilder();
            for (Path file : candidates) {
                String content = tail(file, lines, filter);
                if (content != null && !content.isBlank()) {
                    out.append("=== ").append(file).append(" (tail ").append(lines).append(") ===\n")
                            .append(content).append("\n\n");
                }
            }
            return out.isEmpty() ? "(日志为空)" : out.toString();
        }

        private void collectInstanceLogs(String id, List<Path> candidates) {
            for (String category : List.of("hdsl/instances", "brands", "minecraft/instances",
                    "zcode/instances")) {
                Path base = dataDir.resolve(category);
                if (!Files.isDirectory(base)) {
                    continue;
                }
                // For brands, the id lives one level deeper under the brand dir.
                for (Path dir : expand(base, category.equals("brands"))) {
                    if (!dir.getFileName().toString().equals(id)) {
                        continue;
                    }
                    for (String logName : List.of("logs/pi-host.log", "logs/native.log",
                            "logs/latest.log", "logs/server.log", "latest.log", "server.log")) {
                        Path log = dir.resolve(logName);
                        if (isLogFileForInstance(log)) {
                            candidates.add(log);
                        }
                    }
                }
            }
        }

        private List<Path> expand(Path base, boolean oneLevelDeeper) {
            try (var stream = Files.list(base)) {
                List<Path> dirs = stream.filter(Files::isDirectory).toList();
                if (!oneLevelDeeper) {
                    return dirs;
                }
                List<Path> out = new ArrayList<>();
                for (Path brand : dirs) {
                    Path instances = brand.resolve("instances");
                    if (Files.isDirectory(instances)) {
                        try (var inner = Files.list(instances)) {
                            inner.filter(Files::isDirectory).forEach(out::add);
                        }
                    }
                }
                return out;
            } catch (IOException e) {
                return List.of();
            }
        }
    }

    // ------------------------------------------------------------- diagnose_instance

    private final class DiagnoseInstanceTool implements Tool {
        @Override
        public String name() {
            return "panel_diagnose_instance";
        }

        @Override
        public String description() {
            return "Inspect one instance: whether its directory and config exist, "
                    + "recent log errors, the SDK/Node version it expects, and whether "
                    + "its files are owned by root (a common cause of EACCES failures). "
                    + "Read-only, no approval.";
        }

        @Override
        public JsonObject parametersSchema() {
            JsonObject props = new JsonObject();
            props.add("id", prop("string", "The instance id to diagnose"));
            return objectSchema(props, "id");
        }

        @Override
        public boolean mutates() {
            return false;
        }

        @Override
        public String execute(JsonObject args, ToolContext ctx) throws ToolException {
            String id = require(args, "id");
            if (!validInstanceId(id)) {
                throw new ToolException("实例 id 不合法: " + id);
            }
            Path dir = findInstanceDir(id);
            if (dir == null) {
                throw new ToolException("找不到实例 '" + id + "'（已检查 dsh / brands / minecraft / zcode）");
            }
            StringBuilder out = new StringBuilder();
            out.append("实例: ").append(id).append('\n');
            out.append("目录: ").append(dir).append('\n');
            out.append("存在: ").append(Files.isDirectory(dir)).append('\n');

            // Ownership: a root-owned file an agent must write is the classic
            // EACCES cause.
            int rootOwned = 0;
            try (var stream = Files.walk(dir, 3)) {
                for (Path p : stream.toList()) {
                    try {
                        Object uid = Files.getAttribute(p, "unix:uid",
                                java.nio.file.LinkOption.NOFOLLOW_LINKS);
                        if (uid instanceof Integer && (Integer) uid == 0) {
                            rootOwned++;
                        }
                    } catch (Exception ignored) {
                    }
                }
            } catch (IOException ignored) {
            }
            out.append("root 属主文件(前3层): ").append(rootOwned)
                    .append(rootOwned > 0 ? "  ⚠ 可能导致 uid 1000 写失败" : "  ✓").append('\n');

            // Recent errors from known log files.
            for (String logName : List.of("logs/pi-host.log", "logs/native.log",
                    "logs/latest.log", "latest.log")) {
                Path log = dir.resolve(logName);
                if (!isLogFileForInstance(log) || !insideDataDir(dir)) {
                    continue;
                }
                String content = tail(log, 12, "error");
                if (content != null && !content.isBlank()) {
                    out.append("\n最近错误 (").append(logName).append("):\n").append(content).append('\n');
                    break;
                }
            }
            return out.toString();
        }

        private @Nullable Path findInstanceDir(String id) {
            return RescuePanelTools.this.findInstanceDir(id);
        }
    }

    /// Resolves an instance directory under the data directory, refusing
    /// symlink escapes (the directory must really live inside `<data>`).
    private @Nullable Path findInstanceDir(String id) {
        for (String category : List.of("hdsl/instances", "minecraft/instances", "zcode/instances")) {
            Path dir = dataDir.resolve(category).resolve(id);
            if (insideDataDir(dir)) {
                return dir;
            }
        }
        Path brands = dataDir.resolve("brands");
        if (Files.isDirectory(brands)) {
            try (var stream = Files.list(brands)) {
                for (Path brand : stream.filter(Files::isDirectory).toList()) {
                    Path dir = brand.resolve("instances").resolve(id);
                    if (insideDataDir(dir)) {
                        return dir;
                    }
                }
            } catch (IOException ignored) {
            }
        }
        return null;
    }

    private boolean insideDataDir(Path dir) {
        if (!Files.isDirectory(dir)) {
            return false;
        }
        try {
            Path base = dataDir.toAbsolutePath().normalize();
            Path target = dir.toAbsolutePath().normalize();
            if (!target.startsWith(base)) {
                return false;
            }
            return dir.toRealPath().startsWith(base);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static boolean isLogFileForInstance(Path file) {
        try {
            return Files.isRegularFile(file) && !Files.isSymbolicLink(file)
                    && org.hdsl.rescue.core.PermissionGate.secretMarker(file.toString()) == null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ------------------------------------------------------------- instance_action

    private final class InstanceActionTool implements Tool {
        @Override
        public String name() {
            return "panel_instance_action";
        }

        @Override
        public String description() {
            return "Manage a panel instance in-process (brand / dsh / zcode), using the panel's own runtime objects "
                    + "(no HTTP, no credentials). action=status is read-only and needs no scope; "
                    + "action=start|launch, stop, restart and repair require the 'instances:manage' developer scope "
                    + "(from the 全权限授权 developer-password card), and still go through the permission gate. "
                    + "status reports {kind, brand, id, state, error}; start waits for readiness (brand/zcode) or "
                    + "returns state=starting (dsh). NEVER use this on the panel itself.";
        }

        @Override
        public JsonObject parametersSchema() {
            JsonObject props = new JsonObject();
            props.add("action", prop("string", "status | start | stop | restart | repair (launch = start)"));
            props.add("id", prop("string", "The instance id"));
            return objectSchema(props, "action", "id");
        }

        @Override
        public boolean mutates() {
            return true;
        }

        @Override
        public String execute(JsonObject args, ToolContext ctx) throws ToolException {
            String action = require(args, "action").trim().toLowerCase(java.util.Locale.ROOT);
            String id = require(args, "id");
            if (!validInstanceId(id)) {
                throw new ToolException("实例 id 不合法: " + id);
            }
            return switch (action) {
                case "status" -> status(id);
                case "start", "launch" -> start(id);
                case "stop" -> stop(id);
                case "restart" -> restart(id);
                case "repair" -> repair(id);
                default -> throw new ToolException("未知 action: " + action
                        + "（支持 status / start / stop / restart / repair）");
            };
        }

        private String status(String id) throws ToolException {
            BrandHit hit = findBrandInstance(id);
            if (hit != null) {
                org.jackhuang.hmcl.web.brand.BrandRuntime.Status status =
                        org.jackhuang.hmcl.web.brand.BrandRuntime.status(id);
                return statusJson("brand", hit.brand().id(), id,
                        status.state().name().toLowerCase(java.util.Locale.ROOT), status.error());
            }
            org.jackhuang.hmcl.dsh.DshInstance dsh = org.jackhuang.hmcl.dsh.DshInstanceManager.find(id);
            if (dsh != null) {
                String state = dshRuntime == null ? "unknown" : dshRuntime.stateOf(id);
                return statusJson("dsh", "dsh", id, state.toLowerCase(java.util.Locale.ROOT), null);
            }
            org.jackhuang.hmcl.web.zcode.ZcodeInstanceManager zmanager = zcodeManager();
            org.jackhuang.hmcl.web.zcode.ZcodeInstance zinst = zmanager.find(id);
            if (zinst != null) {
                org.jackhuang.hmcl.web.zcode.ZcodeRuntime.Status status =
                        org.jackhuang.hmcl.web.zcode.ZcodeRuntime.status(id);
                return statusJson("zcode", "zcode", id,
                        status.state().name().toLowerCase(java.util.Locale.ROOT), status.error());
            }
            throw new ToolException("找不到实例 '" + id + "'（已检查 brands / dsh / zcode）");
        }

        private String start(String id) throws ToolException {
            BrandHit hit = findBrandInstance(id);
            if (hit != null) {
                if (org.jackhuang.hmcl.web.brand.BrandRuntime.isRunning(id)) {
                    return status(id);
                }
                org.jackhuang.hmcl.web.brand.BrandPaths.bind(dataDir);
                org.jackhuang.hmcl.web.brand.BrandRuntime.bindPolicy(
                        new org.jackhuang.hmcl.web.brand.BrandPolicy(dataDir), dataDir);
                Path packageDir = org.jackhuang.hmcl.web.brand.BrandInstaller.packageDir(
                        hit.brand(), hit.root(), hit.instance().version());
                if (packageDir == null) {
                    throw new ToolException("品牌 " + hit.brand().id() + " 的版本 " + hit.instance().version()
                            + " 尚未安装（先安装对应 release）");
                }
                if (terminals != null) {
                    terminals.terminate(hit.brand().id(), id);
                }
                org.jackhuang.hmcl.web.brand.BrandRuntime.Status status =
                        org.jackhuang.hmcl.web.brand.BrandRuntime.launch(
                                hit.brand(), hit.manager(), hit.instance(), publicHost(), packageDir);
                if (status.state() == org.jackhuang.hmcl.web.brand.BrandRuntime.State.ERROR) {
                    throw new ToolException("启动品牌实例失败: " + status.error());
                }
                return statusJson("brand", hit.brand().id(), id,
                        status.state().name().toLowerCase(java.util.Locale.ROOT), status.error());
            }
            org.jackhuang.hmcl.dsh.DshInstance dsh = org.jackhuang.hmcl.dsh.DshInstanceManager.find(id);
            if (dsh != null) {
                if (dshRuntime == null) {
                    throw new ToolException("dsh 运行时未注入，无法启停（独立 TUI 下不可用）");
                }
                if (terminals != null) {
                    terminals.terminate("dsh", id);
                }
                String state = dshRuntime.stateOf(id);
                if ("RUNNING".equals(state) || "STARTING".equals(state)) {
                    return statusJson("dsh", "dsh", id, state.toLowerCase(java.util.Locale.ROOT), null);
                }
                if ("STOPPING".equals(state)) {
                    throw new ToolException("实例正在停止中，请稍后再试");
                }
                if (!org.jackhuang.hmcl.dsh.DshVersionManager.isUsable(dsh)) {
                    throw new ToolException("dsh 版本尚未安装完整（请先在面板完成安装）: " + dsh.version());
                }
                dshRuntime.launchAsync(dsh, publicHost());
                return statusJson("dsh", "dsh", id, "starting", null);
            }
            org.jackhuang.hmcl.web.zcode.ZcodeInstanceManager zmanager = zcodeManager();
            org.jackhuang.hmcl.web.zcode.ZcodeInstance zinst = zmanager.find(id);
            if (zinst != null) {
                Path packageDir = zcodePackageDir(zinst);
                if (!Files.isRegularFile(packageDir.resolve("bin/zcode.mjs"))) {
                    throw new ToolException("ZCode 版本 " + (zinst.version() == null ? "(current)" : zinst.version())
                            + " 还没有构建（缺 bin/zcode.mjs）: " + packageDir);
                }
                if (terminals != null) {
                    terminals.terminate(org.jackhuang.hmcl.web.terminal.ZcodeTui.BRAND, id);
                }
                Path node;
                try {
                    node = org.jackhuang.hmcl.web.terminal.ZcodeTui.resolveNode(
                            config == null ? null : config.zcode.nodePath);
                } catch (IOException e) {
                    throw new ToolException("找不到可用的 Node.js: " + e.getMessage(), e);
                }
                java.util.Map<String, String> env = new java.util.HashMap<>(System.getenv());
                env.put("PATH", node.getParent() + java.io.File.pathSeparator
                        + env.getOrDefault("PATH", ""));
                org.jackhuang.hmcl.web.zcode.ZcodeRuntime.Status status =
                        org.jackhuang.hmcl.web.zcode.ZcodeRuntime.launch(
                                zmanager, zinst, env, node.toString(), packageDir);
                if (status.state() == org.jackhuang.hmcl.web.zcode.ZcodeRuntime.State.ERROR) {
                    throw new ToolException("启动 ZCode 失败: " + status.error());
                }
                return statusJson("zcode", "zcode", id,
                        status.state().name().toLowerCase(java.util.Locale.ROOT), status.error());
            }
            throw new ToolException("找不到实例 '" + id + "'（已检查 brands / dsh / zcode）");
        }

        private String stop(String id) throws ToolException {
            BrandHit hit = findBrandInstance(id);
            if (hit != null) {
                if (terminals != null) {
                    terminals.terminate(hit.brand().id(), id);
                }
                org.jackhuang.hmcl.web.brand.BrandRuntime.stop(id);
                org.jackhuang.hmcl.web.brand.BrandRuntime.Status status =
                        org.jackhuang.hmcl.web.brand.BrandRuntime.status(id);
                return statusJson("brand", hit.brand().id(), id,
                        status.state().name().toLowerCase(java.util.Locale.ROOT), status.error());
            }
            org.jackhuang.hmcl.dsh.DshInstance dsh = org.jackhuang.hmcl.dsh.DshInstanceManager.find(id);
            if (dsh != null) {
                if (dshRuntime == null) {
                    throw new ToolException("dsh 运行时未注入，无法启停（独立 TUI 下不可用）");
                }
                if (terminals != null) {
                    terminals.terminate("dsh", id);
                }
                String state = dshRuntime.stateOf(id);
                if ("RUNNING".equals(state) || "STARTING".equals(state) || "STOPPING".equals(state)) {
                    dshRuntime.stopAsync(id);
                    return statusJson("dsh", "dsh", id, "stopping", null);
                }
                return statusJson("dsh", "dsh", id, "stopped", null);
            }
            org.jackhuang.hmcl.web.zcode.ZcodeInstanceManager zmanager = zcodeManager();
            org.jackhuang.hmcl.web.zcode.ZcodeInstance zinst = zmanager.find(id);
            if (zinst != null) {
                if (terminals != null) {
                    terminals.terminate(org.jackhuang.hmcl.web.terminal.ZcodeTui.BRAND, id);
                }
                org.jackhuang.hmcl.web.zcode.ZcodeRuntime.stop(id);
                org.jackhuang.hmcl.web.zcode.ZcodeRuntime.Status status =
                        org.jackhuang.hmcl.web.zcode.ZcodeRuntime.status(id);
                return statusJson("zcode", "zcode", id,
                        status.state().name().toLowerCase(java.util.Locale.ROOT), status.error());
            }
            throw new ToolException("找不到实例 '" + id + "'（已检查 brands / dsh / zcode）");
        }

        private String restart(String id) throws ToolException {
            BrandHit hit = findBrandInstance(id);
            if (hit != null) {
                stop(id);
                return start(id);
            }
            org.jackhuang.hmcl.dsh.DshInstance dsh = org.jackhuang.hmcl.dsh.DshInstanceManager.find(id);
            if (dsh != null) {
                stop(id);
                if (dshRuntime != null) {
                    long deadline = System.currentTimeMillis() + 20_000;
                    while (System.currentTimeMillis() < deadline) {
                        String state = dshRuntime.stateOf(id);
                        if ("RUNNING".equals(state) || "STARTING".equals(state)) {
                            return status(id);
                        }
                        if ("STOPPED".equals(state) || "CREATED".equals(state) || "ERROR".equals(state)) {
                            break;
                        }
                        try {
                            Thread.sleep(250);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
                return start(id);
            }
            org.jackhuang.hmcl.web.zcode.ZcodeInstanceManager zmanager = zcodeManager();
            org.jackhuang.hmcl.web.zcode.ZcodeInstance zinst = zmanager.find(id);
            if (zinst != null) {
                stop(id);
                return start(id);
            }
            throw new ToolException("找不到实例 '" + id + "'（已检查 brands / dsh / zcode）");
        }

        private String repair(String id) throws ToolException {
            Path dir = findInstanceDir(id);
            if (dir == null) {
                throw new ToolException("找不到实例 '" + id + "'");
            }
            int handed = org.jackhuang.hmcl.util.platform.Privileges.handTreeToAgent(dir);
            return "已修复 " + id + "：移交 " + handed + " 个条目给 agent（uid 1000）";
        }
    }

    private record BrandHit(org.jackhuang.hmcl.web.brand.Brand brand,
                            org.jackhuang.hmcl.web.brand.BrandInstanceManager manager,
                            org.jackhuang.hmcl.web.brand.BrandInstance instance,
                            Path root) {
    }

    private @Nullable BrandHit findBrandInstance(String id) {
        Path brandsRoot = dataDir.resolve("brands");
        if (!Files.isDirectory(brandsRoot)) {
            return null;
        }
        for (org.jackhuang.hmcl.web.brand.Brand brand : org.jackhuang.hmcl.web.brand.Brand.values()) {
            Path root = brandsRoot.resolve(brand.id());
            org.jackhuang.hmcl.web.brand.BrandInstanceManager manager =
                    new org.jackhuang.hmcl.web.brand.BrandInstanceManager(brand, root.resolve("instances"));
            org.jackhuang.hmcl.web.brand.BrandInstance instance = manager.find(id);
            if (instance != null) {
                return new BrandHit(brand, manager, instance, root);
            }
        }
        return null;
    }

    private org.jackhuang.hmcl.web.zcode.ZcodeInstanceManager zcodeManager() {
        return new org.jackhuang.hmcl.web.zcode.ZcodeInstanceManager(
                dataDir.resolve("zcode").resolve("instances"));
    }

    private Path zcodePackageDir(org.jackhuang.hmcl.web.zcode.ZcodeInstance instance) {
        Path root = dataDir.resolve("zcode");
        String configured = config == null ? null : config.zcode.packageDir;
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured).toAbsolutePath().normalize();
        }
        String version = instance.version();
        if (version == null || version.isBlank()) {
            return org.jackhuang.hmcl.web.zcode.ZcodeBuilder.currentPackage(root);
        }
        Path direct = root.resolve("releases").resolve(version);
        if (Files.isRegularFile(direct.resolve("bin/zcode.mjs"))) {
            return direct;
        }
        String stripped = version.startsWith("v") || version.startsWith("V") ? version.substring(1) : version;
        Path byVersion = root.resolve("releases").resolve(stripped);
        if (Files.isRegularFile(byVersion.resolve("bin/zcode.mjs"))) {
            return byVersion;
        }
        return org.jackhuang.hmcl.web.zcode.ZcodeBuilder.currentPackage(root);
    }

    private @Nullable String publicHost() {
        if (config == null || config.publicBaseUrl == null || config.publicBaseUrl.isBlank()) {
            return null;
        }
        try {
            String host = java.net.URI.create(config.publicBaseUrl.trim()).getHost();
            return host == null || host.isBlank() ? null : host;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String statusJson(String kind, String brand, String id, String state, @Nullable String error) {
        JsonObject o = new JsonObject();
        o.addProperty("kind", kind);
        o.addProperty("brand", brand);
        o.addProperty("id", id);
        o.addProperty("state", state);
        if (error != null && !error.isBlank()) {
            o.addProperty("error", error);
        }
        return o.toString();
    }

    // ------------------------------------------------------------- small helpers

    private static boolean isLogFile(Path file) {
        String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        if (name.endsWith(".log") || name.endsWith(".txt") || name.endsWith(".out")) {
            return true;
        }
        String path = file.toString().replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        return path.contains("/logs/");
    }

    /// A panel process log (e.g. `2026-12-18T12-53-01.log`) as opposed to a
    /// dated audit JSONL. `panel logs` should show what the panel wrote, not
    /// the login audit trail (that is `panel_audit_log`).
    private static boolean isProcessLog(Path file) {
        String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        return name.endsWith(".log") || name.endsWith(".txt") || name.endsWith(".out");
    }

    private static long lastModifiedOrZero(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static boolean validInstanceId(String id) {
        return id != null && id.matches("[A-Za-z0-9][A-Za-z0-9._-]*")
                && !id.equals(".") && !id.equals("..") && !id.contains("..");
    }

    private static JsonObject objectSchema(JsonObject props, String... required) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", props);
        if (required.length > 0) {
            com.google.gson.JsonArray req = new com.google.gson.JsonArray();
            for (String name : required) {
                req.add(name);
            }
            schema.add("required", req);
        }
        return schema;
    }

    private static JsonObject prop(String type, String description) {
        JsonObject p = new JsonObject();
        p.addProperty("type", type);
        p.addProperty("description", description);
        return p;
    }

    private static @Nullable String str(JsonObject args, String key) {
        return args != null && args.has(key) && args.get(key).isJsonPrimitive()
                ? args.get(key).getAsString() : null;
    }

    private static String require(JsonObject args, String key) throws ToolException {
        String v = str(args, key);
        if (v == null || v.isBlank()) {
            throw new ToolException(key + " is required");
        }
        return v;
    }

    private static int intOr(JsonObject args, String key, int fallback) {
        return args != null && args.has(key) && args.get(key).isJsonPrimitive()
                ? args.get(key).getAsInt() : fallback;
    }
}
