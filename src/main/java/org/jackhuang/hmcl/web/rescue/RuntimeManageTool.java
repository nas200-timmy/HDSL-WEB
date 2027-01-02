/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 */
package org.jackhuang.hmcl.web.rescue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.hdsl.rescue.core.PermissionMode;
import org.hdsl.rescue.core.RuntimePolicy;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jackhuang.hmcl.dsh.DshException;
import org.jackhuang.hmcl.dsh.NodeChannels;
import org.jackhuang.hmcl.dsh.NodeRelease;
import org.jackhuang.hmcl.dsh.NodeRuntime;
import org.jackhuang.hmcl.dsh.NodeRuntimeManager;
import org.jackhuang.hmcl.dsh.NodeSelection;
import org.jackhuang.hmcl.dsh.NodeSource;
import org.jackhuang.hmcl.util.logging.Logger;
import org.jackhuang.hmcl.web.audit.AuditLog;
import org.jackhuang.hmcl.web.config.ServerConfig;
import org.jackhuang.hmcl.web.node.NodeEnvironment;
import org.jackhuang.hmcl.web.task.TaskService;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/// Managed-runtime tool for the Rescue agent: query real runtime state on demand,
/// install missing Node.js runtimes through the panel's own task pipeline, and
/// remove only unreferenced managed versions.
///
/// Safety contract:
/// - `list` and `resolve` are read-only and never ask for approval.
/// - `install`, `uninstall` and `cleanup` require the `root:system` developer scope.
/// - In `yolo` (完全自动) mode mutations run automatically; the model is instructed
///   (by the schema and by the returned text) to state what it is doing.
/// - In any other mode every mutation returns `ASK` and waits on an approval card.
///   The card calls [#approvalPreview(JsonObject)] to show the model's declaration
///   and the consumers currently resolving to the target version in real time.
/// - Uninstall never exposes a `force` flag. It reuses [NodeEnvironment]'s exact
///   protections (refuse while consumers resolve to it, while it is a default
///   selection, or while it is a consumer's `lastGood`), so an active runtime
///   cannot be deleted even in 完全自动 mode.
@NotNullByDefault
final class RuntimeManageTool implements Tool {

    private static final long INSTALL_WAIT_TIMEOUT_MINUTES = 5;

    private final Path dataDir;
    private final @Nullable ServerConfig config;
    private final @Nullable TaskService tasks;

    RuntimeManageTool(Path dataDir, @Nullable ServerConfig config, @Nullable TaskService tasks) {
        this.dataDir = dataDir;
        this.config = config;
        this.tasks = tasks;
    }

    @Override
    public String name() {
        return RuntimePolicy.TOOL_NAME;
    }

    @Override
    public String description() {
        return "Query, install and safely clean up the panel's managed runtimes (Node.js with pnpm) "
                + "and locate Java/Python runtimes — use this instead of assuming runtimes are on PATH. "
                + "action=list (default) returns live system + managed paths, pnpm availability and who "
                + "currently uses each runtime; action=resolve checks which runtime satisfies a selector "
                + "(e.g. auto, 22, 24, or x.y.z). These two are read-only and run freely. "
                + "action=install installs a managed Node.js via the panel task pipeline (waits for completion; "
                + "params: version=x.y.z or channel=22|24|lts|current, source=mirror|official, declaration). "
                + "action=uninstall removes ONE exact managed version (params: version=x.y.z, declaration) — "
                + "it REFUSES while any instance/brand consumer uses it, or when it is the default or a "
                + "last-good fallback; there is NO force flag and it never touches system Node/Java/Python "
                + "or arbitrary directories. action=cleanup removes only unreferenced old versions beyond "
                + "keepPerMajor (default 2). Install/uninstall/cleanup require root:system scope; in 完全自动 "
                + "(yolo) mode they run without an approval card (you MUST briefly tell the user what you are "
                + "about to do and who uses it before calling, and pass a clear `declaration`); in any other "
                + "permission mode they pause on a user approval card. Prefer install over uninstall when "
                + "switching versions: old versions cost only disk space.";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject p = new JsonObject();
        p.add("action", enumProp(List.of("list", "resolve", "install", "uninstall", "cleanup"),
                "list=查询（默认）；resolve=解析需求；install=安装托管 Node；uninstall=卸载指定精确版本；cleanup=安全清理无引用旧版本"));
        p.add("type", prop("string", "运行时类型，当前支持 node（默认）。list 也会一并列出 Java/Python 已知路径供参考。"));
        p.add("version", prop("string", "精确版本号，如 24.24.0（install/uninstall 使用；uninstall 必须精确到 x.y.z）。"));
        p.add("channel", prop("string", "安装大版本渠道：22、24、26、lts、current，或不填自动选受支持最新稳定版（install 使用）。"));
        p.add("selector", prop("string", "resolve 使用的选择器：auto、22、22.23.1 等（默认 auto）。"));
        p.add("source", enumProp(List.of("mirror", "official"), "下载源，默认 mirror（国内镜像）。"));
        p.add("keepPerMajor", prop("integer", "cleanup 每个大版本至少保留几个无引用运行时（默认 2，最小 1）。"));
        p.add("declaration", prop("string", "变更操作前你的明确声明：你正在做什么、为什么需要它。卸载时审批卡片会把这句话连同当前占用情况展示给用户。"));
        return schema(p, "action");
    }

    @Override
    public boolean mutates() {
        return true; // per-action mutability is decided by PermissionGate via RuntimePolicy
    }

    @Override
    public @Nullable String approvalPreview(JsonObject args) {
        String action = RuntimePolicy.actionOf(args);
        if (!RuntimePolicy.isMutating(args)) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        String decl = stringArg(args, "declaration");
        sb.append("声明：").append(decl == null || decl.isBlank() ? "（模型未填写 declaration）" : decl).append('\n');
        switch (action) {
            case "install" -> {
                String target = firstNonBlank(stringArg(args, "version"), stringArg(args, "channel"), "自动选择受支持最新版");
                sb.append("操作：安装面板托管 Node.js（").append(target).append("），存放在数据目录内，不动系统运行时。");
            }
            case "uninstall" -> {
                String version = normalizeVersion(stringArg(args, "version"));
                sb.append("操作：卸载面板托管 Node.js ").append(version == null ? "?" : version).append('\n');
                appendUsageForVersion(sb, version);
            }
            case "cleanup" -> {
                int keep = intArg(args, "keepPerMajor", 2);
                sb.append("操作：清理超出每大版本保留数（").append(keep).append("）且完全无人引用的旧托管 Node。\n");
                appendCleanupCandidates(sb, keep);
            }
            default -> {
                return null;
            }
        }
        return sb.toString();
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws ToolException {
        String action = RuntimePolicy.actionOf(args);
        if (action.isEmpty()) {
            action = "list";
        }
        String type = stringArg(args, "type");
        if (type != null && !type.equalsIgnoreCase("node")) {
            throw new ToolException("目前管理动作只支持 type=node（Java/Python 可用 action=list 查看路径）；收到 type=" + type);
        }
        switch (action) {
            case "list" -> {
                return listJson().toString();
            }
            case "resolve" -> {
                return resolveJson(args).toString();
            }
            case "install" -> {
                return install(args, ctx);
            }
            case "uninstall" -> {
                return uninstall(args, ctx);
            }
            case "cleanup" -> {
                return cleanup(args, ctx);
            }
            default -> throw new ToolException("未知 action: " + action + "；支持 list|resolve|install|uninstall|cleanup");
        }
    }

    private JsonObject listJson() {
        JsonObject out = new JsonObject();
        NodeEnvironment env = environment();
        // 直接从传入的 dataDir 扫描托管目录，不依赖 JVM 全局静态常量初始化顺序。
        JsonObject system = new JsonObject();
        String pathEnv = System.getenv("PATH");
        system.addProperty("PATH", pathEnv == null ? "" : pathEnv);
        for (String bin : List.of("node", "npm", "pnpm", "java", "python3", "python")) {
            system.addProperty(bin, probePath(bin));
        }
        out.add("system", system);
        out.addProperty("defaultSelector", env == null ? "auto" : env.defaultSelector());

        JsonArray arr = new JsonArray();
        List<NodeEnvironment.Consumer> consumers = env == null ? List.of() : env.consumers();
        Path managedRoot = managedRoot();
        if (Files.isDirectory(managedRoot)) {
            try (var stream = Files.list(managedRoot)) {
                for (Path dir : stream.filter(Files::isDirectory).sorted(java.util.Comparator.reverseOrder()).toList()) {
                    String version = dir.getFileName().toString();
                    var layout = org.jackhuang.hmcl.dsh.RuntimeLayout.CURRENT;
                    Path nodeBin = layout.node(dir);
                    Path pnpmBin = layout.pnpm(dir);
                    if (!layout.isUsable(dir) || version.startsWith(".")) continue;
                    JsonObject item = new JsonObject();
                    item.addProperty("version", version);
                    item.addProperty("node", nodeBin.toString());
                    item.addProperty("pnpm", isStartableFile(pnpmBin) ? pnpmBin.toString() : "");
                    item.addProperty("usable", isStartableFile(nodeBin));
                    item.addProperty("default", env != null && env.isPinnedAsDefault(version));
                    item.addProperty("lastGood", env != null && env.isLastGood(version));
                    JsonArray usedBy = new JsonArray();
                    List<String> labels = new java.util.ArrayList<>();
                    for (NodeEnvironment.Consumer c : consumers) {
                        if ("task".equals(c.kind())) continue;
                        if (version.equals(c.resolved())) labels.add(c.label() + (c.running() ? "（运行中）" : ""));
                    }
                    for (String label : labels) usedBy.add(label);
                    item.add("usedBy", usedBy);
                    arr.add(item);
                }
            } catch (IOException ignored) {
            }
        }
        out.add("managedNode", arr);

        JsonArray other = new JsonArray();
        boolean win = org.jackhuang.hmcl.util.platform.OperatingSystem.CURRENT_OS
                == org.jackhuang.hmcl.util.platform.OperatingSystem.WINDOWS;
        addOtherCandidates(other, "java", dataDir.resolve("minecraft/java"), win ? "bin/java.exe" : "bin/java");
        addOtherCandidates(other, "python", dataDir.resolve("toolchains/python"), win ? "python.exe" : "bin/python3");
        out.add("otherManagedPaths", other);
        return out;
    }

    private static boolean isStartableFile(Path p) {
        if (!Files.isRegularFile(p)) return false;
        return org.jackhuang.hmcl.util.platform.OperatingSystem.CURRENT_OS
                == org.jackhuang.hmcl.util.platform.OperatingSystem.WINDOWS || Files.isExecutable(p);
    }

    private static void addOtherCandidates(JsonArray target, String name, Path root, String relBin) {
        if (!Files.isDirectory(root)) return;
        try (var stream = Files.list(root)) {
            for (Path dir : stream.filter(Files::isDirectory).sorted().toList()) {
                Path bin = dir.resolve(relBin).normalize();
                if (isStartableFile(bin)) {
                    JsonObject o = new JsonObject();
                    o.addProperty("type", name);
                    o.addProperty("bin", bin.toString());
                    o.addProperty("verifiedExecutable", true);
                    target.add(o);
                }
            }
        } catch (IOException ignored) {
        }
    }

    private JsonObject resolveJson(JsonObject args) {
        String selector = firstNonBlank(stringArg(args, "selector"), "auto");
        boolean needsPnpm = args.has("needsPnpm") && args.get("needsPnpm").isJsonPrimitive()
                && args.get("needsPnpm").getAsBoolean();
        NodeSelection.Resolution resolution = NodeSelection.resolve(NodeSelection.parse(selector), null, needsPnpm);
        JsonObject out = new JsonObject();
        out.addProperty("selector", selector);
        out.addProperty("needsPnpm", needsPnpm);
        out.addProperty("compatible", resolution.compatible());
        out.addProperty("source", resolution.source().name().toLowerCase(java.util.Locale.ROOT));
        out.addProperty("version", resolution.version() == null ? "" : resolution.version());
        if (resolution.runtime() != null) {
            out.addProperty("node", resolution.runtime().node().toString());
            out.addProperty("pnpm", resolution.runtime().pnpm() != null
                    ? resolution.runtime().pnpm().toString() : "");
        }
        return out;
    }

    private String install(JsonObject args, ToolContext ctx) throws ToolException {
        if (tasks == null) {
            throw new ToolException("当前环境没有后台任务服务，无法安装；请在面板「设置 → Node.js」一键安装");
        }
        NodeSource source = stringArg(args, "source") != null
                ? NodeSource.of(stringArg(args, "source")) : NodeSource.MIRROR;
        String version = normalizeVersion(stringArg(args, "version"));
        String channel = stringArg(args, "channel");
        String requestedLabel = version != null ? version
                : (channel != null && !channel.isBlank() ? "channel:" + channel : "latest-supported");

        String before = listJson().toString();
        TaskService.Task task = tasks.submit("node-install", null, live -> {
            String picked = version;
            if (picked == null) {
                picked = resolveInstallVersion(channel, source);
            }
            live.update("Installing Node.js " + picked, -1);
            NodeRuntime installed = NodeRuntimeManager.install(picked, source,
                    stage -> live.update(stage, -1));
            if (channel != null && !channel.isBlank() && channel.matches("\\d+|lts|current")) {
                NodeChannels.record(channel, installed.version());
            }
            return "Installed Node.js " + installed.version();
        });
        AuditLog.log(AuditLog.Channel.WEB, "node.install", requestedLabel, "submitted-by-rescue", "rescue-agent", "in-process");

        long deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(INSTALL_WAIT_TIMEOUT_MINUTES);
        while (System.currentTimeMillis() < deadline) {
            if (ctx != null && ctx.isCancelled()) {
                tasks.cancel(task.id());
                throw new ToolException("安装已被取消");
            }
            var infoOpt = tasks.get(task.id());
            if (infoOpt.isPresent()) {
                var info = infoOpt.get();
                String state = info.state();
                if ("done".equalsIgnoreCase(state)) {
                    JsonObject result = new JsonObject();
                    result.addProperty("ok", true);
                    result.addProperty("taskId", task.id());
                    result.addProperty("message", info.message());
                    result.addProperty("declaration", stringArg(args, "declaration"));
                    result.add("after", listJson());
                    return result.toString();
                }
                if ("failed".equalsIgnoreCase(state) || "cancelled".equalsIgnoreCase(state)) {
                    String err = info.error() != null ? info.error() : info.message();
                    throw new ToolException("托管 Node 安装失败（" + state + "）：" + err
                            + "。若报 libstdc++/libatomic 缺失，请先在数据目录安装 bootstrap 运行时闭包。");
                }
            }
            try {
                Thread.sleep(800L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ToolException("安装等待被中断");
            }
        }
        throw new ToolException("安装超过 5 分钟仍在进行，后台任务 taskId=" + task.id()
                + "，请稍后用 action=list 查看结果");
    }

    private static String resolveInstallVersion(@Nullable String channel, NodeSource source) throws DshException {
        String wanted = channel == null || channel.isBlank() ? "lts" : channel.trim().toLowerCase(java.util.Locale.ROOT);
        for (NodeRelease r : NodeRuntimeManager.fetchReleases(source)) {
            String v = r.version();
            if (v.contains("-")) continue;
            if (!org.jackhuang.hmcl.dsh.DshNodeRuntime.isSupportedNodeVersion(v)) continue;
            int major = Integer.parseInt(v.split("\\.")[0]);
            if (wanted.equals("current") || (wanted.equals("lts") && major % 2 == 0)
                    || String.valueOf(major).equals(wanted)) {
                return v;
            }
        }
        throw new DshException("未找到符合面版支持范围（" + org.jackhuang.hmcl.dsh.DshNodeRuntime.requirement()
                + "）的 " + wanted + " 稳定版 Node.js");
    }

    private String uninstall(JsonObject args, ToolContext ctx) throws ToolException {
        String version = normalizeVersion(stringArg(args, "version"));
        if (version == null || !version.matches("\\d+\\.\\d+\\.\\d+")) {
            throw new ToolException("uninstall 的 version 必须是精确版本号（如 24.24.0），不支持区间、通配符或 latest");
        }
        if (args.has("force")) {
            throw new ToolException("不支持 force 参数：仍在被依赖的托管运行时绝不强删");
        }
        Path runtimesRoot = managedRoot();
        Path targetDir = runtimesRoot.resolve(version).normalize();
        if (!targetDir.getParent().equals(runtimesRoot) || !Files.isDirectory(targetDir)) {
            throw new ToolException("Node.js " + version + " 未在面板托管目录中安装（仅允许卸载面板托管的 Node）");
        }
        // Path containment guard: resolved directory must be a direct child of runtimes/.
        Path real;
        try {
            real = targetDir.toRealPath();
        } catch (IOException e) {
            throw new ToolException("无法解析运行时目录: " + e.getMessage());
        }
        if (!real.getParent().equals(runtimesRoot) || !real.getFileName().toString().equals(version)) {
            throw new ToolException("拒绝卸载非标准托管路径: " + real);
        }

        NodeEnvironment env = environment();
        String usageSummary = describeUsage(version, env);
        if (env != null) {
            List<NodeEnvironment.Consumer> consumers = env.consumersOf(version);
            if (!consumers.isEmpty()) {
                throw new ToolException("拒绝卸载：Node.js " + version + " 仍被以下使用者依赖（不会强删）。\n"
                        + usageSummary + "\n请先把这些实例的运行时切换到其它版本，或保留该版本（占用磁盘但不影响运行）。");
            }
            if (env.isPinnedAsDefault(version)) {
                throw new ToolException("拒绝卸载：Node.js " + version + " 被设为默认运行时。\n" + usageSummary);
            }
            if (env.isLastGood(version)) {
                throw new ToolException("拒绝卸载：Node.js " + version + " 是某实例上次成功启动的回滚版本（lastGood）。\n" + usageSummary);
            }
        }

        try {
            org.jackhuang.hmcl.util.io.FileUtils.deleteDirectory(real);
        } catch (IOException e) {
            throw new ToolException("卸载失败，无法删除目录 " + real + "：" + e.getMessage(), e);
        }
        try {
            org.jackhuang.hmcl.dsh.NodeChannels.forget(version);
        } catch (RuntimeException ignored) {
        }
        AuditLog.log(AuditLog.Channel.WEB, "node.uninstall", version, "success-by-rescue", "rescue-agent", "in-process");
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("removed", version);
        result.addProperty("freedPath", real.toString());
        result.addProperty("usageBeforeRemoval", usageSummary);
        result.addProperty("declaration", stringArg(args, "declaration"));
        result.addProperty("reminder", "请在你的回复里向用户明确说明你卸载了 Node.js " + version + "，且卸载前它没有任何实例依赖。");
        return result.toString();
    }

    private String cleanup(JsonObject args, ToolContext ctx) throws ToolException {
        NodeEnvironment env = environment();
        if (env == null) {
            throw new ToolException("当前环境无法查询实例依赖，为安全起见拒绝执行批量清理；请用 action=list 确认后逐个 uninstall 无引用的版本");
        }
        int keep = intArg(args, "keepPerMajor", 2);
        if (keep < 1) keep = 1;
        List<String> removed = env.gc(keep);
        AuditLog.log(AuditLog.Channel.WEB, "node.gc", removed.isEmpty() ? "nothing" : String.join(",", removed),
                "success-by-rescue", "rescue-agent", "in-process");
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        JsonArray arr = new JsonArray();
        for (String v : removed) arr.add(v);
        result.add("removed", arr);
        result.addProperty("keepPerMajor", keep);
        return result.toString();
    }

    private void appendUsageForVersion(StringBuilder sb, @Nullable String version) {
        if (version == null) return;
        sb.append(describeUsage(version, environment()));
    }

    private void appendCleanupCandidates(StringBuilder sb, int keep) {
        NodeEnvironment env = environment();
        if (env == null) return;
        sb.append("当前已安装版本及引用情况：\n");
        for (NodeEnvironment.Runtime r : env.view().runtimes()) {
            sb.append("  - Node ").append(r.version()).append("：使用方=")
                    .append(r.usedBy().isEmpty() ? "无" : String.join("、", r.usedBy()))
                    .append("，lastGood=").append(env.isLastGood(r.version()))
                    .append("，默认=").append(env.isPinnedAsDefault(r.version())).append('\n');
        }
    }

    private String describeUsage(String version, @Nullable NodeEnvironment env) {
        StringBuilder sb = new StringBuilder("当前谁在用 Node.js ").append(version).append("：\n");
        if (env == null) {
            return sb.append("  无法读取实时依赖列表（环境缺少 config）").toString();
        }
        List<NodeEnvironment.Consumer> list = env.consumersOf(version);
        if (list.isEmpty()) {
            sb.append("  没有任何 dsh/品牌实例解析使用此版本");
        } else {
            for (NodeEnvironment.Consumer c : list) {
                sb.append("  - ").append(c.label()).append("（kind=").append(c.kind())
                        .append("，选择器=").append(c.selector()).append("，正在运行=")
                        .append(c.running() ? "是" : "否").append("）\n");
            }
        }
        sb.append("\n  是默认运行时吗：").append(env.isPinnedAsDefault(version) ? "是（将拒绝卸载）" : "否");
        sb.append("\n  是某实例 lastGood 回滚版本吗：").append(env.isLastGood(version) ? "是（将拒绝卸载）" : "否");
        return sb.toString();
    }

    private Path managedRoot() {
        return dataDir.toAbsolutePath().normalize().resolve("hdsl").resolve("runtimes");
    }

    private @Nullable NodeEnvironment environment() {
        if (config != null) {
            return new NodeEnvironment(config);
        }
        ServerConfig fallback = new ServerConfig();
        fallback.dataDir = dataDir;
        return new NodeEnvironment(fallback);
    }

    private static String probePath(String bin) {
        var resolved = org.jackhuang.hmcl.util.platform.Executables.resolve(bin);
        return resolved.map(Path::toString).orElse("未找到");
    }

    private static String normalizeVersion(@Nullable String raw) {
        if (raw == null) return null;
        String v = raw.trim();
        if (v.startsWith("v") || v.startsWith("V")) v = v.substring(1);
        return v.isEmpty() ? null : v;
    }

    private static @Nullable String stringArg(JsonObject args, String key) {
        return args != null && args.has(key) && args.get(key).isJsonPrimitive()
                ? args.get(key).getAsString() : null;
    }

    private static int intArg(JsonObject args, String key, int fallback) {
        try {
            return args != null && args.has(key) && args.get(key).isJsonPrimitive()
                    ? args.get(key).getAsInt() : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static @Nullable String firstNonBlank(@Nullable String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }

    private static JsonObject schema(JsonObject props, String... required) {
        JsonObject s = new JsonObject();
        s.addProperty("type", "object");
        s.add("properties", props);
        JsonArray arr = new JsonArray();
        for (String r : required) arr.add(r);
        s.add("required", arr);
        return s;
    }

    private static JsonObject prop(String type, String desc) {
        JsonObject p = new JsonObject();
        p.addProperty("type", type);
        p.addProperty("description", desc);
        return p;
    }

    private static JsonObject enumProp(List<String> values, String desc) {
        JsonObject p = prop("string", desc);
        JsonArray arr = new JsonArray();
        for (String v : values) arr.add(v);
        p.add("enum", arr);
        return p;
    }
}
