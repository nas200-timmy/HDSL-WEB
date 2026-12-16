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
package org.jackhuang.hmcl.web.pi;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jackhuang.hmcl.util.platform.Executables;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// One `pi --mode rpc` child process and its JSONL protocol.
///
/// The process is the agent for one instance; commands are written to stdin,
/// responses and events are read from stdout, and diagnostics go to stderr
/// (a log file, never parsed). Events fan out to every browser tab attached
/// to the same instance.
///
/// The reader thread is the only consumer of stdout: if it stops, Pi's stdout
/// pipe fills and the agent stalls, so it must never block on a listener. A
/// listener that throws is logged and removed, not propagated.
@NotNullByDefault
final class PiRpcProcess implements AutoCloseable {

    private final Process process;
    private final BufferedWriter stdin;
    private final ConcurrentHashMap<String, CompletableFuture<JsonObject>> pending =
            new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Consumer<String>> listeners = new CopyOnWriteArrayList<>();
    private final AtomicLong nextId = new AtomicLong(1);
    private final Thread stdoutThread;
    private final Thread stderrThread;
    private volatile boolean closed;
    private volatile long lastActivity = System.currentTimeMillis();

    private PiRpcProcess(Process process, Path log) {
        this.process = process;
        this.stdin = new BufferedWriter(
                new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        this.stdoutThread = new Thread(this::readStdout, "pi-rpc-stdout");
        this.stdoutThread.setDaemon(true);
        this.stderrThread = new Thread(() -> copyStderr(log), "pi-rpc-stderr");
        this.stderrThread.setDaemon(true);
        this.stdoutThread.start();
        this.stderrThread.start();
        process.onExit().thenAccept(exited -> {
            closed = true;
            String status = "{\"type\":\"native_status\",\"status\":\"exited\",\"code\":"
                    + exited.exitValue() + "}";
            broadcast(status);
            IOException error = new IOException("Pi exited with code " + exited.exitValue());
            pending.values().forEach(future -> future.completeExceptionally(error));
            pending.clear();
        });
    }

    /// Starts the process.
    ///
    /// @param command the argv, ending in `--mode rpc`
    /// @param cwd     the instance workspace
    /// @param env     the complete environment (HOME included)
    /// @param log     the stderr log file (created or appended)
    /// @return the live process
    /// @throws IOException when the child cannot be started
    static PiRpcProcess start(List<String> command, Path cwd, Map<String, String> env, Path log)
            throws IOException {
        ProcessBuilder builder = new ProcessBuilder(
                Privileges.asAgent(Executables.startable(command)));
        builder.directory(cwd.toFile());
        builder.redirectErrorStream(false);
        builder.environment().putAll(env);
        org.jackhuang.hmcl.dsh.BootstrapEnvironment.apply(builder, false);
        Path parent = log.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Process process = builder.start();
        return new PiRpcProcess(process, log);
    }

    /// Sends one command and waits for its response.
    ///
    /// `extension_ui_response` is fire-and-forget by protocol: Pi answers it
    /// through normal session handling, not with a command response.
    ///
    /// @param request       the command object; an `id` is added when absent
    /// @param timeoutMillis how long to wait for the response
    /// @return the response record, or `null` for fire-and-forget commands
    JsonObject command(JsonObject request, long timeoutMillis)
            throws IOException, TimeoutException, InterruptedException, ExecutionException {
        String type = string(request, "type");
        if ("extension_ui_response".equals(type)) {
            String id = string(request, "id");
            if (id.isBlank()) {
                throw new IOException("extension_ui_response needs the request id");
            }
            write(request);
            return null;
        }
        String id = string(request, "id");
        if (id.isBlank()) {
            id = "hdsl-" + nextId.getAndIncrement();
            request.addProperty("id", id);
        }
        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        pending.put(id, future);
        try {
            write(request);
            return future.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } finally {
            pending.remove(id);
        }
    }

    /// Subscribes to every non-response record.
    ///
    /// @param listener the consumer
    /// @return an unsubscribe handle
    Runnable subscribe(Consumer<String> listener) {
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    boolean isAlive() {
        return process.isAlive();
    }

    long lastActivity() {
        return lastActivity;
    }

    void touch() {
        lastActivity = System.currentTimeMillis();
    }

    private void write(JsonObject request) throws IOException {
        String line = request.toString();
        synchronized (stdin) {
            stdin.write(line);
            stdin.write('\n');
            stdin.flush();
        }
        touch();
    }

    private void readStdout() {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                touch();
                JsonObject record;
                try {
                    JsonElement parsed = JsonParser.parseString(line);
                    if (!parsed.isJsonObject()) {
                        continue;
                    }
                    record = parsed.getAsJsonObject();
                } catch (RuntimeException e) {
                    logLine("stdout was not JSON: " + line);
                    continue;
                }
                if ("response".equals(string(record, "type"))) {
                    String id = string(record, "id");
                    CompletableFuture<JsonObject> future = id.isBlank() ? null : pending.get(id);
                    if (future != null) {
                        future.complete(record);
                        continue;
                    }
                }
                broadcast(line);
            }
        } catch (IOException e) {
            if (!closed) {
                logLine("stdout reader stopped: " + e.getMessage());
            }
        }
    }

    private void copyStderr(Path log) {
        // The pipe must be drained even when the log cannot be opened: a full
        // stderr pipe stalls Pi exactly like an unread stdout pipe would.
        BufferedWriter writer = null;
        try {
            writer = Files.newBufferedWriter(log, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            logLine("could not open " + log + ": " + e.getMessage());
        }
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                LOG.info("[pi rpc] " + line);
                if (writer != null) {
                    try {
                        writer.write(line);
                        writer.write('\n');
                        writer.flush();
                    } catch (IOException e) {
                        writer = null;
                        logLine("could not append to " + log + ": " + e.getMessage());
                    }
                }
            }
        } catch (IOException e) {
            if (!closed) {
                logLine("stderr reader stopped: " + e.getMessage());
            }
        } finally {
            if (writer != null) {
                try {
                    writer.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private void logLine(String line) {
        LOG.info("[pi rpc] " + line);
    }

    private void broadcast(String line) {
        for (Consumer<String> listener : listeners) {
            try {
                listener.accept(line);
            } catch (RuntimeException e) {
                listeners.remove(listener);
                LOG.warning("Dropped a Pi event listener that threw", e);
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        try {
            stdin.close();
        } catch (IOException ignored) {
        }
        try {
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroy();
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
        stdoutThread.interrupt();
        stderrThread.interrupt();
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }
}
