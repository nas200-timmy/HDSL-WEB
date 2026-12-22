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
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// One `pi-host.mjs` child process and its newline-delimited JSON byte pump.
///
/// Java deliberately does not parse Pi's RPC payloads: frames from the browser
/// are written verbatim to stdin, and every stdout line is fanned out verbatim
/// to the instance's WebSocket viewers. A viewer whose bounded queue fills up
/// is disconnected rather than allowed to grow the panel's heap.
@NotNullByDefault
final class PiHostProcess implements AutoCloseable {

    static final int MAX_FRAME_CHARS = 16 * 1024 * 1024;

    static final class Viewer {
        final BlockingQueueHolder queue = new BlockingQueueHolder();
        volatile boolean closed;

        boolean offer(String line) {
            if (closed) {
                return false;
            }
            if (!queue.offer(line)) {
                closed = true;
                return false;
            }
            return true;
        }
    }

    /// Small indirection so tests can inspect the queue without exposing its type.
    static final class BlockingQueueHolder {
        private final LinkedBlockingQueue<String> queue;

        BlockingQueueHolder() {
            this(PiNativeManager.SSE_QUEUE);
        }

        BlockingQueueHolder(int capacity) {
            this.queue = new LinkedBlockingQueue<>(capacity);
        }

        boolean offer(String line) {
            return queue.offer(line);
        }

        String poll(long timeout, TimeUnit unit) throws InterruptedException {
            return queue.poll(timeout, unit);
        }
    }

    private final Process process;
    private final BufferedWriter stdin;
    private final Set<Viewer> viewers = ConcurrentHashMap.newKeySet();
    private final CompletableFuture<Void> ready = new CompletableFuture<>();
    private final Thread stdoutThread;
    private final Thread stderrThread;
    private volatile boolean closed;
    private volatile long lastActivity = System.currentTimeMillis();

    private PiHostProcess(Process process, Path log) {
        this.process = process;
        this.stdin = new BufferedWriter(
                new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        this.stdoutThread = new Thread(this::readStdout, "pi-host-stdout");
        this.stdoutThread.setDaemon(true);
        this.stderrThread = new Thread(() -> copyStderr(log), "pi-host-stderr");
        this.stderrThread.setDaemon(true);
        this.stdoutThread.start();
        this.stderrThread.start();
        process.onExit().thenAccept(exited -> {
            closed = true;
            IOException error = new IOException("Pi Agent Host exited with code " + exited.exitValue());
            ready.completeExceptionally(error);
            broadcast("{\"kind\":\"event\",\"topic\":\"host.exited\",\"key\":\"*\",\"data\":{\"code\":"
                    + exited.exitValue() + "}}");
            for (Viewer viewer : viewers) {
                viewer.closed = true;
            }
        });
    }

    static PiHostProcess start(List<String> command, Path cwd, Map<String, String> env, Path log)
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
        return new PiHostProcess(builder.start(), log);
    }

    void awaitReady(long timeoutMillis) throws IOException, TimeoutException, InterruptedException {
        try {
            ready.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            throw new IOException(cause == null ? "Pi Agent Host failed to start" : cause.getMessage(), cause);
        }
    }

    void send(String json) throws IOException {
        if (json.length() > MAX_FRAME_CHARS) {
            throw new IOException("Pi WebSocket frame exceeds 16 MiB");
        }
        if (closed || !process.isAlive()) {
            throw new IOException("Pi Agent Host is not running");
        }
        synchronized (stdin) {
            stdin.write(json);
            stdin.write('\n');
            stdin.flush();
        }
        touch();
    }

    void attach(Viewer viewer) {
        viewers.add(viewer);
        touch();
    }

    void detach(Viewer viewer) {
        viewers.remove(viewer);
        touch();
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

    private void readStdout() {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                touch();
                if (line.contains("\"host.ready\"")) {
                    ready.complete(null);
                    continue;
                }
                broadcast(line);
            }
            ready.completeExceptionally(new IOException("Pi Agent Host closed stdout before ready"));
        } catch (IOException e) {
            if (!closed) {
                LOG.info("[pi host] stdout reader stopped: " + e.getMessage());
            }
            ready.completeExceptionally(e);
        }
    }

    private void broadcast(String line) {
        for (Viewer viewer : viewers) {
            if (!viewer.offer(line)) {
                viewers.remove(viewer);
            }
        }
    }

    private void copyStderr(Path log) {
        BufferedWriter writer = null;
        try {
            writer = Files.newBufferedWriter(log, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            LOG.info("[pi host] could not open " + log + ": " + e.getMessage());
        }
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                LOG.info("[pi host] " + line);
                if (writer != null) {
                    try {
                        writer.write(line);
                        writer.write('\n');
                        writer.flush();
                    } catch (IOException e) {
                        writer = null;
                    }
                }
            }
        } catch (IOException e) {
            if (!closed) {
                LOG.info("[pi host] stderr reader stopped: " + e.getMessage());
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

    static boolean isJsonObject(String line) {
        try {
            return JsonParser.parseString(line).isJsonObject();
        } catch (RuntimeException e) {
            return false;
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
            if (!process.waitFor(4, TimeUnit.SECONDS)) {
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
}
