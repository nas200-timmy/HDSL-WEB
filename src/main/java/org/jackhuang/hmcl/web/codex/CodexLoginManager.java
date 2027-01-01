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
package org.jackhuang.hmcl.web.codex;

import com.google.gson.JsonObject;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// Per-instance Codex login, driven from the panel instead of the TUI.
///
/// Two flows, both writing the instance's `CODEX_HOME/auth.json` (so the TUI
/// and the Web 工作台 of the same instance share the login):
///
/// - **设备码**:`codex login --device-auth` prints a verification URL and a
///   user code, then polls until the user completes the web flow. The panel
///   keeps the process, hands the URL/code to the browser, and reports
///   completion from `auth.json` appearing. A device login expires after
///   [#DEVICE_LOGIN_TTL_MILLIS] — upstream's own code does too.
/// - **API key**:`codex login --with-api-key` reads the key from stdin. The
///   key passes through the child's stdin and is never logged, stored or
///   echoed back.
@NotNullByDefault
public final class CodexLoginManager {

    /// How long a device-code login may sit unfinished before the panel
    /// reclaims the process.
    private static final long DEVICE_LOGIN_TTL_MILLIS = TimeUnit.MINUTES.toMillis(15);
    /// Stdout lines kept for the UI tail (and for parse fallbacks).
    private static final int OUTPUT_TAIL_LINES = 20;

    private static final Pattern URL_PATTERN = Pattern.compile("https://\\S+");
    private static final Pattern CODE_PATTERN =
            Pattern.compile("\\b([A-Z0-9]{4,}(?:-[A-Z0-9]{4,})+)\\b");

    private static final Map<String, DeviceLogin> DEVICE_LOGINS = new ConcurrentHashMap<>();

    private CodexLoginManager() {
    }

    private static final class DeviceLogin {
        final Process process;
        final StringBuilder output = new StringBuilder();
        final long startedAt = System.currentTimeMillis();
        volatile String url;
        volatile String code;

        DeviceLogin(Process process) {
            this.process = process;
        }

        boolean expired() {
            return System.currentTimeMillis() - startedAt > DEVICE_LOGIN_TTL_MILLIS;
        }

        synchronized void append(String line) {
            output.append(line).append('\n');
            if (url == null) {
                Matcher matcher = URL_PATTERN.matcher(line);
                if (matcher.find()) {
                    url = matcher.group();
                }
            }
            if (code == null) {
                Matcher matcher = CODE_PATTERN.matcher(line);
                if (matcher.find()) {
                    code = matcher.group(1);
                }
            }
        }

        synchronized String tail() {
            String[] lines = output.toString().split("\n");
            int from = Math.max(0, lines.length - OUTPUT_TAIL_LINES);
            return String.join("\n", List.of(lines).subList(from, lines.length)).trim();
        }
    }

    /// Starts (or returns the in-flight) device-code login for one instance.
    public static synchronized JsonObject startDeviceLogin(String instanceId, Path packageDir, Path home)
            throws IOException {
        DeviceLogin existing = DEVICE_LOGINS.get(instanceId);
        if (existing != null && existing.process.isAlive() && !existing.expired()) {
            return status(instanceId, home);
        }
        cancel(instanceId);
        CodexSource.ensureHome(home);

        List<String> command = loginCommand(packageDir);
        command.add("login");
        command.add("--device-auth");
        Process process = start(command, home);
        DeviceLogin login = new DeviceLogin(process);
        DEVICE_LOGINS.put(instanceId, login);
        Thread reader = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    login.append(line);
                }
            } catch (IOException ignored) {
                // Process ended; status() reports from auth.json either way.
            }
        }, "codex-device-login-" + instanceId);
        reader.setDaemon(true);
        reader.start();

        // Give the CLI a moment to print the verification URL; the UI polls
        // status() afterwards, so a slow start is not an error.
        long deadline = System.currentTimeMillis() + 15_000;
        while (login.url == null && process.isAlive() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return status(instanceId, home);
    }

    /// The login state of one instance: whether `auth.json` exists, plus the
    /// in-flight device login (URL/code/output tail) when there is one.
    public static JsonObject status(String instanceId, Path home) {
        JsonObject json = new JsonObject();
        json.addProperty("loggedIn", CodexSource.loggedIn(home));
        DeviceLogin login = DEVICE_LOGINS.get(instanceId);
        if (login != null && (!login.process.isAlive() || login.expired())) {
            if (login.process.isAlive()) {
                login.process.destroy();
            }
            DEVICE_LOGINS.remove(instanceId, login);
            login = null;
        }
        if (login != null) {
            JsonObject device = new JsonObject();
            device.addProperty("running", login.process.isAlive());
            if (login.url != null) {
                device.addProperty("url", login.url);
            }
            if (login.code != null) {
                device.addProperty("code", login.code);
            }
            String tail = login.tail();
            if (!tail.isEmpty()) {
                device.addProperty("output", tail);
            }
            json.add("device", device);
        }
        return json;
    }

    /// Cancels an in-flight device login (user closed the dialog, or a new one
    /// is starting).
    public static void cancel(String instanceId) {
        DeviceLogin login = DEVICE_LOGINS.remove(instanceId);
        if (login != null) {
            login.process.destroy();
        }
    }

    /// `codex login --with-api-key`: the key goes to the child's stdin and is
    /// never logged or returned.
    public static JsonObject loginWithApiKey(String instanceId, Path packageDir, Path home, String key)
            throws IOException {
        cancel(instanceId);
        CodexSource.ensureHome(home);
        List<String> command = loginCommand(packageDir);
        command.add("login");
        command.add("--with-api-key");
        Process process = start(command, home);
        StringBuilder tail = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    synchronized (tail) {
                        if (tail.length() < 1500) {
                            tail.append(line).append('\n');
                        }
                    }
                }
            } catch (IOException ignored) {
                // The exit code below carries the outcome.
            }
        }, "codex-api-key-login-" + instanceId);
        reader.setDaemon(true);
        reader.start();
        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write((key + "\n").getBytes(StandardCharsets.UTF_8));
            stdin.flush();
        }
        boolean finished;
        try {
            finished = process.waitFor(90, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("interrupted while logging the Codex instance in", e);
        }
        if (!finished) {
            process.destroyForcibly();
        }
        JsonObject json = status(instanceId, home);
        json.addProperty("exitCode", finished ? process.exitValue() : null);
        synchronized (tail) {
            if (!tail.isEmpty()) {
                // Never echo the key itself: the CLI does not print it, and the
                // tail is filtered anyway before it reaches the response.
                json.addProperty("output", tail.toString().replace(key, "***").trim());
            }
        }
        return json;
    }

    /// The command prefix that runs `codex` for one release: the native binary
    /// when the platform package is installed, otherwise the JS launcher is
    /// unavailable here (no Node in this code path) and we say so.
    private static List<String> loginCommand(Path packageDir) throws IOException {
        Path binary = CodexSource.resolveBinary(packageDir);
        if (binary == null) {
            throw new IOException("this Codex release has no native binary for this platform under "
                    + packageDir + "; log in through the instance terminal instead");
        }
        return new ArrayList<>(List.of(binary.toString()));
    }

    private static Process start(List<String> command, Path home) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(Privileges.asAgent(command));
        builder.directory(home.toFile());
        builder.redirectErrorStream(true);
        Map<String, String> environment = builder.environment();
        environment.put("HOME", home.toString());
        environment.put("USERPROFILE", home.toString());
        environment.put("CODEX_HOME", CodexSource.codexHome(home).toString());
        environment.put("TERM", "dumb");
        return builder.start();
    }

    /// Test hook: no device login may outlive its instance.
    public static void clear() {
        for (String id : new ArrayList<>(DEVICE_LOGINS.keySet())) {
            cancel(id);
        }
    }
}
