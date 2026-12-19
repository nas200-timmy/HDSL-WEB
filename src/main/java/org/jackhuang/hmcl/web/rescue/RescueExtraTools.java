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
                .register(new McActionTool(dataDir));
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
                    .orElse("未检测到受支持的包管理器（apt/apk/dnf/yum/zypper/pacman）")).append('\n');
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
}
