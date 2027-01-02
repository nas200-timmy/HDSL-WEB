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

import com.google.gson.JsonObject;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/// Runs a shell command inside the workspace.
///
/// The shell runtime is probed rather than assumed (POSIX `bash`/`sh`/`busybox sh`,
/// Windows `pwsh`/`powershell`/`cmd`, then direct argv exec when there is no
/// shell at all). The command runs with a minimal environment — credentials
/// are dropped, while CA trust, library paths and toolchain cache variables
/// that minimal containers need are passed through. Output is drained while
/// running so timeouts work, bounded, and the process tree is killed on
/// timeout or cancellation. The result is a JSON object so the UI can render
/// command, exit code, output, cwd and shell consistently.
@NotNullByDefault
public final class RunCommandTool implements Tool {

    private static final int MAX_OUTPUT = 16000;
    private static final long DEFAULT_TIMEOUT_SECONDS = 120;

    private record Runtime(String name, List<String> prefix) {
    }

    /// PowerShell 命令通过 `-EncodedCommand`（UTF-16LE Base64）传入，避免 Java ProcessBuilder
    /// 与 Windows PowerShell 5.1 之间对双引号的二次解析/转义丢失。面板侧硬阻断与审批仍然
    /// 针对原始 `command` 文本执行（在 buildArgv 之前），不绕过安全审查。
    static String powerShellEncodedCommand(String command) {
        byte[] utf16 = command.getBytes(StandardCharsets.UTF_16LE);
        return java.util.Base64.getEncoder().encodeToString(utf16);
    }

    static String decodePowerShellEncodedCommand(String encoded) {
        return new String(java.util.Base64.getDecoder().decode(encoded), StandardCharsets.UTF_16LE);
    }

    private static volatile Runtime cachedRuntime;

    @Override
    public String name() {
        return "Bash";
    }

    @Override
    public String description() {
        return "Execute a shell command in the workspace and return structured JSON "
                + "(command, exitCode, output, truncated, cwd, shell). Use this for shell semantics — pipes, env, "
                + "processes, git, package managers, build/test runners, anything multi-step. "
                + "For git operations, prefer the built-in Git tool (dual backend with JGit fallback and structured display); "
                + "running git here in Bash is allowed and will also be rendered as a git card in the UI. "
                + "Translate known-file reads/list/search to Read/Grep/Glob, and file writes to Write/Edit. "
                + "Each call runs in a fresh shell: variables and cd do not persist, so pass absolute paths or cd inline. "
                + "When the command needs tricky quoting (parentheses, $, heredocs in heredocs), pass `script` instead "
                + "of `command` (POSIX hosts only): the text runs verbatim from a temp file, no shell-level escaping. "
                + "Use BashPreview to pre-flight a command you are unsure about — it reports blocks and approval "
                + "expectations without executing anything. "
                + "Uses the available shell (bash/sh/busybox on POSIX, pwsh/powershell/cmd on Windows) with a minimal "
                + "environment (no panel credentials; CA certs and toolchain caches preserved). "
                + "Do not run interactive or never-exiting commands. Long commands: use run_in_background=true and manage "
                + "them with TaskOutput/TaskList/TaskStop/WaitFor; the process tree is killed on timeout or cancellation. "
                + "Use && for dependent commands on POSIX shells (or cmd); on Windows PowerShell 5.1 use `;` instead of `&&`. "
                + "Avoid paths outside the working directory and superuser privileges unless the user asked; run "
                + "git commit/push/reset/rebase only when the user asked. Run `which <cmd>` (or `where.exe` on Windows) before relying on uncommon tools.";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("command", ToolSupport.prop("string", "The shell command to run"));
        props.add("script", ToolSupport.prop("string",
                "A full POSIX script to run verbatim (script mode, POSIX hosts only): written to a temp file in the "
                        + "system temp dir and executed with the detected shell (`bash/sh/busybox sh <file>`), so "
                        + "quotes, $, parentheses, heredocs and multi-line logic need no shell-level escaping. "
                        + "Not available on Windows (refused with a clear error); mutually exclusive with command"));
        props.add("timeoutSeconds", ToolSupport.prop("integer",
                "Timeout in seconds. Foreground: default 120, max 600. Background: default 0 = no timeout, "
                        + "max 86400; the process tree is killed on timeout"));
        props.add("run_in_background", ToolSupport.prop("boolean", "Run as a background task and return its task id"));
        props.add("cwd", ToolSupport.prop("string",
                "Working directory inside the workspace (default: workspace root); avoids repeated cd X && ..."));
        props.add("purpose", ToolSupport.prop("string", "One line describing why the command is run (shown to the approver)"));
        // `command` is deliberately NOT marked required in the JSON schema:
        // gateways enforce required fields by injecting `""` when the caller
        // only passes `script`, which then trips the mutual-exclusion check.
        // `execute` enforces "exactly one of command/script is non-blank".
        return ToolSupport.objectSchema(props, (String[]) null);
    }

    @Override
    public boolean mutates() {
        return true;
    }

    @Override
    public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String command = blankToNull(ToolSupport.str(args, "command"));
        String script = blankToNull(ToolSupport.str(args, "script"));
        if (command == null && script == null) {
            throw new ToolException("command is required");
        }
        if (command != null && script != null) {
            throw new ToolException("command and script are mutually exclusive: pass one");
        }
        Path scriptFile = null;
        if (script != null) {
            // Script mode: the text lands in a temp file in the system temp
            // directory (not the workspace) and runs as `<shell> <file>`, so
            // quotes, $, parentheses and heredocs never pass through a
            // shell -c quoting layer. POSIX only: cmd cannot run a .sh file
            // at all and pwsh -Command would re-parse the path, so Windows
            // refuses script mode instead of silently misrunning it.
            if (script.isBlank()) {
                throw new ToolException("script must not be empty");
            }
            if (isWindows()) {
                throw new ToolException("script mode is not available on Windows: the detected "
                        + "shell there (pwsh/powershell/cmd) cannot run a POSIX script file; "
                        + "pass the command as `command` instead");
            }
            Path dir = Path.of(System.getProperty("java.io.tmpdir", "/tmp"));
            Files.createDirectories(dir);
            scriptFile = Files.createTempFile(dir, "hdsl-script-", ".sh");
            Files.writeString(scriptFile, script, StandardCharsets.UTF_8);
            // The panel runs as root while the command runs dropped
            // (setpriv → uid 1000): a 0600 file owned by root is unreadable to
            // the shell that is supposed to run it ("Permission denied").
            // afterFileWritten hands it to the agent uid with rw-rw-r--
            // (Privileges.AGENT_SHARED_FILE); the chmod below is the fallback
            // for a host where the hand-over is a no-op but the shells still
            // differ in uid. The content is the model's own command text —
            // nothing secret — so a world-readable mode is fine here.
            try {
                Files.setPosixFilePermissions(scriptFile,
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
            } catch (UnsupportedOperationException | IOException ignored) {
                // Non-POSIX host or an FS without POSIX permissions.
            }
            ctx.afterFileWritten(scriptFile);
            command = scriptFile.toString();
        }
        Path workDir = ctx.workspace();
        String cwdRaw = blankToNull(ToolSupport.str(args, "cwd"));
        if (cwdRaw != null) {
            workDir = ctx.resolve(cwdRaw);
            if (!Files.isDirectory(workDir)) {
                throw new ToolException("cwd is not a directory: " + cwdRaw);
            }
        }
        int timeoutSeconds = Math.max(1, Math.min(600,
                ToolSupport.intOr(args, "timeoutSeconds", (int) DEFAULT_TIMEOUT_SECONDS)));
        if (ToolSupport.boolOr(args, "run_in_background", false) && ctx.runtime() != null) {
            // A background task may legitimately run for hours (builds, test
            // suites, watchers): the foreground 600s cap does not apply.
            // timeoutSeconds<=0 (or the explicit 0) means "no timeout".
            long backgroundTimeout = Math.min(86_400L,
                    ToolSupport.intOr(args, "timeoutSeconds", 0));
            // Background script mode: the temp file must outlive this call, so
            // the task runs `<shell> -c "<shell> <file>; rm -f <file>"` — the
            // trailing rm fires whether the script succeeds or fails, so no
            // script file is ever left behind. The inner shell is the same
            // probe the foreground path uses (busybox → `busybox sh <file>`).
            String startedCommand = command;
            if (scriptFile != null) {
                Runtime runtime = detectRuntime();
                if (runtime == null) {
                    throw new ToolException("script mode requires a shell, none was found");
                }
                List<String> head = new ArrayList<>(runtime.prefix().subList(
                        0, runtime.prefix().size() - 1));
                String inner = String.join(" ", head) + " " + scriptFile
                        + "; rm -f " + scriptFile;
                startedCommand = inner;
            }
            var task = ctx.runtime().tasks().start(startedCommand, workDir, backgroundTimeout, ctx);
            task.ownerAgentId = ctx.runtime().subagentOwnerId();
            JsonObject started = new JsonObject();
            started.addProperty("background", true);
            started.addProperty("taskId", task.id);
            String message = "后台任务已启动: " + task.id
                    + "\n使用 TaskOutput / TaskList / TaskStop / WaitFor 管理。";
            started.addProperty("output", message);
            started.addProperty("message", message);
            started.addProperty("command", startedCommand);
            return ToolSupportGson.GSON.toJson(started);
        }

        Runtime runtime = detectRuntime();
        List<String> argv = ctx.wrapCommand(buildArgv(runtime, command, scriptFile != null));
        ProcessBuilder builder = new ProcessBuilder(argv);
        builder.directory(workDir.toFile());
        builder.redirectErrorStream(true);
        Map<String, String> env = builder.environment();
        applyShellEnvironment(env, workDir.toString(), ctx.workspace().toString());
        ctx.prepareChildEnvironment(env);

        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw new ToolException("could not start the command: " + e.getMessage(), e);
        }

        // Stream stdout/stderr into a system-temp scratch file: never touches
        // the workspace for short commands, never loses bytes after 64 KiB.
        Path scratch = null;
        try {
            scratch = Files.createTempFile("rescue-cmd-", ".tmp");
        } catch (IOException ignored) {
            scratch = null;
        }
        final Path scratchFile = scratch;
        final byte[][] fallbackHolder = new byte[1][];
        final boolean[] overflow = new boolean[1];
        Thread reader = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                if (scratchFile != null) {
                    Files.copy(in, scratchFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    return;
                }
                java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int read;
                int cap = 16 * 1024 * 1024;
                while ((read = in.read(chunk)) >= 0) {
                    if (buf.size() < cap) {
                        int room = cap - buf.size();
                        buf.write(chunk, 0, Math.min(read, room));
                        if (read > room) overflow[0] = true;
                    } else {
                        overflow[0] = true;
                    }
                }
                fallbackHolder[0] = buf.toByteArray();
            } catch (IOException ignored) {
            }
        }, "rescue-cmd-reader");
        reader.setDaemon(true);
        reader.start();

        // Poll in short slices so cancelling/stopping the rescue instance kills
        // the running process tree immediately instead of leaving a shell alive
        // until its timeout expires.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        boolean finished = false;
        try {
            while (System.nanoTime() < deadline) {
                if (ctx.isCancelled()) {
                    destroyTree(process);
                    throw new ToolException("command cancelled");
                }
                if (process.waitFor(200, TimeUnit.MILLISECONDS)) {
                    finished = true;
                    break;
                }
            }
            if (!finished) {
                destroyTree(process);
                throw new ToolException("command timed out after " + timeoutSeconds
                        + " seconds and was killed");
            }
            reader.join(5000);
        } finally {
            if (!finished) {
                destroyTree(process);
                try { process.getInputStream().close(); } catch (IOException ignored) { }
                try { reader.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            if (scriptFile != null) {
                try {
                    Files.deleteIfExists(scriptFile);
                } catch (IOException ignored) {
                    // The workspace tmp cleaner will catch the leftovers.
                }
            }
            if (!finished && scratchFile != null) {
                try { Files.deleteIfExists(scratchFile); } catch (IOException ignored) { }
            }
        }
        int exit = process.exitValue();
        String outputPreview;
        boolean truncated;
        String logPathToDelete = null;
        if (scratchFile != null && Files.exists(scratchFile)) {
            long rawSize = Files.size(scratchFile);
            if (rawSize <= MAX_OUTPUT && !overflow[0]) {
                outputPreview = decodeCommandOutput(scratchFile);
                truncated = false;
            } else {
                truncated = true;
                // Only now (output actually exceeded limit) publish the file into
                // the workspace so the model can Read the omitted middle.
                Path published = publishOutputLog(scratchFile, ctx);
                if (published != null) {
                    logPathToDelete = published.toString();
                    outputPreview = ToolSupport.boundExistingFile(published, rawSize, MAX_OUTPUT, ctx).preview();
                } else {
                    outputPreview = ToolSupport.boundWithLog(
                            readHeadTailFromFile(scratchFile, MAX_OUTPUT * 2), MAX_OUTPUT, ctx, "bash").preview();
                }
            }
        } else {
            byte[] bytes = fallbackHolder[0] == null ? new byte[0] : fallbackHolder[0];
            truncated = overflow[0] || bytes.length > MAX_OUTPUT;
            outputPreview = truncated
                    ? ToolSupport.boundWithLog(new String(bytes, StandardCharsets.UTF_8), MAX_OUTPUT, ctx, "bash").preview()
                    : new String(bytes, StandardCharsets.UTF_8);
        }
        JsonObject o = new JsonObject();
        o.addProperty("command", command);
        o.addProperty("exitCode", exit);
        o.addProperty("output", outputPreview);
        o.addProperty("truncated", truncated);
        o.addProperty("cwd", workDir.toString());
        o.addProperty("shell", runtime.name());
        if (logPathToDelete != null) {
            o.addProperty("outputFile", logPathToDelete);
        }
        if (scratchFile != null) {
            try { Files.deleteIfExists(scratchFile); } catch (IOException ignored) { }
        }
        return ToolSupportGson.GSON.toJson(o);
    }

    private static @Nullable Path publishOutputLog(Path scratchFile, ToolContext ctx) {
        try {
            Path dir = ctx.workspace().resolve(".rescue").resolve("tool-output").normalize();
            Files.createDirectories(dir);
            Path target = dir.resolve("bash-" + System.currentTimeMillis() + "-"
                    + java.util.UUID.randomUUID().toString().substring(0, 8) + ".log");
            try {
                Files.move(scratchFile, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception atomicUnsupported) {
                Files.move(scratchFile, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            return target;
        } catch (Exception e) {
            return null;
        }
    }

    private static String readHeadTailFromFile(Path file, int maxChars) throws IOException {
        long size = Files.size(file);
        if (size <= maxChars) {
            return decodeCommandOutput(file);
        }
        int half = maxChars / 2;
        byte[] headBytes = new byte[half];
        byte[] tailBytes = new byte[half];
        try (var in = Files.newInputStream(file)) {
            int off = 0;
            while (off < half) {
                int n = in.read(headBytes, off, half - off);
                if (n < 0) break;
                off += n;
            }
            long skip = Math.max(0, size - half);
            long skipped = 0;
            while (skipped < skip) {
                long s = in.skip(skip - skipped);
                if (s <= 0) { if (in.read() < 0) break; s = 1; }
                skipped += s;
            }
            int toff = 0;
            while (toff < half) {
                int n = in.read(tailBytes, toff, half - toff);
                if (n < 0) break;
                toff += n;
            }
        }
        return new String(headBytes, StandardCharsets.UTF_8)
                + "\n\n… (oversized file: middle omitted from read-back) …\n\n"
                + new String(tailBytes, StandardCharsets.UTF_8);
    }

    /// Lenient UTF-8 decode for subprocess output (U+FFFD on sliced multibyte
    /// characters from `cut`/`head -c` or non-UTF-8 bytes). Unlike
    /// `Files.readString`, this never throws MalformedInputException and never
    /// discards the command's exit code and output.
    private static String decodeCommandOutput(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static List<String> buildArgv(Runtime runtime, String command, boolean scriptFileMode)
            throws ToolException {
        if (scriptFileMode) {
            // Script mode never goes through a shell -c layer: the file is the
            // script. bash <file> (or sh/busybox fallback) reads it verbatim,
            // so $, quotes, parentheses and heredocs need no escaping. Only
            // POSIX runtimes ever reach here — Windows refuses script mode at
            // the entry check, because cmd cannot run a .sh file and pwsh
            // -Command would re-parse the path.
            if (runtime == null || isWindows()) {
                throw new ToolException("script mode requires a POSIX shell, none was found");
            }
            List<String> argv = new ArrayList<>(runtime.prefix());
            argv.set(argv.size() - 1, command);
            return argv;
        }
        return buildArgv(runtime, command);
    }

    private static final String PS_UTF8_PREFIX =
            "[Console]::OutputEncoding=[System.Text.Encoding]::UTF8; $ProgressPreference='SilentlyContinue'; ";

    private static List<String> buildArgv(Runtime runtime, String command) {
        if (runtime != null) {
            List<String> argv = new ArrayList<>();
            if ("powershell".equals(runtime.name()) || "pwsh".equals(runtime.name())) {
                // 去掉末尾的 -Command，改用 -EncodedCommand 传原始脚本文本（附 UTF-8 输出编码与静默进度条，避免 CLIXML 噪音和中文乱码）
                for (String s : runtime.prefix()) {
                    if (!"-Command".equalsIgnoreCase(s)) argv.add(s);
                }
                argv.add("-EncodedCommand");
                argv.add(powerShellEncodedCommand(PS_UTF8_PREFIX + command));
            } else {
                argv.addAll(runtime.prefix());
                argv.add(command);
            }
            return argv;
        }
        List<String> argv = new ArrayList<>();
        for (String token : command.trim().split("\\s+")) {
            if (!token.isEmpty()) {
                argv.add(token);
            }
        }
        return argv;
    }

    /// Shared command-to-argv wrapper for foreground Bash and background tasks so Windows
    /// (PowerShell `-EncodedCommand` / cmd `/c`) behaves identically in both paths.
    public static List<String> shellCommandArgv(String command) {
        return buildArgv(detectRuntime(), command);
    }

    /// Shared minimal child environment for foreground Bash and background tasks
    /// (includes Windows `SystemRoot`/`TEMP`/`COMSPEC` and POSIX CA/library variables).
    public static void applyShellEnvironment(Map<String, String> env, String cwd, String workspace) {
        env.clear();
        env.put("PATH", org.hdsl.rescue.core.HostPlatform.defaultPath());
        env.put("HOME", cwd);
        env.put("LANG", "C.UTF-8");
        env.put("HDSL_DATA", workspace);
        for (String key : List.of(
                "SSL_CERT_FILE", "SSL_CERT_DIR", "CURL_CA_BUNDLE", "REQUESTS_CA_BUNDLE",
                "GIT_SSL_CAINFO", "NODE_EXTRA_CA_CERTS", "LD_LIBRARY_PATH",
                "LOCPATH", "TERMINFO_DIRS", "TERM", "TMPDIR",
                "XDG_CACHE_HOME", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_STATE_HOME",
                "npm_config_cache", "NPM_CONFIG_CACHE", "COREPACK_HOME", "PNPM_STORE_DIR")) {
            copyEnv(env, key);
        }
        if (isWindows()) {
            for (String key : List.of("SystemRoot", "SystemDrive", "PATHEXT", "COMSPEC", "TEMP", "TMP")) {
                copyEnv(env, key);
            }
            env.putIfAbsent("USERPROFILE", workspace);
        }
    }

    private static Runtime detectRuntime() {
        Runtime cached = cachedRuntime;
        if (cached != null) {
            return cached;
        }
        Runtime runtime;
        if (isWindows()) {
            runtime = detectWindowsRuntime();
        } else {
            runtime = detectPosixRuntime();
        }
        cachedRuntime = runtime;
        return runtime;
    }

    /// Human-readable POSIX shell path that Bash will ACTUALLY use (same resolution
    /// order as detectPosixRuntime: bash → sh → busybox sh; never claims zsh).
    public static String describeResolvedPosixShell() {
        if (isWindows()) return describeExpectedWindowsShell();
        for (String candidate : List.of("/bin/bash", "/usr/bin/bash", "/bin/sh", "/usr/bin/sh")) {
            if (Files.isExecutable(Path.of(candidate))) return candidate;
        }
        for (String candidate : List.of("/bin/busybox", "/usr/bin/busybox")) {
            if (Files.isExecutable(Path.of(candidate))) return candidate + " (sh)";
        }
        return null;
    }

    private static Runtime detectPosixRuntime() {
        for (String candidate : List.of("/bin/bash", "/usr/bin/bash", "/bin/sh", "/usr/bin/sh")) {
            if (Files.isExecutable(Path.of(candidate))) {
                return new Runtime(Path.of(candidate).getFileName().toString(),
                        List.of(candidate, "-c"));
            }
        }
        for (String candidate : List.of("/bin/busybox", "/usr/bin/busybox")) {
            if (Files.isExecutable(Path.of(candidate))) {
                return new Runtime("busybox", List.of(candidate, "sh", "-c"));
            }
        }
        return null;
    }

    private static Runtime detectWindowsRuntime() {
        for (Runtime r : windowsCandidates()) {
            if (probeWindows(r.name(), r.prefix())) {
                return r;
            }
        }
        return null;
    }

    /// Windows shell 候选（与画像共用同一顺序：pwsh → powershell → cmd）。
    static List<Runtime> windowsCandidates() {
        List<Runtime> list = new ArrayList<>();
        list.add(new Runtime("pwsh", List.of("pwsh", "-NoProfile", "-NonInteractive", "-Command")));
        // 优先使用真实系统目录下的 powershell.exe（系统可能装在 G: 等非 C 盘），再尝试 PATH 上的 powershell
        String sysRoot = System.getenv("SystemRoot");
        String psAbs = (sysRoot != null && !sysRoot.isBlank())
                ? Path.of(sysRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe").toString() : null;
        if (psAbs != null && Files.isExecutable(Path.of(psAbs))) {
            list.add(new Runtime("powershell", List.of(psAbs, "-NoProfile", "-NonInteractive", "-Command")));
        }
        list.add(new Runtime("powershell", List.of("powershell", "-NoProfile", "-NonInteractive", "-Command")));
        String cmdAbs = (sysRoot != null && !sysRoot.isBlank())
                ? Path.of(sysRoot, "System32", "cmd.exe").toString() : null;
        if (cmdAbs != null && Files.isExecutable(Path.of(cmdAbs))) {
            list.add(new Runtime("cmd", List.of(cmdAbs, "/d", "/s", "/c")));
        }
        list.add(new Runtime("cmd", List.of("cmd", "/d", "/s", "/c")));
        return list;
    }

    /// 供 EnvProfile 零 fork 使用：根据候选可执行文件是否真实存在，返回实际会选用的 shell 名称。
    static String describeExpectedWindowsShell() {
        for (Runtime r : windowsCandidates()) {
            String exe = r.prefix().get(0);
            if (exe.contains("\\") || exe.contains("/")) {
                if (Files.isExecutable(Path.of(exe))) return r.name();
            } else {
                if (findOnPath(exe + ".exe") != null) return r.name();
            }
        }
        return null;
    }

    private static @Nullable String findOnPath(String exeName) {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null) return null;
        for (String dir : pathEnv.split(";")) {
            if (dir.isBlank()) continue;
            try {
                Path p = Path.of(dir, exeName);
                if (Files.isExecutable(p) && !Files.isDirectory(p)) return p.toString();
            } catch (Exception ignored) { }
        }
        return null;
    }

    private static boolean probeWindows(String exe, List<String> prefix) {
        try {
            List<String> argv = new ArrayList<>(prefix);
            if ("cmd".equals(exe)) {
                argv.add("exit 0");
            } else {
                argv.remove("-Command");
                argv.add("-EncodedCommand");
                argv.add(powerShellEncodedCommand("exit 0"));
            }
            Process p = new ProcessBuilder(argv)
                    .redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }

    static @org.jetbrains.annotations.Nullable String blankToNull(@org.jetbrains.annotations.Nullable String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String defaultPath() {
        return org.hdsl.rescue.core.HostPlatform.defaultPath();
    }

    private static void copyEnv(Map<String, String> env, String key) {
        String value = System.getenv(key);
        if (value != null && !value.isBlank()) {
            env.put(key, value);
        }
    }

    private static void destroyTree(Process process) {
        java.util.List<ProcessHandle> descendants = process.descendants().toList();
        process.destroyForcibly();
        for (int i = descendants.size() - 1; i >= 0; i--) {
            descendants.get(i).destroyForcibly();
        }
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /// Local Gson holder so this class keeps a tiny dependency surface.
    private static final class ToolSupportGson {
        static final com.google.gson.Gson GSON = new com.google.gson.Gson();
    }
}
