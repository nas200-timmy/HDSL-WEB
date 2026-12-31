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
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.jackhuang.hmcl.web.rescue;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.hdsl.rescue.core.FileStamp;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jackhuang.hmcl.util.ProcessTree;
import org.jackhuang.hmcl.util.logging.Logger;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/// Runs the rescue file tools under the agent's own uid instead of the panel's.
///
/// The panel is root inside a container while the agent — and every brand
/// instance it repairs — is uid 1000. The file tools are pure Java, so left
/// alone they execute inside the root JVM and merely *emulate* the agent's
/// permission bits (`AgentAccess`), and the files they create start out owned
/// by root. This class spawns `org.hdsl.rescue.tool.AgentToolRunner` in a
/// child process that `setpriv` has already turned into uid 1000, hands it
/// one tool call as JSON, and returns its answer: the kernel now enforces
/// every read/write under the same identity a brand instance runs with.
///
/// Active only when the panel can actually drop children
/// ([Privileges#dropActive]). On a bare deployment (panel and agent share a
/// uid) or in a BusyBox-only container without a usable `setpriv`, file tools
/// keep executing in-process — the identity is already the right one there.
@NotNullByDefault
final class RescueAgentExec {

    private static final Logger LOG = Logger.LOG;
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Set<String> FILE_TOOLS = Set.of("Read", "Write", "Edit", "Glob", "Grep", "Patch", "JsonEdit", "Archive", "CopyDir");
    private static final String HELPER_MAIN = "org.hdsl.rescue.tool.AgentToolRunner";
    private static final long TIMEOUT_SECONDS = 120;
    private static final long ARCHIVE_TIMEOUT_SECONDS = 600;
    private static final int MAX_CAPTURE = 8 * 1024 * 1024;

    private final @Nullable String classpath;

    RescueAgentExec(@Nullable Path panelJar) {
        this.classpath = helperClasspath(panelJar);
    }

    /// The classpath the helper JVM needs to find [AgentToolRunner]. The panel
    /// jar itself when launched as `-jar`, else whatever this JVM was started
    /// with (dev / tests). `null` when neither names anything runnable.
    static @Nullable String helperClasspath(@Nullable Path panelJar) {
        String cp = System.getProperty("java.class.path", "");
        if (!cp.isBlank()) {
            return cp;
        }
        if (panelJar != null && Files.isRegularFile(panelJar)) {
            return panelJar.toString();
        }
        return null;
    }

    /// Whether a wrapped file tool would really spawn a dropped helper now.
    static boolean available(@Nullable Path panelJar) {
        if (!Privileges.dropsChildren() || !Privileges.dropActive()) {
            return false;
        }
        String cp = helperClasspath(panelJar);
        return cp != null && !cp.isBlank();
    }

    /// Whether `toolName` is a file tool this class knows how to run dropped.
    static boolean handles(String toolName) {
        return FILE_TOOLS.contains(toolName);
    }

    boolean active() {
        return Privileges.dropsChildren() && Privileges.dropActive()
                && classpath != null && !classpath.isBlank();
    }

    /// Wraps `delegate` so each call executes in the dropped helper. Returns
    /// `delegate` untouched when this host cannot drop.
    Tool wrap(Tool delegate) {
        return active() && handles(delegate.name()) ? new DroppedTool(delegate, this) : delegate;
    }

    /// The absolute path of the java binary to spawn the helper with.
    static String javaExecutable() {
        String name = OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", name).toString();
    }

    /// The argv used to start the helper, before [Privileges#asAgent].
    List<String> helperCommand() {
        return List.of(javaExecutable(), "-cp", classpath == null ? "" : classpath, HELPER_MAIN);
    }

    /// Executes one file tool call in a helper process already running as the
    /// agent uid, then merges the helper's file fingerprints back into `ctx`.
    String execute(String toolName, JsonObject args, ToolContext ctx) throws Exception {
        if (!active()) {
            throw new ToolException("降权 helper 在当前环境不可用");
        }
        JsonObject request = new JsonObject();
        request.addProperty("workspace", ctx.workspace().toAbsolutePath().normalize().toString());
        request.addProperty("tool", toolName);
        request.add("args", args == null ? new JsonObject() : args.deepCopy());
        request.add("fileStates", statesJson(ctx.fileStates()));

        ProcessBuilder builder = new ProcessBuilder(Privileges.asAgent(helperCommand()));
        builder.directory(ctx.workspace().toFile());
        builder.redirectErrorStream(false);
        Map<String, String> env = builder.environment();
        env.clear();
        env.put("PATH", org.hdsl.rescue.core.HostPlatform.defaultPath());
        if (org.hdsl.rescue.core.HostPlatform.isWindows()) {
            for (String k : List.of("SystemRoot", "SystemDrive", "PATHEXT", "COMSPEC", "TEMP", "TMP", "USERPROFILE", "windir")) {
                String v = System.getenv(k);
                if (v != null) env.put(k, v);
            }
        }
        env.put("HOME", ctx.workspace().toString());
        env.put("LANG", "C.UTF-8");
        env.put("HDSL_DATA", ctx.workspace().toString());
        env.put("HDSL_AGENT_UID", String.valueOf(Privileges.AGENT_UID));
        Privileges.prepareDroppedChildEnvironment(env);

        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            LOG.warning("Could not start the dropped rescue file helper: " + e.getMessage());
            throw new ToolException("无法启动降权 helper: " + e.getMessage(), e);
        }
        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write(GSON.toJson(request).getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // The helper exited early; its stderr/exit code is reported below.
        }
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        Thread outReader = drain(process.getInputStream(), stdout, "rescue-agent-fs-out");
        Thread errReader = drain(process.getErrorStream(), stderr, "rescue-agent-fs-err");
        boolean done;
        long timeoutSeconds = ("Archive".equals(toolName) || "CopyDir".equals(toolName))
                ? ARCHIVE_TIMEOUT_SECONDS : TIMEOUT_SECONDS;
        try {
            done = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ProcessTree.terminate(process, 1);
            throw new ToolException("降权 helper 被中断", e);
        }
        if (!done) {
            ProcessTree.terminate(process, 2);
            throw new ToolException("降权 helper 超时（" + timeoutSeconds + " 秒）");
        }
        try {
            outReader.join(2000);
            errReader.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        String out = stdout.toString(StandardCharsets.UTF_8).trim();
        String err = stderr.toString(StandardCharsets.UTF_8).trim();
        if (out.isEmpty()) {
            throw new ToolException("降权 helper 没有输出（exit " + process.exitValue() + "）"
                    + (err.isEmpty() ? "" : ": " + abbreviate(err)));
        }
        JsonObject response;
        try {
            response = JsonParser.parseString(out).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new ToolException("降权 helper 输出无法解析: " + abbreviate(out));
        }
        if (!response.has("ok") || !response.get("ok").getAsBoolean()) {
            String message = response.has("error") && response.get("error").isJsonPrimitive()
                    ? response.get("error").getAsString() : "降权 helper 执行失败";
            throw new ToolException(message);
        }
        mergeStates(ctx, response.has("fileStates") ? response.get("fileStates") : null);
        if (response.has("readRange") && response.get("readRange").isJsonObject()) {
            JsonObject range = response.getAsJsonObject("readRange");
            if (range.has("path") && range.has("from") && range.has("to")) {
                ctx.recordReadRange(Path.of(range.get("path").getAsString()),
                        range.get("from").getAsInt(), range.get("to").getAsInt());
            }
        } else if ("Read".equals(toolName)) {
            ctx.recordReadRange(null, null, null);
        }
        return response.has("output") && response.get("output").isJsonPrimitive()
                ? response.get("output").getAsString() : "";
    }

    private static JsonObject statesJson(Map<String, FileStamp> states) {
        JsonObject out = new JsonObject();
        for (Map.Entry<String, FileStamp> entry : states.entrySet()) {
            FileStamp stamp = entry.getValue();
            if (stamp == null) {
                continue;
            }
            JsonObject o = new JsonObject();
            o.addProperty("mtimeMs", stamp.mtimeMs());
            o.addProperty("size", stamp.size());
            o.addProperty("sha256", stamp.sha256());
            out.add(entry.getKey(), o);
        }
        return out;
    }

    private static void mergeStates(ToolContext ctx, @Nullable JsonElement states) {
        if (states == null || !states.isJsonObject()) {
            return;
        }
        JsonObject o = states.getAsJsonObject();
        for (String path : o.keySet()) {
            JsonElement el = o.get(path);
            if (el == null || !el.isJsonObject()) {
                continue;
            }
            JsonObject s = el.getAsJsonObject();
            try {
                long mtime = s.has("mtimeMs") ? s.get("mtimeMs").getAsLong() : 0L;
                long size = s.has("size") ? s.get("size").getAsLong() : 0L;
                String sha = s.has("sha256") && s.get("sha256").isJsonPrimitive()
                        ? s.get("sha256").getAsString() : "";
                ctx.recordFileState(Path.of(path), new FileStamp(mtime, size, sha));
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static Thread drain(InputStream in, ByteArrayOutputStream sink, String name) {
        Thread t = new Thread(() -> {
            try (InputStream stream = in) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = stream.read(buf)) >= 0) {
                    synchronized (sink) {
                        if (sink.size() + n <= MAX_CAPTURE) {
                            sink.write(buf, 0, n);
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static String abbreviate(String text) {
        return text.length() <= 400 ? text : text.substring(0, 400) + "…";
    }

    /// A file tool whose calls go to the dropped helper. The name, description
    /// and mutates flag stay the delegate's, so permission gates and the UI
    /// see exactly the same tool.
    private static final class DroppedTool implements Tool {
        private final Tool delegate;
        private final RescueAgentExec exec;

        DroppedTool(Tool delegate, RescueAgentExec exec) {
            this.delegate = delegate;
            this.exec = exec;
        }

        @Override
        public String name() {
            return delegate.name();
        }

        @Override
        public String description() {
            return delegate.description();
        }

        @Override
        public JsonObject parametersSchema() {
            return delegate.parametersSchema();
        }

        @Override
        public boolean mutates() {
            return delegate.mutates();
        }

        @Override
        public String execute(JsonObject args, ToolContext ctx) throws Exception {
            return exec.execute(delegate.name(), args, ctx);
        }
    }
}
