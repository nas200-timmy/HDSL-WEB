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
import java.time.Duration;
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
    static final int SSE_QUEUE = 4096;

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
                            Path workspaceRoot, Path packageDir, Path cli) {
    }

    private static final String WORKSPACE_FILE = ".hdsl-pi/workspace";
    private static final java.util.regex.Pattern PROVIDER_ID =
            java.util.regex.Pattern.compile("[a-z0-9][a-z0-9-]{1,40}");
    private static final Set<String> APIS = Set.of(
            "openai-completions", "openai-responses", "anthropic-messages");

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
        volatile PiHostProcess host;
        volatile PiAgegrProcess agegr;
        volatile long lastActivity = System.currentTimeMillis();
        /** 正在进行的 agent 回合（agent_start → agent_end/agent_settled）。进行中的 turn 不做空闲回收。 */
        volatile boolean turnActive;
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

    String frontend() {
        return policy.get(Brand.PI_WEB).piFrontend();
    }

    /// Lightweight page descriptor for `/pi/<id>`: picks the frontend bundle
    /// without spawning a legacy RPC agent just to read the switch.
    public JsonObject info(String instanceId) {
        Resolved resolved = resolve(instanceId);
        JsonObject body = new JsonObject();
        body.addProperty("frontend", frontend());
        JsonObject instance = new JsonObject();
        instance.addProperty("id", resolved.instance().id());
        instance.addProperty("name", resolved.instance().name());
        instance.addProperty("version", resolved.instance().version());
        body.add("instance", instance);
        body.addProperty("wsUrl", "/ws/pi-native/" + resolved.instance().id());
        return body;
    }

    /// Attaches a WebSocket viewer to the desktop Agent Host, starting it on
    /// first use.
    public PiHostProcess.Viewer attachHost(String instanceId) {
        requireNotEmergency();
        if ("legacy".equals(frontend())) {
            throw new PiNativeException(HttpServletResponse.SC_CONFLICT,
                    "this Pi brand is switched to the legacy frontend");
        }
        PiHostProcess process = ensureHost(instanceId);
        PiHostProcess.Viewer viewer = new PiHostProcess.Viewer();
        process.attach(viewer);
        return viewer;
    }

    public void detachHost(String instanceId, PiHostProcess.Viewer viewer) {
        Managed state = managed.get(instanceId);
        PiHostProcess process = state == null ? null : state.host;
        if (process != null) {
            process.detach(viewer);
        }
        viewer.closed = true;
    }

    public void sendHost(String instanceId, String json) {
        requireNotEmergency();
        Managed state = managed.get(instanceId);
        PiHostProcess process = state == null ? null : state.host;
        if (process == null || !process.isAlive()) {
            throw new PiNativeException(HttpServletResponse.SC_CONFLICT,
                    "Pi Agent Host is not running");
        }
        try {
            process.send(json);
        } catch (IOException e) {
            throw new PiNativeException(HttpServletResponse.SC_BAD_GATEWAY, e.getMessage());
        }
    }

    private PiAgegrProcess ensureAgegr(String instanceId) {
        Managed state = managed(instanceId);
        synchronized (state.lock) {
            PiAgegrProcess existing = state.agegr;
            if (existing != null && existing.isAlive()) {
                state.lastActivity = System.currentTimeMillis();
                return existing;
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
                    PiAccountConfig.restoreFromHome(resolved.home());
                }

                TerminalTarget target = new PiTui().target(resolved.packageDir(),
                        resolved.home(), resolved.workspace(), resolved.instance().id(), null);
                Path hostEntry = PiHostRuntime.materializeAgegr(dataDir, resolved.home(), resolved.packageDir());
                // Headless panel mode: the default working directory is always the
                // instance's isolated persistent home under <data>.
                Path defaultCwd = resolved.home();
                List<String> argv = new ArrayList<>();
                argv.add(target.command().get(0));
                argv.add(hostEntry.toString());

                Map<String, String> env = new java.util.HashMap<>(target.environment());
                org.jackhuang.hmcl.dsh.BootstrapEnvironment.apply(env, true);
                env.put("HDSL_PI_HOME_DIR", resolved.home().toString());
                env.put("HDSL_PI_WORKSPACE_DIR", resolved.workspaceRoot().toString());
                env.put("HDSL_PI_DEFAULT_CWD", defaultCwd.toString());
                env.put("HOME", resolved.home().toString());
                env.put("PI_CODING_AGENT_DIR",
                        resolved.home().resolve(".pi").resolve("agent").toString());
                env.put("NEXT_PUBLIC_APP_VERSION", "0.25.0");
                env.put("NODE_ENV", "production");
                env.putAll(accountEnv);

                Path logDir = resolved.home().getParent().resolve("logs");
                PiAgegrProcess started = PiAgegrProcess.start(argv, defaultCwd, env,
                        logDir.resolve("agegr-host.log"));
                state.agegr = started;
                state.lastActivity = System.currentTimeMillis();
                LOG.info("Started the agegr Pi host for " + resolved.instance().id()
                        + " on 127.0.0.1:" + started.port());
                return started;
            } catch (PiNativeException e) {
                throw e;
            } catch (IOException | RuntimeException e) {
                throw new PiNativeException(HttpServletResponse.SC_BAD_GATEWAY,
                        "could not start the agegr Pi host: " + e.getMessage());
            }
        }
    }

    private static final Set<String> AGEGR_SKIP_REQ_HEADERS = Set.of(
            "connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade",
            "te", "trailer", "host", "content-length", "cookie", "authorization", "expect");
    // Content-Security-Policy must pass through: HTML preview relies on its
    // `CSP: sandbox ...` response header to keep popups (allow-popups-to-escape-sandbox)
    // in an opaque origin. X-Frame-Options stays skipped; CSP frame-ancestors governs.
    private static final Set<String> AGEGR_SKIP_RES_HEADERS = Set.of(
            "connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade",
            "te", "trailer", "content-length", "set-cookie", "x-frame-options",
            "strict-transport-security");

    /// Streams one agegr HTTP request (including SSE and file streams) from
    /// `/api/pi-native/{id}/agegr/...` to the loopback agegr host child.
    public void proxyAgegr(String instanceId, jakarta.servlet.http.HttpServletRequest req,
                           HttpServletResponse resp) throws IOException {
        requireNotEmergency();
        if (!"agegr".equals(frontend())) {
            throw new PiNativeException(HttpServletResponse.SC_CONFLICT,
                    "this Pi brand is not switched to the agegr frontend");
        }
        String pi = req.getPathInfo() == null ? "" : req.getPathInfo();
        String prefix = "/" + instanceId + "/agegr";
        String upstreamPath = pi.startsWith(prefix) ? pi.substring(prefix.length()) : pi;
        if (!upstreamPath.startsWith("/")) upstreamPath = "/" + upstreamPath;
        String qs = req.getQueryString();
        String targetUri = upstreamPath + (qs != null && !qs.isEmpty() ? "?" + qs : "");

        PiAgegrProcess host = ensureAgegr(instanceId);
        String contentLengthHeader = req.getHeader("Content-Length");
        long contentLength = contentLengthHeader != null ? Long.parseLong(contentLengthHeader) : 0;
        java.net.http.HttpRequest.BodyPublisher bodyPublisher = "GET".equals(req.getMethod()) || "HEAD".equals(req.getMethod())
                ? java.net.http.HttpRequest.BodyPublishers.noBody() : null;
        if (bodyPublisher == null) {
            bodyPublisher = java.net.http.HttpRequest.BodyPublishers.ofInputStream(() -> {
                try { return req.getInputStream(); } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
            });
        }
        java.net.http.HttpRequest.Builder builder = java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("http://127.0.0.1:" + host.port() + targetUri))
                .header("Host", "127.0.0.1:" + host.port())
                .timeout(Duration.ofMinutes(10))
                .method(req.getMethod(), bodyPublisher);
        java.util.Enumeration<String> headerNames = req.getHeaderNames();
        while (headerNames != null && headerNames.hasMoreElements()) {
            String name = headerNames.nextElement();
            if (AGEGR_SKIP_REQ_HEADERS.contains(name.toLowerCase(java.util.Locale.ROOT))) continue;
            java.util.Enumeration<String> values = req.getHeaders(name);
            while (values.hasMoreElements()) {
                builder.header(name, values.nextElement());
            }
        }

        stateTouch(instanceId);
        try {
            java.net.http.HttpResponse<java.io.InputStream> up = host.client().send(
                    builder.build(), java.net.http.HttpResponse.BodyHandlers.ofInputStream());
            stateTouch(instanceId);
            resp.setStatus(up.statusCode());
            resp.setCharacterEncoding("UTF-8");
            up.headers().map().forEach((k, values) -> {
                if (AGEGR_SKIP_RES_HEADERS.contains(k.toLowerCase(java.util.Locale.ROOT))) return;
                for (String v : values) resp.addHeader(k, v);
            });
            if (up.statusCode() >= 200 && up.statusCode() < 300) {
                resp.setHeader("Cache-Control", up.headers().firstValue("cache-control").orElse("no-cache"));
            }
            try (java.io.InputStream in = up.body()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    resp.getOutputStream().write(buf, 0, n);
                    resp.getOutputStream().flush();
                    stateTouch(instanceId);
                }
            } catch (IOException clientClosed) {
                // Browser disconnected or closed the SSE stream; close upstream body.
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted proxying to agegr Pi host", e);
        } catch (java.net.http.HttpTimeoutException | java.io.UncheckedIOException e) {
            if (!resp.isCommitted()) {
                throw new PiNativeException(HttpServletResponse.SC_GATEWAY_TIMEOUT, "agegr host timed out");
            }
        } catch (IOException e) {
            if (!resp.isCommitted()) throw e;
        }
    }

    private void stateTouch(String instanceId) {
        Managed state = managed.get(instanceId);
        if (state != null) state.lastActivity = System.currentTimeMillis();
    }

    /// Last 64 KiB of the desktop Agent Host's stderr log, for the error card.
    public String hostLog(String instanceId) {
        Resolved resolved = resolve(instanceId);
        String logName = "agegr".equals(frontend()) ? "agegr-host.log" : "pi-host.log";
        Path log = resolved.home().getParent().resolve("logs").resolve(logName);
        if (!Files.isRegularFile(log)) {
            return "";
        }
        try {
            byte[] bytes = Files.readAllBytes(log);
            int from = Math.max(0, bytes.length - 64 * 1024);
            return new String(bytes, from, bytes.length - from, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "Could not read " + log + ": " + e.getMessage();
        }
    }

    /// Everything the native page needs for its first paint.
    public JsonObject bootstrap(String instanceId) {
        if (!"legacy".equals(frontend())) {
            return info(instanceId);
        }
        Resolved resolved = resolve(instanceId);
        PiRpcProcess process = ensure(instanceId);
        JsonObject body = new JsonObject();
        body.addProperty("frontend", "legacy");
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
        body.addProperty("workspaceRoot", resolved.workspaceRoot().toString());
        body.addProperty("workspaceRelative",
                resolved.workspaceRoot().equals(resolved.workspace())
                        ? "" : resolved.workspaceRoot().relativize(resolved.workspace()).toString());
        body.add("providers", providers(instanceId));
        return body;
    }

    /// The provider/auth view: Pi's built-in catalog, the credentials already
    /// in `auth.json`, and the custom providers in `models.json`.
    public JsonObject providers(String instanceId) {
        Resolved resolved = resolve(instanceId);
        JsonObject auth = readObject(resolved.home().resolve(".pi").resolve("agent")
                .resolve("auth.json"));
        JsonObject models = readObject(resolved.home().resolve(".pi").resolve("agent")
                .resolve("models.json"));
        JsonObject customProviders = models.has("providers") && models.get("providers").isJsonObject()
                ? models.getAsJsonObject("providers") : new JsonObject();

        JsonArray providers = new JsonArray();
        Set<String> seen = new java.util.LinkedHashSet<>();
        for (PiProviderCatalog.Provider known : PiProviderCatalog.PROVIDERS) {
            seen.add(known.id());
            providers.add(providerEntry(resolved.home(), known.id(), known.name(), known.env(),
                    auth, customProviders));
        }
        for (String id : customProviders.keySet()) {
            if (!seen.add(id)) {
                continue;
            }
            JsonObject entry = new JsonObject();
            entry.addProperty("id", id);
            entry.addProperty("label", id);
            entry.addProperty("configured", true);
            entry.addProperty("source", "models.json");
            JsonObject provider = customProviders.getAsJsonObject(id);
            if (provider.has("baseUrl")) entry.addProperty("baseUrl", string(provider, "baseUrl"));
            if (provider.has("api")) entry.addProperty("api", string(provider, "api"));
            if (provider.has("models") && provider.get("models").isJsonArray()) {
                entry.addProperty("models", provider.getAsJsonArray("models").size());
            }
            providers.add(entry);
        }
        for (String id : auth.keySet()) {
            if (!seen.add(id)) {
                continue;
            }
            providers.add(providerEntry(resolved.home(), id, id, "", auth, customProviders));
        }

        JsonObject body = new JsonObject();
        body.add("providers", providers);
        body.addProperty("workspaceRoot", resolved.workspaceRoot().toString());
        body.addProperty("workspaceRelative", resolved.workspaceRoot().equals(resolved.workspace())
                ? "" : resolved.workspaceRoot().relativize(resolved.workspace()).toString());
        return body;
    }

    /// Adds or replaces an API key in Pi's `auth.json`, then restarts so the
    /// model list is rebuilt from the new credentials.
    public JsonObject setProviderKey(String instanceId, String provider, String key) {
        validateProvider(provider);
        if (key == null || key.isBlank()) {
            throw new PiNativeException(HttpServletResponse.SC_BAD_REQUEST, "API key is required");
        }
        Resolved resolved = resolve(instanceId);
        synchronized (this) {
            Path file = resolved.home().resolve(".pi").resolve("agent").resolve("auth.json");
            JsonObject auth = readObject(file);
            JsonObject entry = new JsonObject();
            entry.addProperty("type", "api_key");
            entry.addProperty("key", key.trim());
            auth.add(provider, entry);
            writeJson(file, auth, true);
        }
        return restart(instanceId);
    }

    /// Removes one credential from `auth.json`. Environment variables and
    /// `models.json` are untouched, matching `pi auth logout`.
    public JsonObject removeProvider(String instanceId, String provider) {
        validateProvider(provider);
        Resolved resolved = resolve(instanceId);
        synchronized (this) {
            Path file = resolved.home().resolve(".pi").resolve("agent").resolve("auth.json");
            JsonObject auth = readObject(file);
            if (auth.has(provider)) {
                auth.remove(provider);
                writeJson(file, auth, true);
            }
        }
        return restart(instanceId);
    }

    /// Writes one custom provider (and one model) into Pi's `models.json`.
    public JsonObject addCustomProvider(String instanceId, JsonObject body) {
        String id = string(body, "id").trim();
        validateProvider(id);
        if ("hdsl".equals(id)) {
            throw new PiNativeException(HttpServletResponse.SC_BAD_REQUEST,
                    "`hdsl` is reserved for the panel account injection");
        }
        String baseUrl = string(body, "baseUrl").trim();
        if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
            throw new PiNativeException(HttpServletResponse.SC_BAD_REQUEST,
                    "baseUrl must start with http:// or https://");
        }
        String api = string(body, "api").isBlank() ? "openai-completions" : string(body, "api");
        if (!APIS.contains(api)) {
            throw new PiNativeException(HttpServletResponse.SC_BAD_REQUEST,
                    "unsupported api: " + api);
        }
        String model = string(body, "model").trim();
        if (model.isBlank()) {
            throw new PiNativeException(HttpServletResponse.SC_BAD_REQUEST, "model is required");
        }
        String keyEnv = string(body, "apiKeyEnv").trim();
        String key = string(body, "apiKey").trim();
        Resolved resolved = resolve(instanceId);
        synchronized (this) {
            Path file = resolved.home().resolve(".pi").resolve("agent").resolve("models.json");
            JsonObject root = readObject(file);
            JsonObject providers = root.has("providers") && root.get("providers").isJsonObject()
                    ? root.getAsJsonObject("providers") : new JsonObject();
            JsonObject provider = new JsonObject();
            provider.addProperty("baseUrl", baseUrl);
            provider.addProperty("api", api);
            if (!keyEnv.isBlank()) {
                provider.addProperty("apiKey", "$" + keyEnv);
            } else if (!key.isBlank()) {
                provider.addProperty("apiKey", key);
            }
            JsonArray models = new JsonArray();
            JsonObject entry = new JsonObject();
            entry.addProperty("id", model);
            entry.addProperty("name", model);
            if (body.has("reasoning") && body.get("reasoning").isJsonPrimitive()) {
                entry.addProperty("reasoning", body.get("reasoning").getAsBoolean());
            }
            entry.addProperty("contextWindow", positive(body, "contextWindow", 128000));
            entry.addProperty("maxTokens", positive(body, "maxTokens", 16384));
            models.add(entry);
            provider.add("models", models);
            providers.add(id, provider);
            root.add("providers", providers);
            writeJson(file, root, !key.isBlank());
        }
        return restart(instanceId);
    }

    /// Deletes one session file. If it is the active session, the agent is
    /// stopped first so the file is not being written while it disappears.
    public JsonObject deleteSession(String instanceId, String path) {
        Resolved resolved = resolve(instanceId);
        if (!PiSessionStore.owns(resolved.home(), path)) {
            throw new PiNativeException(HttpServletResponse.SC_BAD_REQUEST,
                    "that session does not belong to this instance");
        }
        PiRpcProcess process = managed.get(instanceId) == null ? null : managed.get(instanceId).process;
        boolean active = false;
        if (process != null && process.isAlive()) {
            JsonElement state = data(process, "get_state");
            if (state != null && state.isJsonObject()) {
                active = path.equals(string(state.getAsJsonObject(), "sessionFile"));
            }
        }
        if (active) {
            stop(instanceId);
        }
        boolean deleted = false;
        try {
            Path target = Path.of(path).toRealPath();
            deleted = Files.deleteIfExists(target);
        } catch (IOException e) {
            throw new PiNativeException(HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    "could not delete the session: " + e.getMessage());
        }
        JsonObject body = new JsonObject();
        body.addProperty("deleted", deleted);
        body.addProperty("active", active);
        body.add("sessions", sessions(instanceId));
        return body;
    }

    /// Sets the default working directory for new sessions. It must stay
    /// inside the instance workspace; a nested project directory is allowed.
    public JsonObject setWorkspace(String instanceId, String relative) {
        Resolved resolved = resolve(instanceId);
        String value = relative == null ? "" : relative.trim().replace('\\', '/');
        Path root = resolved.workspaceRoot().normalize();
        Path target = value.isBlank() ? root : root.resolve(value).normalize();
        if (!target.startsWith(root)) {
            throw new PiNativeException(HttpServletResponse.SC_BAD_REQUEST,
                    "workspace must stay inside " + root);
        }
        try {
            Files.createDirectories(target);
            Path file = resolved.home().resolve(WORKSPACE_FILE);
            Files.createDirectories(file.getParent());
            Files.writeString(file, value, StandardCharsets.UTF_8);
            Privileges.handToAgent(file, Privileges.AGENT_SHARED_FILE);
        } catch (IOException e) {
            throw new PiNativeException(HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    "could not set the workspace: " + e.getMessage());
        }
        return restart(instanceId);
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
        Managed state = managed(instanceId);
        if (Set.of("prompt", "steer", "follow_up").contains(type)) {
            state.turnActive = true;
        } else if ("abort".equals(type)) {
            state.turnActive = false;
        }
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
        PiHostProcess host;
        PiAgegrProcess agegr;
        synchronized (state.lock) {
            process = state.process;
            state.process = null;
            host = state.host;
            state.host = null;
            agegr = state.agegr;
            state.agegr = null;
        }
        if (process != null) {
            broadcast(state, "{\"type\":\"native_status\",\"status\":\"stopped\"}");
            process.close();
        }
        if (host != null) {
            host.close();
        }
        if (agegr != null) {
            agegr.close();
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

    /// Stops every Pi process while keeping the manager usable for a later
    /// start (used by the emergency stop, unlike [close]).
    public void stopAll() {
        for (String id : new ArrayList<>(managed.keySet())) {
            stop(id);
        }
        managed.clear();
    }

    @Override
    public void close() {
        reaper.shutdownNow();
        stopAll();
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
                PiPanelExtension.install(resolved.home());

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
                        // 维护回合活跃标志：浏览器断开但 agent 在跑长编译/长轮询（半小时不打字）
                        // 时也不能被当作空闲进程停掉。
                        if (line.contains("\"type\":\"agent_start\"")) {
                            owner.turnActive = true;
                        } else if (line.contains("\"type\":\"agent_end\"")
                                || line.contains("\"type\":\"agent_settled\"")) {
                            owner.turnActive = false;
                        }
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

    private PiHostProcess ensureHost(String instanceId) {
        Managed state = managed(instanceId);
        synchronized (state.lock) {
            PiHostProcess existing = state.host;
            if (existing != null && existing.isAlive()) {
                existing.touch();
                return existing;
            }
            Resolved resolved = resolve(instanceId);
            try {
                Privileges.prepareAgentDirectory(resolved.home(), Privileges.AGENT_SHARED_DIRECTORY);
                Privileges.prepareAgentDirectory(resolved.workspace(), Privileges.AGENT_SHARED_DIRECTORY);
                PiPanelExtension.install(resolved.home());

                DshAccount account = BrandAccounts.find(resolved.instance().accountId());
                Map<String, String> accountEnv = Map.of();
                if (account != null && account.kind() != DshAccount.AccountKind.OFFLINE) {
                    accountEnv = PiAccountConfig.prepare(resolved.instance().id(), resolved.home(),
                            account, AccountModels.list(account.key()));
                } else {
                    PiAccountConfig.restoreFromHome(resolved.home());
                }

                TerminalTarget target = new PiTui().target(resolved.packageDir(),
                        resolved.home(), resolved.workspace(), resolved.instance().id(), null);
                Path hostEntry = PiHostRuntime.materialize(dataDir, resolved.home(), resolved.packageDir());
                Path defaultCwd = Files.isRegularFile(resolved.home().resolve(WORKSPACE_FILE))
                        ? resolved.workspace() : resolved.home();
                List<String> argv = new ArrayList<>();
                argv.add(target.command().get(0));
                argv.add(hostEntry.toString());
                argv.add("--cwd");
                argv.add(defaultCwd.toString());

                Map<String, String> env = new java.util.HashMap<>(target.environment());
                org.jackhuang.hmcl.dsh.BootstrapEnvironment.apply(env, true);
                env.put("HDSL_PI_HOME_DIR", resolved.home().toString());
                env.put("HDSL_PI_WORKSPACE_DIR", resolved.workspaceRoot().toString());
                env.put("PI_CODING_AGENT_DIR",
                        resolved.home().resolve(".pi").resolve("agent").toString());
                env.put("PI_DESKTOP_USER_DATA",
                        resolved.home().resolve(".pi").resolve("agent").resolve("desktop").toString());
                env.putAll(accountEnv);

                Path log = resolved.home().getParent().resolve("logs").resolve("pi-host.log");
                PiHostProcess started = PiHostProcess.start(argv, resolved.workspace(), env, log);
                try {
                    started.awaitReady(30_000);
                } catch (Exception e) {
                    started.close();
                    throw new PiNativeException(HttpServletResponse.SC_BAD_GATEWAY,
                            "Pi Agent Host started but did not become ready: " + e.getMessage());
                }
                state.host = started;
                state.lastActivity = System.currentTimeMillis();
                LOG.info("Started the pi-desktop Agent Host for " + resolved.instance().id()
                        + " (" + resolved.instance().version() + ")");
                return started;
            } catch (PiNativeException e) {
                throw e;
            } catch (IOException | RuntimeException e) {
                throw new PiNativeException(HttpServletResponse.SC_BAD_GATEWAY,
                        "could not start the Pi Agent Host: " + e.getMessage());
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
        requireNotEmergency();
        Path root = dataDir.resolve("brands").resolve(BRAND);
        Path packageDir = BrandInstaller.packageDir(Brand.PI_WEB, root, instance.version());
        if (packageDir == null) {
            throw new PiNativeException(HttpServletResponse.SC_CONFLICT,
                    "Pi " + instance.version() + " is not installed for this instance");
        }
        Path cli = packageDir.resolve("node_modules").resolve(SDK).resolve(CLI);
        if (!Files.isRegularFile(cli)) {
            throw new PiNativeException(HttpServletResponse.SC_CONFLICT,
                    "this release has no Pi CLI at node_modules/" + SDK + "/" + CLI
                            + "; reinstall or upgrade the Pi release");
        }
        Path home = instances.homeDirectory(instance);
        Path workspaceRoot = instances.workspaceDirectory(instance);
        return new Resolved(instance, home, workspaceOf(home, workspaceRoot),
                workspaceRoot, packageDir, cli);
    }

    private void requireNotEmergency() {
        if (emergency != null && emergency.isEngaged()) {
            throw new PiNativeException(HttpServletResponse.SC_CONFLICT,
                    "the emergency stop is engaged");
        }
    }

    private static Path workspaceOf(Path home, Path root) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path file = home.resolve(WORKSPACE_FILE);
        if (Files.isRegularFile(file)) {
            try {
                String relative = Files.readString(file, StandardCharsets.UTF_8).trim();
                Path target = relative.isBlank() ? normalizedRoot
                        : normalizedRoot.resolve(relative).normalize();
                if (target.startsWith(normalizedRoot)) {
                    Files.createDirectories(target);
                    return target;
                }
                LOG.warning("Ignoring a Pi workspace outside " + normalizedRoot + ": " + relative);
            } catch (IOException e) {
                LOG.warning("Could not read the Pi workspace override", e);
            }
        }
        try {
            Files.createDirectories(normalizedRoot);
        } catch (IOException e) {
            LOG.warning("Could not create the Pi workspace " + normalizedRoot, e);
        }
        return normalizedRoot;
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
            PiHostProcess host = state.host;
            PiAgegrProcess agegr = state.agegr;
            if (process == null && host == null && agegr == null) {
                continue;
            }
            if ((process != null && !process.isAlive()) || (host != null && !host.isAlive())
                    || (agegr != null && !agegr.isAlive())) {
                stop(entry.getKey());
                continue;
            }
            long last = Math.max(state.lastActivity, Math.max(
                    host != null ? host.lastActivity() : 0L, agegr != null ? agegr.lastActivity() : 0L));
            if (state.clients.isEmpty() && !state.turnActive && now - last > IDLE_MILLIS) {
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

    private JsonObject providerEntry(Path home, String id, String label, String env,
                                     JsonObject auth, JsonObject custom) {
        JsonObject entry = new JsonObject();
        entry.addProperty("id", id);
        entry.addProperty("label", label);
        if (!env.isBlank()) {
            entry.addProperty("env", env);
        }
        JsonObject credential = auth.has(id) && auth.get(id).isJsonObject()
                ? auth.getAsJsonObject(id) : null;
        if (credential != null) {
            String type = string(credential, "type");
            entry.addProperty("configured", true);
            entry.addProperty("source", "auth.json");
            entry.addProperty("type", type);
            if ("api_key".equals(type)) {
                String key = string(credential, "key");
                entry.addProperty("masked", mask(key));
            } else {
                entry.addProperty("masked", "OAuth");
            }
        } else if (!env.isBlank() && System.getenv(env) != null
                && !System.getenv(env).isBlank()) {
            entry.addProperty("configured", true);
            entry.addProperty("source", "env");
            entry.addProperty("masked", "环境变量 " + env);
        } else if (custom.has(id)) {
            JsonObject provider = custom.getAsJsonObject(id);
            entry.addProperty("configured", true);
            entry.addProperty("source", "models.json");
            if (provider.has("baseUrl")) entry.addProperty("baseUrl", string(provider, "baseUrl"));
            if (provider.has("api")) entry.addProperty("api", string(provider, "api"));
            if (provider.has("models") && provider.get("models").isJsonArray()) {
                entry.addProperty("models", provider.getAsJsonArray("models").size());
            }
        } else {
            entry.addProperty("configured", false);
        }
        return entry;
    }

    private static void validateProvider(String provider) {
        if (provider == null || !PROVIDER_ID.matcher(provider.trim()).matches()) {
            throw new PiNativeException(HttpServletResponse.SC_BAD_REQUEST,
                    "provider must be a lowercase id such as `deepseek`");
        }
    }

    private static String mask(String key) {
        if (key == null || key.isBlank()) {
            return "已配置";
        }
        if (key.startsWith("$")) {
            return "环境变量 " + key.substring(1);
        }
        if (key.length() <= 8) {
            return "已配置";
        }
        return key.substring(0, 3) + "…" + key.substring(key.length() - 4);
    }

    private static int positive(JsonObject body, String key, int fallback) {
        try {
            if (body.has(key) && body.get(key).isJsonPrimitive()) {
                int value = body.get(key).getAsInt();
                return value > 0 ? value : fallback;
            }
        } catch (RuntimeException ignored) {
        }
        return fallback;
    }

    private static JsonObject readObject(Path file) {
        if (!Files.isRegularFile(file)) {
            return new JsonObject();
        }
        try {
            JsonElement parsed = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : new JsonObject();
        } catch (IOException | RuntimeException e) {
            LOG.warning("Could not read " + file + ": " + e.getMessage());
            return new JsonObject();
        }
    }

    private static void writeJson(Path file, JsonObject object, boolean privateFile) {
        try {
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling(file.getFileName() + ".hdsl-tmp");
            Files.writeString(temp, PRETTY.toJson(object) + "\n", StandardCharsets.UTF_8);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            if (privateFile) {
                try {
                    Files.setPosixFilePermissions(file,
                            java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
                } catch (UnsupportedOperationException ignored) {
                    // Windows has no POSIX modes; the panel's data dir is the boundary.
                }
                Privileges.handToAgent(file, Privileges.AGENT_PRIVATE_FILE);
            } else {
                Privileges.handToAgent(file, Privileges.AGENT_SHARED_FILE);
            }
        } catch (IOException e) {
            throw new PiNativeException(HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    "could not write " + file + ": " + e.getMessage());
        }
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
