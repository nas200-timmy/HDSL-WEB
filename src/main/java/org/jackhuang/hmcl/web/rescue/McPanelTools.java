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
import org.jackhuang.hmcl.web.audit.AuditLog;
import org.jackhuang.hmcl.web.config.ServerConfig;
import org.jackhuang.hmcl.web.minecraft.McException;
import org.jackhuang.hmcl.web.minecraft.McFeatureState;
import org.jackhuang.hmcl.web.minecraft.McInstance;
import org.jackhuang.hmcl.web.minecraft.McInstanceManager;
import org.jackhuang.hmcl.web.minecraft.McProperties;
import org.jackhuang.hmcl.web.minecraft.McRcon;
import org.jackhuang.hmcl.web.minecraft.McRuntime;
import org.jackhuang.hmcl.web.terminal.TerminalManager;
import org.jackhuang.hmcl.web.terminal.TerminalSession;
import org.jackhuang.hmcl.web.terminal.TerminalSink;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/// Rescue Minecraft tools backed by the panel's own `McInstanceManager`,
/// `McRuntime` and `McRcon` — in-process, no shell, no curl, no RCON password
/// ever printed into model context.
///
/// Cross-platform notes:
/// - POSIX consoles are PTYs: command echo and replies are captured from
///   `TerminalSession` sinks (never assuming `logs/latest.log` receives stdout);
/// - Windows consoles (and FreeBSD/etc. pipe mode) have no PTY: replies are read
///   incrementally from `logs/latest.log` by byte offset, handling `\r\n` and
///   partial multi-byte UTF-8 characters by decoding the byte window;
/// - instance listing always merges primary root and legacy `<data>/minecraft/instances`
///   through `McInstanceManager`, returning one JSON entry per managed instance.
@NotNullByDefault
public final class McPanelTools {

    private static final Set<String> READ_ONLY_PROPS;
    private static final int MAX_CAPTURE_CHARS = 12000;
    private static final Set<String> MANAGED_PROPS = Set.of(
            "motd", "max-players", "online-mode", "white-list", "enforce-whitelist",
            "difficulty", "gamemode", "pvp", "allow-flight", "spawn-protection",
            "view-distance", "simulation-distance", "enable-rcon");
    static {
        Set<String> s = new java.util.HashSet<>(MANAGED_PROPS);
        s.add("server-port");
        s.add("rcon.port");
        s.add("level-name");
        s.add("enable-command-block");
        READ_ONLY_PROPS = Set.copyOf(s);
    }

    private McPanelTools() {
    }

    public static ToolRegistry registry(Path dataDir, @Nullable ServerConfig config,
                                 @Nullable TerminalManager terminals,
                                 @Nullable McRuntime sharedRuntime) {
        McContext mc = new McContext(dataDir, config, terminals, sharedRuntime);
        return new ToolRegistry()
                .register(new McStatusTool(mc))
                .register(new McActionTool(mc))
                .register(new McConsoleTool(mc));
    }

    private static final class McContext {
        final Path dataDir;
        final @Nullable ServerConfig config;
        final @Nullable TerminalManager terminals;
        final McInstanceManager manager;
        final McRuntime runtime;

        McContext(Path dataDir, @Nullable ServerConfig config,
                  @Nullable TerminalManager terminals, @Nullable McRuntime sharedRuntime) {
            this.dataDir = dataDir;
            this.config = config;
            this.terminals = terminals;
            Path primary = McToolSupport.resolvePrimaryRoot(dataDir,
                    config != null ? config.mc.dir : null,
                    System.getenv(), System.getProperty("user.home"));
            Path legacy = McToolSupport.legacyRoot(dataDir);
            this.manager = new McInstanceManager(primary, legacy);
            if (sharedRuntime != null) {
                this.runtime = sharedRuntime;
            } else if (terminals != null) {
                McFeatureState feature = new McFeatureState(
                        dataDir.resolve("minecraft").resolve("feature.json"));
                Path javaRoot = dataDir.resolve("minecraft").resolve("java");
                String javaBin = config != null && config.mc.javaPath != null
                        && !config.mc.javaPath.isBlank() ? config.mc.javaPath : "java";
                this.runtime = new McRuntime(manager, terminals, feature,
                        javaBin, dataDir.resolve("minecraft").resolve("versions"), javaRoot);
            } else {
                this.runtime = null;
            }
        }

        @Nullable TerminalManager terminalsOrNull() {
            return terminals;
        }

        McInstance find(String id) throws ToolException {
            String safeId = McToolSupport.requireId(id);
            McInstance inst = manager.find(safeId);
            if (inst == null) {
                throw new ToolException("面板未纳管的 MC 实例: " + safeId
                        + "（先用 panel_mc_status 查看面板管理的实例列表）");
            }
            return inst;
        }

        @Nullable McRuntime runtimeOrNull() {
            return runtime;
        }

        boolean runtimeBackedByTerminals() {
            // When sharedRuntime was injected, its terminal registry is the live one.
            // When constructed locally, `terminals` was passed to its constructor.
            return runtime != null && terminals != null;
        }
    }

    // ---------------------------------------------------------------- helpers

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

    private static String str(@Nullable JsonObject args, String key) {
        return args != null && args.has(key) && args.get(key).isJsonPrimitive()
                ? args.get(key).getAsString() : null;
    }

    private static String requireStr(@Nullable JsonObject args, String key) throws ToolException {
        String v = str(args, key);
        if (v == null || v.isBlank()) throw new ToolException("缺少参数: " + key);
        // Never use String.trim() here: it strips ALL chars <= U+0020, including
        // Ctrl-C (\x03) and NUL (\x00), silently turning dangerous input into clean text
        // before the command sanitizer sees it. Strip only spaces/tabs at the ends.
        int from = 0, to = v.length();
        while (from < to && (v.charAt(from) == ' ' || v.charAt(from) == '\t')) from++;
        while (to > from && (v.charAt(to - 1) == ' ' || v.charAt(to - 1) == '\t')) to--;
        return v.substring(from, to);
    }

    private static int intArg(@Nullable JsonObject args, String key, int fallback, int min, int max) {
        try {
            int v = args != null && args.has(key) ? args.get(key).getAsInt() : fallback;
            return Math.max(min, Math.min(max, v));
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static boolean boolArg(@Nullable JsonObject args, String key, boolean fallback) {
        try {
            return args != null && args.has(key) && args.get(key).isJsonPrimitive()
                    ? args.get(key).getAsBoolean() : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static void audit(String action, String id, String outcome) {
        try {
            AuditLog.log(AuditLog.Channel.WEB, action, id, outcome, "rescue-agent", "127.0.0.1");
        } catch (Throwable ignored) {
            // Audit trail must never break the tool response.
        }
    }

    private static JsonObject instanceSummary(McContext mc, McInstance inst) {
        JsonObject o = new JsonObject();
        o.addProperty("id", inst.id());
        o.addProperty("name", inst.name());
        o.addProperty("version", inst.version());
        o.addProperty("core", inst.core());
        o.addProperty("port", inst.port());
        o.addProperty("rconPort", inst.rconPort());
        o.addProperty("memoryMb", inst.memoryMb());
        o.addProperty("levelName", inst.levelName());
        o.addProperty("path", mc.manager.instanceDirectory(inst.id()).toString());
        o.addProperty("storage", mc.manager.storageOf(inst.id()));
        o.addProperty("logPath", mc.manager.logFile(inst).toString());
        String state = "unknown";
        String error = null;
        if (mc.runtime != null) {
            try {
                McRuntime.Status st = mc.runtime.status(inst.id());
                state = st.state().name().toLowerCase(Locale.ROOT);
                error = st.error();
            } catch (RuntimeException e) {
                state = "unknown";
                error = e.getMessage();
            }
        }
        o.addProperty("state", state);
        o.addProperty("running", mc.runtime != null && mc.runtime.isRunning(inst.id()));
        String consoleMode = mc.runtime != null ? mc.runtime.consoleMode(inst.id()) : null;
        o.addProperty("consoleMode", consoleMode);
        if (error != null) o.addProperty("error", error);
        return o;
    }

    private static String executeActionWithFeatureScope(McContext mc, String id, String action)
            throws ToolException {
        if (mc.runtime == null) {
            throw new ToolException("MC 运行时未注入（独立 TUI 下仅支持只读查看实例与日志）");
        }
        try {
            if ("start".equals(action)) {
                // Mirror McApiServlet: third-party core gate.
                McInstance inst = mc.manager.find(id);
                if (inst != null && org.jackhuang.hmcl.web.minecraft.McCores.isThirdParty(inst.core())) {
                    var feature = new McFeatureState(mc.dataDir.resolve("minecraft").resolve("feature.json"));
                    if (!feature.thirdPartyEnabled()) {
                        throw new ToolException("该实例使用第三方核心，且第三方核心开关未开启");
                    }
                }
                if (mc.runtime.isRunning(id)) {
                    return mcStatusResult(mc, id);
                }
                mc.runtime.launch(id);
                audit("mc.instance.start", id, "success");
            } else if ("stop".equals(action)) {
                if (!mc.runtime.isRunning(id)) return mcStatusResult(mc, id);
                mc.runtime.stop(id);
                audit("mc.instance.stop", id, "success");
            } else if ("kill".equals(action)) {
                if (!mc.runtime.isRunning(id)) return mcStatusResult(mc, id);
                mc.runtime.kill(id);
                audit("mc.instance.kill", id, "success");
            } else if ("restart".equals(action)) {
                if (mc.runtime.isRunning(id)) mc.runtime.stop(id);
                mc.runtime.launch(id);
                audit("mc.instance.restart", id, "success");
            } else {
                throw new ToolException("不支持的生命周期动作: " + action);
            }
            return mcStatusResult(mc, id);
        } catch (McException e) {
            audit("mc.instance." + action, id, "failed: " + e.getMessage());
            throw new ToolException("MC 实例操作失败 (" + action + "): " + e.getMessage(), e);
        }
    }

    private static String mcStatusResult(McContext mc, String id) {
        JsonObject out = new JsonObject();
        McInstance inst = mc.manager.find(id);
        out.addProperty("id", id);
        if (inst != null) out.add("instance", instanceSummary(mc, inst));
        return out.toString();
    }

    // ------------------------------------------------------------ panel_mc_status

    private static final class McStatusTool implements Tool {
        private final McContext mc;
        McStatusTool(McContext mc) { this.mc = mc; }

        @Override public String name() { return "panel_mc_status"; }

        @Override public String description() {
            return "List every Minecraft server instance managed by the panel (primary MC directory "
                    + "plus legacy <data>/minecraft/instances, one entry per instance), including real "
                    + "path, ports, version, live running state and consoleMode (pty/pipe). Read-only, no scope required.";
        }

        @Override public JsonObject parametersSchema() {
            JsonObject p = new JsonObject();
            p.add("id", prop("string", "Optional: return only this instance's full details (still one instance object)"));
            return schema(p);
        }

        @Override public boolean mutates() { return false; }

        @Override public String execute(JsonObject args, ToolContext ctx) throws ToolException {
            String onlyId = str(args, "id");
            List<McInstance> list = mc.manager.list();
            if (onlyId != null && !onlyId.isBlank()) {
                McInstance one = mc.find(onlyId);
                JsonObject out = instanceSummary(mc, one);
                try {
                    out.add("properties", publicProperties(mc, one));
                    out.addProperty("rconEnabled", "true".equalsIgnoreCase(mc.manager.properties(one).get("enable-rcon")));
                } catch (ToolException | McException ignored) {
                }
                return out.toString();
            }
            JsonObject out = new JsonObject();
            out.addProperty("root", mc.manager.root().toString());
            out.addProperty("legacyRoot", mc.manager.legacyRoot() != null ? mc.manager.legacyRoot().toString() : null);
            out.addProperty("platformConsoleKind", McRuntime.consoleKind());
            JsonArray arr = new JsonArray();
            for (McInstance inst : list) arr.add(instanceSummary(mc, inst));
            out.add("instances", arr);
            out.addProperty("count", arr.size());
            return out.toString();
        }
    }

    private static JsonObject publicProperties(McContext mc, McInstance inst) throws ToolException {
        try {
            JsonObject p = new JsonObject();
            Map<String, String> all = mc.manager.properties(inst).asMap();
            for (String key : READ_ONLY_PROPS) {
                if (all.containsKey(key) && !key.toLowerCase(Locale.ROOT).contains("password")) {
                    p.addProperty(key, all.get(key));
                }
            }
            return p;
        } catch (McException e) {
            throw new ToolException("读取 server.properties 失败: " + e.getMessage(), e);
        }
    }

    // ----------------------------------------------------------- panel_mc_action

    private static final class McActionTool implements Tool {
        private final McContext mc;
        McActionTool(McContext mc) { this.mc = mc; }

        @Override public String name() { return "panel_mc_action"; }

        @Override public String description() {
            return "Inspect or manage a panel-managed Minecraft instance (requires mc:admin scope). "
                    + "action=inspect (status + server.properties without secrets + log tail) | repair (hand directory "
                    + "ownership to agent) | start | stop | restart | kill | players (RCON online roster).";
        }

        @Override public JsonObject parametersSchema() {
            JsonObject p = new JsonObject();
            p.add("action", prop("string", "inspect | repair | start | stop | restart | kill | players"));
            p.add("id", prop("string", "MC instance id (see panel_mc_status)"));
            p.add("lines", prop("integer", "For inspect: how many log lines to include (default 40, max 200)"));
            return schema(p, "action", "id");
        }

        @Override public boolean mutates() { return false; }

        @Override public String execute(JsonObject args, ToolContext ctx) throws ToolException {
            String action = requireStr(args, "action").toLowerCase(Locale.ROOT);
            String id = McToolSupport.requireId(requireStr(args, "id"));
            McInstance inst = mc.find(id);
            switch (action) {
                case "inspect" -> {
                    JsonObject out = instanceSummary(mc, inst);
                    out.add("properties", publicProperties(mc, inst));
                    int lines = intArg(args, "lines", 40, 1, 200);
                    JsonArray logArr = new JsonArray();
                    for (String line : McToolSupport.tailLines(mc.manager.logFile(inst), lines)) {
                        logArr.add(line);
                    }
                    out.add("logTail", logArr);
                    return out.toString();
                }
                case "repair" -> {
                    Path dir = mc.manager.instanceDirectory(inst.id());
                    int handed = org.jackhuang.hmcl.util.platform.Privileges.handTreeToAgent(dir);
                    audit("mc.instance.repair", id, "success");
                    JsonObject out = new JsonObject();
                    out.addProperty("id", id);
                    out.addProperty("repaired", true);
                    out.addProperty("handedEntries", handed);
                    out.addProperty("path", dir.toString());
                    return out.toString();
                }
                case "start", "stop", "restart", "kill" -> {
                    return executeActionWithFeatureScope(mc, id, action);
                }
                case "players" -> {
                    try {
                        McRcon.Players players = McRcon.players(inst, mc.manager);
                        JsonArray names = new JsonArray();
                        for (String n : players.names()) names.add(n);
                        JsonObject out = new JsonObject();
                        out.addProperty("online", players.online());
                        out.addProperty("max", players.max());
                        out.add("names", names);
                        return out.toString();
                    } catch (McException e) {
                        throw new ToolException("查询在线玩家失败（需要服务器已开启 RCON）: " + e.getMessage(), e);
                    }
                }
                default -> throw new ToolException("不支持 action: " + action
                        + "（支持 inspect/repair/start/stop/restart/kill/players）");
            }
        }
    }

    // ---------------------------------------------------------- panel_mc_console

    private static final class McConsoleTool implements Tool {
        private final McContext mc;
        McConsoleTool(McContext mc) { this.mc = mc; }

        @Override public String name() { return "panel_mc_console"; }

        @Override public String description() {
            return "Run commands or read console logs of a RUNNING panel-managed MC server (requires mc:admin scope). "
                    + "action=command (default): sends ONE console line without needing a leading '/', captures the "
                    + "server's reply from PTY output (POSIX) or incremental logs/latest.log (Windows pipe / pipe mode), "
                    + "and returns reply text. Multi-line/control characters are rejected; dangerous commands (stop, "
                    + "kill @a/@e) require confirm=true. Non-mutating queries like data get entity / list / seed can run "
                    + "with readOnly=true. action=logs: reads recent log lines without sending anything. action=properties: "
                    + "get/set safe server.properties keys (no rcon.password).";
        }

        @Override public JsonObject parametersSchema() {
            JsonObject p = new JsonObject();
            p.add("action", prop("string", "command (default) | logs | properties | set_property"));
            p.add("id", prop("string", "MC instance id (see panel_mc_status)"));
            p.add("command", prop("string", "For action=command: single console command line (with or without leading '/')"));
            p.add("lines", prop("integer", "For action=logs: tail line count (default 50, max 300)"));
            p.add("timeoutMs", prop("integer", "For action=command: max wait for reply in ms (default 6000, max 30000)"));
            p.add("quietMs", prop("integer", "For action=command: quiet window with no new output before returning (default 600, max 3000)"));
            p.add("readOnly", prop("boolean", "True only when the command cannot change world/player state (e.g. data get, list, seed, time query)"));
            p.add("confirm", prop("boolean", "Explicit confirmation for stop / kill @a / kill @e"));
            p.add("key", prop("string", "For set_property: property key"));
            p.add("value", prop("string", "For set_property: property value (no newlines)"));
            return schema(p, "id");
        }

        @Override public boolean mutates() { return false; }

        @Override public String execute(JsonObject args, ToolContext ctx) throws ToolException {
            String id = McToolSupport.requireId(requireStr(args, "id"));
            McInstance inst = mc.find(id);
            String action = str(args, "action");
            String a = action == null || action.isBlank() ? "command" : action.trim().toLowerCase(Locale.ROOT);
            switch (a) {
                case "logs" -> {
                    JsonObject out = new JsonObject();
                    out.addProperty("id", id);
                    out.addProperty("running", mc.runtime != null && mc.runtime.isRunning(id));
                    out.addProperty("path", mc.manager.logFile(inst).toString());
                    JsonArray lines = new JsonArray();
                    for (String l : McToolSupport.tailLines(mc.manager.logFile(inst), intArg(args, "lines", 50, 1, 300))) {
                        lines.add(l);
                    }
                    out.add("lines", lines);
                    return out.toString();
                }
                case "properties" -> {
                    return publicProperties(mc, inst).toString();
                }
                case "set_property" -> {
                    String key = requireStr(args, "key");
                    if (!MANAGED_PROPS.contains(key) || "enable-rcon".equals(key)) {
                        throw new ToolException("仅支持修改安全白名单配置键: " + String.join(", ", MANAGED_PROPS.stream().filter(k -> !k.equals("enable-rcon")).sorted().toList()));
                    }
                    String value = requireStr(args, "value");
                    if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0 || value.length() > 300) {
                        throw new ToolException("配置值不能包含换行或超长");
                    }
                    try {
                        McProperties props = mc.manager.properties(inst);
                        props.set(key, value);
                        mc.manager.saveProperties(inst, props);
                        audit("mc.instance.properties", id + " " + key, "success");
                        JsonObject out = new JsonObject();
                        out.addProperty("ok", true);
                        out.addProperty("key", key);
                        out.addProperty("value", value);
                        out.addProperty("note", mc.runtime != null && mc.runtime.isRunning(id)
                                ? "配置已写入 server.properties；部分配置需重启或执行 reload 后才生效" : "配置已写入");
                        return out.toString();
                    } catch (McException e) {
                        throw new ToolException("写入 server.properties 失败: " + e.getMessage(), e);
                    }
                }
                case "command" -> {
                    String command = McToolSupport.normalizeConsoleLine(requireStr(args, "command"));
                    if (McToolSupport.isDangerousConsoleCommand(command)
                            && !boolArg(args, "confirm", false)) {
                        throw new ToolException("危险控制台命令 '" + command
                                + "' 会直接关服或大范围清除实体，需用户确认后带 confirm=true 重试");
                    }
                    if (mc.runtime == null || !mc.runtime.isRunning(id)) {
                        throw new ToolException("MC 服务器未在运行（id=" + id + "），请先启动服务器或检查 panel_mc_status");
                    }
                    int timeoutMs = intArg(args, "timeoutMs", 6000, 500, 30000);
                    int quietMs = intArg(args, "quietMs", 600, 200, 3000);
                    boolean readOnly = boolArg(args, "readOnly", false)
                            && isReadOnlyConsoleCommand(command);
                    CommandReply reply = runWithCapture(mc, id, inst, command, timeoutMs, quietMs, ctx);
                    audit("mc.instance.console.command", id, "success");
                    JsonObject out = new JsonObject();
                    out.addProperty("id", id);
                    out.addProperty("command", command);
                    out.addProperty("readOnly", readOnly);
                    out.addProperty("via", reply.via);
                    out.addProperty("completed", reply.completed);
                    out.addProperty("reply", reply.text);
                    if (!reply.completed) {
                        out.addProperty("note", "已发送命令但未在超时时间内等到完整新输出；命令可能已生效，不要盲目重发非幂等命令（如 give/summon），可先查日志确认。");
                    }
                    return out.toString();
                }
                default -> throw new ToolException("不支持的 action: " + a + "（支持 command / logs / properties / set_property）");
            }
        }
    }

    private record CommandReply(boolean completed, String text, String via) {
    }

    static boolean isReadOnlyConsoleCommand(String line) {
        String lower = line.toLowerCase(Locale.ROOT).strip();
        if (lower.equals("list") || lower.startsWith("list ") || lower.equals("seed")
                || lower.equals("tps") || lower.equals("mspt") || lower.equals("gc")
                || lower.equals("help") || lower.startsWith("help ") || lower.equals("version")) {
            return true;
        }
        if (lower.startsWith("data get ") || lower.startsWith("time query") || lower.startsWith("worldborder get")) {
            return true;
        }
        return false;
    }

    /// Captures output produced by `command` for a running server. PTY path attaches a
    /// sink to the live `TerminalSession` (and detaches in finally); pipe path reads
    /// only bytes appended after the command to `logs/latest.log`.
    static CommandReply runWithCapture(McContext mc, String id, McInstance inst,
                                       String command, int timeoutMs, int quietMs,
                                       @Nullable ToolContext ctx) throws ToolException {
        String mode = mc.runtime.consoleMode(id);
        if ("pty".equals(mode) && mc.runtimeOrNull() != null) {
            TerminalSession session = mc.runtime.console(id).orElse(null);
            if (session != null) {
                return capturePty(session, mc, id, command, timeoutMs, quietMs, ctx);
            }
        }
        // pipe mode (or PTY session handle unavailable): incremental log file read
        Path logFile = mc.manager.logFile(inst);
        long startOffset;
        try {
            startOffset = Files.isRegularFile(logFile) ? Files.size(logFile) : 0L;
        } catch (IOException e) {
            startOffset = 0L;
        }
        try {
            mc.runtime.sendCommand(id, command);
        } catch (McException e) {
            throw new ToolException("发送控制台命令失败: " + e.getMessage(), e);
        }
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        long lastChange = System.nanoTime();
        String lastText = "";
        while (System.nanoTime() < deadline) {
            if (ctx != null && ctx.isCancelled()) break;
            String current = readLogFrom(logFile, startOffset);
            long now = System.nanoTime();
            if (!current.equals(lastText)) {
                lastText = current;
                lastChange = now;
            } else if (!current.isBlank() && now - lastChange >= quietMs * 1_000_000L) {
                return new CommandReply(true, current.strip(), "console-log");
            }
            sleepQuietly(80);
        }
        return new CommandReply(!lastText.isBlank(), lastText.strip(), "console-log");
    }

    private static CommandReply capturePty(TerminalSession session, McContext mc, String id,
                                           String command, int timeoutMs, int quietMs,
                                           @Nullable ToolContext ctx) throws ToolException {
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        Object lock = new Object();
        TerminalSink sink = new TerminalSink() {
            @Override public void data(byte[] bytes, int offset, int length) {
                synchronized (lock) {
                    if (captured.size() < MAX_CAPTURE_CHARS * 4) {
                        captured.write(bytes, offset, length);
                    }
                }
            }
            @Override public void exited(int code) { }
        };
        // Attach BEFORE sending so we do not miss fast replies (list / data get).
        // TerminalSession.attach replays ring buffer; skip pre-send replay by noting its length.
        int beforeLen;
        synchronized (lock) {
            // Attach replays synchronously under TerminalSession.lock before returning.
        }
        session.attach(sink);
        synchronized (lock) {
            beforeLen = captured.size();
        }
        try {
            try {
                mc.runtime.sendCommand(id, command);
            } catch (McException e) {
                throw new ToolException("发送控制台命令失败: " + e.getMessage(), e);
            }
            long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
            long lastChange = System.nanoTime();
            int lastLen = beforeLen;
            while (System.nanoTime() < deadline) {
                if (ctx != null && ctx.isCancelled()) break;
                int len;
                synchronized (lock) {
                    len = captured.size();
                }
                long now = System.nanoTime();
                if (len > lastLen) {
                    lastLen = len;
                    lastChange = now;
                } else if (len > beforeLen && now - lastChange >= quietMs * 1_000_000L) {
                    String raw;
                    synchronized (lock) {
                        raw = new String(captured.toByteArray(), beforeLen, len - beforeLen, StandardCharsets.UTF_8);
                    }
                    return new CommandReply(true, cleanCommandEcho(command, McToolSupport.cleanConsoleText(raw)), "console-pty");
                }
                sleepQuietly(60);
            }
            String raw;
            synchronized (lock) {
                raw = new String(captured.toByteArray(), beforeLen, Math.max(0, lastLen - beforeLen), StandardCharsets.UTF_8);
            }
            return new CommandReply(false, cleanCommandEcho(command, McToolSupport.cleanConsoleText(raw)), "console-pty");
        } finally {
            session.detach(sink);
        }
    }

    private static String cleanCommandEcho(String command, String text) {
        String s = text == null ? "" : text.strip();
        // Remove echoed command line (PTY echoes input; Minecraft also logs `> ...` or not).
        String[] lines = s.split("\n", -1);
        StringBuilder out = new StringBuilder();
        boolean skippedEcho = false;
        for (String line : lines) {
            String l = line.strip();
            if (!skippedEcho && (l.equals(command) || l.equals("> " + command) || l.endsWith("> " + command))) {
                skippedEcho = true;
                continue;
            }
            if (out.length() > 0) out.append('\n');
            out.append(line.stripTrailing());
        }
        return out.toString().strip();
    }

    private static String readLogFrom(Path file, long startOffset) {
        try {
            if (!Files.isRegularFile(file)) return "";
            long size = Files.size(file);
            if (size < startOffset) {
                // Log rotated/truncated; read tail instead.
                startOffset = Math.max(0, size - 65536);
            }
            long len = Math.min(size - startOffset, MAX_CAPTURE_CHARS * 4L);
            if (len <= 0) return "";
            byte[] buf = new byte[(int) len];
            try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
                raf.seek(startOffset);
                raf.readFully(buf);
            }
            return McToolSupport.cleanConsoleText(new String(buf, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return "";
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
