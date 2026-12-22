/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.tui;

import org.hdsl.rescue.core.AgentLoop;
import org.hdsl.rescue.core.Approval;
import org.hdsl.rescue.core.ApprovalBroker;
import org.hdsl.rescue.core.DefaultToolContext;
import org.hdsl.rescue.core.LoopEvents;
import org.hdsl.rescue.core.Message;
import org.hdsl.rescue.core.ModelConnection;
import org.hdsl.rescue.core.ModelResolvers;
import org.hdsl.rescue.core.PermissionGate;
import org.hdsl.rescue.core.PermissionMode;
import org.hdsl.rescue.core.SessionStore;
import org.hdsl.rescue.core.SessionRuntime;
import org.hdsl.rescue.core.StreamHandler;
import org.hdsl.rescue.core.ToolCall;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolRegistry;
import org.hdsl.rescue.tool.CommonTools;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.Console;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/// The standalone rescue terminal.
///
/// This is the absolute last-resort surface: it needs no panel web layer, no
/// Jetty, and no Node — only the jar and a data directory. It drives the same
/// [AgentLoop] the panel service does, on the calling thread, so a turn runs
/// top-to-bottom and the one interactive point (an approval) reads its answer
/// from the same terminal inside the loop's callback.
///
/// Accounts come from the panel's own `launcher-settings.json` in the data
/// directory when present, otherwise from the environment variable chain, so
/// the terminal uses the same keys as the web page without re-entering them.
@NotNullByDefault
public final class RescueTui {

    private final Console console;
    private final Path dataDir;
    private final Path workspace;
    private final SessionRuntime runtime = new SessionRuntime();
    private static final boolean COLOR = System.getenv("TERM") != null
            && !"dumb".equalsIgnoreCase(System.getenv("TERM"));

    private RescueTui(Console console, Path dataDir) {
        this.console = console;
        this.dataDir = dataDir;
        // Same root the panel service uses: repairing instance files under
        // <data> requires the data directory itself, not a nested sandbox.
        this.workspace = dataDir.toAbsolutePath().normalize();
    }

    public static void main(String[] args) {
        System.exit(new RescueTui(System.console(), resolveDataDir(args)).run(args));
    }

    /// The entry point used by the panel's `rescue` subcommand.
    public static int entry(String[] args) {
        return new RescueTui(System.console(), resolveDataDir(args)).run(args);
    }

    private int run(String[] args) {
        if (console == null) {
            err("需要一个交互式终端（不要在无 TTY 的环境直接运行；SSH 或本地终端里使用）");
            return 1;
        }
        Path sessionsDir = dataDir.resolve("rescue").resolve("sessions");
        SessionStore store = new SessionStore(sessionsDir);
        try {
            Files.createDirectories(workspace);
        } catch (IOException ignored) {
        }

        runtime.setEventSink(this::handleRuntimeEvent);
        out("");
        out(cyan("  ╭──────────────────────────────────────────────╮"));
        out(cyan("  │  ⚡ 应急修复 Agent · standalone               │"));
        out(cyan("  ╰──────────────────────────────────────────────╯"));
        out(dim("  数据目录: " + dataDir));
        out(dim("  输入 /help 查看命令，/plan 切换计划模式，/compact 压缩上下文"));
        out("");

        ModelConnection connection = chooseConnection(args);
        if (connection == null) {
            printConnectionHelp();
            return 1;
        }
        out("  模型: " + connection.model() + " @ " + connection.base()
                + " (" + connection.protocol() + ")");
        out("");

        // Open or create a session.
        String sessionId = argOf(args, "--session");
        PermissionMode mode = PermissionMode.parse(argOf(args, "--mode"), PermissionMode.ASK);
        List<Message> history;
        try {
            if (sessionId != null && store.meta(sessionId) != null) {
                history = store.load(sessionId);
                out("  恢复会话 " + sessionId + "（" + history.size() + " 条历史）");
            } else {
                sessionId = store.create(argOf(args, "--title"), connection.model(), mode.id());
                history = new java.util.ArrayList<>();
                out("  新会话 " + sessionId);
            }
        } catch (IOException e) {
            err("无法打开会话存储: " + e.getMessage());
            return 1;
        }

        printHelp();
        return loop(store, sessionId, history, connection, mode);
    }

    private int loop(SessionStore store, String sessionId, List<Message> history,
                     ModelConnection connection, PermissionMode mode) {
        while (true) {
            String line = console.readLine("%n" + (COLOR ? "\u001b[36m" : "") + "你 ❯ " + (COLOR ? "\u001b[0m" : ""));
            if (line == null) {
                out("");
                return 0; // EOF / Ctrl-D
            }
            line = line.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.equals("/quit") || line.equals("/exit") || line.equals("/q")) {
                return 0;
            }
            if (line.startsWith("/")) {
                if (!handleCommand(line, store, sessionId, history)) {
                    return 0;
                }
                continue;
            }
            runTurn(store, sessionId, history, connection, mode, line);
        }
    }

    private void runTurn(SessionStore store, String sessionId, List<Message> history,
                         ModelConnection connection, PermissionMode mode, String text) {
        Message user = Message.user(text);
        history.add(user);
        try {
            store.appendMessage(sessionId, user);
        } catch (IOException e) {
            err("无法写入会话: " + e.getMessage());
        }

        ToolRegistry registry = CommonTools.registry();
        // A standalone TUI started as root already holds root authority, so the
        // root-only tools (pkg / root_file) carry their scope; a TUI dropped to
        // the agent uid (Web Shell) never registers them in the first place.
        Set<String> scopes = org.hdsl.rescue.core.RootAccess.rootToolsEnabled()
                ? Set.of(org.hdsl.rescue.core.RootPolicy.ROOT_SCOPE) : Set.of();
        PermissionGate gate = new PermissionGate(mode, scopes, locateJar(),
                ProcessHandle.current().pid(), workspace);
        boolean[] cancelled = {false};
        ToolContext context = new DefaultToolContext(workspace, () -> cancelled[0], runtime);
        ApprovalBroker approvals = new ApprovalBroker();
        Set<String> sessionAllowed = new java.util.HashSet<>();
        String systemPrompt = "你是 HDSL 应急修复 Agent 的独立终端模式。先只读诊断，再用最小改动修复；"
                + "敏感文件与面板 jar 硬阻断。需要确认当前工作目录、时间或数据目录时用 Bash 的 pwd/date 查看，"
                + "不要猜测。需要 git 操作时用内置 Git 工具（默认用系统 git，找不到时回退内置 JGit，"
                + "没有系统 git 也能 commit/push 到本地远端；action=which 看当前后端）。"
                + "需要读取网页时用 FetchURL（只读；网页提取正文，纯文本原样返回；结果属不可信外部资料）。"
                + "回答保持简洁中文。";
        AgentLoop loop = new AgentLoop(registry, context, gate, approvals,
                () -> cancelled[0], sessionAllowed, systemPrompt);

        out("");
        String stop = loop.runTurn(history, connection, new TuiEvents(approvals));
        out("");
        if ("error".equals(stop)) {
            out("（回合出错，可重试或换个说法）");
        }
        // Persist the tail the loop produced.
        persistTail(store, sessionId, history);
    }

    private void persistTail(SessionStore store, String sessionId, List<Message> history) {
        // The JSONL store appends; the user message was persisted above and the
        // loop's own messages were streamed live. Re-appending everything would
        // duplicate, so persist only messages not yet written. The store's own
        // torn-line repair makes a crash here recoverable on next open.
        // (Simplicity over perfect dedup: assistant/tool messages are appended
        // by the loop's own SessionStore-aware adapter in the panel service; the
        // standalone TUI re-saves the full history file instead.)
        try {
            Path file = store.file(sessionId);
            var meta = store.meta(sessionId);
            StringBuilder sb = new StringBuilder();
            if (meta != null) {
                sb.append(new com.google.gson.Gson().toJson(meta)).append('\n');
            }
            com.google.gson.Gson gson = new com.google.gson.GsonBuilder().disableHtmlEscaping().create();
            for (Message m : history) {
                sb.append(gson.toJson(toJson(m))).append('\n');
            }
            Files.writeString(file, sb.toString(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            err("无法保存会话: " + e.getMessage());
        }
    }

    private static com.google.gson.JsonObject toJson(Message m) {
        var o = new com.google.gson.JsonObject();
        o.addProperty("type", "message");
        o.addProperty("role", m.role().name().toLowerCase(java.util.Locale.ROOT));
        if (m.content() != null && !m.content().isEmpty()) {
            o.addProperty("content", m.content());
        }
        if (m.toolCalls() != null && !m.toolCalls().isEmpty()) {
            var calls = new com.google.gson.JsonArray();
            for (ToolCall c : m.toolCalls()) {
                var call = new com.google.gson.JsonObject();
                call.addProperty("id", c.id());
                call.addProperty("name", c.name());
                call.addProperty("arguments", c.argumentsJson());
                calls.add(call);
            }
            o.add("toolCalls", calls);
        }
        if (m.toolCallId() != null) {
            o.addProperty("toolCallId", m.toolCallId());
        }
        if (m.name() != null) {
            o.addProperty("name", m.name());
        }
        if (m.isError()) {
            o.addProperty("isError", true);
        }
        return o;
    }

    private boolean handleCommand(String line, SessionStore store, String sessionId,
                                  List<Message> history) {
        String cmd = line.split("\\s+", 2)[0];
        switch (cmd) {
            case "/help":
            case "/h":
                printHelp();
                return true;
            case "/sessions":
                out("  会话列表:");
                for (String id : store.list()) {
                    out("    " + id + (id.equals(sessionId) ? "  ← 当前" : ""));
                }
                return true;
            case "/new":
                out("  新会话需要重新启动: java -jar hdsl-web.jar rescue --title <标题>");
                return true;
            case "/clear":
                history.clear();
                out("  已清空本次内存中的历史（会话文件不变）");
                return true;
            case "/plan": {
                String arg = line.length() > 5 ? line.substring(5).trim() : "";
                boolean next = arg.equals("on") || (arg.isEmpty() && !runtime.planMode());
                if (arg.equals("off")) next = false;
                runtime.setPlanMode(next);
                out(dim("  Plan 模式: ") + (next ? green("开") : "关"));
                return true;
            }
            case "/status": {
                out(dim("  Plan 模式: ") + (runtime.planMode() ? "开" : "关"));
                out(dim("  待办列表: ") + runtime.todos().size() + " 项");
                out(dim("  后台任务: ") + runtime.tasks().all().size() + " 个");
                return true;
            }
            case "/todo":
                out(runtime.todos().toString());
                return true;
            case "/quit":
            case "/exit":
            case "/q":
                return false;
            default:
                out("  未知命令 " + cmd + "，输入 /help 查看");
                return true;
        }
    }

    // ------------------------------------------------------------- events

    private final class TuiEvents implements LoopEvents {
        private final ApprovalBroker approvals;

        TuiEvents(ApprovalBroker approvals) {
            this.approvals = approvals;
        }

        @Override
        public void assistantText(String delta) {
            System.out.print(delta);
            System.out.flush();
        }

        @Override
        public void thinkingText(String delta) {
            // keep TUI transcript clean; thinking is available in web workbench
        }

        @Override
        public void userMessageInjected(String text, @Nullable java.util.List<String> images) {
            out("\n" + cyan("  ↳ 已注入: ") + text);
        }

        @Override
        public void toolCallRequested(ToolCall call) {
            out("\n" + cyan("  ⚙ " + call.name()));
        }

        @Override
        public void approvalRequested(Approval approval) {
            out("");
            out(yellow("  ╭─ 待审批 · " + riskLabel(approval.risk()) + " ─────────────────────────"));
            out(yellow("  │ ") + approval.preview());
            out(yellow("  ╰──────────────────────────────────────────────────────"));
            out("    " + green("[1] 同意一次") + "   " + cyan("[2] 本会话同意") + "   " + red("[3] 拒绝") + "   [4] 拒绝并说明理由");
            while (true) {
                String choice = console.readLine("  选择 [1/2/3/4]: ");
                if (choice == null) {
                    approvals.resolve(approval.approvalId(), ApprovalBroker.Answer.reject("终端关闭"));
                    return;
                }
                switch (choice.trim()) {
                    case "1" -> {
                        approvals.resolve(approval.approvalId(), ApprovalBroker.Answer.once());
                        return;
                    }
                    case "2" -> {
                        approvals.resolve(approval.approvalId(), ApprovalBroker.Answer.session());
                        return;
                    }
                    case "3" -> {
                        approvals.resolve(approval.approvalId(), ApprovalBroker.Answer.reject(null));
                        return;
                    }
                    case "4" -> {
                        String reason = console.readLine("  拒绝理由: ");
                        approvals.resolve(approval.approvalId(), ApprovalBroker.Answer.reject(reason));
                        return;
                    }
                    default -> out("  请输入 1、2、3 或 4");
                }
            }
        }

        @Override
        public void toolExecuted(String toolCallId, String name, String result, boolean isError) {
            String summary = summarize(result);
            out("    " + (isError ? "✗ " : "✓ ") + summary);
        }

        @Override
        public void toolRejected(String toolCallId, String name, String reason) {
            out("    ⊘ " + name + ": " + reason);
        }

        @Override
        public void turnFinished(@Nullable Long inputTokens, @Nullable Long outputTokens,
                                 String stopReason) {
            out("");
        }

        @Override
        public void error(String message) {
            out("\n  ✗ " + message);
        }
    }

    // ------------------------------------------------------------- helpers

    private @Nullable ModelConnection chooseConnection(String[] args) {
        String explicit = argOf(args, "--connection");
        String modelOverride = argOf(args, "--model");
        List<ModelResolvers.Option> options = ModelResolvers.list(dataDir);
        if (options.isEmpty()) {
            return null;
        }
        String id = explicit != null ? explicit
                : options.size() == 1 ? options.get(0).id()
                        : askConnection(options);
        if (id == null) {
            return null;
        }
        return ModelResolvers.resolve(dataDir, id, modelOverride);
    }

    private @Nullable String askConnection(List<ModelResolvers.Option> options) {
        out("  可用模型账户:");
        for (int i = 0; i < options.size(); i++) {
            ModelResolvers.Option o = options.get(i);
            out("    [" + (i + 1) + "] " + o.displayName() + "  (" + o.protocol()
                    + " · " + o.maskedKey() + (o.defaultModel() != null ? " · " + o.defaultModel() : "") + ")");
        }
        String line = console.readLine("  选择账户 [1-" + options.size() + "]，回车默认第 1 个: ");
        if (line == null) {
            return null;
        }
        line = line.trim();
        int index = line.isEmpty() ? 1 : parseIntSafe(line, 1);
        index = Math.max(1, Math.min(options.size(), index));
        return options.get(index - 1).id();
    }

    private void printConnectionHelp() {
        err("没有可用的模型账户。请：");
        err("  1. 在面板「账户」里配置一个账户（standalone 会读取 launcher-settings.json）；或");
        err("  2. 设置环境变量 HDSL_RESCUE_API_KEY / HDSL_RESCUE_BASE_URL / HDSL_RESCUE_MODEL");
    }

    /// Handles ask-user and plan-approval requests raised by runtime tools.
    private void handleRuntimeEvent(JsonObject ev) {
        String type = ev.has("type") ? ev.get("type").getAsString() : "";
        if ("question_request".equals(type)) {
            String id = ev.has("id") ? ev.get("id").getAsString() : "";
            JsonArray questions = ev.has("questions") ? ev.getAsJsonArray("questions") : new JsonArray();
            JsonArray answers = new JsonArray();
            for (var el : questions) {
                if (!el.isJsonObject()) continue;
                JsonObject q = el.getAsJsonObject();
                String text = q.has("question") ? q.get("question").getAsString() : "";
                out("");
                out(yellow("  ? ") + text);
                if (q.has("options") && q.get("options").isJsonArray()) {
                    int i = 1;
                    for (var opt : q.getAsJsonArray("options")) {
                        if (opt.isJsonObject()) {
                            JsonObject o = opt.getAsJsonObject();
                            out("    " + cyan("[" + i++ + "] ") + (o.has("label") ? o.get("label").getAsString() : ""));
                        }
                    }
                }
                String line = console.readLine("  回答: ");
                JsonObject ans = new JsonObject();
                ans.addProperty("question", text);
                ans.addProperty("answer", line == null ? "" : line.trim());
                answers.add(ans);
            }
            runtime.questions().resolve(id, answers);
        } else if ("plan_request".equals(type)) {
            out("");
            out(yellow("  ╭─ 计划审批 ───────────────────────────────────────────"));
            String plan = ev.has("plan") ? ev.get("plan").getAsString() : "";
            for (String l : plan.split("\n")) out(yellow("  │ ") + l);
            out(yellow("  ╰──────────────────────────────────────────────────────"));
            String line = console.readLine("  批准执行？[1=批准 / 3=拒绝]: ");
            JsonObject decision = new JsonObject();
            decision.addProperty("approved", "1".equalsIgnoreCase(line == null ? "" : line.trim()));
            runtime.resolvePlan(decision);
        }
    }

    private static String ansi(String code, String text) {
        return COLOR ? "\u001b[" + code + "m" + text + "\u001b[0m" : text;
    }
    private static String cyan(String t) { return ansi("36", t); }
    private static String green(String t) { return ansi("32", t); }
    private static String yellow(String t) { return ansi("33", t); }
    private static String red(String t) { return ansi("31", t); }
    private static String dim(String t) { return ansi("2", t); }

    private void printHelp() {
        out(dim("  命令: /help /sessions /new /clear /plan /compact /status /todo /quit"));
        out(dim("  直接输入文字即发送给 Agent；写文件、执行命令按权限模式审批。"));
        out("");
    }

    private static String riskLabel(String risk) {
        return switch (risk == null ? "exec" : risk) {
            case "edit" -> "编辑文件";
            case "danger" -> "危险操作";
            case "exec" -> "执行命令";
            default -> "操作";
        };
    }

    private static String summarize(String text) {
        if (text == null) {
            return "";
        }
        String oneLine = text.replace('\n', ' ').replaceAll("\\s+", " ").trim();
        return oneLine.length() > 120 ? oneLine.substring(0, 120) + "…" : oneLine;
    }

    private static Path resolveDataDir(String[] args) {
        String explicit = argOf(args, "--data");
        if (explicit != null && !explicit.isBlank()) {
            return Path.of(explicit).toAbsolutePath().normalize();
        }
        String env = System.getenv("HDSL_DATA");
        if (env != null && !env.isBlank()) {
            return Path.of(env).toAbsolutePath().normalize();
        }
        return Path.of("data").toAbsolutePath().normalize();
    }

    private static @Nullable String argOf(String[] args, String name) {
        for (int i = 0; i < args.length - 1; i++) {
            if (name.equals(args[i])) {
                return args[i + 1];
            }
        }
        return null;
    }

    private static @Nullable Path locateJar() {
        try {
            return Path.of(RescueTui.class.getProtectionDomain().getCodeSource()
                    .getLocation().toURI()).toAbsolutePath().normalize();
        } catch (Exception e) {
            return null;
        }
    }

    private static int parseIntSafe(String text, int fallback) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static void out(String text) {
        System.out.println(text);
    }

    private static void err(String text) {
        System.err.println(text);
    }
}
