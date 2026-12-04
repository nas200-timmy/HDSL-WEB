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
                + "需要先在 设置 → Agent 权限 选择白名单或全部放行。每次执行都会记审计。";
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

    @Override
    public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
        String command = args.has("command") ? args.get("command").getAsString().strip() : "";
        String mode = setting(MODE_KEY, "off");
        if (!"all".equals(mode) && !"allowlist".equals(mode)) {
            return error("permission_denied",
                    "shell 执行未开启（设置 → Agent 权限）", command);
        }
        if (command.isEmpty()) return error("invalid_params", "command 不能为空");
        if ("allowlist".equals(mode)) {
            // 白名单模式只放行"单条命令"：出现 ; | & $ 反引号 括号 重定向 换行
            // 等组合语法一律拒绝——否则 `ls; rm -rf /` 会以 ls 的前缀混过去。
            if (command.matches(".*[;&|`$(){}<>\n\r].*")) {
                audit(ctx, command, -1, false);
                return error("permission_denied",
                        "白名单模式不支持管道/重定向/命令拼接；需要组合命令请用 '全部放行' 或拆开执行",
                        command);
            }
            if (!allowedFirstWord(command)) {
                audit(ctx, command, -1, false);
                return error("permission_denied",
                        "命令不在白名单里（设置 → Agent 权限 可编辑）", command);
            }
        }

        // 审批门：敏感命令（rm/env/权限/密钥/上传…）或"始终询问"时挂起等人工批准。
        String approvalPolicy = setting("agent.shell.approval", "sensitive");
        boolean needsApproval = "always".equals(approvalPolicy)
                || ("sensitive".equals(approvalPolicy) && isSensitive(command));
        if (needsApproval) {
            ApprovalGate.Gate gate = ctx == null ? null : ctx.approvals();
            if (gate == null) {
                audit(ctx, command, -1, false);
                return error("permission_denied", "这条命令需要人工授权，但当前通道不支持审批卡", command);
            }
            JsonObject context = new JsonObject();
            context.addProperty("command", command);
            context.addProperty("cwd", workspace.toString());
            if (args.has("purpose") && !args.get("purpose").getAsString().isBlank()) {
                context.addProperty("purpose", args.get("purpose").getAsString());
            }
            ApprovalGate.Decision decision = gate.request(name(),
                    "执行命令：" + (command.length() > 200 ? command.substring(0, 200) : command),
                    context);
            if (!decision.approved()) {
                audit(ctx, command, -1, false);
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
        // 输出必须边跑边读：先读后等会在长命令上一直阻塞，超时永远触发不了。
        final byte[][] holder = new byte[1][];
        Thread reader = Thread.ofVirtual().start(() -> {
            try (InputStream in = process.getInputStream()) {
                holder[0] = readBounded(in, MAX_OUTPUT + 1);
            } catch (IOException ignored) {
            }
        });
        boolean finished = process.waitFor(timeout, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            process.waitFor(2, TimeUnit.SECONDS);
            reader.join(1000);
            audit(ctx, command, -1, false);
            return error("timeout", "命令超过 " + timeout + " 秒，已终止", command);
        }
        reader.join(2000);
        byte[] out = holder[0] == null ? new byte[0] : holder[0];
        int exit = process.exitValue();
        boolean truncated = out.length > MAX_OUTPUT;
        audit(ctx, command, exit, truncated);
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

    private static byte[] readBounded(InputStream in, int max) throws IOException {
        var buf = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) > 0) {
            int room = max - buf.size();
            if (room <= 0) break;
            buf.write(chunk, 0, Math.min(n, room));
        }
        return buf.toByteArray();
    }

    private void audit(ToolContext ctx, String command, int exit, boolean truncated) {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO audit(id, owner_id, action, subject, detail_json, ip, created_at)"
                        + " VALUES(?,?,?,?,?,NULL,?)")) {
            ps.setString(1, UUID.randomUUID().toString());
            ps.setString(2, ctx != null && ctx.identity() != null ? ctx.identity().id() : "agent");
            ps.setString(3, "agent.shell");
            ps.setString(4, command.length() > 200 ? command.substring(0, 200) : command);
            ps.setString(5, "{\"exit\":" + exit + ",\"truncated\":" + truncated + "}");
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
