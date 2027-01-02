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
package org.jackhuang.hmcl.web.minimax;

import org.jackhuang.hmcl.util.platform.Privileges;
import org.jackhuang.hmcl.web.brand.Brand;
import org.jackhuang.hmcl.web.brand.BrandInstaller;
import org.jackhuang.hmcl.web.brand.BrandInstance;
import org.jackhuang.hmcl.web.brand.BrandInstanceManager;
import org.jackhuang.hmcl.web.config.ServerConfig;
import org.jackhuang.hmcl.web.emergency.EmergencyStop;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Owns the `mcode app-server` child processes of MiniMax brand instances.
///
/// One instance has at most one live `app-server` process. Per-instance locks
/// serialize concurrent `start` calls from several browser tabs so a double
/// click never spawns two writers on the same `.minimax` SQLite store. Stopping
/// is idempotent and always closes stdin and terminates the process tree.
@NotNullByDefault
public final class MiniMaxAppServerManager {

    public static final String DEFAULT_REGION = "cn";
    private static final long IDLE_TIMEOUT_MS = 30 * 60 * 1000L;
    private static final String REGION_FILE_NAME = "minimax-web-region";

    public static final class MiniMaxException extends Exception {
        private final int status;

        public MiniMaxException(int status, String message) {
            super(message);
            this.status = status;
        }

        public MiniMaxException(int status, String message, Throwable cause) {
            super(message, cause);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    private final ServerConfig config;
    private final EmergencyStop emergency;
    private final BiConsumer<String, String> terminalCloser;
    private final Path brandRoot;
    private final BrandInstanceManager instanceManager;
    private final Map<String, MiniMaxServerProcess> servers = new ConcurrentHashMap<>();
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    private final ScheduledExecutorService reaper;
    private volatile boolean closed;

    public MiniMaxAppServerManager(ServerConfig config, EmergencyStop emergency,
                                   BiConsumer<String, String> terminalCloser) {
        this.config = config;
        this.emergency = emergency;
        this.terminalCloser = terminalCloser;
        this.brandRoot = config.dataDir.resolve("brands").resolve(Brand.MINIMAX.id());
        this.instanceManager = new BrandInstanceManager(Brand.MINIMAX, brandRoot.resolve("instances"));
        this.reaper = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "minimax-web-reaper");
            t.setDaemon(true);
            return t;
        });
        this.reaper.scheduleWithFixedDelay(this::reapIdle, 60, 60, TimeUnit.SECONDS);
        Runtime.getRuntime().addShutdownHook(new Thread(this::closeAll, "minimax-web-shutdown"));
    }

    private Object lockFor(String instanceId) {
        return locks.computeIfAbsent(instanceId, k -> new Object());
    }

    public @Nullable BrandInstance findInstance(String instanceId) {
        return instanceManager.find(instanceId);
    }

    public Path instanceRootPath(String instanceId) {
        return brandRoot.resolve("instances").resolve(instanceId);
    }

    /// The fixed `.minimax` runtime data directory of an instance (no process start side effect).
    public Path dataDirPath(String instanceId) throws MiniMaxException {
        BrandInstance instance = instanceManager.find(instanceId);
        if (instance == null) {
            throw new MiniMaxException(404, "实例不存在：" + instanceId);
        }
        return instanceManager.homeDirectory(instance).resolve(".minimax").toAbsolutePath().normalize();
    }

    public @Nullable MiniMaxServerProcess getRunning(String instanceId) {
        MiniMaxServerProcess server = servers.get(instanceId);
        if (server != null && !server.isRunning()) {
            servers.remove(instanceId, server);
            return null;
        }
        return server;
    }

    /// Starts (or reuses) the instance's `app-server` process. Starting the web
    /// runtime closes the PTY terminal first, matching the panel's non-coexistence
    /// rule for brands whose terminal and web mode share one state directory.
    public MiniMaxServerProcess ensureStarted(String instanceId, @Nullable String regionOverride)
            throws MiniMaxException {
        BrandInstance instance = instanceManager.find(instanceId);
        if (instance == null) {
            throw new MiniMaxException(404, "实例不存在：" + instanceId);
        }
        if (emergency.isEngaged()) {
            throw new MiniMaxException(503, "紧急停机中，无法启动 MiniMax 运行时");
        }
        String region = normalizeRegion(regionOverride != null && !regionOverride.isBlank()
                ? regionOverride
                : readSavedRegion(instanceId));

        synchronized (lockFor(instanceId)) {
            MiniMaxServerProcess existing = getRunning(instanceId);
            if (existing != null && existing.region().equals(region)) {
                existing.touch();
                return existing;
            }
            if (existing != null) {
                stopQuietly(instanceId);
            }
            if (closed) {
                throw new MiniMaxException(503, "面板正在关闭");
            }
            Path packageDir = BrandInstaller.packageDir(Brand.MINIMAX, brandRoot, instance.version());
            if (packageDir == null) {
                throw new MiniMaxException(400, "MiniMax Code 版本 " + instance.version()
                        + " 尚未安装完成，请先在实例列表完成安装");
            }
            terminalCloser.accept(Brand.MINIMAX.id(), instanceId);
            Path home = instanceManager.homeDirectory(instance);
            Path workspace = instanceManager.workspaceDirectory(instance);
            try {
                Files.createDirectories(home);
                Files.createDirectories(workspace);
                Privileges.prepareAgentDirectory(home, Privileges.AGENT_SHARED_DIRECTORY);
                Privileges.prepareAgentDirectory(workspace, Privileges.AGENT_SHARED_DIRECTORY);
                Path dataDir = home.resolve(".minimax").toAbsolutePath().normalize();
                Files.createDirectories(dataDir);
                // OAuth Core requires the auth subtree owned by child uid and 0700 dirs / 0600 files;
                // reconcile path-hashed record keys and hand auth/ to AGENT_UID without mode damage.
                Privileges.prepareAgentDirectory(dataDir, Privileges.AGENT_PRIVATE_DIRECTORY);
                MiniMaxAuthPersistence.prepare(dataDir);
                Privileges.handTreeToAgent(dataDir.resolve("auth"));
            } catch (IOException e) {
                LOG.warning("Could not prepare MiniMax instance dirs for " + instanceId + ": " + e.getMessage());
            }
            MiniMaxServerProcess launched;
            try {
                launched = MiniMaxServerProcess.launch(instanceId, packageDir, home, workspace, region);
            } catch (IOException e) {
                throw new MiniMaxException(500, e.getMessage(), e);
            }
            servers.put(instanceId, launched);
            saveRegion(instanceId, region);
            LOG.info("Started MiniMax app-server for instance " + instanceId
                    + " (version " + instance.version() + ", region " + region + ", pid "
                    + launched.pid() + ")");
            return launched;
        }
    }

    public void stop(String instanceId) throws MiniMaxException {
        if (instanceManager.find(instanceId) == null) {
            throw new MiniMaxException(404, "实例不存在：" + instanceId);
        }
        synchronized (lockFor(instanceId)) {
            stopQuietly(instanceId);
        }
    }

    /// Non-throwing, idempotent stop used by instance delete/version/TUI hooks.
    public void stopQuietly(String instanceId) {
        MiniMaxServerProcess server;
        synchronized (lockFor(instanceId)) {
            server = servers.remove(instanceId);
        }
        if (server != null) {
            try {
                server.close();
            } catch (RuntimeException e) {
                LOG.warning("Error stopping MiniMax app-server for " + instanceId + ": " + e.getMessage());
            }
        }
    }

    public Map<String, Object> status(String instanceId) throws MiniMaxException {
        BrandInstance instance = instanceManager.find(instanceId);
        if (instance == null) {
            throw new MiniMaxException(404, "实例不存在：" + instanceId);
        }
        MiniMaxServerProcess server = getRunning(instanceId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("running", server != null);
        out.put("ready", server != null);
        out.put("version", instance.version());
        out.put("workspace", instanceManager.workspaceDirectory(instance).toString());
        out.put("region", server != null ? server.region() : readSavedRegion(instanceId));
        if (server != null) {
            out.put("pid", server.pid());
            out.put("startedAt", server.startedAtMs());
            out.put("activeStreams", server.activeStreamCount());
        } else {
            out.put("pid", 0L);
            out.put("startedAt", 0L);
            out.put("activeStreams", 0);
        }
        return out;
    }

    public java.util.List<String> logs(String instanceId, int tail) {
        MiniMaxServerProcess server = getRunning(instanceId);
        return server == null ? java.util.List.of() : server.logTail(tail);
    }

    private Path regionFile(String instanceId) {
        return brandRoot.resolve("instances").resolve(instanceId).resolve(REGION_FILE_NAME);
    }

    private String readSavedRegion(String instanceId) {
        try {
            Path file = regionFile(instanceId);
            if (Files.isRegularFile(file)) {
                String text = Files.readString(file, StandardCharsets.UTF_8).trim();
                if ("global".equals(text) || "cn".equals(text)) {
                    return text;
                }
            }
        } catch (IOException ignored) {
            // Fall back to default region.
        }
        return DEFAULT_REGION;
    }

    private void saveRegion(String instanceId, String region) {
        try {
            Path file = regionFile(instanceId);
            Files.writeString(file, region, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException e) {
            LOG.warning("Could not save MiniMax region for " + instanceId + ": " + e.getMessage());
        }
    }

    public static String normalizeRegion(@Nullable String region) {
        return "global".equalsIgnoreCase(region) ? "global" : DEFAULT_REGION;
    }

    private void reapIdle() {
        if (closed) {
            return;
        }
        long now = System.currentTimeMillis();
        for (Map.Entry<String, MiniMaxServerProcess> entry : servers.entrySet()) {
            MiniMaxServerProcess server = entry.getValue();
            if (!server.isRunning()) {
                servers.remove(entry.getKey(), server);
                continue;
            }
            if (server.activeStreamCount() == 0
                    && now - server.lastActivityMs() > IDLE_TIMEOUT_MS) {
                LOG.info("Stopping idle MiniMax app-server for instance " + entry.getKey());
                stopQuietly(entry.getKey());
            }
        }
    }

    public void stopAllRunning() {
        for (String id : new java.util.ArrayList<>(servers.keySet())) {
            stopQuietly(id);
        }
    }

    public void closeAll() {
        closed = true;
        reaper.shutdownNow();
        for (String id : servers.keySet()) {
            stopQuietly(id);
        }
    }
}
