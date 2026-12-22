package org.hdsl.studio.agent;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.db.SettingsStore;

/**
 * shell_exec：在实例工作目录里跑一条 shell 命令（agent 的「手」）。
 *
 * <p>权限是显式的（设置 → Agent 权限）：off（默认）/ allowlist（命令前缀白名单）/
 * all。每次执行都落 audit；环境变量只给最小集合（PATH/HOME/LANG），不把
 * API key 之类的进程环境漏给命令；输出截断，超时强杀。
 */
public final class ShellTool implements Tool {

    /** 命令解释器：Windows 上优先 pwsh，其次 powershell / cmd；POSIX 用 sh。 */
    public record Runtime(String name, List<String> prefix) {}

    private static volatile Runtime cachedRuntime;

    public static Runtime detectRuntime() {
        Runtime cached = cachedRuntime;
        if (cached != null) return cached;
        boolean windows = System.getProperty("os.name", "").toLowerCase()
                .startsWith("windows");
        Runtime runtime = windows
                ? detectWindows(ShellTool::probe)
                : new Runtime("sh", List.of("sh", "-c"));
        cachedRuntime = runtime;
        return runtime;
    }

    static Runtime detectWindows(java.util.function.Predicate<String> probe) {
        if (probe.test("pwsh")) {
            return new Runtime("pwsh", List.of("pwsh", "-NoProfile", "-NonInteractive", "-Command"));
        }
        if (probe.test("powershell")) {
            return new Runtime("powershell",
                    List.of("powershell", "-NoProfile", "-NonInteractive", "-Command"));
        }
        return new Runtime("cmd", List.of("cmd", "/d", "/s", "/c"));
    }

    /** 起一次 `-Command exit 0` 看解释器在不在。 */
    private static boolean probe(String exe) {
        try {
            Process p = new ProcessBuilder(exe, "-NoProfile", "-NonInteractive", "-Command", "exit 0")
                    .redirectErrorStream(true)
                    .start();
            p.getInputStream().readAllBytes();
            return p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    public static final String MODE_KEY = "agent.shell.mode";
    public static final String ALLOW_KEY = "agent.shell.allowlist";
    public static final String TIMEOUT_KEY = "agent.shell.timeoutSeconds";
    /// 工作区沙箱：`workspace`（默认，离开工作区要授权）/ `all`（完全权限，不再管理）。
    public static final String SANDBOX_KEY = "agent.shell.sandbox";
    public static final String SANDBOX_WORKSPACE = "workspace";
    public static final String SANDBOX_ALL = "all";
    private static final int MAX_OUTPUT = 20_000;

    private final Db db;
    private final SettingsStore settings;
    private final Path workspace;

    public ShellTool(Db db, SettingsStore settings, Path workspace) {
        this.db = db;
        this.settings = settings;
        this.workspace = workspace;
    }

    @Override
    public String name() {
        return "shell_exec";
    }

    @Override
    public String description() {
        return "在实例的工作目录执行一条 shell 命令并返回输出。默认关闭；"
                + "需要先在 设置 → Agent 权限 选择白名单或全部放行。默认的工作区沙箱"
                + "只允许在 workspace 内操作，读写工作区外需要人工授权。每次执行都会记审计。";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject schema = Tool.objectSchema("command");
        schema.getAsJsonObject("properties").add("command", Tool.stringProp("要执行的命令"));
        schema.getAsJsonObject("properties").add("timeoutSeconds",
                Tool.intProp("超时秒数", 1, 120, 20));
        schema.getAsJsonObject("properties").add("purpose",
                Tool.stringProp("这条命令的目的（给审批人看，建议填写）"));
        return schema;
    }

    @Override
    public boolean costsMoney() {
        return false;
    }

    /**
     * 命令的程序名，用作免问的粒度。
     *
     * <p>跳过 {@code sudo} / {@code env} / {@code command} / {@code nice} 这类前缀，
     * 否则 {@code sudo rm -rf /} 的键会是 {@code sudo}，批准一次等于把 sudo 全放行。
     * 只取第一段路径的末段（{@code /usr/bin/cat} → {@code cat}）。
     */
    static String programOf(String command) {
        String[] tokens = command.trim().split("\\s+");
        int index = 0;
        while (index < tokens.length - 1
                && ("sudo".equals(tokens[index]) || "env".equals(tokens[index])
                    || "command".equals(tokens[index]) || "nice".equals(tokens[index]))) {
            index++;
        }
        String program = tokens.length == 0 ? "" : tokens[index];
        int slash = Math.max(program.lastIndexOf('/'), program.lastIndexOf('\\'));
        if (slash >= 0 && slash < program.length() - 1) {
            program = program.substring(slash + 1);
        }
        return program;
    }

    @Override
    public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
        String command = args.has("command") ? args.get("command").getAsString().strip() : "";
        String mode = setting(MODE_KEY, "off");
        if (!"all".equals(mode) && !"allowlist".equals(mode)) {
            return error("permission_denied",
                    "shell 执行未开启（设置 → Agent 权限）", command);
        }
        if (command.isEmpty()) return error("invalid_params", "command 不能为空");
        String sandbox = setting(SANDBOX_KEY, SANDBOX_WORKSPACE);
        boolean outside = !SANDBOX_ALL.equals(sandbox) && leavesWorkspace(command, workspace);
        if ("allowlist".equals(mode)) {
            // 白名单模式只放行"单条命令"：出现 ; | & $ 反引号 括号 重定向 换行
            // 等组合语法一律拒绝——否则 `ls; rm -rf /` 会以 ls 的前缀混过去。
            if (command.matches(".*[;&|`$(){}<>\n\r].*")) {
                audit(ctx, command, -1, false, outside);
                return error("permission_denied",
                        "白名单模式不支持管道/重定向/命令拼接；需要组合命令请用 '全部放行' 或拆开执行",
                        command);
            }
            if (!allowedFirstWord(command)) {
                audit(ctx, command, -1, false, outside);
                return error("permission_denied",
                        "命令不在白名单里（设置 → Agent 权限 可编辑）", command);
            }
        }

        // 审批门：敏感命令（rm/env/权限/密钥/上传…）或"始终询问"时挂起等人工批准。
        String approvalPolicy = setting("agent.shell.approval", "sensitive");
        // 离开工作区是硬边界：即使审批策略是「不问」，也要过一张授权卡；
        // 只有沙箱被显式改成 all（允许全部权限，不再管理）才跳过。
        boolean needsApproval = outside || "always".equals(approvalPolicy)
                || ("sensitive".equals(approvalPolicy) && isSensitive(command));
        if (needsApproval) {
            ApprovalGate.Gate gate = ctx == null ? null : ctx.approvals();
            if (gate == null) {
                audit(ctx, command, -1, false, outside);
                return error("permission_denied", outside
                        ? "这条命令会离开工作区，需要人工授权，但当前通道不支持审批卡"
                        : "这条命令需要人工授权，但当前通道不支持审批卡", command);
            }
            JsonObject context = new JsonObject();
            context.addProperty("command", command);
            context.addProperty("cwd", workspace.toString());
            context.addProperty("outsideWorkspace", outside);
            if (outside) context.addProperty("workspace", workspace.toString());
            // 免问粒度：程序名。批准过 `cat` 之后本轮/本会话不再问 `cat /etc/hosts`，
            // 但 `rm` 仍然会弹卡——按整条命令记的话几乎没有复用，按工具记又太宽。
            // 越界授权是另一条轴：由 outsideWorkspace 标记，选项 2 直接把沙箱
            // 持久化成 all，不靠 scopeKey。
            context.addProperty("scopeKey", programOf(command));
            if (args.has("purpose") && !args.get("purpose").getAsString().isBlank()) {
                context.addProperty("purpose", args.get("purpose").getAsString());
            }
            ApprovalGate.Decision decision = gate.request(name(),
                    (outside ? "离开工作区执行命令：" : "执行命令：")
                            + (command.length() > 200 ? command.substring(0, 200) : command),
                    context);
            if (!decision.approved()) {
                audit(ctx, command, -1, false, outside);
                if ("timeout".equals(decision.scope())) {
                    // 不是用户拒绝：说「用户不同意」会让模型以为这条路走不通而放弃。
                    return error("approval_timeout",
                            "等待人工审批超时，命令没有运行；可以重试，或请用户在设置里放宽权限",
                            command);
                }
                // 拒绝理由回给模型：它会读进上下文，据此换做法（参考 Kimi Code / Claude Code
                // 的「拒绝并说明理由」）。
                return error("denied_by_user", decision.feedback().isBlank()
                        ? "用户拒绝了这次命令执行，没有运行"
                        : "用户拒绝了这次执行，理由：" + decision.feedback(),
                        command);
            }
        }

        int timeout = args.has("timeoutSeconds")
                ? Math.max(1, Math.min(120, args.get("timeoutSeconds").getAsInt()))
                : parseTimeout(setting(TIMEOUT_KEY, "20"));
        Files.createDirectories(workspace);
        Runtime runtime = detectRuntime();
        List<String> argv = new ArrayList<>(runtime.prefix());
        argv.add(command);
        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.directory(workspace.toFile());
        pb.redirectErrorStream(true);
        // 最小环境：不把 studio 进程里的 API key 漏给命令；Windows 需要
        // SystemRoot/PATHEXT 才能让 cmd 和 .exe 查找正常工作。
        pb.environment().clear();
        String path = System.getenv("PATH");
        pb.environment().put("PATH", path == null ? defaultPath() : path);
        pb.environment().put("HOME", workspace.toString());
        pb.environment().put("LANG", "C.UTF-8");
        // 非敏感的运行时变量：极简容器里 CA 证书与共享库路径由面板注入，
        // 不透传会让 shell 里的 curl/git/npm/node 报证书或动态库错误。
        for (String key : List.of(
                "SSL_CERT_FILE", "SSL_CERT_DIR", "CURL_CA_BUNDLE", "REQUESTS_CA_BUNDLE",
                "GIT_SSL_CAINFO", "NODE_EXTRA_CA_CERTS", "LD_LIBRARY_PATH",
                "LOCPATH", "TERMINFO_DIRS", "TERM", "TMPDIR",
                "XDG_CACHE_HOME", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_STATE_HOME",
                "npm_config_cache", "NPM_CONFIG_CACHE", "COREPACK_HOME", "PNPM_STORE_DIR")) {
            copyEnv(pb, key);
        }
        if (runtime.name().equals("cmd") || System.getProperty("os.name", "")
                .toLowerCase().startsWith("windows")) {
            copyEnv(pb, "SystemRoot");
            copyEnv(pb, "SystemDrive");
            copyEnv(pb, "PATHEXT");
            copyEnv(pb, "COMSPEC");
            copyEnv(pb, "TEMP");
            copyEnv(pb, "TMP");
            pb.environment().putIfAbsent("USERPROFILE", workspace.toString());
        }

        Process process = pb.start();
        // 输出必须边跑边读，而且超过 20 KB 后仍要读到 EOF：提前关流会让写满管道的
        // 正常命令吃 SIGPIPE（exit 141），Studio 把成功的大输出误报成失败。
        final OutputBuffer output = new OutputBuffer();
        Thread reader = Thread.ofVirtual().start(() -> {
            try (InputStream in = process.getInputStream()) {
                byte[] chunk = new byte[8192];
                int n;
                while ((n = in.read(chunk)) >= 0) {
                    synchronized (output) {
                        int room = MAX_OUTPUT - output.bytes.size();
                        if (room > 0) {
                            int keep = Math.min(room, n);
                            output.bytes.write(chunk, 0, keep);
                            if (keep < n) output.truncated = true;
                        } else if (n > 0) {
                            output.truncated = true;
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        });
        boolean finished = process.waitFor(timeout, TimeUnit.SECONDS);
        if (!finished) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            process.waitFor(2, TimeUnit.SECONDS);
            reader.join(1000);
            audit(ctx, command, -1, false, outside);
            return error("timeout", "命令超过 " + timeout + " 秒，已终止", command);
        }
        reader.join(2000);
        byte[] out;
        boolean truncated;
        synchronized (output) {
            out = output.bytes.toByteArray();
            truncated = output.truncated || out.length > MAX_OUTPUT;
        }
        int exit = process.exitValue();
        audit(ctx, command, exit, truncated, outside);
        JsonObject o = new JsonObject();
        o.addProperty("exitCode", exit);
        o.addProperty("output", new String(out, 0, Math.min(out.length, MAX_OUTPUT),
                StandardCharsets.UTF_8));
        o.addProperty("truncated", truncated);
        o.addProperty("cwd", workspace.toString());
        o.addProperty("shell", runtime.name());
        // 前端要显示「跑了什么」：命令随结果一起回，刷新页面也还在。
        o.addProperty("command", command);
        return o;
    }

    /// 命令是否可能碰到工作区之外。这是**策略边界**而不是操作系统级隔离：
    /// 绝对路径、`..` 穿越、`~其他用户`、`--flag=/abs` 都会被识别；
    /// 纯字符串拼接出来的路径仍可能绕过，所以真正危险的环境应把 workspace
    /// 放在权限受限的账号/容器里。
    static boolean leavesWorkspace(String command, Path workspace) {
        Path root = workspace.toAbsolutePath().normalize();
        for (String raw : command.split("[\\s;|&<>()]+")) {
            String token = stripQuotes(raw);
            if (token.isEmpty()) continue;
            if (token.startsWith("http://") || token.startsWith("https://")) continue;
            // 动态拼接的路径无法静态解析：`$(pwd)/../x` 直接按越界处理。
            if (token.contains("../") && (token.contains("$(") || token.contains("`"))) {
                return true;
            }
            if (token.contains("$OLDPWD") || token.contains("${OLDPWD}")) {
                return true;
            }
            String expanded = token
                    .replace("${PWD}", root.toString()).replace("$PWD", root.toString())
                    .replace("${HOME}", root.toString()).replace("$HOME", root.toString());
            if (expanded.equals("..") || expanded.contains("../")
                    || expanded.contains("..\\")) {
                if (outsideRoot(root, expanded)) return true;
                continue;
            }
            if (expanded.startsWith("~")) {
                // ShellTool 把 HOME 指到 workspace：~ 和 ~/ 仍在工作区内，
                // ~其他用户才是真的离开。
                if (!expanded.equals("~") && !expanded.startsWith("~/")
                        && !expanded.startsWith("~\\")) {
                    return true;
                }
                continue;
            }
            int eq = expanded.indexOf('=');
            String value = eq > 0 ? stripQuotes(expanded.substring(eq + 1)) : expanded;
            if (looksAbsolute(value) && !isHarmlessDevice(value) && outsideRoot(root, value)) {
                return true;
            }
        }
        // 引号里的绝对路径 / Windows 盘符路径也要认：`python -c "open('/etc/passwd')"`
        java.util.regex.Matcher absolute = java.util.regex.Pattern
                .compile("(?<![\\w:/~])/(?:[^\\s'\";|&<>)]+)")
                .matcher(command);
        while (absolute.find()) {
            String value = absolute.group();
            if (!isHarmlessDevice(value) && outsideRoot(root, value)) return true;
        }
        java.util.regex.Matcher windows = java.util.regex.Pattern
                .compile("(?i)(?<![\\w])([A-Z]:[\\\\/][^\\s'\";|&<>)]+)")
                .matcher(command);
        while (windows.find()) {
            if (outsideRoot(root, windows.group(1))) return true;
        }
        // 不写绝对路径、但明确改系统/全局环境的命令：包管理器全局安装、系统服务、
        // 容器挂载。它们的工作目录在工作区内，影响面却在外面。
        String lower = command.toLowerCase(java.util.Locale.ROOT);
        if (lower.matches("(?s).*(^|[\\s;&|])(npm|pnpm|yarn)\\s+.*(-g|--global)([\\s;&|]|$).*")
                || lower.matches("(?s).*(^|[\\s;&|])(apt|apt-get|dnf|yum|apk|pacman|brew|"
                        + "systemctl|service|mount|umount|chroot|docker|podman)([\\s;&|]|$).*")) {
            return true;
        }
        return false;
    }

    private static String stripQuotes(String value) {
        String v = value.strip();
        while (v.length() >= 2
                && ((v.startsWith("\"") && v.endsWith("\""))
                    || (v.startsWith("'") && v.endsWith("'")))) {
            v = v.substring(1, v.length() - 1).strip();
        }
        return v;
    }

    private static boolean looksAbsolute(String value) {
        return value.startsWith("/") || value.startsWith("\\")
                || value.matches("^[A-Za-z]:([\\\\/].*)?$");
    }

    private static boolean isHarmlessDevice(String value) {
        return "/dev/null".equals(value) || "/dev/stdout".equals(value)
                || "/dev/stderr".equals(value) || value.startsWith("/dev/fd/")
                || "NUL".equalsIgnoreCase(value) || "CON".equalsIgnoreCase(value);
    }

    private static boolean outsideRoot(Path root, String raw) {
        String value = raw.strip();
        if (value.isEmpty()) return false;
        boolean windows = System.getProperty("os.name", "").toLowerCase()
                .startsWith("windows");
        if (!windows && (value.matches("^[A-Za-z]:.*") || value.startsWith("\\\\"))) {
            return true; // 在 POSIX 上出现 Windows 盘符/UNC，按离开工作区处理
        }
        try {
            Path candidate = Path.of(value);
            if (!candidate.isAbsolute()) candidate = root.resolve(candidate);
            return !candidate.toAbsolutePath().normalize().startsWith(root);
        } catch (Exception e) {
            return true; // 解析不了的“像路径”的东西按离开处理
        }
    }

    /** 敏感命令：删除/移动/权限/进程/环境变量/密钥/外传/提权。 */
    static boolean isSensitive(String command) {
        String c = command.toLowerCase(java.util.Locale.ROOT);
        return c.matches("(?s).*(^|[\\s;&|])(rm|rmdir|del|mv|chmod|chown|mkfs|dd|shutdown|reboot|kill|pkill|sudo|su)([\\s;&|]|$).*")
                || c.matches("(?s).*(^|[\\s;&|])(env|printenv|export|set)([\\s;&|]|$).*")
                || c.matches("(?s).*\\.(env|pem|key)|_key|_token|secret|passw|credential|id_rsa|\\.ssh|/etc/.*")
                || c.matches("(?s).*(curl|wget|scp|rsync).*(-f|--data|--upload|-t|@).*")
                || c.matches("(?s).*>\\s*/.*");
    }

    /** 白名单按"第一个词"精确匹配（可带子命令，如 `git status`）。 */
    private boolean allowedFirstWord(String command) throws Exception {
        String normalized = command.strip().replaceAll("\\s+", " ");
        List<String> entries = new ArrayList<>();
        for (String line : setting(ALLOW_KEY, "").split("\n")) {
            String t = line.strip().replaceAll("\\s+", " ");
            if (!t.isEmpty() && !t.startsWith("#")) entries.add(t);
        }
        for (String entry : entries) {
            if (normalized.equals(entry)) return true;
            if (normalized.startsWith(entry + " ")) return true;
        }
        return false;
    }

    private static String defaultPath() {
        return System.getProperty("os.name", "").toLowerCase().startsWith("windows")
                ? "C:\\Windows\\System32;C:\\Windows"
                : "/usr/local/bin:/usr/bin:/bin";
    }

    private static void copyEnv(ProcessBuilder pb, String key) {
        String v = System.getenv(key);
        if (v != null) pb.environment().put(key, v);
    }

    private String setting(String key, String def) {
        try {
            String v = settings.get(key);
            return v == null || v.isBlank() ? def : v;
        } catch (Exception e) {
            return def;
        }
    }

    private static int parseTimeout(String raw) {
        try {
            return Math.max(1, Math.min(120, Integer.parseInt(raw.strip())));
        } catch (Exception e) {
            return 20;
        }
    }

    private static final class OutputBuffer {
        final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        boolean truncated;
    }

    private void audit(ToolContext ctx, String command, int exit, boolean truncated,
                       boolean outside) {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO audit(id, owner_id, action, subject, detail_json, ip, created_at)"
                        + " VALUES(?,?,?,?,?,NULL,?)")) {
            ps.setString(1, UUID.randomUUID().toString());
            ps.setString(2, ctx != null && ctx.identity() != null ? ctx.identity().id() : "agent");
            ps.setString(3, "agent.shell");
            ps.setString(4, command.length() > 200 ? command.substring(0, 200) : command);
            ps.setString(5, "{\"exit\":" + exit + ",\"truncated\":" + truncated
                    + ",\"outsideWorkspace\":" + outside + "}");
            ps.setLong(6, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (Exception ignored) {
        }
    }

    private static JsonObject error(String code, String message) {
        JsonObject o = new JsonObject();
        o.addProperty("error", code);
        o.addProperty("message", message);
        return o;
    }

    /// 带命令的错误：前端要把「跑了什么」和「为什么没跑」一起显示，缺了命令就没法对照。
    private static JsonObject error(String code, String message, String command) {
        JsonObject o = error(code, message);
        o.addProperty("command", command);
        return o;
    }
}
