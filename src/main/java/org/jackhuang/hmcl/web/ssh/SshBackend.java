/*
 * HDSL-web — outbound SSH transport and persistent shell session.
 */
package org.jackhuang.hmcl.web.ssh;

import org.jetbrains.annotations.Nullable;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/// Outbound-only SSH backends ("java" = JSch pure-Java client, "system" =
/// system OpenSSH binary). Neither backend starts an SSH server or binds any
/// listening port. Both expose the duplex stream of one long-lived remote login
/// shell so login state, environment and working directory persist.
public interface SshBackend {

    record Credentials(String host, int port, String username,
                       String authType, // "password" or "publickey"
                       @Nullable String password,
                       @Nullable String keyPath,
                       @Nullable String passphrase) {
        @Override public String toString() {
            return "Credentials[" + username + "@" + host + ":" + port + " auth=" + authType + "]";
        }
    }

    interface Connection {
        InputStream input();
        OutputStream output();
        boolean isAlive();
        void close();
    }

    String id();

    Connection connect(Credentials credentials, int timeoutMillis) throws Exception;

    /// One persistent interactive shell per card: tracks cwd, exit code and
    /// running command, and supports Ctrl-C interrupt without dropping the link.
    final class PersistentShell {
        private final Connection conn;
        private final StringBuilder pending = new StringBuilder();
        private final Object lock = new Object();
        private volatile boolean closed;
        private volatile boolean running;
        private volatile String runningCommand;
        private volatile String lastToken;
        private volatile String cwd = "~";
        private volatile boolean windowsMode;
        private volatile boolean posixPromptMode;
        private String posixTag = "__HDSL_PS1__";
        private volatile boolean eof;
        private volatile boolean interruptRequested;
        /// Raw stream offsets. A timeout preview never consumes output; completion and
        /// readDelta return only bytes after the offset acknowledged by the model.
        private String presentedOutput = "";
        private long discardedRawChars;
        private final Thread readerThread;

        public PersistentShell(Connection conn) {
            this.conn = conn;
            this.readerThread = new Thread(() -> {
                byte[] buf = new byte[8192];
                try {
                    InputStream in = conn.input();
                    int n;
                    while (!closed && (n = in.read(buf)) >= 0) {
                        if (n == 0) continue;
                        synchronized (pending) {
                            pending.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                            // Hard emergency bound only. Normal long output is returned through
                            // explicit truncation metadata and a manager-owned full log file.
                            if (pending.length() > 16_000_000) {
                                int drop = pending.length() - 12_000_000;
                                pending.delete(0, drop);
                                discardedRawChars += drop;
                            }
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    eof = true;
                }
            }, "ssh-shell-reader");
            readerThread.setDaemon(true);
            readerThread.start();
        }

        public String cwd() { return cwd; }
        public boolean isWindows() { return windowsMode; }
        public boolean isRunning() { return running; }
        public @Nullable String runningCommand() { return runningCommand; }
        public boolean isAlive() { return !closed && !eof && conn.isAlive(); }

        /// Event-driven init: probes the remote default shell instead of assuming Unix bash.
        /// Supports Windows OpenSSH cmd.exe (and PowerShell which we switch to cmd.exe),
        /// as well as Unix bash / POSIX shells. Never blindly sleeps and clears the buffer.
        public void init() throws Exception {
            // First read whatever banner/prompt arrived on login (up to 2.5s).
            StringBuilder probeOut = new StringBuilder();
            synchronized (pending) { probeOut.append(pending); pending.setLength(0); }
            write("echo __HDSL_PROBE_START__\n");
            long probeDeadline = System.currentTimeMillis() + 2500;
            while (System.currentTimeMillis() < probeDeadline) {
                synchronized (pending) { probeOut.append(pending); pending.setLength(0); }
                String clean = stripAnsi(probeOut.toString());
                if (clean.contains("__HDSL_PROBE_START__") && countOccurrences(clean, "__HDSL_PROBE_START__") >= 2) break;
                if (!conn.isAlive()) throw new java.io.IOException("SSH 会话在初始化前已断开");
                Thread.sleep(60);
            }
            String cleanProbe = stripAnsi(probeOut.toString()).replace("\r", "");
            boolean looksWindows = cleanProbe.contains("Microsoft Windows")
                    || cleanProbe.matches("(?s).*\\b[A-Za-z]:\\\\[^\\r\\n>]*>.*")
                    || cleanProbe.matches("(?s).*PS\\s+[A-Za-z]:\\\\[^>]*>.*");
            if (looksWindows) {
                windowsMode = true;
                boolean isPowerShell = cleanProbe.matches("(?s).*PS\\s+[A-Za-z]:\\\\[^>]*>.*");
                if (isPowerShell) {
                    write("cmd.exe\r\n");
                    Thread.sleep(800);
                    synchronized (pending) { pending.setLength(0); }
                }
                // Switch cmd into UTF-8 & minimal prompt.
                write("@echo off & chcp 65001>nul & set prompt=$ \r\n");
                // Wait until ConPTY settles after prompt change (look for bare prompt `$ ` line or short silence)
                long deadline = System.currentTimeMillis() + 5000;
                while (System.currentTimeMillis() < deadline) {
                    Thread.sleep(120);
                    synchronized (pending) {
                        String tail = stripAnsi(pending.toString()).replace("\r", "");
                        if (tail.contains("$ ") || tail.endsWith("$")) { pending.setLength(0); break; }
                        if (pending.length() > 0) { pending.setLength(0); }
                    }
                }
                // Verify command round-trip works now (event-driven via first exec).
                ExecResult check = exec("ver", 8000, null);
                if (!check.finished || !isAlive()) throw new java.io.IOException("Windows SSH shell 初始化无响应");
                return;
            }

            // POSIX shell path: do NOT assume bash exists (Alpine/musl, embedded BusyBox ash,
            // OpenWrt, FreeBSD/OpenBSD sh may have no bash at all). Never run `exec bash` which
            // would kill a POSIX shell if bash is missing.
            // Try interactive bash first ONLY as a soft probe via `bash -c true` check; if absent
            // or if bash setup doesn't produce frames, fall back to pure POSIX sh PS1 framing.
            write("stty -echo -onlcr 2>/dev/null; PS2=''; export PS2; bind 'set enable-bracketed-paste off' 2>/dev/null || true\n");
            synchronized (pending) { pending.setLength(0); }

            // Check if bash is available; only exec into bash when it really exists.
            if (commandExistsBash()) {
                write("exec bash -i\n");
                String initLine = "stty -echo -onlcr 2>/dev/null; export PS1='' PS2=''; bind 'set enable-bracketed-paste off' 2>/dev/null || true; "
                        + "PROMPT_COMMAND='__hrc=$?; printf \"\\n%s:%s\\n\" \"$__HDSL_TOK\" \"$__hrc\"; pwd'\n";
                write(initLine);
                write("__HDSL_TOK=''\n");
                Thread.sleep(300);
                synchronized (pending) { pending.setLength(0); }
                ExecResult probe = exec("cd .", 6000, null);
                if (probe.finished && probe.exitCode == 0 && !probe.disconnected && isAlive()) {
                    return; // bash framing confirmed working
                }
            }

            // Pure POSIX sh fallback (FreeBSD/OpenBSD sh, BusyBox ash, dash, ksh):
            // FreeBSD's builtin `sh` does NOT expand `$?` / `$(pwd)` inside a single-quoted
            // PS1 (it only expands special prompt vars), and its editline echoes typed lines
            // even after `stty -echo` — so PS1-based framing hangs on FreeBSD forever.
            // Instead wrap each command with explicit `printf` markers and reuse the exact
            // same token:rc + pwd matcher used by bash (posixPromptMode flag only marks
            // "no PROMPT_COMMAND", and pollTokenInternal uses the marker path for both).
            posixPromptMode = true;
            posixTag = "__HDSL_PS1_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8) + "__";
            write("unset PROMPT_COMMAND; PS1=''; PS2=''\n");
            Thread.sleep(300);
            synchronized (pending) { pending.setLength(0); }
            // Verify marker framing works with a probe command.
            ExecResult pprobe = execPosixRaw("pwd", 8000, null);
            if (!pprobe.finished || !isAlive()) {
                // Last-resort fallback for csh/tcsh (e.g. FreeBSD root default shell): switch to /bin/sh.
                if (isAlive()) {
                    try { write("exec /bin/sh -i\n"); } catch (Exception ignored) {}
                    Thread.sleep(800);
                    synchronized (pending) { pending.setLength(0); }
                    write("stty -echo 2>/dev/null; PS1=''; PS2=''\n");
                    Thread.sleep(300);
                    synchronized (pending) { pending.setLength(0); }
                    pprobe = execPosixRaw("pwd", 8000, null);
                }
            }
            if (!pprobe.finished || !isAlive()) {
                throw new java.io.IOException("远端 shell（非 bash POSIX 环境）初始化无响应");
            }
            cwd = pprobe.cwd;
        }

        private boolean commandExistsBash() throws Exception {
            // Send a sentinel line that tells us whether `bash` is runnable.
            String tag = "__BASH_AVAIL_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8) + "__";
            write("command -v bash >/dev/null 2>&1 && echo " + tag + "_YES || echo " + tag + "_NO\n");
            long deadline = System.currentTimeMillis() + 4000;
            StringBuilder sb = new StringBuilder();
            while (System.currentTimeMillis() < deadline) {
                synchronized (pending) { sb.append(pending); pending.setLength(0); }
                String s = stripAnsi(sb.toString());
                if (s.contains(tag + "_YES")) return true;
                if (s.contains(tag + "_NO")) return false;
                if (!conn.isAlive()) return false;
                Thread.sleep(50);
            }
            return false;
        }

        private ExecResult execPosixRaw(String command, long timeoutMs, @Nullable java.util.function.Supplier<Boolean> stop) throws Exception {
            synchronized (lock) {
                running = true;
                interruptRequested = false;
                presentedOutput = "";
                discardedRawChars = 0;
                runningCommand = command;
                String token = "__HDSL_END_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16) + "__";
                lastToken = token;
                String cleanCmd = command.endsWith("\n") ? command.substring(0, command.length() - 1) : command;
                String script = "printf '\\n" + token + "_B\\n'; { " + cleanCmd + "\n}; __hrc=$?; printf '\\n%s:%s\\n' '" + token + "' \"$__hrc\"; pwd\n";
                try {
                    synchronized (pending) { pending.setLength(0); }
                    write(script);
                } catch (Exception e) {
                    running = false; runningCommand = null;
                    return new ExecResult(true, -1, "error: 发送命令失败（连接已断开）", cwd, true);
                }
                return awaitCompletion(timeoutMs, stop);
            }
        }

        private static int countOccurrences(String s, String sub) {
            int c = 0, idx = 0;
            while ((idx = s.indexOf(sub, idx)) >= 0) { c++; idx += sub.length(); }
            return c;
        }

        public static final class ExecResult {
            public final boolean finished;
            public final int exitCode;
            public final String output;
            public final String cwd;
            public final boolean disconnected;
            public final boolean interrupted;
            public final @Nullable String outputFull;

            ExecResult(boolean finished, int exitCode, String output, String cwd, boolean disconnected) {
                this(finished, exitCode, output, cwd, disconnected, false, null);
            }

            ExecResult(boolean finished, int exitCode, String output, String cwd, boolean disconnected,
                       boolean interrupted, @Nullable String outputFull) {
                this.finished = finished;
                this.exitCode = exitCode;
                this.output = output;
                this.cwd = cwd;
                this.disconnected = disconnected;
                this.interrupted = interrupted;
                this.outputFull = outputFull;
            }
        }

        /// Executes one command on the persistent shell. On timeout returns finished=false
        /// while keeping the command running on the remote shell and preserving the link.
        public ExecResult exec(String command, long timeoutMs, @Nullable java.util.function.Supplier<Boolean> userStopRequested) {
            return execInternal(command, null, timeoutMs, userStopRequested);
        }

        /// JSch Windows cards upload a real .cmd file first. Supplying its completion
        /// token here keeps script generation and terminal framing on the same id.
        public ExecResult execPrepared(String command, String token, long timeoutMs,
                                       @Nullable java.util.function.Supplier<Boolean> userStopRequested) {
            return execInternal(command, token, timeoutMs, userStopRequested);
        }

        private ExecResult execInternal(String command, @Nullable String preparedToken, long timeoutMs,
                                        @Nullable java.util.function.Supplier<Boolean> userStopRequested) {
            synchronized (lock) {
                if (!isAlive()) {
                    return new ExecResult(true, -1, "session_lost: SSH 连接已断开", cwd, false);
                }
                String prevSummary = null;
                if (running) {
                    // If the previous timed-out command just finished, release the slot AND
                    // continue executing THIS command (never silently drop the caller's command).
                    ExecResult poll = pollTokenInternal();
                    if (poll != null) {
                        running = false;
                        runningCommand = null;
                        prevSummary = "previous_running_finished: " + poll.output;
                    } else {
                        return new ExecResult(false, -1, "error: 当前会话仍有一条命令在运行：" + runningCommand + "（可用 read 查看、interrupt 中断或等其结束）", cwd, false);
                    }
                }
                running = true;
                interruptRequested = false;
                presentedOutput = "";
                discardedRawChars = 0;
                runningCommand = command;
                String token = preparedToken != null ? preparedToken
                        : "__HDSL_END_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16) + "__";
                lastToken = token;
                String script;
                if (windowsMode) {
                    if (preparedToken != null) {
                        script = command + "\r\n";
                    } else {
                        // Compatibility fallback for non-JSch backends.
                        String winCmd = command.replace("\r", "").replace("\n", " & ");
                        script = "(" + winCmd + ") & call echo " + token + " %^errorlevel% & cd\r\n";
                    }
                } else if (posixPromptMode) {
                    String cleanCmd = command.endsWith("\n") ? command.substring(0, command.length() - 1) : command;
                    // Emit BEGIN marker, run command, then emit exit code token and pwd.
                    // Group `{ ...; }` keeps `cd`/`export` effective in the parent shell while
                    // capturing `$?` of the whole command reliably on BSD sh / ash / dash.
                    script = "printf '\\n" + token + "_B\\n'; { " + cleanCmd + "\n}; __hrc=$?; printf '\\n%s:%s\\n' '" + token + "' \"$__hrc\"; pwd\n";
                } else {
                    // Execute directly in the top-level persistent shell so `cd`/`export` persist,
                    // and send NOTHING after the command line: PROMPT_COMMAND emits the end token
                    // and exit code once bash returns to the prompt, leaving stdin untouched for
                    // interactive programs (`read`, password prompts, etc.).
                    String cleanCmd = command.endsWith("\n") ? command : command + "\n";
                    script = "printf '\\n" + token + "_B\\n'; __HDSL_TOK='" + token + "'; " + cleanCmd;
                }
                try {
                    synchronized (pending) { pending.setLength(0); }
                    write(script);
                } catch (Exception e) {
                    running = false; runningCommand = null;
                    return new ExecResult(true, -1, "error: 发送命令失败（连接已断开）", cwd, true);
                }
                ExecResult res = awaitCompletion(timeoutMs, userStopRequested);
                if (prevSummary != null) {
                    return new ExecResult(res.finished, res.exitCode, (prevSummary + "\n" + res.output).trim(), res.cwd, res.disconnected);
                }
                return res;
            }
        }

        /// Continues reading a running command after a previous exec timed out (or sends input).
        public ExecResult awaitCompletion(long timeoutMs, @Nullable java.util.function.Supplier<Boolean> userStopRequested) {
            long deadline = System.currentTimeMillis() + timeoutMs;
            try {
                while (System.currentTimeMillis() < deadline) {
                    if (userStopRequested != null && Boolean.TRUE.equals(userStopRequested.get())) {
                        return new ExecResult(true, -1, "disconnected_by_user", cwd, true);
                    }
                    ExecResult done = pollTokenInternal();
                    if (done != null) {
                        running = false;
                        runningCommand = null;
                        return done;
                    }
                    if (!conn.isAlive()) {
                        closed = true; running = false; runningCommand = null;
                        return new ExecResult(true, -1, "session_lost: SSH 连接已断开（远端主机或网络中断）", cwd, false);
                    }
                    Thread.sleep(50);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return new ExecResult(false, -1, "interrupted", cwd, false);
            }
            String preview = previewUnconsumed(12000);
            return new ExecResult(false, -1, preview + (preview.isEmpty() ? "" : "\n")
                    + "[命令仍在远端运行中：可稍后 read 查看新增输出，或用 interrupt 发送 Ctrl-C]", cwd, false);
        }

        /// Returns only output not acknowledged by an earlier exec/read call.
        public ExecResult readDelta(int maxChars) {
            synchronized (lock) {
                ExecResult done = pollTokenInternal();
                if (done != null) {
                    running = false;
                    runningCommand = null;
                    return done;
                }
                String cleaned = readCurrentOutput();
                String out = takeUnpresented(cleaned);
                return new ExecResult(!running, running ? -1 : 0, out, cwd, false,
                        interruptRequested && !running, null);
            }
        }

        private String readCurrentOutput() {
            String raw;
            synchronized (pending) {
                int from = windowsMode ? 0 : bashBodyStart(pending.toString(), lastToken);
                int to = running ? pending.lastIndexOf("\n") + 1 : pending.length();
                if (to <= from) return "";
                raw = pending.substring(from, to);
            }
            return cleanIncrementalFragment(raw);
        }

        private static int bashBodyStart(String content, @Nullable String token) {
            if (token == null) return 0;
            int at = content.indexOf(token + "_B");
            return at < 0 ? 0 : at + token.length() + 2;
        }

        private String takeUnpresented(String current) {
            if (current.equals(presentedOutput)) return "";
            String suffix;
            if (current.startsWith(presentedOutput)) {
                suffix = current.substring(presentedOutput.length());
            } else {
                // Terminal echo/control cleanup may have changed the prefix. Never
                // replay the whole command output; return only the genuinely new tail.
                int common = 0;
                int max = Math.min(current.length(), presentedOutput.length());
                while (common < max && current.charAt(common) == presentedOutput.charAt(common)) common++;
                suffix = current.substring(common);
            }
            presentedOutput = current;
            return suffix;
        }

        private String previewUnconsumed(int maxChars) {
            String clean = readCurrentOutput();
            String fresh = takeUnpresented(clean);
            if (fresh.length() <= maxChars) return fresh;
            int head = Math.min(3000, maxChars / 3);
            return fresh.substring(0, head) + "\n… [预览截断；read 读取完整新增输出] …\n"
                    + fresh.substring(fresh.length() - (maxChars - head));
        }

        private static String cleanIncrementalFragment(String s) {
            String cleaned = stripAnsi(s).replace("\r", "");
            StringBuilder sb = new StringBuilder();
            for (String ln : cleaned.split("\n", -1)) {
                String t = ln.trim();
                if (t.contains("__HDSL_END_") || t.contains("__HDSL_PS1_")) continue;
                if (t.matches("^(?:call|cmd\\s+/d\\s+/s\\s+/c)\\s+\"[^\"]*\\.hdsl-exec-[0-9a-f]+\\.cmd\"\\s*$")) continue;
                if (t.matches("^[\\w.-]+@[\\w.-]+:[^\\n]*[#$]\\s*$")) continue;
                sb.append(ln).append('\n');
            }
            return sb.toString().trim();
        }

        /// Sends Ctrl-C but deliberately keeps the command slot occupied until the
        /// remote framing reports completion. In particular a cmd.exe `a & b & c`
        /// chain must not be reported as stopped merely because one child saw Ctrl-C.
        public void interrupt() {
            synchronized (lock) {
                if (!running) return;
                interruptRequested = true;
                try {
                    write("\u0003");
                } catch (Exception ignored) { }
            }
        }

        public void send(String text) throws Exception {
            String ending = windowsMode ? "\r\n" : "\n";
            write(text.endsWith("\n") ? text : text + ending);
        }

        private @Nullable ExecResult completedResult(int code, String fullBody, @Nullable String pwd, int rawFrameEnd) {
            if (pwd != null && !pwd.isEmpty()) cwd = pwd;
            String full = cleanIncrementalFragment(fullBody);
            String body = takeUnpresented(full).trim();
            synchronized (pending) {
                // Preserve bytes that arrived after this command's completion frame:
                // they may already belong to an interactive response or the next command.
                int consumed = Math.max(0, Math.min(rawFrameEnd, pending.length()));
                pending.delete(0, consumed);
            }
            if (discardedRawChars > 0) {
                body = "[更早的输出超过终端内存上限，已省略 " + discardedRawChars + " 字符]\n" + body;
            }
            discardedRawChars = 0;
            return new ExecResult(true, code, body, cwd, false, interruptRequested, full);
        }

        private @Nullable ExecResult pollTokenInternal() {
            String content;
            synchronized (pending) { content = pending.toString(); }
            String token = lastToken;
            if (token == null || content.isEmpty()) return null;
            if (windowsMode) return pollWindowsToken(content, token);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                    java.util.regex.Pattern.quote(token) + ":(-?\\d+)\\r?\\n").matcher(content);
            int end = -1, start = -1, code = -1;
            while (m.find()) { start = m.start(); end = m.end(); code = Integer.parseInt(m.group(1)); }
            if (end < 0) return null;
            // The text after the token:rc line is exactly one pwd line followed by its newline
            // (or partial pwd line if still arriving — wait for its terminating newline).
            int nl = content.indexOf('\n', end);
            if (nl < 0) return null;
            String afterClean = stripAnsi(content.substring(end, nl)).replace("\r", "").trim();
            String pwd = afterClean.isEmpty() ? cwd : afterClean;
            int consumed = nl + 1;

            String beforeAll = content.substring(0, start);
            String beginMarker = token + "_B";
            int bIdx = beforeAll.lastIndexOf(beginMarker);
            // Cut everything before the BEGIN marker of THIS command (so stale buffered
            // output from a previously interrupted/timed-out command never leaks in).
            String before = bIdx >= 0 ? beforeAll.substring(bIdx + beginMarker.length()) : beforeAll;
            String body = stripAnsi(before);
            body = stripTrailingPromptLines(body);
            // completedResult owns consumption and buffer cleanup; deleting here
            // would erase the raw offsets needed to suppress duplicate output.
            return completedResult(code, body, pwd, consumed);
        }

        private @Nullable ExecResult pollPosixPromptToken(String content, String tag) {
            // Frame emitted by PS1: \n<tag><rc>__CWD_<pwd>__END__\n
            // The echoed command line contains literal `$?` and `$(pwd)`, never digits + __CWD_.
            String clean = stripAnsi(content).replace("\r", "");
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                    java.util.regex.Pattern.quote(tag) + "(-?\\d+)__CWD_([\\s\\S]*?)__END__").matcher(clean);
            int start = -1, end = -1, code = 0;
            String pwd = null;
            while (m.find()) { start = m.start(); end = m.end(); code = Integer.parseInt(m.group(1)); pwd = m.group(2).trim(); }
            if (end < 0) return null;
            // Require newline after __END__ or end-of-buffer already complete enough
            String body = clean.substring(0, start).trim();
            // If body still contains the echoed command (echo disabled via stty so usually empty), drop it:
            String[] bLines = body.split("\n", -1);
            StringBuilder b2 = new StringBuilder();
            for (String ln : bLines) {
                String t = ln.trim();
                if (t.equals(tag + "$?__CWD_$(pwd)__END__") || t.endsWith(tag + "$?__CWD_$(pwd)__END__")) continue;
                b2.append(ln).append('\n');
            }
            body = b2.toString().trim();
            int consumed = clean.indexOf('\n', end);
            consumed = consumed >= 0 ? consumed + 1 : content.length();
            // Do not consume here; completedResult needs the original raw buffer.
            return completedResult(code, body, pwd, consumed);
        }

        private @Nullable ExecResult pollWindowsToken(String content, String token) {
            // ConPTY output: first line(s) echo the command (may wrap), then real command output,
            // then a line `<token> <exitcode>`, then `cd` output (path line). Match `<token> <digits>`
            // strictly as a standalone line so echoed command text never matches.
            String clean = stripAnsi(content).replace("\r", "");
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                    "(?m)^" + java.util.regex.Pattern.quote(token) + " (-?\\d+)[ \\t]*$").matcher(clean);
            if (!m.find()) return null;
            int start = m.start();
            int code = Integer.parseInt(m.group(1));
            int endMeta = m.end();
            int nlAfter = clean.indexOf('\n', endMeta);
            if (nlAfter < 0) return null;
            int rawNlAfter = content.indexOf('\n', endMeta);
            if (rawNlAfter < 0) return null;
            int rawFrameEnd = content.indexOf('\n', rawNlAfter + 1);
            rawFrameEnd = rawFrameEnd >= 0 ? rawFrameEnd + 1 : content.length();
            int nextNl = clean.indexOf('\n', nlAfter + 1);
            String pwd = clean.substring(nlAfter + 1, nextNl >= 0 ? nextNl : clean.length()).trim();
            if (!pwd.matches("(?i)^[A-Z]:\\\\.*$")) pwd = cwd;

            int echoEnd = clean.lastIndexOf("call echo " + token, start);
            int bodyStart = 0;
            if (echoEnd >= 0) {
                int nl = clean.indexOf('\n', echoEnd);
                bodyStart = nl >= 0 && nl < start ? nl + 1 : start;
            } else {
                // A persistent @echo off connection emits no wrapper at all.
                int firstNl = clean.indexOf('\n');
                bodyStart = firstNl >= 0 && clean.substring(0, firstNl).contains("call ") ? firstNl + 1 : 0;
            }
            String body = clean.substring(Math.min(bodyStart, start), start).trim();
            StringBuilder cleaned = new StringBuilder();
            for (String ln : body.split("\n", -1)) {
                String t = ln.replaceAll("\\s+$", "");
                if (t.trim().equals("$") || t.trim().equals(">")) continue;
                cleaned.append(t).append('\n');
            }
            return completedResult(code, body, pwd, rawFrameEnd);
        }

        private static String stripAnsi(String s) {
            String esc = String.valueOf((char) 27);
            return s.replace(esc + "[?2004h", "").replace(esc + "[?2004l", "")
                    .replaceAll(esc + "\\[[0-9;?]*[ -/]*[@-~]", "")
                    .replaceAll(esc + "\\][^\\007]*\\007", "")
                    .replace("", "");
        }

        private static String stripTrailingPromptLines(String s) {
            StringBuilder sb = new StringBuilder();
            for (String ln : s.split("\n")) {
                String t = ln.trim();
                if (t.equals("$") || t.equals("#") || t.equals(">")) continue;
                if (t.matches("^[\\w.-]+@[\\w.-]+:[^\\n]*[#$]\\s*$")) continue;
                sb.append(ln).append('\n');
            }
            return sb.toString().trim();
        }

        public String readTail(int maxChars) {
            synchronized (pending) {
                String s = pending.length() <= maxChars ? pending.toString() : pending.substring(pending.length() - maxChars);
                return stripAnsi(s).replace("\r", "").replaceAll("[ \\t]+(?=\\n|$)", "").trim();
            }
        }

        private void write(String text) throws Exception {
            OutputStream out = conn.output();
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        public void close() {
            closed = true;
            conn.close();
        }
    }
}
