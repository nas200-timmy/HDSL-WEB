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
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// One agegr/pi-web HTTP host child process, bound to 127.0.0.1 on an ephemeral port.
/// Only the panel's Jetty filter (Cookie + developer guard + E-Stop) reaches it
/// through [PiNativeManager#proxyAgegr].
@NotNullByDefault
final class PiAgegrProcess implements AutoCloseable {

    private final Process process;
    private final int port;
    private final Path logFile;
    private volatile long lastActivity = System.currentTimeMillis();
    private volatile boolean closed;
    private final HttpClient client;

    private PiAgegrProcess(Process process, int port, Path logFile) {
        this.process = process;
        this.port = port;
        this.logFile = logFile;
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    static PiAgegrProcess start(List<String> argv, Path workdir, Map<String, String> env, Path logFile) throws IOException {
        Files.createDirectories(logFile.getParent());
        Privileges.prepareAgentDirectory(logFile.getParent(), Privileges.AGENT_SHARED_DIRECTORY);
        ProcessBuilder builder = new ProcessBuilder(Privileges.asAgent(Executables.startable(argv)))
                .directory(workdir.toFile())
                .redirectErrorStream(false);
        builder.environment().putAll(env);
        org.jackhuang.hmcl.dsh.BootstrapEnvironment.apply(builder, false);
        Process process = builder.start();

        Path errOut = logFile.resolveSibling("agegr-host.log");
        Thread errPump = new Thread(() -> copyErr(process, errOut), "pi-agegr-stderr");
        errPump.setDaemon(true);
        errPump.start();

        CompletableFuture<Integer> ready = new CompletableFuture<>();
        Thread outPump = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("{\"type\":\"agegr_ready\"")) {
                        try {
                            JsonObject obj = JsonParser.parseString(line).getAsJsonObject();
                            ready.complete(obj.get("port").getAsInt());
                        } catch (RuntimeException ignored) {
                            // keep reading until timeout
                        }
                    } else {
                        appendLog(errOut, line);
                    }
                }
            } catch (IOException ignored) {
            }
        }, "pi-agegr-stdout");
        outPump.setDaemon(true);
        outPump.start();

        try {
            int port = ready.get(60, TimeUnit.SECONDS);
            return new PiAgegrProcess(process, port, logFile);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("interrupted starting agegr Pi host", e);
        } catch (TimeoutException e) {
            process.destroyForcibly();
            throw new IOException("agegr Pi host did not become ready within 60s (see " + errOut + ")");
        } catch (Exception e) {
            process.destroyForcibly();
            throw new IOException("agegr Pi host failed to start: " + e.getMessage(), e);
        }
    }

    HttpClient client() {
        lastActivity = System.currentTimeMillis();
        return client;
    }

    int port() {
        lastActivity = System.currentTimeMillis();
        return port;
    }

    long lastActivity() {
        return lastActivity;
    }

    boolean isAlive() {
        return !closed && process.isAlive();
    }

    Path logPath() {
        return logFile.resolveSibling("agegr-host.log");
    }

    @Override
    public void close() {
        closed = true;
        if (!process.isAlive()) return;
        process.destroy();
        try {
            if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    private static void copyErr(Process process, Path log) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                appendLog(log, line);
            }
        } catch (IOException ignored) {
        }
    }

    private static synchronized void appendLog(Path log, String line) {
        try {
            Files.writeString(log, line + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // best-effort logging
        }
    }
}
