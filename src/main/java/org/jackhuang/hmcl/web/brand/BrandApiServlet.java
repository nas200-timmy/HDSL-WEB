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
package org.jackhuang.hmcl.web.brand;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.web.audit.AuditLog;
import org.jackhuang.hmcl.web.auth.AuthFilter;
import org.jackhuang.hmcl.web.config.ServerConfig;
import org.jackhuang.hmcl.web.http.Json;
import org.jackhuang.hmcl.web.node.NodePreflight;
import org.jackhuang.hmcl.web.task.TaskService;
import org.jackhuang.hmcl.web.terminal.BrandTui;
import org.jackhuang.hmcl.web.terminal.TerminalManager;
import org.jackhuang.hmcl.web.terminal.TerminalSession;
import org.jackhuang.hmcl.web.terminal.TerminalTarget;
import org.jackhuang.hmcl.web.terminal.InstanceTerminal;
import org.jackhuang.hmcl.web.terminal.TerminalTickets;
import org.jackhuang.hmcl.web.terminal.pty.PtySize;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;
import org.jackhuang.hmcl.util.platform.Privileges;

/// The REST surface of the third-party brand categories, mapped at
/// `/api/brands/<brand>/*` (behind the same session gate as every other
/// `/api/*` route):
///
/// - `GET  /api/brands/<brand>/versions` — `{versions, latest, releases,
///   default}`: the registry's clean versions (newest first), the `latest`
///   dist-tag, the installed releases and the version a new instance gets
/// - `GET  /api/brands/<brand>/releases` — the installed releases
/// - `POST /api/brands/<brand>/install` — `{version}`: install that version,
///   202 `{taskId}`; one install per brand at a time
/// - `GET  /api/brands/<brand>/install` — the install task's state
/// - `GET  /api/brands/<brand>/install/log?tail=N` — the install log's tail
/// - `POST /api/brands/octop/portable?version=<v>` — upload Octop's portable
///   archive when GitHub's download route is unusable; the body is the zip,
///   checked against the release's own SHA-256 (a mismatch deletes it)
/// - `GET/POST /api/brands/<brand>/instances` — list / create `{name, version?}`
/// - `GET/PATCH/DELETE /api/brands/<brand>/instances/{id}` — version changes
///   are refused while the instance runs
/// - `POST /api/brands/<brand>/instances/{id}/launch` | `stop`
/// - `GET  /api/brands/<brand>/instances/{id}/open` — `{url}` of the running
///   instance: `/i/<id>/`, same mount, certificate and session gate as dsh
/// - `GET  /api/brands/<brand>/instances/{id}/logs?tail=N` — the process log
/// - `GET  /api/brands/<brand>/instances/{id}/plugins` — the plugin channel:
///   `{supported: false, plugins: []}` until a brand grows plugins
///
/// These tools are third-party: the panel installs them from their npm
/// packages, launches their own web modes and reverse-proxies them. Their
/// functionality, security and billing belong to their vendors.
@NotNullByDefault
public final class BrandApiServlet extends HttpServlet {

    private static final int DEFAULT_LOG_TAIL = 200;
    private static final int MAX_LOG_TAIL = 2000;
    private static final int DEFAULT_INSTALL_LOG_TAIL = 400;
    private static final int MAX_INSTALL_LOG_TAIL = 4000;

    private final ServerConfig config;
    private final TaskService tasks;
    private final TerminalManager terminals;
    private final TerminalTickets terminalTickets;
    private final org.jackhuang.hmcl.web.auth.AuthService auth;
    private final org.jackhuang.hmcl.web.developer.DeveloperAuth developerAuth;
    private final org.jackhuang.hmcl.web.developer.DeveloperElevation developerElevation;
    /// Live TLS state of the main connector; the terminal is HTTPS-only.
    private final java.util.function.BooleanSupplier tlsActive;
    private final InstanceTerminal instanceTerminal;
    private final BrandPolicy policy;
    private volatile org.jackhuang.hmcl.web.minimax.MiniMaxAppServerManager miniMaxWeb;
    private final Map<Brand, PathRef> brands = new EnumMap<>(Brand.class);

    private record PathRef(Path root, BrandInstanceManager manager) {
    }

    public BrandApiServlet(ServerConfig config, TaskService tasks,
                           TerminalManager terminals, TerminalTickets terminalTickets,
                           org.jackhuang.hmcl.web.auth.AuthService auth,
                           org.jackhuang.hmcl.web.developer.DeveloperAuth developerAuth,
                           org.jackhuang.hmcl.web.developer.DeveloperElevation developerElevation,
                           java.util.function.BooleanSupplier tlsActive,
                           org.jackhuang.hmcl.web.emergency.EmergencyStop emergency) {
        this.config = config;
        this.tasks = tasks;
        this.terminals = terminals;
        this.terminalTickets = terminalTickets;
        this.auth = auth;
        this.developerAuth = developerAuth;
        this.developerElevation = developerElevation;
        this.tlsActive = tlsActive;
        this.policy = new BrandPolicy(config.dataDir);
        // The launch path needs the brand defaults even when no HTTP request
        // carries them; bind the same instance rather than reading the file a
        // second time per launch.
        BrandRuntime.bindPolicy(this.policy, config.dataDir);
        // The version catalog keeps its cache and the GitHub token under the
        // panel's data directory; bind them once before any request can ask.
        BrandCatalog.bind(config.dataDir);
        this.instanceTerminal = new InstanceTerminal(config, terminals, terminalTickets, auth,
                developerAuth, developerElevation, tlsActive, emergency);
        BrandPaths.bind(config.dataDir);
        Path base = config.dataDir.resolve("brands");
        for (Brand brand : Brand.values()) {
            Path root = base.resolve(brand.id());
            BrandInstanceManager manager = new BrandInstanceManager(brand, root.resolve("instances"));
            // Directories a delete could not remove (something held a file inside) were
            // renamed aside; at startup whatever held them is most likely gone.
            manager.sweepTombstones();
            // A previous panel process may have died without stopping its
            // children; they hold ports, and `ports.json` would then point at
            // something that is not ours. Reconcile before anything can launch.
            BrandRuntime.reconcile(manager);
            brands.put(brand, new PathRef(root, manager));
        }
        // Instances created by a development panel pin `0.1.0-dev` (or another
        // `-dev` string). The formal release has a versioned embedded jar, so
        // move those instances to it once at boot, with their data directory
        // untouched. A failed extraction leaves the legacy instance exactly as
        // it was: the old release is still on disk and still launchable.
        migrateLegacyStudioInstances();
    }

    /// Moves every Studio instance off a `-dev` version to the embedded release.
    ///
    /// Only the instance manifest changes; `home/data` (studio.db, assets,
    /// provider keys) is never touched. The old release directory is kept for
    /// rollback and for the audit trail — this is a migration, not a cleanup.
    private void migrateLegacyStudioInstances() {
        PathRef ref = brands.get(Brand.STUDIO);
        String embedded = StudioSource.embeddedVersion();
        if (ref == null || embedded == null) {
            return;
        }
        for (BrandInstance instance : ref.manager().list()) {
            if (!StudioSource.isLegacyVersion(instance.version())) {
                continue;
            }
            if (BrandRuntime.isRunning(instance.id())) {
                continue;
            }
            try {
                BrandInstaller.install(Brand.STUDIO, embedded, ref.root(),
                        (message, fraction) -> {
                        });
                ref.manager().update(instance.withVersion(embedded));
                LOG.info("Migrated Studio instance " + instance.id() + " from "
                        + instance.version() + " to " + embedded + " (data kept in place)");
            } catch (BrandException e) {
                LOG.warning("Could not migrate Studio instance " + instance.id() + " from "
                        + instance.version() + ": " + e.getMessage());
            }
        }
    }

    /// Binds the MiniMax web workbench process manager so terminal opens, web
    /// stops and instance lifecycle actions keep the two modes from sharing one
    /// `.minimax` data directory at the same time.
    public void setMiniMaxWeb(@Nullable org.jackhuang.hmcl.web.minimax.MiniMaxAppServerManager manager) {
        this.miniMaxWeb = manager;
    }

    /// Closes the instance PTY terminal when its web runtime starts; used by the
    /// MiniMax web process manager to honour non-coexistence on one HOME.
    public boolean closeInstanceTerminal(String brandId, String instanceId) {
        return instanceTerminal.close(brandId, instanceId);
    }

    private void stopMiniMaxWeb(String instanceId) {
        org.jackhuang.hmcl.web.minimax.MiniMaxAppServerManager manager = miniMaxWeb;
        if (manager != null) {
            manager.stopQuietly(instanceId);
        }
    }

    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
        // Someone is using the brand surface: the idle scheduler must not
        // compete with the 1-hour on-access refresh.
        BrandCatalog.noteUserAccess();
        String[] segments = split(request.getPathInfo());
        if (segments.length == 0) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "not found");
            return;
        }
        if (segments.length == 1 && "capabilities".equals(segments[0]) && "GET".equals(request.getMethod())) {
            capabilities(response);
            return;
        }
        Brand brand = Brand.fromId(segments[0]);
        if (brand == null) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "unknown brand");
            return;
        }
        PathRef ref = brands.get(brand);
        String[] rest = new String[segments.length - 1];
        System.arraycopy(segments, 1, rest, 0, rest.length);
        try {
            route(brand, ref, request, response, rest);
        } catch (BrandException e) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
        }
    }

    /// The platform capabilities of every brand, without touching a network.
    ///
    /// This exists so the tab row can say "Hermes is not installable here"
    /// before the user opens that brand and waits for a version list. The
    /// sentence itself still comes from [Brand#notInstallableReason] — one
    /// source, so the tab, the install button and the launch refusal cannot
    /// drift apart.
    private void capabilities(HttpServletResponse response) throws IOException {
        JsonArray array = new JsonArray();
        for (Brand brand : Brand.values()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("id", brand.id());
            entry.addProperty("kind", brand.kind().name().toLowerCase(java.util.Locale.ROOT));
            entry.addProperty("category", brand.category().id());
            entry.addProperty("categoryLabel", brand.category().label());
            entry.addProperty("web", brand.hasWeb());
            entry.addProperty("terminal", brand.hasTerminal());
            String reason = brand.notInstallableReason(OperatingSystem.CURRENT_OS);
            entry.addProperty("installable", reason == null);
            if (reason != null) {
                entry.addProperty("reason", reason);
            }
            JsonObject account = new JsonObject();
            account.addProperty("supported", BrandAccounts.supports(brand));
            String mechanism = BrandAccounts.mechanism(brand);
            if (mechanism != null) {
                account.addProperty("mechanism", mechanism);
            }
            entry.add("accountInjection", account);
            array.add(entry);
        }
        JsonObject body = new JsonObject();
        body.addProperty("platform", OperatingSystem.CURRENT_OS.name());
        body.add("brands", array);
        Json.write(response, body);
    }

    private void route(Brand brand, PathRef ref, HttpServletRequest request, HttpServletResponse response,
                       String[] segments) throws IOException, BrandException {
        if (segments.length == 1 && "versions".equals(segments[0]) && "GET".equals(request.getMethod())) {
            versions(brand, ref, request, response);
            return;
        }
        if (segments.length == 1 && "releases".equals(segments[0]) && "GET".equals(request.getMethod())) {
            releases(brand, ref, response);
            return;
        }
        if (segments.length == 2 && "releases".equals(segments[0])
                && "DELETE".equals(request.getMethod())) {
            deleteRelease(brand, ref, segments[1], request, response);
            return;
        }
        if (segments.length >= 1 && "install".equals(segments[0])) {
            if (segments.length == 1) {
                switch (request.getMethod()) {
                    case "GET" -> installStatus(brand, response);
                    case "POST" -> startInstall(brand, ref, request, response);
                    default -> Json.error(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, "method not allowed");
                }
                return;
            }
            if (segments.length == 2 && "log".equals(segments[1]) && "GET".equals(request.getMethod())) {
                installLog(brand, ref, request, response);
                return;
            }
        }
        if (segments.length == 1 && "portable".equals(segments[0])
                && "POST".equals(request.getMethod())) {
            uploadOctopPortable(brand, ref, request, response);
            return;
        }
        if (segments.length == 1 && "instances".equals(segments[0])) {
            switch (request.getMethod()) {
                case "GET" -> listInstances(brand, ref, request, response);
                case "POST" -> createInstance(brand, ref, request, response);
                default -> Json.error(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, "method not allowed");
            }
            return;
        }
        if (segments.length >= 2 && "instances".equals(segments[0])) {
            String id = segments[1];
            if (segments.length == 2) {
                switch (request.getMethod()) {
                    case "GET" -> getInstance(brand, ref, request, response, id);
                    case "PATCH" -> patchInstance(brand, ref, request, response, id);
                    case "DELETE" -> deleteInstance(brand, ref, request, response, id);
                    default -> Json.error(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, "method not allowed");
                }
                return;
            }
            if (segments.length == 3 && "launch".equals(segments[2]) && "POST".equals(request.getMethod())) {
                launch(brand, ref, request, response, id);
                return;
            }
            if (segments.length == 3 && "stop".equals(segments[2]) && "POST".equals(request.getMethod())) {
                stop(brand, ref, request, response, id);
                return;
            }
            if (segments.length == 3 && "upgrade".equals(segments[2]) && "POST".equals(request.getMethod())) {
                upgradeStudio(brand, ref, request, response, id);
                return;
            }
            if (segments.length == 3 && "open".equals(segments[2]) && "GET".equals(request.getMethod())) {
                open(brand, ref, request, response, id);
                return;
            }
            if (segments.length == 3 && "logs".equals(segments[2]) && "GET".equals(request.getMethod())) {
                logs(ref, request, response, id);
                return;
            }
            if (segments.length == 3 && "plugins".equals(segments[2]) && "GET".equals(request.getMethod())) {
                plugins(brand, ref, response, id);
                return;
            }
            if (segments.length == 3 && "terminals".equals(segments[2]) && "GET".equals(request.getMethod())) {
                kernels(brand, ref, response, id);
                return;
            }
            if (segments.length == 3 && "terminal".equals(segments[2])
                    && ("POST".equals(request.getMethod()) || "DELETE".equals(request.getMethod()))) {
                terminal(brand, ref, request, response, id);
                return;
            }
            if (segments.length == 3 && "admin-password".equals(segments[2])
                    && "POST".equals(request.getMethod())) {
                adminPassword(brand, ref, request, response, id);
                return;
            }
            if (segments.length == 3 && "reveal".equals(segments[2]) && "POST".equals(request.getMethod())) {
                reveal(ref, request, response, id);
                return;
            }
            if (segments.length == 3 && "endpoint".equals(segments[2]) && "GET".equals(request.getMethod())) {
                endpoint(brand, ref, response, id);
                return;
            }
            if (segments.length == 3 && "login".equals(segments[2]) && brand == Brand.CODEX) {
                codexLogin(ref, request, response, id);
                return;
            }
        }
        Json.error(response, HttpServletResponse.SC_NOT_FOUND, "not found");
    }

    // --------------------------------------------------------------- versions --

    private void versions(Brand brand, PathRef ref, HttpServletRequest request,
                          HttpServletResponse response) throws IOException {
        // A platform this brand cannot be installed on answers before anything
        // touches the network: the page needs "why not", not a version list it
        // would then refuse to install.
        String unsupported = brand.notInstallableReason(
                org.jackhuang.hmcl.util.platform.OperatingSystem.CURRENT_OS);
        if (unsupported != null) {
            JsonObject body = new JsonObject();
            body.add("versions", new JsonArray());
            body.addProperty("latest", "");
            body.add("releases", new JsonArray());
            body.add("default", JsonNull.INSTANCE);
            body.addProperty("supported", false);
            body.addProperty("reason", unsupported);
            Json.writePreservingNulls(response, body);
            return;
        }
        boolean force = "1".equals(request.getParameter("refresh"));
        BrandCatalog.Snapshot snapshot = BrandCatalog.load(brand, force);
        List<String> versions = snapshot.versions();
        if (versions.isEmpty()) {
            // An empty picker is indistinguishable from "this project has no releases",
            // and the certificate failure behind it is the one thing a person can act
            // on. Say it here, in the place they are looking.
            org.jackhuang.hmcl.util.platform.OutboundTls.Trouble trouble = BrandCatalog.trouble(brand);
            if (trouble != null) {
                Json.error(response, 409, "读不到 " + brand.id() + " 的版本列表。\n\n"
                        + org.jackhuang.hmcl.util.platform.OutboundTls.explain(trouble));
                return;
            }
        }
        JsonObject body = new JsonObject();
        JsonArray array = new JsonArray();
        versions.forEach(array::add);
        body.add("versions", array);
        body.addProperty("latest", snapshot.latest());
        // 上游到哪儿了、有几个版本因为面板没配套适配包而不提供（Octop 的 patched
        // dashboard 是逐版本内置的）。不说清楚的话，界面会把最老的适配版标成「最新」。
        String upstreamLatest = BrandCatalog.upstreamLatest(brand);
        if (upstreamLatest != null) {
            body.addProperty("upstreamLatest", upstreamLatest);
        }
        body.addProperty("withheld", BrandCatalog.withheldCount(brand));
        BrandCatalog.Status catalogStatus = BrandCatalog.status(brand);
        JsonObject catalog = new JsonObject();
        catalog.addProperty("source", catalogStatus.source());
        catalog.addProperty("fetchedAt", catalogStatus.fetchedAt());
        catalog.addProperty("checkedAt", catalogStatus.checkedAt());
        catalog.addProperty("ttlMillis", catalogStatus.ttlMillis());
        catalog.addProperty("limit", catalogStatus.limit());
        catalog.addProperty("remaining", catalogStatus.remaining());
        catalog.addProperty("resetAt", catalogStatus.resetAt());
        catalog.addProperty("refreshCooldownUntil", catalogStatus.refreshCooldownUntil());
        catalog.addProperty("rateLimitedUntil", catalogStatus.rateLimitedUntil());
        catalog.addProperty("backoffUntil", catalogStatus.backoffUntil());
        catalog.addProperty("failures", catalogStatus.failures());
        catalog.addProperty("tokenConfigured", catalogStatus.tokenConfigured());
        if (catalogStatus.tokenLogin() != null) {
            catalog.addProperty("tokenLogin", catalogStatus.tokenLogin());
        }
        if (versions.isEmpty()) {
            catalog.addProperty("reason", catalogStatus.rateLimitedUntil() > System.currentTimeMillis()
                    ? "rate_limited"
                    : catalogStatus.fetchedAt() <= 0 ? "never_fetched" : "empty");
        }
        body.add("catalog", catalog);
        // Node requirements: the picker can warn *before* a four-minute download.
        // Installed releases answer from their own package.json; uninstalled ones
        // from the brand's known threshold (Hermes 0.22.6+ -> >=26).
        org.jackhuang.hmcl.dsh.NodeSelection.Resolution currentNode = BrandRuntime.currentNode(brand);
        JsonObject nodeRequirements = new JsonObject();
        JsonObject nodeCompatibility = new JsonObject();
        for (String version : versions) {
            String requirement = nodeRequirementFor(brand, ref, version);
            if (requirement == null) {
                continue;
            }
            nodeRequirements.addProperty(version, requirement);
            nodeCompatibility.addProperty(version, currentNode.version() != null
                    && org.jackhuang.hmcl.dsh.NodeSemver.satisfies(currentNode.version(), requirement));
        }
        if (nodeRequirements.size() > 0) {
            body.add("nodeRequirements", nodeRequirements);
            body.add("nodeCompatibility", nodeCompatibility);
            String latest = snapshot.latest();
            String latestRequirement = nodeRequirementFor(brand, ref, latest);
            if (latestRequirement != null) {
                body.addProperty("latestNodeCompatible", currentNode.version() != null
                        && org.jackhuang.hmcl.dsh.NodeSemver.satisfies(currentNode.version(), latestRequirement));
            }
        }
        JsonObject nodeInfo = new JsonObject();
        if (currentNode.version() == null) {
            nodeInfo.add("version", JsonNull.INSTANCE);
        } else {
            nodeInfo.addProperty("version", currentNode.version());
        }
        nodeInfo.addProperty("source", currentNode.source().name().toLowerCase(java.util.Locale.ROOT));
        body.add("node", nodeInfo);
        if (brand == Brand.PI_WEB) {
            String paired = brand.pairedSdkVersion(snapshot.latest());
            if (paired != null) {
                body.addProperty("pairedSdk", paired);
            }
        }
        JsonArray installed = new JsonArray();
        boolean embeddedInstalled = false;
        String embeddedVersion = brand == Brand.STUDIO ? StudioSource.embeddedVersion() : null;
        String embeddedSha256 = brand == Brand.STUDIO ? StudioSource.embeddedSha256() : null;
        for (BrandInstaller.Release release : BrandInstaller.releases(brand, ref.root())) {
            JsonObject item = new JsonObject();
            item.addProperty("version", release.version());
            item.addProperty("current", release.current());
            addReleaseAudit(item, brand, java.nio.file.Path.of(release.path()));
            addNodeRequirement(item, brand, ref, release.version());
            if (brand == Brand.STUDIO) {
                BrandInstaller.StudioReleaseInfo audit =
                        BrandInstaller.studioReleaseInfo(java.nio.file.Path.of(release.path()));
                boolean exact = audit != null && embeddedVersion != null
                        && embeddedVersion.equals(audit.version())
                        && embeddedSha256 != null && embeddedSha256.equals(audit.sha256());
                if (exact) {
                    embeddedInstalled = true;
                }
                item.addProperty("embedded", exact);
                if (audit != null) {
                    item.addProperty("sha256", audit.sha256());
                }
            }
            installed.add(item);
        }
        body.add("releases", installed);
        String def = defaultVersion(brand, ref);
        body.add("default", def == null ? JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(def));
        if (brand == Brand.STUDIO) {
            JsonObject studio = new JsonObject();
            if (embeddedVersion == null) {
                studio.add("embeddedVersion", JsonNull.INSTANCE);
            } else {
                studio.addProperty("embeddedVersion", embeddedVersion);
            }
            if (embeddedSha256 == null) {
                studio.add("embeddedSha256", JsonNull.INSTANCE);
            } else {
                studio.addProperty("embeddedSha256", embeddedSha256);
            }
            studio.addProperty("embeddedInstalled", embeddedInstalled);
            studio.addProperty("updateAvailable", embeddedVersion != null && !embeddedInstalled);
            body.add("studio", studio);
        }
        // Single-instance state travels with the version list because that is
        // what the instance card already reads: the create row can then disable
        // itself and explain why, without a second policy request.
        List<BrandInstance> currentInstances = ref.manager().list();
        BrandPolicy.Entry policyEntry = policy.reconcile(brand,
                currentInstances.stream().map(BrandInstance::id).toList());
        body.addProperty("singleInstance", policyEntry.singleInstance());
        if (policyEntry.survivor() == null) {
            body.add("survivor", JsonNull.INSTANCE);
        } else {
            body.addProperty("survivor", policyEntry.survivor());
        }
        body.addProperty("needsSurvivorChoice", policy.needsSurvivorChoice(brand,
                currentInstances.stream().map(BrandInstance::id).toList()));
        body.addProperty("supported", true);
        Json.writePreservingNulls(response, body);
    }

    private void releases(Brand brand, PathRef ref, HttpServletResponse response) throws IOException {
        JsonArray array = new JsonArray();
        for (BrandInstaller.Release release : BrandInstaller.releases(brand, ref.root())) {
            JsonObject item = new JsonObject();
            item.addProperty("version", release.version());
            item.addProperty("path", release.path());
            item.addProperty("current", release.current());
            addReleaseAudit(item, brand, java.nio.file.Path.of(release.path()));
            addNodeRequirement(item, brand, ref, release.version());
            array.add(item);
        }
        JsonObject body = new JsonObject();
        body.add("releases", array);
        Json.write(response, body);
    }

    /// Removes an installed release from disk.
    ///
    /// The panel could install a release but never delete one: a build that turned out broken stayed
    /// for good, and the only way out was a shell on the host. Two states are refused because
    /// removing the directory would leave an instance that can never start again — an instance still
    /// pinned to that version, and the `current` pointer.
    private void deleteRelease(Brand brand, PathRef ref, String version,
                               HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        Path releases = ref.root().resolve("releases").normalize();
        Path target = releases.resolve(version).normalize();
        if (!target.startsWith(releases) || target.equals(releases)) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST, "invalid version");
            return;
        }
        if (!Files.isDirectory(target)) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND,
                    "release_not_installed: " + version);
            return;
        }
        for (BrandInstance instance : ref.manager().list()) {
            if (brand.id().equals(instance.brand()) && version.equals(instance.version())) {
                Json.error(response, HttpServletResponse.SC_CONFLICT,
                        "release_in_use: instance " + instance.id() + " is on " + version
                                + "; delete or move it first");
                return;
            }
        }
        // The `current` pointer is the panel's own bookkeeping, so deleting the release it names is
        // allowed — refusing it forced "install something else first", which is busywork when all the
        // operator wants is the disk back. The pointer moves to the newest remaining release, or goes
        // away when this was the last one.
        boolean wasCurrent = false;
        Path successor = null;
        for (BrandInstaller.Release release : BrandInstaller.releases(brand, ref.root())) {
            if (release.version().equals(version)) {
                wasCurrent = release.current();
            } else if (successor == null) {
                // releases() is newest-first and skips half-finished trees, so the first other
                // entry is the newest usable one.
                successor = Path.of(release.path());
            }
        }
        long freed = directorySize(target);
        org.jackhuang.hmcl.util.io.FileUtils.deleteDirectoryQuietly(target);
        if (Files.exists(target)) {
            Json.error(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    "delete_failed: " + target + " is still there");
            return;
        }
        if (wasCurrent) {
            Path current = ref.root().resolve("current");
            try {
                if (successor != null) {
                    org.jackhuang.hmcl.util.io.Links.pointAt(current, successor);
                } else {
                    java.nio.file.Files.deleteIfExists(current);
                }
            } catch (IOException e) {
                // The release is gone either way; a stale pointer only means the brand page shows
                // "no version installed" until the next install fixes it.
                LOG.warning("Could not move the current pointer of " + brand.id() + " off "
                        + version, e);
            }
        }
        AuditLog.log(AuditLog.Channel.WEB, "brand.release.delete",
                brand.id() + " " + version + " freed=" + freed, "success", null,
                request.getRemoteAddr());
        JsonObject body = new JsonObject();
        body.addProperty("deleted", version);
        body.addProperty("freedBytes", freed);
        Json.write(response, body);
    }

    /// Bytes under `directory`, for the "this freed N GB" line.
    private static long directorySize(Path directory) {
        try (var walk = Files.walk(directory)) {
            return walk.filter(Files::isRegularFile).mapToLong(path -> {
                try {
                    return Files.size(path);
                } catch (IOException e) {
                    return 0L;
                }
            }).sum();
        } catch (IOException e) {
            return 0L;
        }
    }

    /// The `engines.node` a release declares, for the page's version card.
    ///
    /// Installed releases answer from their own `package.json`; uninstalled ones
    /// from [Brand#knownNodeRequirement] (Hermes 0.22.6+ is `>=26`). The
    /// compatibility bit is computed against the Node this brand resolves to
    /// right now, so the UI does not have to compare ranges itself.
    private static void addNodeRequirement(JsonObject item, Brand brand, PathRef ref, String version) {
        String requirement = nodeRequirementFor(brand, ref, version);
        if (requirement == null) {
            return;
        }
        item.addProperty("nodeRequirement", requirement);
        org.jackhuang.hmcl.dsh.NodeSelection.Resolution node = BrandRuntime.currentNode(brand);
        item.addProperty("nodeCompatible", node.version() != null
                && org.jackhuang.hmcl.dsh.NodeSemver.satisfies(node.version(), requirement));
    }

    private static @Nullable String nodeRequirementFor(Brand brand, PathRef ref, String version) {
        java.nio.file.Path release = ref.root().resolve(BrandInstaller.RELEASES_DIR).resolve(version);
        String installed = BrandNodeRequirement.ofDirectory(release);
        return installed != null ? installed : brand.knownNodeRequirement(version);
    }

    /// Whether an installed release can start the brand's web process.
    ///
    /// Only PI WEB can answer `false`: a terminal-only release carries the Pi
    /// SDK and nothing else. Other brands' releases are their web app.
    private static boolean hasWeb(Brand brand, PathRef ref, String version) {
        if (brand.isTui()) {
            return false;
        }
        if (brand != Brand.PI_WEB) {
            return true;
        }
        java.nio.file.Path release = ref.root().resolve(BrandInstaller.RELEASES_DIR).resolve(version);
        BrandInstaller.ReleaseInfo info = BrandInstaller.releaseInfo(release);
        return info != null ? info.webAvailable()
                : java.nio.file.Files.exists(release.resolve("node_modules/.bin/pi-web"));
    }

    /// What a PI WEB release contains, for the page's version card.
    ///
    /// A release installed before the audit existed has no `release.json`; the
    /// executable on disk is the same answer the installer used then, so the
    /// page still gets a usable shape.
    private static void addReleaseAudit(JsonObject item, Brand brand, java.nio.file.Path releasePath) {
        if (brand != Brand.PI_WEB) {
            return;
        }
        String version = item.has("version") ? item.get("version").getAsString() : "";
        String paired = brand.pairedSdkVersion(version);
        if (paired != null) {
            item.addProperty("pairedSdk", paired);
        }
        String installedSdk = installedPiSdk(releasePath);
        if (installedSdk != null) {
            item.addProperty("installedSdk", installedSdk);
        }
        BrandInstaller.ReleaseInfo info = BrandInstaller.releaseInfo(releasePath);
        if (info != null) {
            item.addProperty("webAvailable", info.webAvailable());
            item.addProperty("ptyAvailable", info.ptyAvailable());
        } else {
            item.addProperty("webAvailable",
                    java.nio.file.Files.exists(releasePath.resolve("node_modules/.bin/pi-web")));
            item.addProperty("ptyAvailable", true);
        }
    }

    /// The Pi SDK version actually present on disk (as opposed to the pairing
    /// table's recommendation), so an old 1.4.0 tree is shown honestly.
    private static @Nullable String installedPiSdk(java.nio.file.Path releasePath) {
        java.nio.file.Path manifest = releasePath.resolve("node_modules")
                .resolve(Brand.PI_SDK_PACKAGE).resolve("package.json");
        try {
            if (!java.nio.file.Files.isRegularFile(manifest)) {
                return null;
            }
            com.google.gson.JsonElement parsed = com.google.gson.JsonParser.parseString(
                    java.nio.file.Files.readString(manifest, java.nio.charset.StandardCharsets.UTF_8));
            if (parsed.isJsonObject() && parsed.getAsJsonObject().has("version")) {
                return parsed.getAsJsonObject().get("version").getAsString();
            }
        } catch (IOException | RuntimeException e) {
            LOG.info("Could not read installed Pi SDK version at " + manifest + ": " + e.getMessage());
        }
        return null;
    }

    /// The version a new instance gets: the newest installed release.
    private static @Nullable String defaultVersion(Brand brand, PathRef ref) {
        List<BrandInstaller.Release> releases = BrandInstaller.releases(brand, ref.root());
        return releases.isEmpty() ? null : releases.get(0).version();
    }

    // ---------------------------------------------------- portable upload (Octop) --

    /// `POST /api/brands/octop/portable?version=<v>` — the manual way past a
    /// GitHub download this network will not finish.
    ///
    /// The request body is the archive itself (not multipart): a browser `File`
    /// can be handed to `fetch` as the body, and the panel streams it straight
    /// to disk. The version comes from the query; the expected SHA-256 comes
    /// from the release's own metadata (`assets[].digest`), so a file for the
    /// wrong version — or a tampered one — is rejected. A mismatch deletes the
    /// upload and answers 400 with both hashes.
    private void uploadOctopPortable(Brand brand, PathRef ref, HttpServletRequest request,
                                     HttpServletResponse response) throws IOException {
        if (brand != Brand.OCTOP) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND,
                    "only octop accepts a manually uploaded portable");
            return;
        }
        String version = request.getParameter("version");
        if (version == null || version.isBlank()) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST, "version is required");
            return;
        }
        String target = version.trim();
        if (!BrandCatalog.versions(brand).contains(target)) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                    target + " is not a published " + brand.sourceLabel() + " version");
            return;
        }
        String asset;
        String expected;
        try {
            asset = BrandInstaller.octopPortableAsset(target);
            expected = BrandInstaller.octopPortableDigest(target, asset);
        } catch (BrandException e) {
            Json.error(response, HttpServletResponse.SC_BAD_GATEWAY, e.getMessage());
            return;
        }
        if (expected == null) {
            Json.error(response, HttpServletResponse.SC_BAD_GATEWAY,
                    "GitHub's release metadata carries no SHA-256 for " + asset
                            + "; the upload cannot be verified");
            return;
        }
        Path directory = ref.root().resolve(BrandInstaller.PORTABLE_DIR);
        Files.createDirectories(directory);
        Path temp = Files.createTempFile(directory, asset + ".", ".upload");
        String actual;
        try (java.io.InputStream in = request.getInputStream()) {
            actual = BrandInstaller.copyAndHash(in, temp, BrandInstaller.MAX_PORTABLE_BYTES);
        } catch (BrandException e) {
            Files.deleteIfExists(temp);
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
            return;
        }
        if (!expected.equalsIgnoreCase(actual)) {
            Files.deleteIfExists(temp);
            AuditLog.log(AuditLog.Channel.WEB, "brand.portable.reject", asset, "failure", null,
                    request.getRemoteAddr());
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                    "SHA-256 mismatch: this file is not " + asset + ".\nexpected " + expected
                            + "\ngot " + actual + "\nThe upload was deleted.");
            return;
        }
        Path destination = BrandInstaller.octopUploadedPortable(ref.root(), asset);
        Files.move(temp, destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.writeString(BrandInstaller.octopPortableDigestFile(destination), actual + "\n",
                StandardCharsets.UTF_8);
        AuditLog.log(AuditLog.Channel.WEB, "brand.portable.upload", asset + " sha256=" + actual,
                "success", null, request.getRemoteAddr());
        JsonObject body = new JsonObject();
        body.addProperty("asset", asset);
        body.addProperty("sha256", actual);
        body.addProperty("size", Files.size(destination));
        Json.write(response, body);
    }

    // ---------------------------------------------------------------- install --

    private void startInstall(Brand brand, PathRef ref, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        JsonObject body = body(request, response);
        if (body == null) {
            return;
        }
        // The page hides the button on a platform this brand cannot run on; the
        // endpoint has to say no for the same reason, before a task is queued.
        String unsupported = brand.notInstallableReason(OperatingSystem.CURRENT_OS);
        if (unsupported != null) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST, unsupported);
            return;
        }
        String version = stringField(body, "version");
        if (version == null || version.isBlank()) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST, "version is required");
            return;
        }
        String target = version.trim();
        if (!BrandCatalog.versions(brand).contains(target)) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                    target + " is not a published " + brand.sourceLabel() + " version");
            return;
        }
        String modeValue = stringField(body, "mode");
        BrandInstaller.Mode installMode = "terminal-only".equalsIgnoreCase(modeValue)
                ? BrandInstaller.Mode.TERMINAL_ONLY
                : BrandInstaller.Mode.FULL;
        if (installMode == BrandInstaller.Mode.TERMINAL_ONLY && !brand.supportsTerminalOnly()) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                    brand.id() + " has no terminal-only release; only pi-web and codex do");
            return;
        }
        boolean sourceBuild = brand == Brand.OCTOP && policy.get(brand).sourceBuild();
        // Reinstalling deletes the target directory, so it must not happen under
        // a running instance — whatever the install path. (The source build has
        // the same rule for its own reason: it would rebuild the tree the
        // process is executing from.)
        for (BrandInstance instance : ref.manager().list()) {
            if (target.equals(instance.version()) && BrandRuntime.isRunning(instance.id())) {
                Json.error(response, HttpServletResponse.SC_CONFLICT,
                        sourceBuild
                                ? "stop the running instance before rebuilding this version from source"
                                : "stop the running instance before reinstalling this version");
                return;
            }
        }
        java.util.Optional<TaskService.TaskInfo> running = tasks.activeInstall(brand.id());
        if (running.isPresent()) {
            TaskService.TaskInfo info = running.get();
            // Asking for the version that is already being installed is not an error: the create
            // and switch flows both land here, and failing them left the page saying "install
            // failed" while an install was in fact under way. Hand back the live task instead.
            if (info.result() != null && info.result().has("version")
                    && target.equals(info.result().get("version").getAsString())) {
                JsonObject attached = new JsonObject();
                attached.addProperty("taskId", info.id());
                attached.addProperty("alreadyRunning", true);
                Json.write(response, attached);
                return;
            }
            Json.error(response, HttpServletResponse.SC_CONFLICT,
                    "an install for " + brand.id() + " is already running (" + info.message() + ")");
            return;
        }
        // The prebuilt portable release (Octop) carries its own runtime; only the
        // npm / GitHub-source installs need Node.js beforehand.
        if (brand.source() != Brand.Source.GITHUB_RELEASE) {
            String missing = NodePreflight.missingBrandReason(brand.source() == Brand.Source.NPM);
            if (missing != null) {
                Json.error(response, HttpServletResponse.SC_CONFLICT, NodePreflight.message(missing));
                return;
            }
        }
        TaskService.Task task = tasks.submit("install", brand.id(), live -> {
            BrandInstaller.Progress progress = new BrandInstaller.Progress() {
                @Override
                public void update(String message, double fraction) {
                    live.update(message, fraction);
                }

                @Override
                public boolean isCancelled() {
                    return live.isCancelled();
                }

                @Override
                public void stage(String stage, double fraction) {
                    live.updateStage(stage, fraction);
                }

                @Override
                public void stage(String stage, String key, double fraction) {
                    live.updateStage(stage, key, fraction);
                }
            };
            // What this task is installing, so a second request for the same version can attach
            // to it instead of being told "already running".
            JsonObject installing = new JsonObject();
            installing.addProperty("version", target);
            installing.addProperty("sourceBuild", sourceBuild);
            installing.addProperty("mode", installMode.name().toLowerCase(java.util.Locale.ROOT));
            live.attachResult(installing);
            try {
                if (sourceBuild) {
                    BrandInstaller.installOctopSource(brand, target, ref.root(),
                            ref.root().resolve(BrandInstaller.RELEASES_DIR).resolve(target), progress);
                } else {
                    BrandInstaller.install(brand, target, ref.root(), progress, installMode);
                }
                return "Installed " + brand.sourceLabel() + " " + target
                        + (sourceBuild ? " (source build)" : "")
                        + (installMode == BrandInstaller.Mode.TERMINAL_ONLY ? " (terminal only)" : "");
            } catch (BrandException e) {
                throw new RuntimeException(e.getMessage(), e);
            }
        });
        JsonObject result = new JsonObject();
        result.addProperty("taskId", task.id());
        Json.write(response, HttpServletResponse.SC_ACCEPTED, result);
    }

    private void installStatus(Brand brand, HttpServletResponse response) throws IOException {
        JsonObject body = new JsonObject();
        java.util.Optional<TaskService.TaskInfo> active = tasks.activeInstall(brand.id());
        java.util.Optional<TaskService.TaskInfo> last = tasks.lastInstall(brand.id());
        TaskService.TaskInfo info = active.or(() -> last).orElse(null);
        if (info == null) {
            body.addProperty("state", "none");
            body.addProperty("message", "");
            body.addProperty("fraction", -1);
            body.addProperty("stageFraction", -1);
        } else {
            body.addProperty("taskId", info.id());
            body.addProperty("state", info.state().toLowerCase(java.util.Locale.ROOT));
            body.addProperty("message", info.message());
            body.addProperty("fraction", info.fraction());
            if (info.stage() != null) {
                body.addProperty("stage", info.stage());
            }
            if (info.stageKey() != null) {
                body.addProperty("stageKey", info.stageKey());
            }
            body.addProperty("stageFraction", info.stageFraction());
            if (info.error() != null) {
                body.addProperty("error", info.error());
            }
        }
        Json.writePreservingNulls(response, body);
    }

    private void installLog(Brand brand, PathRef ref, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        JsonArray array = new JsonArray();
        BrandInstaller.tailLog(ref.root(), boundedTail(request, DEFAULT_INSTALL_LOG_TAIL, MAX_INSTALL_LOG_TAIL))
                .forEach(array::add);
        JsonObject body = new JsonObject();
        body.add("lines", array);
        Json.write(response, body);
    }

    // --------------------------------------------------------------- instances --

    private void listInstances(Brand brand, PathRef ref, HttpServletRequest request,
                               HttpServletResponse response) throws IOException {
        JsonArray instances = new JsonArray();
        java.util.List<BrandInstance> list = ref.manager().list();
        BrandPolicy.Entry policyEntry = policy.reconcile(brand,
                list.stream().map(BrandInstance::id).toList());
        for (BrandInstance instance : list) {
            instances.add(instanceJson(brand, instance, request, policyEntry));
        }
        JsonObject body = new JsonObject();
        body.add("instances", instances);
        Json.writePreservingNulls(response, body);
    }

    private void createInstance(Brand brand, PathRef ref, HttpServletRequest request, HttpServletResponse response)
            throws IOException, BrandException {
        String unsupported = brand.notInstallableReason(OperatingSystem.CURRENT_OS);
        if (unsupported != null) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST, unsupported);
            return;
        }
        JsonObject body = body(request, response);
        if (body == null) {
            return;
        }
        // Single-instance enforcement lives here as well as in the page: the
        // button is a hint, this is the rule. A second Studio instance would
        // silently fork where studio.db, assets and provider keys live.
        List<BrandInstance> existing = ref.manager().list();
        BrandPolicy.Entry policyEntry = policy.reconcile(brand,
                existing.stream().map(BrandInstance::id).toList());
        if (policyEntry.singleInstance() && !existing.isEmpty()) {
            Json.error(response, HttpServletResponse.SC_CONFLICT,
                    "single_instance: " + brand.sourceLabel() + " is in single-instance mode and"
                            + " already has an instance; open the existing instance, or turn"
                            + " single-instance mode off in Settings -> Brand instances");
            return;
        }
        String name = stringField(body, "name");
        String version = stringField(body, "version");
        if (version != null) {
            // A padded value would fail the marker lookup for a version that is installed.
            version = version.trim();
        }
        if (version == null || version.isBlank()) {
            version = defaultVersion(brand, ref);
        }
        if (version == null || version.isBlank()) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                    "install a " + brand.sourceLabel() + " version before creating an instance");
            return;
        }
        if (BrandInstaller.packageDir(brand, ref.root(), version) == null) {
            // A version that is being installed right now is not a mistake: saying so turns
            // "creation is broken" into "wait a moment".
            java.util.Optional<TaskService.TaskInfo> running = tasks.activeInstall(brand.id());
            if (running.isPresent() && running.get().result() != null
                    && running.get().result().has("version")
                    && version.equals(running.get().result().get("version").getAsString())) {
                Json.error(response, HttpServletResponse.SC_CONFLICT,
                        brand.sourceLabel() + " " + version + " is being installed ("
                                + running.get().message() + "); create the instance when it finishes");
                return;
            }
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                    brand.sourceLabel() + " " + version + " is not installed");
            return;
        }
        // TUI brands never start a web process. The field is forced off (and
        // stored off) rather than rejected, so a client that posts the default
        // `webEnabled: true` still creates a usable terminal-only instance.
        boolean webEnabled = !brand.isTui();
        if (!brand.isTui() && body.has("webEnabled") && !body.get("webEnabled").isJsonNull()) {
            webEnabled = body.get("webEnabled").getAsBoolean();
        }
        if (!webEnabled && !brand.supportsTerminalOnly() && !brand.isTui()) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                    brand.id() + " instances always run their web mode");
            return;
        }
        if (webEnabled && brand == Brand.PI_WEB && !hasWeb(brand, ref, version)) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                    brand.sourceLabel() + " " + version + " was installed as a terminal-only release; "
                            + "install the full pair before creating a web instance");
            return;
        }
        BrandInstance created = ref.manager().create(name, version);
        if (policyEntry.singleInstance()
                && (policyEntry.survivor() == null || ref.manager().find(policyEntry.survivor()) == null)) {
            // The first instance becomes the survivor, so the state the page
            // reads next is explicit rather than "single mode, nobody chosen".
            // A survivor deleted together with the last instance is repaired
            // here too; otherwise the next instance would come back disabled.
            try {
                policy.set(brand, policyEntry.withSurvivor(created.id()));
            } catch (IOException e) {
                LOG.warning("Could not record the " + brand.id() + " survivor " + created.id(), e);
            }
        }
        if (!webEnabled) {
            created = created.withWebEnabled(false);
            ref.manager().update(created);
        }
        if (body.has("baseUrl")) {
            created = created.withBaseUrl(baseUrlFrom(brand, body));
            ref.manager().update(created);
        }
        Json.writePreservingNulls(response, HttpServletResponse.SC_CREATED,
                Map.of("instance", instanceJson(brand, created, request)));
    }

    /// Claude Web's endpoint override, read out of a request body.
    ///
    /// `ANTHROPIC_BASE_URL`: Anthropic refuses the official kernel outright in
    /// unsupported regions, and pointing the CLI at a reachable gateway is the
    /// documented way around that. Only Claude Web stores one, and only over
    /// http/https — the value goes into the child's environment verbatim.
    ///
    /// @param brand the brand the instance belongs to
    /// @param body  the request body, which carries the field
    /// @return the value to store, or `null` to clear it
    /// @throws BrandException when the brand has no such setting or the URL is
    ///                        not one a client could talk to
    private static @Nullable String baseUrlFrom(Brand brand, JsonObject body) throws BrandException {
        if (brand != Brand.CLAUDE_WEB) {
            throw new BrandException(brand.id()
                    + " instances have no ANTHROPIC_BASE_URL; only claude-web does");
        }
        String raw = stringField(body, "baseUrl");
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            throw new BrandException("baseUrl must start with http:// or https://");
        }
        return trimmed;
    }

    private void getInstance(Brand brand, PathRef ref, HttpServletRequest request, HttpServletResponse response,
                             String id) throws IOException {
        BrandInstance instance = ref.manager().find(id);
        if (instance == null) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "no such instance");
            return;
        }
        Json.writePreservingNulls(response, Map.of("instance", instanceJson(brand, instance, request)));
    }

    private void patchInstance(Brand brand, PathRef ref, HttpServletRequest request, HttpServletResponse response,
                               String id)
            throws IOException, BrandException {
        BrandInstance instance = ref.manager().find(id);
        if (instance == null) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "no such instance");
            return;
        }
        if (refuseDisabled(brand, id, response)) {
            return;
        }
        JsonObject body = body(request, response);
        if (body == null) {
            return;
        }
        boolean touchesVersion = body.has("version");
        boolean webAfter = body.has("webEnabled")
                ? body.get("webEnabled").getAsBoolean()
                : instance.webEnabledOrDefault();
        if (touchesVersion && BrandRuntime.isRunning(id)) {
            Json.error(response, HttpServletResponse.SC_CONFLICT,
                    "stop the instance before changing its version");
            return;
        }
        if (touchesVersion && brand.isTui()) {
            // A TUI instance has no web process to stop; the terminal is what
            // holds the old release. Close it before the version record moves.
            instanceTerminal.close(brand.id(), id);
            stopMiniMaxWeb(id);
        }
        if (touchesVersion && instance.versionLockedOrDefault()) {
            String requested = stringField(body, "version");
            if (requested != null && !requested.isBlank() && !requested.trim().equals(instance.version())) {
                Json.error(response, HttpServletResponse.SC_CONFLICT,
                        "version_locked: this instance is pinned to " + instance.version()
                                + "; unlock it first if the move is intended");
                return;
            }
        }
        BrandInstance patched = instance;
        if (body.has("versionLocked")) {
            if (!brand.supportsTerminalOnly()) {
                Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                        brand.id() + " instances cannot be pinned to a release");
                return;
            }
            patched = patched.withVersionLocked(body.get("versionLocked").getAsBoolean());
        }
        if (body.has("webEnabled") && !brand.isTui()) {
            if (!brand.supportsTerminalOnly()) {
                Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                        brand.id() + " instances always run their web mode");
                return;
            }
            boolean enabled = body.get("webEnabled").getAsBoolean();
            if (!enabled && BrandRuntime.isRunning(id)) {
                Json.error(response, HttpServletResponse.SC_CONFLICT,
                        "stop the instance before turning its web mode off");
                return;
            }
            if (enabled && !hasWeb(brand, ref, patched.version())) {
                Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                        brand.sourceLabel() + " " + patched.version()
                                + " is a terminal-only release; install the full pair to run its web mode");
                return;
            }
            patched = patched.withWebEnabled(enabled);
        }
        String name = stringField(body, "name");
        if (name != null && !name.trim().isEmpty() && !name.trim().equals(instance.name())) {
            patched = patched.withName(name.trim());
        }
        if (touchesVersion) {
            String version = stringField(body, "version");
            if (version != null && !version.isBlank() && !version.trim().equals(instance.version())
                    && BrandInstaller.packageDir(brand, ref.root(), version.trim()) == null) {
                Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                        brand.sourceLabel() + " " + version.trim() + " is not installed");
                return;
            }
            if (version != null && !version.isBlank() && !version.trim().equals(instance.version())
                    && webAfter && !hasWeb(brand, ref, version.trim())) {
                Json.error(response, HttpServletResponse.SC_CONFLICT,
                        brand.sourceLabel() + " " + version.trim()
                                + " is a terminal-only release; this instance runs its web mode");
                return;
            }
            if (version != null && !version.isBlank() && !version.trim().equals(instance.version())) {
                patched = patched.withVersion(version.trim());
            }
        }
        if (body.has("baseUrl")) {
            patched = patched.withBaseUrl(baseUrlFrom(brand, body));
        }
        if (body.has("nodeRuntime")) {
            com.google.gson.JsonElement element = body.get("nodeRuntime");
            String selector = element.isJsonNull() ? null : element.getAsString().trim();
            if (selector != null && selector.isBlank()) {
                selector = null;
            }
            if (selector != null && org.jackhuang.hmcl.dsh.NodeSelection.parse(selector).kind()
                    == org.jackhuang.hmcl.dsh.NodeSelection.Kind.INVALID) {
                Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                        "unknown nodeRuntime selector: " + selector);
                return;
            }
            patched = patched.withNodeRuntime(selector);
        }
        if (body.has("accountId")) {
            com.google.gson.JsonElement element = body.get("accountId");
            String account = element.isJsonNull() ? null : element.getAsString().trim();
            if (account != null && account.isBlank()) {
                account = null;
            }
            if (account != null) {
                if (!BrandAccounts.supports(brand)) {
                    Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                            brand.id() + " has no documented account injection");
                    return;
                }
                org.jackhuang.hmcl.dsh.DshAccount bound = BrandAccounts.find(account);
                if (bound == null) {
                    Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                            "unknown account: " + account);
                    return;
                }
                if (bound.kind() == org.jackhuang.hmcl.dsh.DshAccount.AccountKind.OFFLINE) {
                    Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                            "an offline account carries no key to inject");
                    return;
                }
            }
            patched = patched.withAccount(account);
        }
        ref.manager().update(patched);
        if (body.has("accountId")) {
            AuditLog.log(AuditLog.Channel.WEB, "brand.account", brand.id() + "/" + id, "success",
                    actorOf(request), request.getRemoteAddr());
        }
        if (body.has("nodeRuntime")) {
            AuditLog.log(AuditLog.Channel.WEB, "brand.node", brand.id() + "/" + id, "success",
                    actorOf(request), request.getRemoteAddr());
        }
        Json.writePreservingNulls(response, Map.of("instance", instanceJson(brand, patched, request)));
    }

    private void deleteInstance(Brand brand, PathRef ref, HttpServletRequest request,
                                HttpServletResponse response, String id)
            throws IOException, BrandException {
        BrandInstance instance = ref.manager().find(id);
        if (instance == null) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "no such instance");
            return;
        }
        // 删除是被禁用实例唯一允许的变更操作：它本来就因为不是 survivor 而被策略挡住，
        // 正该允许删掉。删完让 reconcile 收养下一个，避免 survivor 消失后整品牌锁死。
        if (BrandRuntime.isRunning(id)) {
            Json.error(response, HttpServletResponse.SC_CONFLICT, "stop the instance before deleting it");
            return;
        }
        instanceTerminal.close(brand.id(), id);
        stopMiniMaxWeb(id);
        if (brand == Brand.CODEX) {
            // 未完成的设备码登录进程随实例一起回收。
            org.jackhuang.hmcl.web.codex.CodexLoginManager.cancel(id);
        }
        ref.manager().delete(id);
        BrandAccounts.forget(id);
        policy.reconcile(brand, ref.manager().list().stream().map(BrandInstance::id).toList());
        AuditLog.log(AuditLog.Channel.WEB, "brand.instance.delete", brand.id() + "/" + id,
                AuthFilter.selfDirected(request, brand.id(), id) ? "self_delete" : "success",
                actorOf(request), request.getRemoteAddr());
        response.setStatus(204);
    }

    /// The single-instance policy hides every non-survivor. Refuse the actions
    /// that would start, open, change or delete one; stopping remains allowed
    /// so an operator can always wind a disabled instance down.
    private boolean refuseDisabled(Brand brand, String id, HttpServletResponse response) throws IOException {
        if (!policy.disabled(brand, id)) {
            return false;
        }
        Json.error(response, HttpServletResponse.SC_CONFLICT,
                "disabled_by_brand_policy: this instance is disabled by the single-instance policy; "
                        + "choose it as the survivor in Settings → Brand Instances");
        return true;
    }

    // ------------------------------------------------------------ launch / stop --

    private void launch(Brand brand, PathRef ref, HttpServletRequest request, HttpServletResponse response, String id)
            throws IOException {
        BrandInstance instance = ref.manager().find(id);
        if (instance == null) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "no such instance");
            return;
        }
        if (brand == Brand.MINIMAX) {
            // MiniMax 的网页工作台是面板原生页（/minimax/<id>），由 MiniMaxAppServerManager
            // 拉起实例的 mcode app-server，不走 BrandRuntime 的外部 Web 进程。
            if (refuseDisabled(brand, id, response)) {
                return;
            }
            if (miniMaxWeb == null) {
                Json.error(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                        "MiniMax workbench runtime is unavailable");
                return;
            }
            try {
                miniMaxWeb.ensureStarted(id, null);
            } catch (org.jackhuang.hmcl.web.minimax.MiniMaxAppServerManager.MiniMaxException e) {
                Json.error(response, e.status(), e.getMessage());
                return;
            }
            AuditLog.log(AuditLog.Channel.WEB, "brand.instance.launch", brand.id() + "/" + id,
                    AuthFilter.selfDirected(request, brand.id(), id) ? "self_launch" : "success",
                    actorOf(request), request.getRemoteAddr());
            JsonObject body = new JsonObject();
            body.addProperty("state", "running");
            body.addProperty("url", minimaxWorkbenchUrl(id));
            Json.write(response, body);
            return;
        }
        if (brand.isTui()) {
            Json.error(response, HttpServletResponse.SC_CONFLICT,
                    "tui_only: " + brand.id()
                            + " instances are terminal-only; open the terminal instead of launching a web process");
            return;
        }
        if (brand == Brand.OPENCODE && !OpenCodeSource.supported(instance.version())) {
            Json.error(response, HttpServletResponse.SC_CONFLICT,
                    "unsupported_version: OpenCode 2.0–2.5 已不再支持，请安装 2.6.0 或更新版本");
            return;
        }
        if (refuseDisabled(brand, id, response)) {
            return;
        }
        java.nio.file.Path packageDir = BrandInstaller.packageDir(brand, ref.root(), instance.version());
        if (packageDir == null) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                    brand.sourceLabel() + " " + instance.version() + " is not installed");
            return;
        }
        if (brand.supportsTerminalOnly() && !instance.webEnabledOrDefault()) {
            Json.error(response, HttpServletResponse.SC_CONFLICT,
                    "terminal_only: this instance runs the " + brand.id()
                            + " terminal only; turn its web mode on first");
            return;
        }
        if (!hasWeb(brand, ref, instance.version())) {
            Json.error(response, HttpServletResponse.SC_CONFLICT,
                    brand.sourceLabel() + " " + instance.version()
                            + " is a terminal-only release; install the full pair to run its web mode");
            return;
        }
        // The two modes are exclusive only for brands whose TUI starts a second
        // supervisor on the same state (Hermes). PI WEB's terminal and web share
        // one agent directory but run separate sessions, so they may coexist.
        if (!brand.terminalCoexistsWithWeb() && instanceTerminal.close(brand.id(), id)) {
            LOG.info("Closed the " + brand.id() + " terminal of " + id + " before launching its web mode");
        }
        // The terminal's TUI leaves a detached gateway holding the API port; drop
        // it before the wrapper picks its ports, or every switch lands on a new
        // pair (and a saved account pointed at the old one).
        BrandRuntime.releaseTerminalGateway(ref.manager(), instance);
        BrandRuntime.Status status = BrandRuntime.launch(
                brand, ref.manager(), instance,
                // The **raw** Host, port included: a brand's own origin check compares the
                // browser's Origin verbatim, and behind a panel on :3080 that origin is
                // `https://host:3080`, not `https://host`. Brands that want a bare host strip it
                // themselves (Kimi's --allowed-host).
                request.getHeader("Host"), packageDir);
        AuditLog.log(AuditLog.Channel.WEB, "brand.instance.launch", brand.id() + "/" + id,
                AuthFilter.selfDirected(request, brand.id(), id) ? "self_launch" : "success",
                actorOf(request), request.getRemoteAddr());
        writeStatus(response, status);
    }

    /// Upgrades one Studio instance to the jar this panel build carries.
    ///
    /// Unlike the other brands, Studio has exactly one available release — the
    /// embedded one. "Upgrade" therefore means: extract the new release (the
    /// install state is version + hash), repoint the instance manifest, and
    /// restart it if it was running. The instance's data directory is never
    /// touched: studio.mv.db, assets and provider keys stay where they were.
    ///
    /// A failed extraction restarts the old release, so an upgrade attempt does
    /// not leave the instance down.
    private void upgradeStudio(Brand brand, PathRef ref, HttpServletRequest request,
                               HttpServletResponse response, String id) throws IOException, BrandException {
        if (brand != Brand.STUDIO) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                    "upgrade is only available for studio; other brands switch releases by version");
            return;
        }
        BrandInstance instance = ref.manager().find(id);
        if (instance == null) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "no such instance");
            return;
        }
        if (refuseDisabled(brand, id, response)) {
            return;
        }
        String embedded = StudioSource.embeddedVersion();
        String embeddedHash = StudioSource.embeddedSha256();
        if (embedded == null || embeddedHash == null) {
            Json.error(response, HttpServletResponse.SC_CONFLICT,
                    "this panel jar was built without the Studio bundle (-PskipStudio)");
            return;
        }
        java.util.Optional<TaskService.TaskInfo> active = tasks.activeInstall(brand.id());
        if (active.isPresent()) {
            Json.error(response, HttpServletResponse.SC_CONFLICT,
                    "an install for studio is already running (" + active.get().message() + ")");
            return;
        }
        String fromVersion = instance.version();
        boolean wasRunning = BrandRuntime.isRunning(id);
        if (wasRunning) {
            // Replacing studio.jar under a running JVM is safe on POSIX but not
            // on Windows, and the process would keep the old classes anyway.
            instanceTerminal.close(brand.id(), id);
            BrandRuntime.stop(id);
        }
        try {
            BrandInstaller.install(brand, embedded, ref.root(), (message, fraction) -> {
                LOG.info("Studio upgrade " + id + ": " + message);
            });
        } catch (BrandException e) {
            // Put the instance back the way it was: the old release is still on
            // disk and was running a moment ago.
            if (wasRunning) {
                Path oldPackage = BrandInstaller.packageDir(brand, ref.root(), fromVersion);
                if (oldPackage != null) {
                    BrandRuntime.launch(brand, ref.manager(), instance, request.getHeader("Host"),
                            oldPackage);
                }
            }
            Json.error(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    "upgrade failed: " + e.getMessage());
            return;
        }
        Path release = ref.root().resolve(BrandInstaller.RELEASES_DIR).resolve(embedded);
        if (!BrandInstaller.studioReleaseCurrent(release)) {
            Json.error(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    "upgrade failed: the extracted Studio release does not match the embedded jar");
            return;
        }
        instance = instance.withVersion(embedded);
        ref.manager().update(instance);
        Integer port = instance.lastPort();
        if (wasRunning) {
            BrandRuntime.Status status = BrandRuntime.launch(brand, ref.manager(), instance,
                    request.getHeader("Host"), release);
            if (status.state() == BrandRuntime.State.ERROR) {
                Json.error(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                        "Studio " + embedded + " is installed, but it did not start: "
                                + status.error());
                return;
            }
            BrandInstance reloaded = ref.manager().find(id);
            if (reloaded != null) {
                instance = reloaded;
            }
            port = instance.lastPort();
        }
        JsonObject body = new JsonObject();
        body.add("instance", instanceJson(brand, instance, request));
        body.addProperty("upgraded", !embedded.equals(fromVersion));
        body.addProperty("fromVersion", fromVersion);
        body.addProperty("toVersion", embedded);
        body.addProperty("sha256", embeddedHash);
        body.addProperty("restarted", wasRunning);
        body.addProperty("dataPreserved", true);
        if (port != null) {
            body.addProperty("port", port);
        }
        AuditLog.log(AuditLog.Channel.WEB, "brand.instance.upgrade", brand.id() + "/" + id,
                AuthFilter.selfDirected(request, brand.id(), id) ? "self_upgrade" : "success",
                actorOf(request), request.getRemoteAddr());
        Json.write(response, body);
    }

    private void stop(Brand brand, PathRef ref, HttpServletRequest request, HttpServletResponse response, String id)
            throws IOException {
        BrandInstance instance = ref.manager().find(id);
        if (instance == null) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "no such instance");
            return;
        }
        // Stopping the instance stops its terminal: the agent process belongs
        // to the instance, and leaving it running behind a "stopped" state
        // would be a lie the next browser tab could still see.
        instanceTerminal.close(brand.id(), id);
        BrandRuntime.stop(id);
        stopMiniMaxWeb(id);
        AuditLog.log(AuditLog.Channel.WEB, "brand.instance.stop", brand.id() + "/" + id,
                AuthFilter.selfDirected(request, brand.id(), id) ? "self_stop" : "success",
                actorOf(request), request.getRemoteAddr());
        writeStatus(response, BrandRuntime.status(id));
    }

    // --------------------------------------------------------------- terminal --

    /// `POST /api/brands/{brand}/instances/{id}/terminal` opens the instance's
    /// native TUI; `DELETE` kills it (the footer's stop button).
    ///
    /// On POSIX the panel spawns the agent on a PTY and answers a one-use
    /// ticket for `/ws/terminal/{ticket}`. On Windows the console belongs to
    /// the desktop, so the panel starts a console window in the instance
    /// workspace instead and answers `{"mode":"desktop"}`.
    /// Opens one of the instance's own folders (or its log) in the desktop.
    /// The path is computed here from the instance record — the request only
    /// names one of three known targets, never a path.
    private void reveal(PathRef ref, HttpServletRequest request, HttpServletResponse response, String id)
            throws IOException {
        BrandInstance instance = ref.manager().find(id);
        if (instance == null) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "no such instance");
            return;
        }
        if (!org.jackhuang.hmcl.web.desktop.DesktopIntegration.supported()) {
            Json.error(response, HttpServletResponse.SC_CONFLICT, "desktop_unsupported: this host has no desktop");
            return;
        }
        String target = readBodyField(request, "target");
        Path path = switch (target == null ? "" : target) {
            case "home" -> ref.manager().homeDirectory(instance);
            case "workspace" -> ref.manager().workspaceDirectory(instance);
            case "log" -> ref.manager().logFile(instance);
            default -> null;
        };
        if (path == null) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                    "target must be one of home, workspace, log");
            return;
        }
        try {
            if ("log".equals(target)) {
                org.jackhuang.hmcl.web.desktop.DesktopIntegration.openText(path);
            } else {
                Files.createDirectories(path);
                org.jackhuang.hmcl.web.desktop.DesktopIntegration.reveal(path);
            }
        } catch (IOException e) {
            Json.error(response, HttpServletResponse.SC_CONFLICT, e.getMessage());
            return;
        }
        AuditLog.log(AuditLog.Channel.TERMINAL, "desktop.reveal", id, "success",
                actorOf(request), request.getRemoteAddr());
        JsonObject body = new JsonObject();
        body.addProperty("opened", path.toString());
        Json.write(response, body);
    }

    /// Reads one string field out of the request body, or `null`.
    private static @Nullable String readBodyField(HttpServletRequest request, String field) throws IOException {
        try (java.io.InputStreamReader reader =
                     new java.io.InputStreamReader(request.getInputStream(), StandardCharsets.UTF_8)) {
            JsonObject body = JsonParser.parseReader(reader).getAsJsonObject();
            return body.has(field) && !body.get(field).isJsonNull()
                    ? body.get(field).getAsString()
                    : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /// Who asked, for the audit trail. `null` when the panel runs with
    /// authentication disabled (loopback-only).
    private static @Nullable String actorOf(HttpServletRequest request) {
        Object session = request.getAttribute(AuthFilter.SESSION_ATTRIBUTE);
        return session instanceof org.jackhuang.hmcl.web.auth.AuthService.Session value
                ? value.username()
                : null;
    }

    private void terminal(Brand brand, PathRef ref, HttpServletRequest request,
                          HttpServletResponse response, String id) throws IOException {
        BrandInstance instance = ref.manager().find(id);
        if (instance == null) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "no such instance");
            return;
        }
        if ("DELETE".equals(request.getMethod())) {
            JsonObject body = new JsonObject();
            body.addProperty("ok", true);
            body.addProperty("killed", instanceTerminal.close(brand.id(), id));
            Json.write(response, body);
            return;
        }
        try {
            instanceTerminal.authorize(request);
            // Claude Web is a workbench in front of the Claude Code CLI and ships
            // two kernels: the community engine its provider configuration is
            // written for, and the official CLI. The caller picks one
            // (`?kernel=`); the adapter refuses rather than substituting.
            BrandTui tui = brand == Brand.CLAUDE_WEB
                    ? new org.jackhuang.hmcl.web.terminal.ClaudeWebTui(
                            request.getParameter("kernel"), instance.baseUrl())
                    : BrandTui.forBrand(brand.id());
            if (tui == null) {
                throw new InstanceTerminal.Refused(409,
                        "brand_has_no_tui: " + brand.id() + " has no interactive terminal");
            }
            Path packageDir = BrandInstaller.packageDir(brand, ref.root(), instance.version());
            if (packageDir == null) {
                throw new InstanceTerminal.Refused(409,
                        brand.sourceLabel() + " " + instance.version() + " is not installed");
            }
            // The terminal runs as the agent (Privileges.asAgent), and the TUI
            // creates its data directory under HOME on first launch. Hand the
            // instance dirs over again before every attach: an instance created
            // by an older build, or a home left root-owned by a failed setup,
            // would otherwise make Qwen/MiMo/MiniMax write into a directory
            // their uid cannot create or read.
            BrandRuntime.handInstanceDirsToAgent(ref.manager(), instance);
            // The official kernel is refused outright in unsupported regions, and
            // Claude Code exits with "App unavailable in region" after a 403 the
            // user cannot act on. Ask the endpoint first and answer with a
            // sentence pointing at the two ways out.
            if (brand == Brand.CLAUDE_WEB
                    && org.jackhuang.hmcl.web.terminal.ClaudeWebTui.OFFICIAL
                            .equals(request.getParameter("kernel"))) {
                org.jackhuang.hmcl.web.terminal.ClaudeWebTui.Probe probe =
                        org.jackhuang.hmcl.web.terminal.ClaudeWebTui.probeAnthropic(instance.baseUrl());
                if (probe != null && org.jackhuang.hmcl.web.terminal.ClaudeWebTui
                        .regionBlocked(probe.status(), probe.body())) {
                    throw new InstanceTerminal.Refused(409,
                            "terminal_failed: 官方内核在这里被 Anthropic 拒绝（HTTP " + probe.status()
                                    + "）。面板位于不受支持地区时，官方 Claude Code 会被直接拒绝——"
                                    + "请改用社区引擎，或在这个实例上配置 ANTHROPIC_BASE_URL 指向可达的网关。");
                }
            }
            // A web runtime and a TUI on one HOME race the agent's own state;
            // the terminal takes the instance over, and the footer's start
            // button brings the web mode back when the user wants it.
            JsonObject body = instanceTerminal.open(request, id,
                    brand.terminalCoexistsWithWeb()
                            ? () -> { }
                            : () -> {
                                BrandRuntime.stop(id);
                                stopMiniMaxWeb(id);
                            },
                    resume -> BrandAccounts.attach(brand, instance,
                            tui.target(packageDir, ref.manager().homeDirectory(instance),
                                    ref.manager().workspaceDirectory(instance), id, resume),
                            ref.manager().homeDirectory(instance)));
            Json.write(response, body);
        } catch (InstanceTerminal.Refused e) {
            InstanceTerminal.write(request, response, e);
        }
    }

    // ------------------------------------------------------------------ kernels --

    /// `GET /api/brands/claude-web/instances/{id}/terminals` — the Claude Code
    /// kernels this installation can start, community engine first.
    ///
    /// Exists so the picker never offers a kernel that would fail: the answer
    /// carries availability and, when missing, the reason. Other brands answer
    /// 404 — they have exactly one TUI and therefore nothing to choose.
    private void kernels(Brand brand, PathRef ref, HttpServletResponse response, String id)
            throws IOException {
        BrandInstance instance = ref.manager().find(id);
        if (instance == null) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "no such instance");
            return;
        }
        if (brand != Brand.CLAUDE_WEB) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "not found");
            return;
        }
        Path packageDir = BrandInstaller.packageDir(brand, ref.root(), instance.version());
        if (packageDir == null) {
            Json.error(response, HttpServletResponse.SC_CONFLICT,
                    brand.sourceLabel() + " " + instance.version() + " is not installed");
            return;
        }
        JsonArray array = new JsonArray();
        for (org.jackhuang.hmcl.web.terminal.ClaudeWebTui.Kernel kernel
                : org.jackhuang.hmcl.web.terminal.ClaudeWebTui.kernels(packageDir)) {
            JsonObject item = new JsonObject();
            item.addProperty("id", kernel.id());
            item.addProperty("label", kernel.label());
            item.addProperty("available", kernel.available());
            item.addProperty("detail", kernel.detail());
            array.add(item);
        }
        JsonObject body = new JsonObject();
        body.add("kernels", array);
        body.addProperty("default",
                org.jackhuang.hmcl.web.terminal.ClaudeWebTui.defaultKernel(packageDir));
        Json.writePreservingNulls(response, body);
    }

    // ------------------------------------------------------------------ open --

    private void open(Brand brand, PathRef ref, HttpServletRequest request, HttpServletResponse response, String id)
            throws IOException {
        BrandInstance instance = ref.manager().find(id);
        if (instance == null) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "no such instance");
            return;
        }
        if (refuseDisabled(brand, id, response)) {
            return;
        }
        // PI WEB's primary surface is the panel-native page now. It does not
        // need the pi-web gateway to be running: the page starts its own RPC
        // child in the instance home.
        if (brand == Brand.PI_WEB && nativeAvailable(brand, instance)) {
            JsonObject body = new JsonObject();
            body.addProperty("url", nativeUrl(instance));
            Json.write(response, body);
            return;
        }
        if (brand == Brand.MINIMAX) {
            JsonObject body = new JsonObject();
            body.addProperty("url", minimaxWorkbenchUrl(id));
            Json.write(response, body);
            return;
        }
        if (brand.isTui()) {
            Json.error(response, HttpServletResponse.SC_CONFLICT,
                    "tui_only: " + brand.id() + " instances have no web mode");
            return;
        }
        if (!BrandRuntime.isRunning(id)) {
            Json.error(response, HttpServletResponse.SC_CONFLICT, "the instance is not running");
            return;
        }
        if (brand.supportsTerminalOnly() && !instance.webEnabledOrDefault()) {
            Json.error(response, HttpServletResponse.SC_CONFLICT,
                    "terminal_only: this instance has no web mode");
            return;
        }
        JsonObject body = new JsonObject();
        // An own origin is absolute: the instance owns that origin's root and
        // the panel's session cookie (host-scoped, ports ignored) rides along;
        // the mount keeps everything on one origin, certificate and gate.
        body.addProperty("url", openUrl(brand, instance, request));
        Json.write(response, body);
    }

    // ------------------------------------------------------------------ logs --

    private void logs(PathRef ref, HttpServletRequest request, HttpServletResponse response, String id)
            throws IOException {
        BrandInstance instance = ref.manager().find(id);
        if (instance == null) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "no such instance");
            return;
        }
        JsonArray array = new JsonArray();
        ref.manager().tailLog(instance, boundedTail(request, DEFAULT_LOG_TAIL, MAX_LOG_TAIL)).forEach(array::add);
        JsonObject body = new JsonObject();
        body.add("lines", array);
        Json.write(response, body);
    }

    // ----------------------------------------------------------------- plugins --

    /// The per-instance plugin channel: `{supported, plugins[]}`.
    ///
    /// Nothing to install, list or toggle today — no brand the panel drives has
    /// a plugin story — so this answers `supported: false` plus an empty list.
    /// The endpoint exists anyway: the panel's plugin dialog reads this shape,
    /// so the day [Brand#supportsPlugins()] flips and real plugins appear here,
    /// the UI lists them without a change.
    /// `GET /api/brands/hermes/instances/<id>/endpoint`: the OpenAI-compatible
    /// endpoint a launcher account would be pointed at, plus the key the
    /// gateway accepts.
    ///
    /// The key is only ever answered here, behind the panel's own session gate
    /// (`/api/*` passes through `AuthFilter`). Other brands have no such surface
    /// and answer 404, which keeps the endpoint from becoming a generic
    /// secret-reader.
    ///
    /// @param brand    the brand from the path
    /// @param ref      the brand's paths and manager
    /// @param response the answer
    /// @param id       the instance id
    private void endpoint(Brand brand, PathRef ref, HttpServletResponse response, String id)
            throws IOException {
        if (brand != Brand.HERMES) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "not found");
            return;
        }
        BrandInstance instance = ref.manager().find(id);
        if (instance == null) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "no such instance");
            return;
        }
        BrandRuntime.HermesEndpoint endpoint = BrandRuntime.hermesEndpoint(ref.manager(), instance);
        if (endpoint == null) {
            Json.error(response, HttpServletResponse.SC_CONFLICT,
                    "this instance has never been started, so it has no ports yet");
            return;
        }
        JsonObject body = new JsonObject();
        body.addProperty("baseUrl", endpoint.baseUrl());
        body.addProperty("apiPort", endpoint.apiPort());
        body.addProperty("key", endpoint.key());
        body.addProperty("running", endpoint.running());
        Json.write(response, body);
    }

    /// `GET/POST/DELETE /api/brands/codex/instances/<id>/login` — 不打开 TUI
    /// 的每实例 Codex 登录：设备码流程（ChatGPT 账号，浏览器新标签完成授权）
    /// 或 API key。凭据落在实例 `CODEX_HOME/auth.json`，同实例的 TUI 与 Web
    /// 工作台共享；API key 只经子进程 stdin 传递，不落地、不回显。
    private void codexLogin(PathRef ref, HttpServletRequest request, HttpServletResponse response, String id)
            throws IOException {
        BrandInstance instance = ref.manager().find(id);
        if (instance == null) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "no such instance");
            return;
        }
        Path home = ref.manager().homeDirectory(instance);
        switch (request.getMethod()) {
            case "GET" -> Json.writePreservingNulls(response,
                    org.jackhuang.hmcl.web.codex.CodexLoginManager.status(id, home));
            case "DELETE" -> {
                org.jackhuang.hmcl.web.codex.CodexLoginManager.cancel(id);
                Json.writePreservingNulls(response,
                        org.jackhuang.hmcl.web.codex.CodexLoginManager.status(id, home));
            }
            case "POST" -> {
                JsonObject body = body(request, response);
                if (body == null) {
                    return;
                }
                Path packageDir = BrandInstaller.packageDir(Brand.CODEX, ref.root(), instance.version());
                if (packageDir == null) {
                    Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                            Brand.CODEX.sourceLabel() + " " + instance.version() + " is not installed");
                    return;
                }
                String mode = stringField(body, "mode");
                JsonObject result;
                if ("api-key".equals(mode)) {
                    String key = stringField(body, "key");
                    if (key == null || key.isBlank()) {
                        Json.error(response, HttpServletResponse.SC_BAD_REQUEST, "missing API key");
                        return;
                    }
                    result = org.jackhuang.hmcl.web.codex.CodexLoginManager
                            .loginWithApiKey(id, packageDir, home, key.trim());
                    AuditLog.log(AuditLog.Channel.WEB, "brand.instance.login", "codex/" + id,
                            "api_key", actorOf(request), request.getRemoteAddr());
                } else {
                    result = org.jackhuang.hmcl.web.codex.CodexLoginManager
                            .startDeviceLogin(id, packageDir, home);
                    AuditLog.log(AuditLog.Channel.WEB, "brand.instance.login", "codex/" + id,
                            "device", actorOf(request), request.getRemoteAddr());
                }
                Json.writePreservingNulls(response, result);
            }
            default -> Json.error(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, "method not allowed");
        }
    }

    private void plugins(Brand brand, PathRef ref, HttpServletResponse response, String id)
            throws IOException {
        if (ref.manager().find(id) == null) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "no such instance");
            return;
        }
        JsonObject body = new JsonObject();
        body.addProperty("supported", brand.supportsPlugins());
        body.add("plugins", new JsonArray());
        Json.write(response, body);
    }

    // ------------------------------------------------------ admin credentials --

    /// Throttle for the panel-password fallback: a plain-HTTP panel cannot elevate at all, so the
    /// panel password is the only second factor there — it must not become an unthrottled oracle.
    private final org.jackhuang.hmcl.web.auth.LoginThrottle adminPasswordThrottle =
            new org.jackhuang.hmcl.web.auth.LoginThrottle();

    /// Octop's own denylist (`src/octop/infra/users/password.py`, compared case-insensitively).
    /// Its `user passwd` does **not** enforce the policy (the offline path only hashes), so the
    /// panel checks the same list itself — otherwise the page would happily set `password123`,
    /// which the web console then refuses to accept as a new password.
    private static final java.util.Set<String> OCTOP_COMMON_PASSWORDS = java.util.Set.of(
            "password", "password1", "password12", "password123", "12345678", "123456789",
            "qwerty123", "admin123", "welcome1", "letmein1", "changeme1", "octop123",
            "abc12345", "iloveyou1");

    /// The instance's own admin credentials.
    ///
    /// Octop generates them on first boot and writes `octop-admin.txt`; until now the only way to
    /// learn or change that password was `docker exec … octop user passwd`. Reading is allowed
    /// without a password for the first minutes after the instance was created — the password was
    /// generated moments ago and the user has to log in at least once. Everything else (a later
    /// read, and every reset) needs the developer password over HTTPS, or the panel password on a
    /// plain-HTTP panel, where elevation is impossible by design.
    private void adminPassword(Brand brand, PathRef ref, HttpServletRequest request,
                               HttpServletResponse response, String id) throws IOException {
        // Defence in depth: AgentScopes already refuses every `.../admin-password`
        // route in the filter — the first-run window answers without any
        // elevation, so this method cannot be the only guard. Say the same thing
        // here in case a future route reaches it another way.
        if (AuthFilter.isAgent(request)) {
            Json.error(response, HttpServletResponse.SC_FORBIDDEN,
                    "agent_scope_denied: admin credentials are not handed to agents");
            return;
        }
        if (brand != Brand.OCTOP) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                    "admin-password is not supported for " + brand.id());
            return;
        }
        BrandInstance instance = ref.manager().find(id);
        if (instance == null) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "unknown instance");
            return;
        }
        JsonObject body = optionalBody(request);
        boolean reset = body != null && body.has("password") && !body.get("password").isJsonNull();
        if (reset || !firstRunWindow(instance)) {
            if (!authorizeSecretAccess(request, response, body)) {
                return;
            }
        }

        Path home = ref.manager().homeDirectory(instance);
        String username = "admin";
        String password = null;
        boolean wizard = false;
        // Octop's own credential file first (`$OCTOP_HOME/credential.txt`), then the panel's
        // `octop-admin.txt`. The same file carries either a login block or Octop's "Setup Required"
        // hint with a wizard password; both are read, because "finish the wizard" and "log in" are
        // two different answers the page must be able to give.
        for (String line : readCredentialFile(home.resolve("credential.txt"))) {
            if (line.startsWith("Setup Required") || line.startsWith("Octop Setup Required")) {
                wizard = true;
                continue;
            }
            String value = credentialValue(line, "Username:");
            if (value != null) {
                username = value;
                continue;
            }
            value = credentialValue(line, "Password:");
            if (value != null && !value.isBlank()) {
                password = value;
                continue;
            }
            value = credentialValue(line, "Wizard password:");
            if (value != null && !value.isBlank()) {
                wizard = true;
                password = value;
            }
        }
        for (String line : readCredentialFile(home.resolve("octop-admin.txt"))) {
            if (line.startsWith("username:")) {
                username = line.substring("username:".length()).trim();
            } else if (line.startsWith("password:")) {
                password = line.substring("password:".length()).trim();
            }
        }
        if (password == null) {
            // 只留下 octop-login.txt 的实例（没有 credential.txt / octop-admin.txt）：
            // 它的第一行就是 Octop 初始化向导要的“启动密码”。以前只在 wizard=true 时
            // 才读这个文件，而 wizard 恰恰要由那两个文件里的提示行来置位——结果这类
            // 实例在面板上永远显示不出启动密码，用户卡死在向导第一步。
            password = wizardPassword(home);
            if (password != null) {
                wizard = true;
            }
        }
        if (password == null) {
            // Nothing recorded: ask Octop's own user table who the admin is, so the page does not
            // tell somebody their admin is called "admin" when they renamed it during the wizard.
            String discovered = discoverAdminUsername(instance, ref.root(), home);
            if (discovered != null) {
                username = discovered;
            }
        }

        if (reset) {
            String wanted = stringField(body, "password");
            String next = wanted != null && !wanted.isBlank() ? wanted.trim() : randomPassword();
            if (next.length() < 8 || !next.matches(".*[A-Za-z].*") || !next.matches(".*[0-9].*")) {
                Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                        "password must be at least 8 characters and contain letters and digits");
                return;
            }
            if (OCTOP_COMMON_PASSWORDS.contains(next.toLowerCase(java.util.Locale.ROOT))) {
                Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                        "password is too common (Octop refuses it in its own console)");
                return;
            }
            try {
                resetOctopPassword(instance, ref.root(), home, username, next);
                writeAdminCredentials(home, username, next);
            } catch (IOException e) {
                String detail = e.getMessage() == null ? "" : e.getMessage();
                if (detail.contains("locked") || detail.contains("busy")) {
                    // `octop user passwd` writes the SQLite database of a *running* server; a busy
                    // instance is the ordinary reason it fails, and stopping it is the fix.
                    Json.error(response, HttpServletResponse.SC_CONFLICT,
                            "database is busy (stop the instance, then retry): " + detail);
                    return;
                }
                Json.error(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, detail);
                return;
            }
            AuditLog.log(AuditLog.Channel.WEB, "brand.admin-password", brand.id() + "/" + id,
                    "reset", actorOf(request), request.getRemoteAddr());
            LOG.info("Reset the Octop admin password for instance " + id);
            password = next;
        }

        if (password == null) {
            // Not an error: Octop keeps only a hash, and a password set in its own wizard or web
            // console is not knowable from the panel. Say so, and let the page offer a reset.
            JsonObject result = new JsonObject();
            result.addProperty("username", username);
            result.add("password", JsonNull.INSTANCE);
            result.addProperty("reset", false);
            result.addProperty("readable", false);
            result.addProperty("mode", wizard ? "wizard" : "admin");
            Json.write(response, result);
            return;
        }
        JsonObject result = new JsonObject();
        result.addProperty("username", username);
        result.addProperty("password", password);
        result.addProperty("readable", true);
        result.addProperty("mode", wizard ? "wizard" : "admin");
        result.addProperty("reset", reset);
        Json.write(response, result);
    }

    /// Whether the instance is still inside the "just created" window, where showing the generated
    /// password needs no second factor.
    private static boolean firstRunWindow(BrandInstance instance) {
        return System.currentTimeMillis() - instance.createdAt() < 15 * 60 * 1000L;
    }

    /// Refuses a credentials request that has not proven the developer password — or, on a panel
    /// without HTTPS, the panel password, because there is nothing to elevate over there.
    private boolean authorizeSecretAccess(HttpServletRequest request, HttpServletResponse response,
                                          @Nullable JsonObject body) throws IOException {
        if (org.jackhuang.hmcl.web.http.RequestSecurity.isSecure(request,
                tlsActive.getAsBoolean(), config)) {
            if (developerElevation.require(keyOf(request), sessionAlive(request))) {
                return true;
            }
            Json.error(response, HttpServletResponse.SC_FORBIDDEN,
                    "developer_elevation_required: elevate with the developer password first");
            return false;
        }
        String adminPassword = body == null ? null : stringField(body, "adminPassword");
        if (adminPassword == null || adminPassword.isBlank()) {
            Json.error(response, HttpServletResponse.SC_UNAUTHORIZED,
                    "panel_password_required: this panel has no HTTPS; confirm with the panel password");
            return false;
        }
        return confirmPanelPassword(request, response, adminPassword);
    }

    /// Verifies the panel password, with the same per-address throttle the developer page uses.
    private boolean confirmPanelPassword(HttpServletRequest request, HttpServletResponse response,
                                         String adminPassword) throws IOException {
        String address = org.jackhuang.hmcl.web.http.ClientAddresses.remote(request, config.network.trustedProxies);
        String key = address == null || address.isBlank() ? "unknown" : address;
        java.time.Instant now = java.time.Instant.now();
        if (adminPasswordThrottle.isBlocked(key, now)) {
            response.setHeader("Retry-After",
                    Long.toString(Math.max(1, adminPasswordThrottle.block().toSeconds())));
            Json.error(response, 429, "too many failed panel-password attempts; try again later");
            return false;
        }
        org.jackhuang.hmcl.web.auth.UserStore users = auth.userStore();
        org.jackhuang.hmcl.web.auth.UserStore.User admin = users.admin();
        if (admin != null && users.verify(admin.username(), adminPassword)) {
            adminPasswordThrottle.clear(key);
            return true;
        }
        java.time.Duration refused = adminPasswordThrottle.recordFailure(key, java.time.Instant.now());
        if (refused.isZero()) {
            Json.error(response, HttpServletResponse.SC_FORBIDDEN, "the panel password does not match");
        } else {
            response.setHeader("Retry-After", Long.toString(Math.max(1, refused.toSeconds())));
            Json.error(response, 429, "too many failed panel-password attempts; try again later");
        }
        return false;
    }

    /// The lines of a credential file, or an empty list when it does not exist.
    private static List<String> readCredentialFile(Path file) {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return List.of();
        }
    }

    /// The value after `prefix` in a `Key: value` line, or `null` when the line is something else.
    private static @Nullable String credentialValue(String line, String prefix) {
        return line.startsWith(prefix) ? line.substring(prefix.length()).trim() : null;
    }

    /// Writes the new password where both the panel and Octop's own documentation look for it.
    ///
    /// `octop-admin.txt` is the panel's record; `credential.txt` is Octop's (`<OCTOP_HOME>/credential.txt`,
    /// the file its entrypoint writes and its docs tell people to `cat`). No URL is written: the panel
    /// does not know which hostname the instance will be opened under, and a wrong one misleads.
    private static void writeAdminCredentials(Path home, String username, String password)
            throws IOException {
        Path file = home.resolve("octop-admin.txt");
        Files.writeString(file, "username: " + username + "\npassword: " + password + "\n",
                StandardCharsets.UTF_8);
        restrictToOwner(file);
        Path credential = home.resolve("credential.txt");
        Files.writeString(credential, "Octop Login Credential\n"
                + "======================\n"
                + "Username: " + username + "\n"
                + "Password: " + password + "\n\n"
                + "Rewritten by the hdsl-web panel's password reset.\n"
                + "A password changed in Octop's web console wins over this file.\n",
                StandardCharsets.UTF_8);
        restrictToOwner(credential);
    }

    private static void restrictToOwner(Path file) {
        try {
            Files.setPosixFilePermissions(file,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows has no POSIX modes; a volume that refuses the chmod is still confined to the
            // instance directory.
        }
    }

    /// Sets the password of `username`, creating the admin if the instance has no user yet.
    ///
    /// A fresh Octop writes an empty `users` table until its first-run wizard finishes.
    /// The panel used to run `user passwd` unconditionally, which fails with
    /// `error: user not found: admin` and leaves the page with no way to set a first
    /// password. Creating the admin through Octop's own CLI is the same door the wizard
    /// uses, and keeps the panel's "reset" button meaningful on a never-opened instance.
    private static void resetOctopPassword(BrandInstance instance, Path brandRoot, Path home,
                                           String username, String password) throws IOException {
        Path packageDir = BrandInstaller.packageDir(Brand.OCTOP, brandRoot, instance.version());
        if (packageDir == null) {
            throw new IOException("Octop " + instance.version() + " is not installed");
        }
        try {
            runOctop(packageDir, home, List.of("user", "passwd", username, "--password", password));
        } catch (IOException e) {
            if (!isUnknownUser(e.getMessage())) {
                throw e;
            }
            runOctop(packageDir, home,
                    List.of("user", "create", username, "--password", password, "--role", "admin"));
        }
    }

    /// Whether Octop's CLI answered that the named user does not exist.
    static boolean isUnknownUser(@Nullable String message) {
        return message != null && message.toLowerCase(java.util.Locale.ROOT).contains("user not found");
    }

    /// Runs one Octop CLI invocation with the instance's own environment.
    private static String runOctop(Path packageDir, Path home, List<String> args) throws IOException {
        List<String> command = new java.util.ArrayList<>(octopCommand(packageDir));
        command.addAll(args);

        // As the instance's uid: Octop rewrites its own store, and a root-owned
        // file there is one the instance can no longer maintain.
        ProcessBuilder builder = new ProcessBuilder(Privileges.asAgent(command));
        builder.directory(home.toFile());
        builder.redirectErrorStream(true);
        builder.environment().put("OCTOP_HOME", home.toString());
        org.jackhuang.hmcl.dsh.BootstrapEnvironment.apply(builder);
        Process process = builder.start();
        StringBuilder output = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (java.io.BufferedReader lines = new java.io.BufferedReader(
                    new java.io.InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = lines.readLine()) != null) {
                    synchronized (output) {
                        if (output.length() < 4000) {
                            output.append(line).append('\n');
                        }
                    }
                }
            } catch (IOException ignored) {
                // The exit code is what matters.
            }
        }, "brand-admin-password");
        reader.setDaemon(true);
        reader.start();
        boolean finished;
        try {
            finished = process.waitFor(90, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("octop " + String.join(" ", args) + " was interrupted", e);
        }
        if (!finished) {
            process.descendants().forEach(java.lang.ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            throw new IOException("octop " + String.join(" ", args) + " timed out");
        }
        String text;
        synchronized (output) {
            text = output.toString().trim();
        }
        if (process.exitValue() != 0) {
            throw new IOException("octop " + String.join(" ", args) + " failed (exit "
                    + process.exitValue() + "): " + (text.isEmpty() ? "no output" : text));
        }
        return text;
    }

    /// How to invoke Octop's CLI inside an installed release: the source build has an entry point, the
    /// portable archive ships an interpreter plus `launch.py`.
    private static List<String> octopCommand(Path packageDir) throws IOException {
        List<String> command = new java.util.ArrayList<>();
        Path sourceOctop = packageDir.resolve(".venv/bin/octop");
        if (Files.isRegularFile(sourceOctop)) {
            command.add(sourceOctop.toString());
            return command;
        }
        Path launch = packageDir.resolve("launch.py");
        if (!Files.isRegularFile(launch)) {
            throw new IOException("Octop launcher not found: " + launch);
        }
        command.add(BrandRuntime.octopPython(packageDir).toString());
        command.add(launch.toString());
        return command;
    }

    /// The first admin in Octop's own user table, via `octop --json user list`.
    ///
    /// Only used when no credential file records a username — Octop's setup wizard lets people
    /// rename the admin, and guessing `admin` would then be wrong. Any failure keeps the default
    /// rather than turning a read into an error.
    private static @Nullable String discoverAdminUsername(BrandInstance instance, Path brandRoot,
                                                          Path home) {
        try {
            Path packageDir = BrandInstaller.packageDir(Brand.OCTOP, brandRoot, instance.version());
            if (packageDir == null) {
                return null;
            }
            List<String> command = new java.util.ArrayList<>(octopCommand(packageDir));
            command.addAll(List.of("--json", "user", "list"));
            ProcessBuilder builder = new ProcessBuilder(Privileges.asAgent(command));
            builder.directory(home.toFile());
            builder.redirectErrorStream(true);
            builder.environment().put("OCTOP_HOME", home.toString());
            org.jackhuang.hmcl.dsh.BootstrapEnvironment.apply(builder);
            Process process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            if (process.exitValue() != 0) {
                return null;
            }
            int start = output.indexOf('[');
            int end = output.lastIndexOf(']');
            if (start < 0 || end <= start) {
                return null;
            }
            JsonArray users = JsonParser.parseString(output.substring(start, end + 1)).getAsJsonArray();
            for (com.google.gson.JsonElement element : users) {
                JsonObject user = element.getAsJsonObject();
                String role = user.has("role") ? user.get("role").getAsString() : "";
                if ("admin".equals(role) && user.has("username")) {
                    return user.get("username").getAsString();
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.info("Could not list Octop users for " + instance.id() + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    /// Octop 的启动向导密码（`octop-login.txt` 第一行），文件不存在或为空时 `null`。
    static @Nullable String wizardPassword(Path home) {
        List<String> lines = readCredentialFile(home.resolve("octop-login.txt"));
        if (lines.isEmpty()) {
            return null;
        }
        String first = lines.get(0).trim();
        return first.isEmpty() ? null : first;
    }

    /// A 16-character password with letters and digits, for the "reset" without a typed value.
    private static String randomPassword() {
        String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";
        java.security.SecureRandom random = new java.security.SecureRandom();
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 16; i++) {
            text.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return text.toString();
    }

    /// Reads a body when there is one; `null` otherwise (read requests may carry none).
    private static @Nullable JsonObject optionalBody(HttpServletRequest request) throws IOException {
        String text = new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (text.isBlank()) {
            return null;
        }
        try {
            com.google.gson.JsonElement parsed = JsonParser.parseString(text);
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String keyOf(HttpServletRequest request) {
        Object token = request.getAttribute(AuthFilter.SESSION_TOKEN_ATTRIBUTE);
        return org.jackhuang.hmcl.web.developer.DeveloperElevation.key(
                token instanceof String value ? value : null, request.getRemoteAddr());
    }

    private boolean sessionAlive(HttpServletRequest request) {
        Object token = request.getAttribute(AuthFilter.SESSION_TOKEN_ATTRIBUTE);
        return !(token instanceof String value) || value.isBlank() || auth.isAlive(value);
    }

    // --------------------------------------------------------------- response --

    private JsonObject instanceJson(Brand brand, BrandInstance instance, HttpServletRequest request) {
        return instanceJson(brand, instance, request, policy.get(brand));
    }

    private JsonObject instanceJson(Brand brand, BrandInstance instance, HttpServletRequest request,
                                    BrandPolicy.Entry policyEntry) {
        BrandRuntime.Status status = BrandRuntime.status(instance.id());
        JsonObject body = new JsonObject();
        body.addProperty("id", instance.id());
        body.addProperty("brand", instance.brand());
        body.addProperty("name", instance.name());
        body.addProperty("version", instance.version());
        body.addProperty("kind", brand.kind().name().toLowerCase(java.util.Locale.ROOT));
        body.addProperty("webEnabled", !brand.isTui() && instance.webEnabledOrDefault());
        if (brand == Brand.PI_WEB) {
            body.addProperty("versionLocked", instance.versionLockedOrDefault());
            String paired = brand.pairedSdkVersion(instance.version());
            body.addProperty("pairedSdk", paired == null ? "" : paired);
            java.nio.file.Path release = config.dataDir.resolve("brands").resolve(brand.id())
                    .resolve(BrandInstaller.RELEASES_DIR).resolve(instance.version());
            String installedSdk = installedPiSdk(release);
            body.addProperty("installedSdk", installedSdk == null ? "" : installedSdk);
            BrandInstaller.ReleaseInfo info = BrandInstaller.releaseInfo(release);
            boolean webAvailable = info != null
                    ? info.webAvailable()
                    : java.nio.file.Files.exists(release.resolve("node_modules/.bin/pi-web"));
            body.addProperty("releaseWebAvailable", webAvailable);
            body.addProperty("releasePtyAvailable", info == null || info.ptyAvailable());
        }
        if (instance.nodeRuntime() == null) {
            body.add("nodeRuntime", com.google.gson.JsonNull.INSTANCE);
        } else {
            body.addProperty("nodeRuntime", instance.nodeRuntime());
        }
        org.jackhuang.hmcl.dsh.NodeSelection.Resolution node = org.jackhuang.hmcl.dsh.NodeSelection.resolve(
                org.jackhuang.hmcl.dsh.NodeSelection.parse(instance.nodeRuntime()),
                brandFallback(brand), false);
        JsonObject resolvedNode = new JsonObject();
        resolvedNode.addProperty("version", node.version());
        resolvedNode.addProperty("source", node.source().name().toLowerCase(java.util.Locale.ROOT));
        resolvedNode.addProperty("compatible", node.compatible());
        resolvedNode.addProperty("reason", node.reason());
        body.add("nodeResolved", resolvedNode);
        if (brand == Brand.CLAUDE_WEB) {
            body.addProperty("baseUrl", instance.baseUrl());
        }
        body.addProperty("lastPort", instance.lastPort());
        body.addProperty("createdAt", instance.createdAt());
        boolean mmRunning = brand == Brand.MINIMAX && miniMaxWeb != null && miniMaxWeb.getRunning(instance.id()) != null;
        body.addProperty("state", brand == Brand.MINIMAX
                ? (mmRunning ? "running" : "stopped")
                : status.state().name().toLowerCase(java.util.Locale.ROOT));
        body.addProperty("disabled",
                policyEntry.singleInstance() && !instance.id().equals(policyEntry.survivor()));
        // Hermes' web mode and its terminal are exclusive; the UI asks before a
        // click ends the other mode, so it needs the server's answer (a browser
        // that never opened a terminal still has to know one is running).
        boolean terminalOpen = instanceTerminal.isOpen(brand.id(), instance.id());
        body.addProperty("terminalOpen", terminalOpen);
        if (status.error() != null && brand != Brand.MINIMAX) {
            body.addProperty("error", status.error());
        }
        if (status.state() == BrandRuntime.State.RUNNING && brand != Brand.MINIMAX) {
            body.addProperty("url", openUrl(brand, instance, request));
        }
        if (brand == Brand.MINIMAX) {
            body.addProperty("nativeUrl", minimaxWorkbenchUrl(instance.id()));
            if (mmRunning) {
                body.addProperty("url", minimaxWorkbenchUrl(instance.id()));
            }
        }
        if (brand == Brand.PI_WEB) {
            boolean available = nativeAvailable(brand, instance);
            body.addProperty("nativeAvailable", available);
            if (available) {
                body.addProperty("nativeUrl", nativeUrl(instance));
            }
        }
        String accountId = instance.accountId();
        if (accountId == null || accountId.isBlank()) {
            body.add("accountId", com.google.gson.JsonNull.INSTANCE);
            body.add("account", com.google.gson.JsonNull.INSTANCE);
        } else {
            body.addProperty("accountId", accountId);
            org.jackhuang.hmcl.dsh.DshAccount account = BrandAccounts.find(accountId);
            if (account == null) {
                body.add("account", com.google.gson.JsonNull.INSTANCE);
            } else {
                JsonObject bound = new JsonObject();
                bound.addProperty("id", account.key());
                bound.addProperty("vendor", account.vendorId());
                bound.addProperty("label", account.label() == null || account.label().isBlank()
                        ? account.vendorId() : account.label());
                bound.addProperty("model", account.modelOrDefault());
                org.jackhuang.hmcl.dsh.DshVendor vendor =
                        org.jackhuang.hmcl.dsh.DshVendor.byId(account.vendorId());
                if (vendor != null) {
                    bound.addProperty("protocol", vendor.api());
                }
                body.add("account", bound);
            }
        }
        boolean active = status.state() == BrandRuntime.State.RUNNING || terminalOpen;
        BrandAccounts.Status injection = BrandAccounts.status(brand, instance, active);
        JsonObject inj = new JsonObject();
        inj.addProperty("state", injection.state());
        if (injection.mechanism() != null) {
            inj.addProperty("mechanism", injection.mechanism());
        }
        if (injection.target() != null) {
            inj.addProperty("target", injection.target());
        }
        body.add("injection", inj);
        return body;
    }

    /// The selector a brand instance follows when its own is `inherit`: the
    /// brand default, unless that is itself `inherit`, in which case the
    /// launcher default wins.
    private String brandFallback(Brand brand) {
        String brandDefault = policy.get(brand).nodeRuntime();
        return org.jackhuang.hmcl.dsh.NodeSelection.parse(brandDefault).isInherit()
                ? org.jackhuang.hmcl.setting.SettingsManager.settings().defaultNodeRuntime()
                : brandDefault;
    }

    /// Whether the installed release ships the Pi SDK's CLI, which is what the
    /// native page runs. A terminal-only Pi release still qualifies.
    private boolean nativeAvailable(Brand brand, BrandInstance instance) {
        Path root = config.dataDir.resolve("brands").resolve(brand.id());
        Path packageDir = BrandInstaller.packageDir(brand, root, instance.version());
        return packageDir != null && java.nio.file.Files.isRegularFile(packageDir
                .resolve("node_modules")
                .resolve(Brand.PI_SDK_PACKAGE)
                .resolve("dist/bundle/cli.js"));
    }

    /// `/minimax/<id>` for this instance, mount-aware.
    private String minimaxWorkbenchUrl(String id) {
        String base = config.basePath == null ? "" : config.basePath.replaceAll("/+$", "");
        return base + "/minimax/" + id;
    }

    /// `/pi/<id>` for this instance, mount-aware.
    private String nativeUrl(BrandInstance instance) {
        String base = config.basePath == null ? "" : config.basePath.replaceAll("/+$", "");
        return base + "/pi/" + instance.id();
    }

    /// Where the browser reaches a running instance: the panel's own mount —
    /// same origin, same certificate, same session gate as dsh. Path-routed
    /// clients (OpenCode) get the router shim injected there instead of an
    /// origin of their own.
    private String openUrl(Brand brand, BrandInstance instance, HttpServletRequest request) {
        return mountPath(config.basePath, brand, instance.id(), BrandRuntime.lockedSurvivor(brand));
    }

    /// The mount a browser should open for one instance.
    ///
    /// Normally the token mount `/i/<instanceId>/`. When the developer policy
    /// has switched the brand's fixed `/i/<brand>/` alias on **and** this
    /// instance is its survivor, that alias is the URL to hand out — otherwise
    /// the "open" button would keep sending people to the token path and the
    /// fixed route would only ever be reachable by typing it.
    ///
    /// Only the brands with a last-resort door ([Brand#supportsLastResort])
    /// can take the alias; every other brand always gets its token path.
    ///
    /// Studio is the exception: it is part of the panel now (its UI lives in
    /// the panel SPA at `/studio/<id>`), so its "open" hands out that client
    /// route instead of the `/i/<id>/` proxy surface. The proxy keeps serving
    /// `/i/<id>/api/*` — that is what the panel page talks to.
    ///
    /// Package-private and pure so both cases can be asserted without a
    /// running instance.
    static String mountPath(String basePath, Brand brand, String instanceId, @Nullable String lockedSurvivor) {
        // Browser-consumed URL: carries the mount base so a subpath-mounted
        // panel hands out /panel/i/<id>/ instead of a root path that 404s.
        if (brand == Brand.STUDIO) {
            return basePath + "/studio/" + instanceId;
        }
        if (brand.supportsLastResort() && lockedSurvivor != null && lockedSurvivor.equals(instanceId)) {
            return basePath + "/i/" + brand.id() + "/";
        }
        return basePath + "/i/" + instanceId + "/";
    }

    private static void writeStatus(HttpServletResponse response, BrandRuntime.Status status) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("state", status.state().name().toLowerCase(java.util.Locale.ROOT));
        if (status.error() != null) {
            body.addProperty("error", status.error());
        }
        Json.writePreservingNulls(response, body);
    }

    private static int boundedTail(HttpServletRequest request, int defaultTail, int maxTail) {
        String parameter = request.getParameter("tail");
        if (parameter == null) {
            return defaultTail;
        }
        try {
            return Math.min(maxTail, Math.max(1, Integer.parseInt(parameter.trim())));
        } catch (NumberFormatException ignored) {
            return defaultTail;
        }
    }

    private static String[] split(@Nullable String pathInfo) {
        if (pathInfo == null || pathInfo.isEmpty() || pathInfo.equals("/")) {
            return new String[0];
        }
        String trimmed = pathInfo.startsWith("/") ? pathInfo.substring(1) : pathInfo;
        return trimmed.split("/");
    }

    private static @Nullable JsonObject body(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        try {
            JsonObject object = JsonParser
                    .parseString(new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                    .getAsJsonObject();
            if (object.isJsonNull()) {
                throw new JsonParseException("not an object");
            }
            return object;
        } catch (JsonParseException | IllegalStateException e) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST, "request body must be a JSON object");
            return null;
        }
    }

    private static @Nullable String stringField(JsonObject object, String name) {
        return object.has(name) && object.get(name).isJsonPrimitive() ? object.get(name).getAsString() : null;
    }
}
