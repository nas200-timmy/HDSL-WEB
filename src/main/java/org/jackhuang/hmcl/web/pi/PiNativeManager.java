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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServletResponse;
import org.jackhuang.hmcl.dsh.AccountModels;
import org.jackhuang.hmcl.dsh.DshAccount;
import org.jackhuang.hmcl.dsh.DshVendor;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.jackhuang.hmcl.web.brand.Brand;
import org.jackhuang.hmcl.web.brand.BrandAccounts;
import org.jackhuang.hmcl.web.brand.BrandInstance;
import org.jackhuang.hmcl.web.brand.BrandInstanceManager;
import org.jackhuang.hmcl.web.brand.BrandInstaller;
import org.jackhuang.hmcl.web.brand.PiAccountConfig;
import org.jackhuang.hmcl.web.terminal.PiTui;
import org.jackhuang.hmcl.web.terminal.TerminalTarget;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// The panel's own Pi agent runtime: one `pi --mode rpc` child per instance.
///
/// The browser never talks to Pi directly. This class owns the child, the
/// JSONL command/response correlation, the event fan-out to every attached
/// tab, and the account injection that the TUI already uses. It deliberately
/// has no relationship with pi-web: there is no web gateway, no session
/// daemon, no ownership marker and no port allocation.
@NotNullByDefault
public final class PiNativeManager implements AutoCloseable {

    private static final String BRAND = Brand.PI_WEB.id();
    private static final String SDK = Brand.PI_SDK_PACKAGE;
    private static final String CLI = "dist/bundle/cli.js";
    private static final long IDLE_MILLIS = 30 * 60 * 1000L;
    private static final int SSE_QUEUE = 4096;

    private static final Gson PRETTY = new GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .create();

    /// Commands the browser may send. Everything here is part of Pi's RPC
    /// contract; an unknown type is a 400 rather than an arbitrary write to
    /// the agent's stdin.
    private static final Set<String> COMMANDS = Set.of(
            "get_state", "get_messages", "get_available_models",
            "get_available_thinking_levels", "get_commands", "get_session_stats",
            "get_entries", "get_tree", "get_last_assistant_text",
            "prompt", "steer", "follow_up", "abort", "clear_queue",
            "set_model", "cycle_model", "set_thinking_level", "cycle_thinking_level",
            "set_steering_mode", "set_follow_up_mode",
            "new_session", "switch_session", "set_session_name",
            "fork", "clone", "compact", "set_auto_compaction",
            "set_auto_retry", "abort_retry", "bash", "abort_bash",
            "export_html", "extension_ui_response");

    private record Resolved(BrandInstance instance, Path home, Path workspace,
                            Path packageDir, Path cli) {
    }

    private static final class Client {
        final java.util.concurrent.BlockingQueue<String> queue =
                new java.util.concurrent.LinkedBlockingQueue<>(SSE_QUEUE);
        volatile boolean closed;

        void offer(String json) {
            if (closed) {
                return;
            }
            if (!queue.offer(json)) {
                // A stalled tab must not grow the panel's heap. Drop it; the
                // page reconnects and refetches state, which is authoritative.
                closed = true;
            }
        }
    }

    private static final class Managed {
        final Object lock = new Object();
        final Set<Client> clients = ConcurrentHashMap.newKeySet();
        volatile PiRpcProcess process;
        volatile long lastActivity = System.currentTimeMillis();
    }

    private final Path dataDir;
    private final BrandInstanceManager instances;
    private final org.jackhuang.hmcl.web.brand.BrandPolicy policy;
    private final @Nullable org.jackhuang.hmcl.web.emergency.EmergencyStop emergency;
    private final Map<String, Managed> managed = new ConcurrentHashMap<>();
    private final ScheduledExecutorService reaper;

    public PiNativeManager(Path dataDir) {
        this(dataDir, null);
    }

    public PiNativeManager(Path dataDir,
                           @Nullable org.jackhuang.hmcl.web.emergency.EmergencyStop emergency) {
        this.dataDir = dataDir;
        this.policy = new org.jackhuang.hmcl.web.brand.BrandPolicy(dataDir);
        this.emergency = emergency;
        this.instances = new BrandInstanceManager(Brand.PI_WEB,
                dataDir.resolve("brands").resolve(BRAND).resolve("instances"));
        instances.sweepTombstones();
        this.reaper = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "pi-native-reaper");
            thread.setDaemon(true);
            return thread;
        });
        reaper.scheduleWithFixedDelay(this::reap, 60, 60, TimeUnit.SECONDS);
    }

    /// Everything the native page needs for its first paint.
    public JsonObject bootstrap(String instanceId) {
        Resolved resolved = resolve(instanceId);
        PiRpcProcess process = ensure(instanceId);
        JsonObject body = new JsonObject();
        JsonObject instance = new JsonObject();
        instance.addProperty("id", resolved.instance().id());
        instance.addProperty("name", resolved.instance().name());
        instance.addProperty("version", resolved.instance().version());
        instance.addProperty("brand", resolved.instance().brand());
        body.add("instance", instance);
        body.addProperty("workspace", resolved.workspace().toString());
        body.addProperty("sdkVersion", sdkVersion(resolved.packageDir()));

        DshAccount account = BrandAccounts.find(resolved.instance().accountId());
        if (account == null || account.kind() == DshAccount.AccountKind.OFFLINE) {
            body.add("account", JsonNull.INSTANCE);
        } else {
            JsonObject bound = new JsonObject();
            bound.addProperty("vendor", account.vendorId());
            bound.addProperty("label", account.label() == null || account.label().isBlank()
                    ? account.vendorId() : account.label());
            bound.addProperty("model", account.modelOrDefault());
            DshVendor vendor = DshVendor.byId(account.vendorId());
            if (vendor != null) {
                bound.addProperty("protocol", vendor.api());
            }
            body.add("account", bound);
        }

        body.add("state", data(process, "get_state"));
        body.add("messages", data(process, "get_messages"));
        body.add("models", data(process, "get_available_models"));
        body.add("thinkingLevels", data(process, "get_available_thinking_levels"));
        body.add("commands", data(process, "get_commands"));
        body.add("stats", data(process, "get_session_stats"));
        body.add("sessions", sessions(instanceId));
        body.add("default", defaultModel(resolved.home()));
        return body;
    }

    /// Lists the instance's session files, newest first.
    public JsonArray sessions(String instanceId) {
        Resolved resolved = resolve(instanceId);
        JsonArray sessions = new JsonArray();
        for (PiSessionStore.Session session : PiSessionStore.list(resolved.home())) {
            JsonObject row = new JsonObject();
            row.addProperty("path", session.path());
            row.addProperty("id", session.id());
            row.addProperty("name", session.name());
            row.addProperty("cwd", session.cwd());
            row.addProperty("updatedAt", session.updatedAt());
            sessions.add(row);
        }
        return sessions;
    }

    /// Runs one RPC command.
    public JsonObject command(String instanceId, JsonObject request) {
        String type = string(request, "type");
        if (!COMMANDS.contains(type)) {
            throw new PiNativeException(HttpServletResponse.SC_BAD_REQUEST,
                    "unsupported Pi command: " + type);
        }
        Resolved resolved = resolve(instanceId);
        if ("switch_session".equals(type)) {
            String path = string(request, "sessionPath");
            if (!PiSessionStore.owns(resolved.home(), path)) {
                throw new PiNativeException(HttpServletResponse.SC_BAD_REQUEST,
                        "that session does not belong to this instance");
            }
        }
        PiRpcProcess process = ensure(instanceId);
        try {
            JsonObject response = process.command(request, timeoutOf(type));
            if (response != null && !"extension_ui_response".equals(type)) {
                if (Set.of("new_session", "switch_session", "compact", "fork", "clone",
                        "set_session_name").contains(type)) {
                    broadcast(managed(instanceId), "{\"type\":\"native_refresh\",\"reason\":\""
                            + type + "\"}");
                }
                return response;
            }
            JsonObject ok = new JsonObject();
            ok.addProperty("type", "response");
            ok.addProperty("command", type);
            ok.addProperty("success", true);
            return ok;
        } catch (TimeoutException e) {
            throw new PiNativeException(HttpServletResponse.SC_GATEWAY_TIMEOUT,
                    "Pi did not answer " + type + " in time");
        } catch (Exception e) {
            throw new PiNativeException(HttpServletResponse.SC_BAD_GATEWAY,
                    "Pi command failed: " + e.getMessage());
        }
    }

    /// Serves the instance's event stream.
    public void events(String instanceId, HttpServletResponse response) throws IOException {
        PiRpcProcess process = ensure(instanceId);
        Managed state = managed(instanceId);
        Client client = new Client();
        state.clients.add(client);
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("text/event-stream; charset=utf-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Connection", "keep-alive");
        var out = response.getOutputStream();
        try {
            writeEvent(out, "{\"type\":\"native_status\",\"status\":\"running\"}");
            out.flush();
            while (!client.closed) {
                String json = client.queue.poll(15, TimeUnit.SECONDS);
                if (json == null) {
                    out.write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
                } else {
                    writeEvent(out, json);
                }
                out.flush();
            }
        } catch (IOException | InterruptedException e) {
            // A closed tab is the normal way out.
        } finally {
            state.clients.remove(client);
            process.touch();
        }
    }

    /// Stops the instance's agent process.
    ///
    /// The [Managed] entry stays: attached tabs keep their event stream open
    /// and see the next start's events without reconnecting.
    public void stop(String instanceId) {
        Managed state = managed.get(instanceId);
        if (state == null) {
            return;
        }
        PiRpcProcess process;
        synchronized (state.lock) {
            process = state.process;
            state.process = null;
        }
        if (process != null) {
            broadcast(state, "{\"type\":\"native_status\",\"status\":\"stopped\"}");
            process.close();
        }
    }

    /// Stops and starts the agent, for "重新注入" after an account change.
    public JsonObject restart(String instanceId) {
        stop(instanceId);
        return bootstrap(instanceId);
    }

    /// Writes the default model into Pi's own `settings.json`.
    public JsonObject setDefaultModel(String instanceId, String provider, String model) {
        if (provider.isBlank() || model.isBlank()) {
            throw new PiNativeException(HttpServletResponse.SC_BAD_REQUEST,
                    "provider and model are required");
        }
        Resolved resolved = resolve(instanceId);
        Path file = resolved.home().resolve(".pi").resolve("agent").resolve("settings.json");
        synchronized (this) {
            try {
                JsonObject settings = new JsonObject();
                if (Files.isRegularFile(file)) {
                    JsonElement parsed = JsonParser.parseString(
                            Files.readString(file, StandardCharsets.UTF_8));
                    if (!parsed.isJsonObject()) {
                        throw new IOException(file + " is not a JSON object");
                    }
                    settings = parsed.getAsJsonObject();
                }
                settings.addProperty("defaultProvider", provider);
                settings.addProperty("defaultModel", model);
                Files.createDirectories(file.getParent());
                Path temp = file.resolveSibling("settings.json.hdsl-tmp");
                Files.writeString(temp, PRETTY.toJson(settings) + "\n", StandardCharsets.UTF_8);
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
                Privileges.handToAgent(file, Privileges.AGENT_SHARED_FILE);
            } catch (IOException | RuntimeException e) {
                throw new PiNativeException(HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                        "could not write the Pi default model: " + e.getMessage());
            }
        }
        JsonObject body = new JsonObject();
        body.addProperty("provider", provider);
        body.addProperty("model", model);
        return body;
    }

    @Override
    public void close() {
        reaper.shutdownNow();
        for (String id : new ArrayList<>(managed.keySet())) {
            stop(id);
        }
        managed.clear();
    }

    private PiRpcProcess ensure(String instanceId) {
        Managed state = managed(instanceId);
        synchronized (state.lock) {
            PiRpcProcess process = state.process;
            if (process != null && process.isAlive()) {
                process.touch();
                return process;
            }
            Resolved resolved = resolve(instanceId);
            try {
                Privileges.prepareAgentDirectory(resolved.home(), Privileges.AGENT_SHARED_DIRECTORY);
                Privileges.prepareAgentDirectory(resolved.workspace(), Privileges.AGENT_SHARED_DIRECTORY);

                DshAccount account = BrandAccounts.find(resolved.instance().accountId());
                Map<String, String> accountEnv = Map.of();
                if (account != null && account.kind() != DshAccount.AccountKind.OFFLINE) {
                    accountEnv = PiAccountConfig.prepare(resolved.instance().id(), resolved.home(),
                            account, AccountModels.list(account.key()));
                } else {
                    // A previously injected provider must not outlive an
                    // unbound account; the TUI reads the same file.
                    PiAccountConfig.restoreFromHome(resolved.home());
                }

                TerminalTarget target = new PiTui().target(resolved.packageDir(),
                        resolved.home(), resolved.workspace(), resolved.instance().id(), null);
                List<String> argv = new ArrayList<>(target.command());
                argv.add("--mode");
                argv.add("rpc");
                Map<String, String> env = new java.util.HashMap<>(target.environment());
                // Pin the agent directory the injection wrote, even if the
                // panel's own environment carries a global override.
                env.put("PI_CODING_AGENT_DIR",
                        resolved.home().resolve(".pi").resolve("agent").toString());
                env.putAll(accountEnv);
                Path log = resolved.home().getParent().resolve("logs").resolve("native.log");
                process = PiRpcProcess.start(argv, resolved.workspace(), env, log);
                JsonObject handshake = new JsonObject();
                handshake.addProperty("type", "get_state");
                try {
                    JsonObject response = process.command(handshake, 30_000);
                    if (!success(response)) {
                        throw new IOException(error(response));
                    }
                } catch (Exception e) {
                    process.close();
                    throw new PiNativeException(HttpServletResponse.SC_BAD_GATEWAY,
                            "Pi started but did not answer the RPC handshake: " + e.getMessage());
                }
                state.process = process;
                state.lastActivity = System.currentTimeMillis();
                Managed owner = state;
                PiRpcProcess started = process;
                // Drop events from a process the manager has already replaced
                // (stop/restart): its exit must not surface as a crash in a
                // page that is now watching the new process.
                started.subscribe(line -> {
                    if (owner.process == started) {
                        broadcast(owner, line);
                    }
                });
                broadcast(state, "{\"type\":\"native_status\",\"status\":\"running\"}");
                LOG.info("Started the native Pi agent for " + resolved.instance().id()
                        + " (" + resolved.instance().version() + ")");
                return process;
            } catch (PiNativeException e) {
                throw e;
            } catch (IOException | RuntimeException e) {
                throw new PiNativeException(HttpServletResponse.SC_BAD_GATEWAY,
                        "could not start Pi: " + e.getMessage());
            }
        }
    }

    private Resolved resolve(String instanceId) {
        BrandInstance instance = instances.find(instanceId);
        if (instance == null) {
            throw new PiNativeException(HttpServletResponse.SC_NOT_FOUND, "no such instance");
        }
        if (policy.disabled(Brand.PI_WEB, instanceId)) {
            throw new PiNativeException(HttpServletResponse.SC_FORBIDDEN,
                    "this instance is disabled by the single-instance policy");
        }
        if (emergency != null && emergency.isEngaged()) {
            throw new PiNativeException(HttpServletResponse.SC_CONFLICT,
                    "the emergency stop is engaged");
        }
        Path root = dataDir.resolve("brands").resolve(BRAND);
        Path packageDir = BrandInstaller.packageDir(Brand.PI_WEB, root, instance.version());
        if (packageDir == null) {
            throw new PiNativeException(HttpServletResponse.SC_CONFLICT,
                    "Pi " + instance.version() + " is not installed for this instance");
        }
        Path cli = packageDir.resolve("node_modules").resolve(SDK).resolve(CLI);
        if (!Files.isRegularFile(cli)) {
            throw new PiNativeException(HttpServletResponse.SC_CONFLICT,
                    "this release has no Pi CLI at node_modules/" + SDK + "/" + CLI);
        }
        return new Resolved(instance, instances.homeDirectory(instance),
                instances.workspaceDirectory(instance), packageDir, cli);
    }

    private Managed managed(String instanceId) {
        return managed.computeIfAbsent(instanceId, id -> new Managed());
    }

    private void broadcast(Managed state, String json) {
        state.lastActivity = System.currentTimeMillis();
        for (Client client : state.clients) {
            client.offer(json);
            if (client.closed) {
                state.clients.remove(client);
            }
        }
    }

    private void reap() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Managed> entry : managed.entrySet()) {
            Managed state = entry.getValue();
            PiRpcProcess process = state.process;
            if (process == null) {
                continue;
            }
            if (!process.isAlive()) {
                stop(entry.getKey());
                continue;
            }
            if (state.clients.isEmpty() && now - state.lastActivity > IDLE_MILLIS) {
                LOG.info("Stopping the idle native Pi agent for " + entry.getKey());
                stop(entry.getKey());
            }
        }
    }

    private static void writeEvent(java.io.OutputStream out, String json) throws IOException {
        out.write("data: ".getBytes(StandardCharsets.UTF_8));
        out.write(json.getBytes(StandardCharsets.UTF_8));
        out.write("\n\n".getBytes(StandardCharsets.UTF_8));
    }

    private static long timeoutOf(String type) {
        return switch (type) {
            case "compact", "bash", "export_html" -> 300_000L;
            default -> 120_000L;
        };
    }

    private static @Nullable JsonElement data(PiRpcProcess process, String command) {
        JsonObject request = new JsonObject();
        request.addProperty("type", command);
        try {
            JsonObject response = process.command(request, 30_000);
            if (success(response)) {
                JsonElement data = response.get("data");
                return data == null ? JsonNull.INSTANCE : data;
            }
            LOG.info("Pi command " + command + " failed: " + error(response));
        } catch (Exception e) {
            LOG.info("Pi command " + command + " failed: " + e.getMessage());
        }
        return null;
    }

    private static boolean success(@Nullable JsonObject response) {
        return response != null && response.has("success")
                && response.get("success").getAsBoolean();
    }

    private static String error(@Nullable JsonObject response) {
        if (response == null) {
            return "no response";
        }
        JsonElement error = response.get("error");
        return error == null || error.isJsonNull() ? "unknown error" : error.getAsString();
    }

    private static JsonObject defaultModel(Path home) {
        JsonObject body = new JsonObject();
        Path file = home.resolve(".pi").resolve("agent").resolve("settings.json");
        if (!Files.isRegularFile(file)) {
            return body;
        }
        try {
            JsonElement parsed = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
            if (parsed.isJsonObject()) {
                JsonObject settings = parsed.getAsJsonObject();
                String provider = string(settings, "defaultProvider");
                String model = string(settings, "defaultModel");
                if (!provider.isBlank()) {
                    body.addProperty("provider", provider);
                }
                if (!model.isBlank()) {
                    body.addProperty("model", model);
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.info("Could not read the Pi default model: " + e.getMessage());
        }
        return body;
    }

    private static String sdkVersion(Path packageDir) {
        Path manifest = packageDir.resolve("node_modules").resolve(SDK).resolve("package.json");
        try {
            JsonElement parsed = JsonParser.parseString(
                    Files.readString(manifest, StandardCharsets.UTF_8));
            if (parsed.isJsonObject()) {
                return string(parsed.getAsJsonObject(), "version");
            }
        } catch (IOException | RuntimeException e) {
            LOG.info("Could not read the Pi SDK version: " + e.getMessage());
        }
        return "";
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }

    /// A refusal the servlet turns into a JSON error with the given status.
    static final class PiNativeException extends RuntimeException {
        final int status;

        PiNativeException(int status, String message) {
            super(message);
            this.status = status;
        }
    }
}
