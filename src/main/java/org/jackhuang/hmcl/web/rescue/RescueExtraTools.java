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

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.hdsl.rescue.core.ToolRegistry;
import org.jackhuang.hmcl.dsh.AccountModels;
import org.jackhuang.hmcl.dsh.DshAccount;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/// Additional panel inspection and feature tools (self-check, audit log,
/// instance inventory, accounts, runtimes, transcode/MC status).
@NotNullByDefault
final class RescueExtraTools {

    private RescueExtraTools() {
    }

    static ToolRegistry registry(Path dataDir) {
        return new ToolRegistry()
                .register(new SelfCheckTool(dataDir))
                .register(new ConfigShowTool(dataDir))
                .register(new AuditLogTool(dataDir))
                .register(new InstancesListTool(dataDir))
                .register(new AccountsListTool())
                .register(new ModelsListTool())
                .register(new TranscodeStatusTool(dataDir))
                .register(new TranscodeActionTool(dataDir))
                .register(new NodeStatusTool())
                .register(new McStatusTool(dataDir))
                .register(new McActionTool(dataDir))
                .register(new DiskCleanupTool(dataDir));
    }

    private static JsonObject schema(JsonObject props, String... required) {
        JsonObject s = new JsonObject();
        s.addProperty("type", "object");
        s.add("properties", props);
        if (required.length > 0) {
            JsonArray arr = new JsonArray();
            for (String r : required) arr.add(r);
            s.add("required", arr);
        }
        return s;
    }

    private static JsonObject prop(String type, String desc) {
        JsonObject p = new JsonObject();
        p.addProperty("type", type);
        p.addProperty("description", desc);
        return p;
    }

    private static String tail(Path file, int lines) {
        if (!Files.isRegularFile(file)) return "";
        try {
            List<String> all = Files.readAllLines(file, StandardCharsets.UTF_8);
            int from = Math.max(0, all.size() - lines);
            return String.join("\n", all.subList(from, all.size()));
        } catch (IOException e) {
            return "";
        }
    }

    private static List<Path> instanceDirs(Path dataDir, String category) {
        Path dir = dataDir.resolve(category);
        if (!Files.isDirectory(dir)) return List.of();
        try (var s = Files.list(dir)) {
            return s.filter(Files::isDirectory).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static JsonArray instancesJson(Path dataDir, String category, boolean nested) {
        return instancesJson(dataDir, category, nested, null, false);
    }

    /// The instance inventory. By default each entry is compact (id, path and
    /// a handful of fields pulled out of instance.json — `meta` as raw JSON
    /// made a full listing ~19 KB and got truncated by the model's tool-output
    /// window); `verbose=true` returns the raw meta again, and `filter`
    /// narrows to ids/names containing it.
    private static JsonArray instancesJson(Path dataDir, String category, boolean nested,
                                           @Nullable String filter, boolean verbose) {
        JsonArray arr = new JsonArray();
        List<Path> dirs = new ArrayList<>();
        if (nested) {
            for (Path brand : instanceDirs(dataDir, category)) {
                dirs.addAll(instanceDirs(brand, "instances"));
            }
        } else {
            dirs.addAll(instanceDirs(dataDir, category));
        }
        String needle = filter == null ? "" : filter.trim().toLowerCase(java.util.Locale.ROOT);
        for (Path dir : dirs) {
            String id = dir.getFileName().toString();
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("category", category);
            o.addProperty("path", dir.toString());
            Path meta = dir.resolve("instance.json");
            JsonObject parsed = null;
            String rawMeta = null;
            if (Files.isRegularFile(meta)) {
                try {
                    rawMeta = Files.readString(meta, StandardCharsets.UTF_8);
                    if (rawMeta.length() > 4000) {
                        rawMeta = rawMeta.substring(0, 4000);
                    }
                    parsed = com.google.gson.JsonParser.parseString(rawMeta).getAsJsonObject();
                } catch (IOException | RuntimeException ignored) {
                }
            }
            if (parsed != null) {
                for (String key : List.of("name", "brand", "version", "port", "lastPort",
                        "webEnabled", "nodeRuntime", "accountId")) {
                    if (parsed.has(key) && parsed.get(key).isJsonPrimitive()) {
                        o.add(key, parsed.get(key));
                    }
                }
                if (verbose && rawMeta != null) {
                    o.addProperty("meta", rawMeta);
                }
            }
            String haystack = (id + " " + o.toString()).toLowerCase(java.util.Locale.ROOT);
            if (!needle.isEmpty() && !haystack.contains(needle)) {
                continue;
            }
            arr.add(o);
        }
        return arr;
    }

    private static final class SelfCheckTool implements Tool {
        private final Path dataDir;
        SelfCheckTool(Path dataDir) { this.dataDir = dataDir; }
        @Override public String name() { return "panel_self_check"; }
        @Override public String description() {
            return "Run panel self-checks: auth/credential files, certificates, data directory writability, "
                    + "root-owned files, disk/memory, toolchains, TLS/HTTPS state, rescue policy and recent errors.";
        }
        @Override public JsonObject parametersSchema() { return schema(new JsonObject()); }
        @Override public boolean mutates() { return false; }
        @Override public String execute(JsonObject args, ToolContext ctx) {
            StringBuilder out = new StringBuilder("面板自检\n");
            out.append("数据目录: ").append(dataDir).append(Files.isWritable(dataDir) ? " (可写)" : " (不可写！)").append('\n');
            Path auth = dataDir.resolve("auth");
            out.append("auth/: ").append(Files.isDirectory(auth) ? "存在" : "缺失").append('\n');
            out.append("developer.json: ").append(Files.isRegularFile(auth.resolve("developer.json")) ? "已设置" : "未设置").append('\n');
            Path certs = dataDir.resolve("certs");
            out.append("certs/: ").append(Files.isDirectory(certs) ? "存在" : "缺失").append('\n');
            Path policy = dataDir.resolve("rescue/policy.json");
            out.append("rescue policy: ").append(Files.isRegularFile(policy) ? "存在" : "未初始化").append('\n');
            long total = 0, usable = 0;
            try {
                var store = Files.getFileStore(dataDir);
                total = store.getTotalSpace() / (1024 * 1024);
                usable = store.getUsableSpace() / (1024 * 1024);
            } catch (IOException ignored) {
            }
            out.append("磁盘: ").append(usable).append(" MB 可用 / ").append(total).append(" MB\n");
            Runtime rt = Runtime.getRuntime();
            out.append("内存: ").append((rt.totalMemory() - rt.freeMemory()) / (1024 * 1024))
                    .append(" MB 已用 / ").append(rt.maxMemory() / (1024 * 1024)).append(" MB 上限\n");
            out.append("工具链: node=").append(probe("node", "--version"))
                    .append(" pnpm=").append(probe("pnpm", "--version"))
                    .append(" python3=").append(probe("python3", "--version"))
                    .append(" git=").append(probe("git", "--version")).append('\n');
            int rootOwned = 0;
            try (var walk = Files.walk(dataDir, 2)) {
                for (Path p : walk.toList()) {
                    try {
                        Object uid = Files.getAttribute(p, "unix:uid",
                                java.nio.file.LinkOption.NOFOLLOW_LINKS);
                        if (uid instanceof Integer && (Integer) uid == 0) rootOwned++;
                    } catch (Exception ignored) {
                    }
                }
            } catch (IOException ignored) {
            }
            out.append("root 属主条目(前2层): ").append(rootOwned).append('\n');
            // Who the agent works as: the panel JVM is root in a container
            // while the agent and every brand instance share the image's uid.
            out.append("面板进程身份: ").append(org.jackhuang.hmcl.util.platform.Privileges.panelIdentityText())
                    .append('\n');
            out.append("Agent 工作身份: ").append(org.jackhuang.hmcl.util.platform.Privileges.agentIdentityText())
                    .append('\n');
            // Whether child processes actually drop to the agent uid: a
            // container running as root without a usable util-linux setpriv
            // (BusyBox-only) runs them as root.
            out.append("子进程降权: ").append(org.jackhuang.hmcl.util.platform.Privileges.dropActive()
                    ? "生效" : (org.jackhuang.hmcl.util.platform.Privileges.dropsChildren()
                            ? "未生效（缺 util-linux setpriv，子进程与面板同 uid）"
                            : "不适用（非容器 root）")).append('\n');
            out.append("文件工具降权: ").append(RescueAgentExec.available(null)
                    ? "生效（Read/Write/Edit/Glob/Grep 以 agent 身份在 helper 子进程执行）"
                    : "未启用（面板进程内按 agent uid 权限位判定，写后交还属主）").append('\n');
            // Root-only tools (pkg / root_file): only registered when the panel
            // itself is root and HDSL_RESCUE_ROOT_TOOL is not 0.
            out.append("Root 工具(pkg/root_file): ").append(
                    org.hdsl.rescue.core.RootAccess.rootToolsEnabled()
                            ? "可用（面板以 root 运行；变更动作需 root:system 开发者授权）"
                            : (org.hdsl.rescue.core.RootAccess.isRoot()
                            ? "已禁用（HDSL_RESCUE_ROOT_TOOL=0）"
                            : "未启用（面板非 root，不注册）")).append('\n');
            var pkgManager = org.hdsl.rescue.core.PackageManager.detect();
            out.append("系统包管理器: ").append(pkgManager
                    .map(org.hdsl.rescue.core.PackageManager::describe)
                    .orElse("未检测到受支持的包管理器（apt/apk/dnf/yum/zypper/pacman、FreeBSD pkg、OpenBSD pkg_add 或 brew）")).append('\n');
            String err = tail(dataDir.resolve("logs/latest.log"), 8);
            if (!err.isBlank()) out.append("\n最近日志尾部:\n").append(err).append('\n');
            return out.toString();
        }
        private static String probe(String... cmd) {
            try {
                var p = org.jackhuang.hmcl.util.platform.Privileges
                        .agentProcessBuilder(List.of(cmd)).redirectErrorStream(true).start();
                if (!p.waitFor(4, java.util.concurrent.TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    return "(超时)";
                }
                String s = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                return s.isEmpty() ? "(无输出)" : s.lines().findFirst().orElse("(无输出)");
            } catch (Exception e) {
                return "(不可用)";
            }
        }
    }

    private static final class ConfigShowTool implements Tool {
        private final Path dataDir;
        ConfigShowTool(Path dataDir) { this.dataDir = dataDir; }
        @Override public String name() { return "panel_config_show"; }
        @Override public String description() {
            return "Show redacted key panel configuration (guard scope, web shell, auth, features); never returns keys/passwords.";
        }
        @Override public JsonObject parametersSchema() { return schema(new JsonObject()); }
        @Override public boolean mutates() { return false; }
        @Override public String execute(JsonObject args, ToolContext ctx) {
            StringBuilder out = new StringBuilder("关键配置（脱敏）\n");
            for (String name : List.of("server.yaml", "hdsl/server.yaml")) {
                Path f = dataDir.resolve(name);
                if (!Files.isRegularFile(f)) continue;
                try {
                    for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                        String t = line.trim();
                        if (t.startsWith("#") || t.isEmpty()) continue;
                        String lower = t.toLowerCase(java.util.Locale.ROOT);
                        if (lower.contains("password") || lower.contains("secret") || lower.contains("key")
                                || lower.contains("token") || lower.contains("cert") || lower.contains("credential")) {
                            continue;
                        }
                        if (t.startsWith("guard") || t.startsWith("scope") || t.startsWith("web_shell")
                                || t.startsWith("enabled") || t.startsWith("port") || t.startsWith("host")
                                || t.startsWith("auth") || t.startsWith("tls") || t.startsWith("http")) {
                            out.append(t).append('\n');
                        }
                    }
                } catch (IOException ignored) {
                }
            }
            out.append("\n账户数量: ").append(accounts().size()).append('\n');
            return out.toString();
        }
    }

    private static final class AuditLogTool implements Tool {
        private final Path dataDir;
        AuditLogTool(Path dataDir) { this.dataDir = dataDir; }
        @Override public String name() { return "panel_audit_log"; }
        @Override public String description() { return "Read the tail of the panel audit log (recent actions/denials)."; }
        @Override public JsonObject parametersSchema() {
            JsonObject p = new JsonObject();
            p.add("lines", prop("integer", "Tail lines (default 80, max 500)"));
            return schema(p);
        }
        @Override public boolean mutates() { return false; }
        @Override public String execute(JsonObject args, ToolContext ctx) {
            int lines = args.has("lines") && args.get("lines").isJsonPrimitive()
                    ? Math.max(1, Math.min(500, args.get("lines").getAsInt())) : 80;
            StringBuilder out = new StringBuilder();
            for (Path f : List.of(dataDir.resolve("audit/audit.jsonl"),
                    dataDir.resolve("logs/audit.jsonl"),
                    dataDir.resolve("rescue/audit.jsonl"))) {
                String t = tail(f, lines);
                if (!t.isBlank()) {
                    out.append("=== ").append(f).append(" ===\n").append(t).append("\n");
                }
            }
            return out.length() == 0 ? "(暂无审计记录)" : out.toString();
        }
    }

    private static final class InstancesListTool implements Tool {
        private final Path dataDir;
        InstancesListTool(Path dataDir) { this.dataDir = dataDir; }
        @Override public String name() { return "panel_instances_list"; }
        @Override public String description() {
            return "List panel instances: dsh, brand, minecraft, zcode with ids, paths and a few "
                    + "fields from instance.json (name/brand/version/port/webEnabled). Optional "
                    + "filter narrows the list by id/name; verbose=true adds the raw meta JSON.";
        }
        @Override public JsonObject parametersSchema() {
            JsonObject props = new JsonObject();
            props.add("filter", prop("string", "Only instances whose id/name contains this (optional)"));
            props.add("verbose", prop("boolean", "Include the raw instance.json meta (default false)"));
            return schema(props);
        }
        @Override public boolean mutates() { return false; }
        @Override public String execute(JsonObject args, ToolContext ctx) {
            String filter = args.has("filter") && args.get("filter").isJsonPrimitive()
                    ? args.get("filter").getAsString() : null;
            boolean verbose = args.has("verbose") && args.get("verbose").isJsonPrimitive()
                    && args.get("verbose").getAsBoolean();
            JsonObject o = new JsonObject();
            o.add("dsh", instancesJson(dataDir, "hdsl/instances", false, filter, verbose));
            o.add("brands", instancesJson(dataDir, "brands", true, filter, verbose));
            o.add("minecraft", instancesJson(dataDir, "minecraft/instances", false, filter, verbose));
            o.add("zcode", instancesJson(dataDir, "zcode/instances", false, filter, verbose));
            return o.toString();
        }
    }

    private static List<DshAccount> accounts() {
        try {
            return SettingsManager.settings().getAccounts();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static final class AccountsListTool implements Tool {
        @Override public String name() { return "panel_accounts_list"; }
        @Override public String description() { return "List panel model accounts (keys masked; never returns plaintext keys)."; }
        @Override public JsonObject parametersSchema() { return schema(new JsonObject()); }
        @Override public boolean mutates() { return false; }
        @Override public String execute(JsonObject args, ToolContext ctx) {
            JsonArray arr = new JsonArray();
            for (DshAccount a : accounts()) {
                JsonObject o = new JsonObject();
                o.addProperty("vendor", a.vendorId());
                o.addProperty("label", a.label() == null ? "" : a.label());
                o.addProperty("kind", a.kind().name().toLowerCase(java.util.Locale.ROOT));
                o.addProperty("endpoint", a.endpoint() == null ? "" : a.endpoint());
                o.addProperty("model", a.modelOrDefault());
                o.addProperty("maskedKey", a.maskedKey());
                arr.add(o);
            }
            return arr.toString();
        }
    }

    private static final class ModelsListTool implements Tool {
        @Override public String name() { return "panel_models_list"; }
        @Override public String description() { return "List cached model ids for panel accounts."; }
        @Override public JsonObject parametersSchema() { return schema(new JsonObject()); }
        @Override public boolean mutates() { return false; }
        @Override public String execute(JsonObject args, ToolContext ctx) {
            JsonArray arr = new JsonArray();
            for (DshAccount a : accounts()) {
                JsonObject o = new JsonObject();
                o.addProperty("account", a.key());
                o.addProperty("displayName", a.displayName());
                JsonArray models = new JsonArray();
                for (String m : AccountModels.list(a.key())) models.add(m);
                o.add("models", models);
                arr.add(o);
            }
            return arr.toString();
        }
    }

    private static final class TranscodeStatusTool implements Tool {
        private final Path dataDir;
        TranscodeStatusTool(Path dataDir) { this.dataDir = dataDir; }
        @Override public String name() { return "panel_transcode_status"; }
        @Override public String description() { return "Show transcode feature state and queue files from the panel data directory."; }
        @Override public JsonObject parametersSchema() { return schema(new JsonObject()); }
        @Override public boolean mutates() { return false; }
        @Override public String execute(JsonObject args, ToolContext ctx) {
            Path dir = dataDir.resolve("transcode");
            JsonObject o = new JsonObject();
            o.addProperty("dir", dir.toString());
            o.addProperty("exists", Files.isDirectory(dir));
            Path feature = dir.resolve("feature.json");
            if (Files.isRegularFile(feature)) {
                try { o.addProperty("feature", Files.readString(feature, StandardCharsets.UTF_8)); }
                catch (IOException ignored) {}
            }
            JsonArray files = new JsonArray();
            if (Files.isDirectory(dir)) {
                try (var s = Files.list(dir)) {
                    s.filter(Files::isRegularFile).limit(50).forEach(p -> files.add(p.getFileName().toString()));
                } catch (IOException ignored) {}
            }
            o.add("files", files);
            return o.toString();
        }
    }

    private static final class TranscodeActionTool implements Tool {
        private final Path dataDir;
        TranscodeActionTool(Path dataDir) { this.dataDir = dataDir; }
        @Override public String name() { return "panel_transcode_action"; }
        @Override public String description() {
            return "Act on transcode state (requires transcode scope). Currently supports action=status; "
                    + "queue mutations must go through the panel transcode page.";
        }
        @Override public JsonObject parametersSchema() {
            JsonObject p = new JsonObject();
            p.add("action", prop("string", "status"));
            return schema(p, "action");
        }
        @Override public boolean mutates() { return true; }
        @Override public String execute(JsonObject args, ToolContext ctx) throws ToolException {
            return new TranscodeStatusTool(dataDir).execute(args, ctx);
        }
    }

    private static final class NodeStatusTool implements Tool {
        @Override public String name() { return "panel_node_status"; }
        @Override public String description() { return "Show Node/pnpm/Python runtime availability and paths."; }
        @Override public JsonObject parametersSchema() { return schema(new JsonObject()); }
        @Override public boolean mutates() { return false; }
        @Override public String execute(JsonObject args, ToolContext ctx) {
            StringBuilder out = new StringBuilder("运行时状态\n");
            for (String bin : List.of("node", "npm", "pnpm", "python3", "uv")) {
                out.append(bin).append(": ").append(SelfCheckTool.probe(bin, "--version")).append('\n');
            }
            out.append("PATH: ").append(System.getenv("PATH")).append('\n');
            return out.toString();
        }
    }

    private static final class McStatusTool implements Tool {
        private final Path dataDir;
        McStatusTool(Path dataDir) { this.dataDir = dataDir; }
        @Override public String name() { return "panel_mc_status"; }
        @Override public String description() { return "List Minecraft server instances and their directories."; }
        @Override public JsonObject parametersSchema() { return schema(new JsonObject()); }
        @Override public boolean mutates() { return false; }
        @Override public String execute(JsonObject args, ToolContext ctx) {
            return instancesJson(dataDir, "minecraft/instances", false).toString();
        }
    }

    private static final class McActionTool implements Tool {
        private final Path dataDir;
        McActionTool(Path dataDir) { this.dataDir = dataDir; }
        @Override public String name() { return "panel_mc_action"; }
        @Override public String description() {
            return "Inspect or maintain an MC instance (requires mc:admin scope). action=inspect|repair.";
        }
        @Override public JsonObject parametersSchema() {
            JsonObject p = new JsonObject();
            p.add("action", prop("string", "inspect or repair"));
            p.add("id", prop("string", "MC instance id"));
            return schema(p, "action", "id");
        }
        @Override public boolean mutates() { return true; }
        @Override public String execute(JsonObject args, ToolContext ctx) throws ToolException {
            String action = args.has("action") ? args.get("action").getAsString() : "";
            String id = args.has("id") ? args.get("id").getAsString() : "";
            if (!id.matches("[A-Za-z0-9][A-Za-z0-9._-]*") || id.contains("..")) {
                throw new ToolException("实例 id 不合法: " + id);
            }
            Path dir = dataDir.resolve("minecraft/instances").resolve(id);
            if (!Files.isDirectory(dir)) throw new ToolException("找不到 MC 实例: " + id);
            if ("inspect".equalsIgnoreCase(action)) {
                return "MC 实例目录: " + dir + "\n" + tail(dir.resolve("latest.log"), 40);
            }
            if ("repair".equalsIgnoreCase(action)) {
                int handed = org.jackhuang.hmcl.util.platform.Privileges.handTreeToAgent(dir);
                return "已移交 " + handed + " 个条目给 agent（uid 1000）";
            }
            throw new ToolException("支持 action=inspect|repair");
        }
    }

    /// Frees disk space by deleting only from a fixed allowlist, and only after
    /// showing exactly what would go (`dry_run`, the default).
    ///
    /// The panel's own `rm` through Bash needs an approval card per call and can
    /// name anything; when the disk is what is broken, that is both too slow and
    /// too easy to get wrong. This tool deletes logs and rebuildable caches and
    /// nothing else — no instance data, no configuration, no jar.
    private static final class DiskCleanupTool implements Tool {
        /// One allowlisted target: what to delete, the exact directories to look
        /// in, and how deep to walk under each. Enumerating instance `logs/`
        /// directories up front keeps `instance_logs` from walking the whole data
        /// directory (which also holds node_modules and worlds).
        private record Target(String key, String description, List<Path> roots, int depth) {
        }

        private final Path dataDir;
        DiskCleanupTool(Path dataDir) { this.dataDir = dataDir; }

        @Override public String name() { return "panel_disk_cleanup"; }

        @Override public String description() {
            return "Free disk space from a fixed allowlist of disposable files. ALWAYS call with dry_run=true "
                    + "first (that is the default) and read the listing: it names every file, its age and how much "
                    + "space each target would free. Then call again with dry_run=false and the same `targets` to "
                    + "delete them. Targets:\n"
                    + "- `old_logs`: rotated panel logs (*.log.xz / *.log.gz / *.log.1) under <data>/logs — the "
                    + "current log is never touched.\n"
                    + "- `instance_logs`: rotated logs inside every instance's logs/ directory.\n"
                    + "- `gradle_cache`: <data>/.gradle-home caches (rebuilt by the next build; kills nothing).\n"
                    + "- `pnpm_store` / `npm_cache`: pnpm and npm download caches (re-downloaded on demand).\n"
                    + "- `tmp`: the agent workspace's own .rescue/tmp and <data>/rescue/tmp.\n"
                    + "Nothing else can be named: no instance data, no configuration, no jar, no database. Deletion "
                    + "is a real mutation and needs approval in ask modes; `olderThanDays` (default 7) keeps recent "
                    + "files. Omit `targets` to list the available targets with their sizes.";
        }

        @Override public JsonObject parametersSchema() {
            JsonObject p = new JsonObject();
            p.add("dry_run", prop("boolean", "true (default) lists only; false deletes what the listing showed"));
            p.add("targets", prop("array", "Target keys to clean (old_logs, instance_logs, gradle_cache, pnpm_store, npm_cache, tmp)"));
            p.add("older_than_days", prop("integer", "Only delete files not modified in this many days (default 7)"));
            return schema(p);
        }

        @Override public boolean mutates() { return true; }

        @Override public String execute(JsonObject args, ToolContext ctx) throws ToolException {
            boolean dryRun = !args.has("dry_run") || !args.get("dry_run").isJsonPrimitive()
                    || args.get("dry_run").getAsBoolean();
            int olderThanDays = args.has("older_than_days") && args.get("older_than_days").isJsonPrimitive()
                    ? Math.max(0, args.get("older_than_days").getAsInt()) : 7;
            long cutoff = System.currentTimeMillis() - olderThanDays * 24L * 60 * 60 * 1000;

            List<Target> all = targets(ctx);
            List<Target> chosen = new ArrayList<>();
            if (args.has("targets") && args.get("targets").isJsonArray()) {
                List<String> unknown = new ArrayList<>();
                for (var el : args.getAsJsonArray("targets")) {
                    if (!el.isJsonPrimitive()) continue;
                    String key = el.getAsString().trim();
                    Target match = all.stream().filter(t -> t.key().equals(key)).findFirst().orElse(null);
                    if (match == null) unknown.add(key); else chosen.add(match);
                }
                if (!chosen.isEmpty() && !unknown.isEmpty()) {
                    throw new ToolException("未知的 target: " + String.join(", ", unknown)
                            + "（可用：" + String.join(", ", all.stream().map(Target::key).toList()) + "）");
                }
                if (chosen.isEmpty() && !unknown.isEmpty()) {
                    throw new ToolException("未知的 target: " + String.join(", ", unknown)
                            + "（可用：" + String.join(", ", all.stream().map(Target::key).toList()) + "）");
                }
            }

            if (chosen.isEmpty()) {
                // No targets: report the menu with sizes, so the model can pick.
                StringBuilder out = new StringBuilder("磁盘清理可用目标（未指定 targets，仅列出）\n");
                out.append("磁盘: ").append(freeSpaceText()).append('\n');
                for (Target t : all) {
                    out.append("- ").append(t.key()).append(": ").append(t.description())
                            .append(" · ").append(sizeText(t)).append('\n');
                }
                out.append("下一步：先 panel_disk_cleanup 带 dry_run=true 预览，再带 dry_run=false 真删。");
                return out.toString();
            }

            StringBuilder out = new StringBuilder();
            out.append(dryRun ? "【预览，不会删除任何文件】\n" : "【执行删除】\n");
            out.append("磁盘: ").append(freeSpaceText()).append('\n');
            out.append("只清理 ").append(olderThanDays).append(" 天前的文件。\n");
            long totalBytes = 0;
            int totalFiles = 0;
            List<String> errors = new ArrayList<>();
            for (Target target : chosen) {
                out.append('\n').append(target.key()).append(" (")
                        .append(target.roots().isEmpty() ? "(无目录)" : target.roots().get(0))
                        .append(target.roots().size() > 1
                                ? " 等 " + target.roots().size() + " 个目录" : "")
                        .append(")\n");
                if (target.roots().stream().noneMatch(Files::isDirectory)) {
                    out.append("  （该目标不存在，跳过）\n");
                    continue;
                }
                List<Path> victims = new ArrayList<>();
                for (Path root : target.roots()) {
                    if (!Files.isDirectory(root)) {
                        continue;
                    }
                    try (var stream = Files.walk(root, target.depth())) {
                        stream.filter(Files::isRegularFile)
                                .filter(p -> !Files.isSymbolicLink(p))
                                .filter(p -> matchesTarget(target.key(), p))
                                .filter(p -> lastModified(p) <= cutoff)
                                .filter(p -> safeToDelete(p, dataDir))
                                .forEach(victims::add);
                    } catch (IOException e) {
                        errors.add(target.key() + ": " + e.getMessage());
                    }
                }
                if (victims.isEmpty()) {
                    out.append("  （没有符合条件的文件）\n");
                    continue;
                }
                victims.sort((a, b) -> Long.compare(lastModified(a), lastModified(b)));
                int listed = 0;
                for (Path file : victims) {
                    long size = sizeOf(file);
                    totalBytes += size;
                    totalFiles++;
                    if (listed < 12) {
                        out.append("  ").append(ageText(file)).append(' ')
                                .append(sizeText(size)).append(' ')
                                .append(file).append('\n');
                        listed++;
                    }
                }
                if (victims.size() > listed) {
                    out.append("  …另有 ").append(victims.size() - listed).append(" 个文件\n");
                }
                out.append("  合计 ").append(victims.size()).append(" 个 / ")
                        .append(sizeText(sum(victims))).append('\n');
                if (!dryRun) {
                    int deleted = 0;
                    for (Path file : victims) {
                        try {
                            Files.deleteIfExists(file);
                            deleted++;
                        } catch (IOException e) {
                            errors.add(file + ": " + e.getMessage());
                        }
                    }
                    out.append("  已删除 ").append(deleted).append(" 个文件\n");
                }
            }
            out.append('\n').append(dryRun ? "将清理" : "已清理").append(": ")
                    .append(totalFiles).append(" 个文件 / ").append(sizeText(totalBytes))
                    .append('\n');
            if (dryRun && totalFiles > 0) {
                out.append("确认无误后重新调用，带 dry_run=false 与相同的 targets。\n");
            }
            out.append("磁盘: ").append(freeSpaceText()).append('\n');
            if (!errors.isEmpty()) {
                out.append("\n跳过/失败:\n");
                for (String e : errors.subList(0, Math.min(8, errors.size()))) {
                    out.append("  ").append(e).append('\n');
                }
            }
            return out.toString();
        }

        /// The allowlist for this host. Paths outside the data directory are
        /// only the two caches the agent's own toolchain owns.
        ///
        /// `instance_logs` enumerates the instance `logs/` directories instead of
        /// walking `<data>`: the data directory also holds `node_modules`,
        /// worlds and release trees, and a 6-deep walk over all of it is both
        /// slow and needless when the directories can be named exactly.
        private List<Target> targets(ToolContext ctx) {
            List<Target> out = new ArrayList<>();
            out.add(new Target("old_logs", "面板轮转日志（当前日志保留）",
                    List.of(dataDir.resolve("logs")), 2));
            out.add(new Target("instance_logs", "各实例 logs/ 下的轮转日志",
                    instanceLogDirs(), 2));
            Path home = Path.of(System.getProperty("user.home", "/"));
            out.add(new Target("gradle_cache", "Gradle 缓存（下次构建重建）",
                    List.of(dataDir.resolve(".gradle-home")), 3));
            out.add(new Target("pnpm_store", "pnpm 下载缓存",
                    List.of(home.resolve(".local/share/pnpm")), 3));
            out.add(new Target("npm_cache", "npm 下载缓存", List.of(home.resolve(".npm")), 3));
            out.add(new Target("tmp", "应急会话临时目录",
                    List.of(dataDir.resolve("rescue/tmp")), 3));
            if (ctx != null) {
                try {
                    Path wsTmp = ctx.workspace().resolve(".rescue").resolve("tmp");
                    if (wsTmp.toAbsolutePath().normalize().startsWith(dataDir)) {
                        out.add(new Target("workspace_tmp", "工作区 .rescue/tmp",
                                List.of(wsTmp), 3));
                    }
                } catch (RuntimeException ignored) {
                }
            }
            return out;
        }

        /// Every `logs/` directory an instance keeps: dsh, zcode, Minecraft and
        /// each brand's instances. Only directories that really sit inside the
        /// data directory are returned (a symlinked brand dir is skipped).
        private List<Path> instanceLogDirs() {
            List<Path> dirs = new ArrayList<>();
            for (String category : List.of("hdsl/instances", "zcode/instances", "minecraft/instances")) {
                addInstanceLogDirs(dataDir.resolve(category), dirs);
            }
            Path brands = dataDir.resolve("brands");
            if (Files.isDirectory(brands)) {
                try (var stream = Files.list(brands)) {
                    for (Path brand : stream.filter(Files::isDirectory).toList()) {
                        addInstanceLogDirs(brand.resolve("instances"), dirs);
                    }
                } catch (IOException ignored) {
                }
            }
            return dirs;
        }

        private void addInstanceLogDirs(Path instancesDir, List<Path> out) {
            if (!Files.isDirectory(instancesDir)) {
                return;
            }
            try (var stream = Files.list(instancesDir)) {
                for (Path instance : stream.filter(Files::isDirectory).toList()) {
                    Path logs = instance.resolve("logs");
                    if (Files.isDirectory(logs)
                            && logs.toAbsolutePath().normalize().startsWith(dataDir)) {
                        out.add(logs);
                    }
                }
            } catch (IOException ignored) {
            }
        }

        /// Which files a target may delete. Never "everything under the root":
        /// `instance_logs` walks all of `<data>`, so only *rotated* log names
        /// match — a live instance's current `latest.log` and the panel's own
        /// running log survive, because they are the files being diagnosed.
        private static boolean matchesTarget(String key, Path file) {
            String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
            return switch (key) {
                case "old_logs", "instance_logs" ->
                        name.endsWith(".log.xz") || name.endsWith(".log.gz")
                                || name.endsWith(".log.1") || name.endsWith(".log.old")
                                || name.matches(".*\\.log\\.\\d+");
                case "gradle_cache" -> true;
                case "pnpm_store", "npm_cache" -> true;
                case "tmp", "workspace_tmp" -> true;
                default -> false;
            };
        }

        /// Whether deleting `file` is inside the boundary this tool promises: the
        /// data directory, or one of the two caches the agent's toolchain owns
        /// (which live under the agent's home). Resolved through the real path so
        /// a symlink cannot point the deletion somewhere else.
        private static boolean safeToDelete(Path file, Path dataDir) {
            try {
                Path real = file.toRealPath();
                Path base = dataDir.toRealPath();
                if (real.startsWith(base)) {
                    return true;
                }
                Path home = Path.of(System.getProperty("user.home", "/")).toRealPath();
                return real.startsWith(home.resolve(".npm"))
                        || real.startsWith(home.resolve(".local/share/pnpm"));
            } catch (IOException | RuntimeException e) {
                return false;
            }
        }

        private String freeSpaceText() {
            try {
                var store = Files.getFileStore(dataDir);
                long usable = store.getUsableSpace() / (1024 * 1024);
                long total = store.getTotalSpace() / (1024 * 1024);
                return usable + " MB 可用 / " + total + " MB";
            } catch (IOException e) {
                return "(无法读取)";
            }
        }

        private static String sizeText(Target target) {
            if (target.roots().stream().noneMatch(Files::isDirectory)) {
                return "(不存在)";
            }
            return sizeText(sum(target));
        }

        private static long sum(Target target) {
            long total = 0;
            for (Path root : target.roots()) {
                if (!Files.isDirectory(root)) {
                    continue;
                }
                try (var stream = Files.walk(root, target.depth())) {
                    total += stream.filter(Files::isRegularFile)
                            .mapToLong(RescueExtraTools.DiskCleanupTool::sizeOf)
                            .sum();
                } catch (IOException ignored) {
                }
            }
            return total;
        }

        private static long sum(List<Path> files) {
            long total = 0;
            for (Path file : files) {
                total += sizeOf(file);
            }
            return total;
        }

        private static long sizeOf(Path file) {
            try {
                return Files.size(file);
            } catch (IOException e) {
                return 0;
            }
        }

        private static long lastModified(Path file) {
            try {
                return Files.getLastModifiedTime(file).toMillis();
            } catch (IOException e) {
                return 0L;
            }
        }

        private static String ageText(Path file) {
            long days = Math.max(0, (System.currentTimeMillis() - lastModified(file))
                    / (24L * 60 * 60 * 1000));
            return days + "天";
        }

        private static String sizeText(long bytes) {
            if (bytes < 1024) {
                return bytes + " B";
            }
            if (bytes < 1024 * 1024) {
                return String.format(java.util.Locale.ROOT, "%.0f KB", bytes / 1024.0);
            }
            if (bytes < 1024L * 1024 * 1024) {
                return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024));
            }
            return String.format(java.util.Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024 * 1024));
        }
    }
}
