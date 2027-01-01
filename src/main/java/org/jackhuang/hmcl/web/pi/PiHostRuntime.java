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

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jackhuang.hmcl.dsh.BootstrapEnvironment;
import org.jackhuang.hmcl.dsh.DshNodeRuntime;
import org.jackhuang.hmcl.dsh.NpmRegistry;
import org.jackhuang.hmcl.util.logging.Logger;
import org.jackhuang.hmcl.util.platform.Executables;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/// Unpacks the bundled pi-desktop Agent Host (`/pi-web/host/` in the jar) into
/// the data directory and materialises a per-instance launch directory with a
/// complete `@earendil-works/*` module set.
///
/// Two installation realities are handled here:
///
/// - **pnpm isolation**: a Pi release's top-level `node_modules/@earendil-works`
///   only holds `pi-coding-agent`; `pi-ai`, `pi-mcp` and siblings live in
///   `.pnpm/node_modules/@earendil-works` (or `.pnpm/@earendil-works+*`).
///   `node_modules` in the launch directory is therefore a real directory of
///   per-package links, never a single link to the release's `node_modules`.
/// - **SDK version skew**: pi-desktop v0.8.0 requires the pinned Pi SDK (e.g.
///   1.10.0). When an existing release still carries an older SDK (1.4.0), the
///   panel installs the pinned SDK once into a shared `host-sdk/<version>`
///   cache instead of failing on missing exports or forcing a release reinstall.
@NotNullByDefault
final class PiHostRuntime {

    private static final String RESOURCE_ROOT = "/pi-web/host/";
    private static final String AGEGR_RESOURCE_ROOT = "/pi-web/agegr-host/";
    private static final String DEFAULT_SDK_VERSION = "1.10.0";
    private static final Object SDK_INSTALL_LOCK = new Object();

    private PiHostRuntime() {
    }

    /// Unpacks the agegr/pi-web host (`/pi-web/agegr-host/`) into a per-instance
    /// launch directory with a complete `@earendil-works/*` module set, reusing
    /// the shared pinned SDK cache when the release's SDK is older than agegr's.
    static Path materializeAgegr(Path dataDir, Path home, Path packageDir) throws IOException {
        JsonObject manifest = readManifest(AGEGR_RESOURCE_ROOT);
        JsonArray files = manifest.getAsJsonArray("files");
        String revision = manifest.has("revision") && manifest.get("revision").isJsonPrimitive()
                ? manifest.get("revision").getAsString()
                : Integer.toHexString(files.toString().hashCode());
        String requiredSdk = manifest.has("piVersion") && manifest.get("piVersion").isJsonPrimitive()
                ? manifest.get("piVersion").getAsString() : "1.12.0";

        Path shared = dataDir.resolve("brands").resolve("pi-web").resolve("agegr-host").resolve(safe(revision));
        if (!Files.isRegularFile(shared.resolve(".complete"))) {
            unpack(shared, files, AGEGR_RESOURCE_ROOT);
        }

        Path launchDir = home.resolve(".hdsl-pi").resolve("agegr-host");
        requireNotSymlink(home.resolve(".hdsl-pi"));
        requireNotSymlink(launchDir);
        Privileges.prepareAgentDirectory(home.resolve(".hdsl-pi"), Privileges.AGENT_SHARED_DIRECTORY);
        Privileges.prepareAgentDirectory(launchDir, Privileges.AGENT_SHARED_DIRECTORY);
        Path revisionFile = launchDir.resolve(".revision");
        String existingRevision = Files.isRegularFile(revisionFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                ? Files.readString(revisionFile, StandardCharsets.UTF_8).trim() : "";
        if (!revision.equals(existingRevision) || !Files.isRegularFile(launchDir.resolve("pi-agegr-host.mjs"), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            for (JsonElement element : files) {
                String name = safe(element.getAsString());
                if (!name.endsWith(".mjs")) {
                    continue;
                }
                Path dest = launchDir.resolve(name);
                Files.deleteIfExists(dest);
                Files.copy(shared.resolve(name), dest);
                Privileges.handToAgent(dest, Privileges.AGENT_SHARED_FILE);
            }
            writeRevisionAtomic(revisionFile, revision + "\n");
        }

        String installed = readSdkVersion(packageDir.resolve("node_modules"));
        Path sdkRoot = packageDir;
        if (!requiredSdk.equals(installed)) {
            Path cache = dataDir.resolve("brands").resolve("pi-web").resolve("host-sdk").resolve(safe(requiredSdk));
            synchronized (SDK_INSTALL_LOCK) {
                if (!requiredSdk.equals(readSdkVersion(cache.resolve("node_modules")))) {
                    installSharedSdk(dataDir, cache, requiredSdk);
                }
            }
            sdkRoot = cache;
        }
        linkNodeModules(sdkRoot, launchDir, requiredSdk);

        Path entry = launchDir.resolve("pi-agegr-host.mjs");
        if (!Files.isRegularFile(entry)) {
            throw new IOException("agegr Pi host entry is missing at " + entry);
        }
        return entry;
    }

    static Path materialize(Path dataDir, Path home, Path packageDir) throws IOException {
        JsonObject manifest = readManifest(RESOURCE_ROOT);
        JsonArray files = manifest.getAsJsonArray("files");
        String revision = manifest.has("revision") && manifest.get("revision").isJsonPrimitive()
                ? manifest.get("revision").getAsString()
                : Integer.toHexString(files.toString().hashCode());
        String requiredSdk = manifest.has("piVersion") && manifest.get("piVersion").isJsonPrimitive()
                ? manifest.get("piVersion").getAsString()
                : DEFAULT_SDK_VERSION;

        Path shared = dataDir.resolve("brands").resolve("pi-web").resolve("host").resolve(safe(revision));
        if (!Files.isRegularFile(shared.resolve(".complete"))) {
            unpack(shared, files, RESOURCE_ROOT);
        }

        Path launchDir = home.resolve(".hdsl-pi").resolve("host");
        requireNotSymlink(home.resolve(".hdsl-pi"));
        requireNotSymlink(launchDir);
        Privileges.prepareAgentDirectory(home.resolve(".hdsl-pi"), Privileges.AGENT_SHARED_DIRECTORY);
        Privileges.prepareAgentDirectory(launchDir, Privileges.AGENT_SHARED_DIRECTORY);
        // Copy (not symlink) the .mjs files: Node resolves realpath() on the entry
        // and its chunks, and would otherwise look for node_modules next to the
        // shared cache instead of the launch directory's own node_modules.
        Path revisionFile = launchDir.resolve(".revision");
        String existingRevision = Files.isRegularFile(revisionFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                ? Files.readString(revisionFile, StandardCharsets.UTF_8).trim() : "";
        if (!revision.equals(existingRevision) || !Files.isRegularFile(launchDir.resolve("pi-host.mjs"), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            for (JsonElement element : files) {
                String name = safe(element.getAsString());
                if (!name.endsWith(".mjs")) {
                    continue;
                }
                Path dest = launchDir.resolve(name);
                Files.deleteIfExists(dest);
                Files.copy(shared.resolve(name), dest);
                Privileges.handToAgent(dest, Privileges.AGENT_SHARED_FILE);
            }
            writeRevisionAtomic(revisionFile, revision + "\n");
        }

        Path sdkRoot = resolveSdkRoot(dataDir, packageDir, requiredSdk);
        linkNodeModules(sdkRoot, launchDir, requiredSdk);

        Path entry = launchDir.resolve("pi-host.mjs");
        if (!Files.isRegularFile(entry)) {
            throw new IOException("Pi Agent Host entry is missing at " + entry);
        }
        return entry;
    }

    private static Path resolveSdkRoot(Path dataDir, Path packageDir, String requiredSdk) throws IOException {
        String installed = readSdkVersion(packageDir.resolve("node_modules"));
        if (requiredSdk.equals(installed)) {
            return packageDir;
        }
        Logger.LOG.info("Pi host: release SDK is " + (installed == null ? "missing" : installed)
                + ", using shared Pi SDK " + requiredSdk + " for the desktop frontend");
        Path cache = dataDir.resolve("brands").resolve("pi-web").resolve("host-sdk").resolve(safe(requiredSdk));
        synchronized (SDK_INSTALL_LOCK) {
            if (requiredSdk.equals(readSdkVersion(cache.resolve("node_modules")))) {
                return cache;
            }
            installSharedSdk(dataDir, cache, requiredSdk);
        }
        if (!requiredSdk.equals(readSdkVersion(cache.resolve("node_modules")))) {
            throw new IOException("shared Pi SDK " + requiredSdk + " did not install correctly into " + cache);
        }
        return cache;
    }

    private static void installSharedSdk(Path dataDir, Path target, String sdkVersion) throws IOException {
        DshNodeRuntime runtime = DshNodeRuntime.detectWithPnpm().orElseThrow(() -> new IOException(
                "Pi " + sdkVersion + " is required by the new frontend, and neither Node.js with pnpm "
                        + "nor a panel-managed Node runtime was found; upgrade the Pi release or install Node.js"));
        if (!runtime.canManagePlugins()) {
            throw new IOException(runtime.pnpmMissing("installing the Pi Agent Host SDK").getMessage());
        }
        try {
            Files.createDirectories(target);
            Privileges.prepareAgentDirectory(target.getParent(), Privileges.AGENT_SHARED_DIRECTORY);
            Privileges.prepareAgentDirectory(target, Privileges.AGENT_SHARED_DIRECTORY);
            Path manifest = target.resolve("package.json");
            if (!Files.exists(manifest)) {
                Files.writeString(manifest,
                        "{\"name\":\"hdsl-pi-host-sdk\",\"private\":true}\n", StandardCharsets.UTF_8);
            }
            Privileges.handWrittenFile(manifest, dataDir);
        } catch (IOException e) {
            throw new IOException("could not prepare " + target + ": " + e.getMessage(), e);
        }

        String pnpm = Executables.startable(List.of(runtime.pnpm().toString())).get(0);
        List<String> command = new ArrayList<>(List.of(pnpm, "add", "--dir", target.toString()));
        for (String pkg : List.of("@earendil-works/pi-coding-agent", "@earendil-works/pi-ai", "@earendil-works/pi-mcp")) {
            command.add(pkg + "@" + sdkVersion);
        }
        command.add("--reporter=append-only");
        command.add("--registry=" + NpmRegistry.effective().registry());
        command.add("--config.dangerously-allow-all-builds=true");
        if (OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS) {
            command.add("--config.node-linker=hoisted");
        }

        Path logDir = dataDir.resolve("brands").resolve("pi-web").resolve("logs");
        Files.createDirectories(logDir);
        Path log = logDir.resolve("host-sdk-install.log");
        Logger.LOG.info("Installing shared Pi Agent Host SDK " + sdkVersion + " into " + target);
        Map<String, String> env = new java.util.HashMap<>(System.getenv());
        env.putAll(runtime.pathEnvironment());
        BootstrapEnvironment.apply(env, false);

        ProcessBuilder builder = new ProcessBuilder(Privileges.asAgent(command))
                .directory(target.toFile())
                .redirectErrorStream(true);
        builder.environment().putAll(env);
        Process process = builder.start();
        StringBuilder tail = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
             var writer = Files.newBufferedWriter(log, StandardCharsets.UTF_8,
                     java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)) {
            String line;
            while ((line = reader.readLine()) != null) {
                writer.write(line);
                writer.newLine();
                writer.flush();
                if (tail.length() < 1500) {
                    tail.append(line).append('\n');
                }
            }
        }
        boolean finished;
        try {
            finished = process.waitFor(10, TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("interrupted while installing the Pi Agent Host SDK", e);
        }
        if (!finished || process.exitValue() != 0) {
            if (!finished) {
                process.destroyForcibly();
            }
            throw new IOException("failed to install Pi SDK " + sdkVersion + " (see " + log + "): " + tail);
        }
    }

    private static void requireNotSymlink(Path path) throws IOException {
        if (Files.isSymbolicLink(path)) {
            throw new IOException("refusing to materialize Pi host through symbolic link: " + path);
        }
    }

    /// Writes via a fresh temp file + atomic rename so an agent-planted `.revision`
    /// symlink is replaced as a directory entry and never followed for writing.
    private static void writeRevisionAtomic(Path revisionFile, String content) throws IOException {
        Path tmp = Files.createTempFile(revisionFile.getParent(), ".revision-", ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            Privileges.handToAgent(tmp, Privileges.AGENT_SHARED_FILE);
            try {
                Files.move(tmp, revisionFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, revisionFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void linkNodeModules(Path sdkRoot, Path launchDir, String requiredSdk) throws IOException {
        Path releaseModules = sdkRoot.resolve("node_modules");
        Path modules = launchDir.resolve("node_modules");
        // Older builds linked node_modules itself; replace that symlink with a
        // real directory so pnpm's non-hoisted siblings can be linked alongside.
        if (Files.isSymbolicLink(modules)) {
            Files.delete(modules);
        }
        Files.createDirectories(modules);
        Privileges.handToAgent(modules, Privileges.AGENT_SHARED_DIRECTORY);

        Map<String, Path> scoped = new LinkedHashMap<>();
        Path pnpmStore = releaseModules.resolve(".pnpm");
        if (Files.isDirectory(pnpmStore)) {
            try (var entries = Files.list(pnpmStore)) {
                for (Path entry : entries.toList()) {
                    String name = entry.getFileName().toString();
                    if (!name.startsWith("@earendil-works+")) {
                        continue;
                    }
                    String rest = name.substring("@earendil-works+".length());
                    String pkg = rest.split("@", 2)[0];
                    String version = rest.contains("@") ? rest.substring(rest.indexOf('@') + 1).split("_", 2)[0] : "";
                    Path candidate = entry.resolve("node_modules/@earendil-works").resolve(pkg);
                    if (Files.isDirectory(candidate) && (requiredSdk.equals(version)
                            || !scoped.containsKey(pkg))) {
                        scoped.put(pkg, candidate);
                    }
                }
            }
        }
        collectScope(releaseModules.resolve(".pnpm/node_modules/@earendil-works"), scoped);
        collectScope(releaseModules.resolve("@earendil-works"), scoped);

        Path scopeDir = modules.resolve("@earendil-works");
        if (Files.isSymbolicLink(scopeDir)) {
            Files.delete(scopeDir);
        }
        Files.createDirectories(scopeDir);
        Privileges.handToAgent(scopeDir, Privileges.AGENT_SHARED_DIRECTORY);
        for (Map.Entry<String, Path> item : scoped.entrySet()) {
            linkOrReplace(scopeDir.resolve(item.getKey()), item.getValue());
        }

        try (var entries = Files.list(releaseModules)) {
            for (Path entry : entries.toList()) {
                String name = entry.getFileName().toString();
                if (name.startsWith(".") || name.startsWith("@earendil-works") || name.endsWith(".json")) {
                    continue;
                }
                linkOrReplace(modules.resolve(name), entry);
            }
        }
        if (!Files.isRegularFile(scopeDir.resolve("pi-coding-agent/package.json"))) {
            throw new IOException("Pi SDK (" + BrandHolder.SDK + ") is missing under " + releaseModules);
        }
    }

    private static void collectScope(Path directory, Map<String, Path> into) throws IOException {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (var entries = Files.list(directory)) {
            for (Path entry : entries.toList()) {
                String name = entry.getFileName().toString();
                if (!name.startsWith(".") && Files.isDirectory(entry)) {
                    into.put(name, entry);
                }
            }
        }
    }

    private static void linkOrReplace(Path link, Path target) throws IOException {
        if (Files.isSymbolicLink(link)) {
            try {
                if (Files.readSymbolicLink(link).equals(target)) {
                    return;
                }
            } catch (IOException ignored) {
            }
            Files.delete(link);
        } else if (Files.exists(link)) {
            if (Files.isDirectory(link) && !Files.isSymbolicLink(link)) {
                deleteTree(link);
            } else {
                Files.delete(link);
            }
        }
        try {
            Files.createSymbolicLink(link, target);
            return;
        } catch (IOException | UnsupportedOperationException symlinkFailed) {
            if (OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS && Files.isDirectory(target)) {
                try {
                    Process mklink = new ProcessBuilder("cmd", "/c", "mklink", "/J",
                            link.toString(), target.toString()).redirectErrorStream(true).start();
                    if (mklink.waitFor(10, TimeUnit.SECONDS) && mklink.exitValue() == 0 && Files.isDirectory(link)) {
                        return;
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (IOException ignored) {
                    // Fall through to the copy below.
                }
            }
            if (Files.isDirectory(target)) {
                copyTree(target, link);
            } else {
                Files.copy(target, link, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private static @Nullable String readSdkVersion(Path nodeModules) {
        Path manifest = nodeModules.resolve("@earendil-works/pi-coding-agent/package.json");
        try {
            if (!Files.isRegularFile(manifest)) {
                return null;
            }
            JsonElement parsed = JsonParser.parseString(Files.readString(manifest, StandardCharsets.UTF_8));
            if (parsed.isJsonObject() && parsed.getAsJsonObject().has("version")) {
                return parsed.getAsJsonObject().get("version").getAsString();
            }
        } catch (IOException | RuntimeException e) {
            Logger.LOG.warning("Could not read Pi SDK version at " + manifest, e);
        }
        return null;
    }

    private static JsonObject readManifest(String resourceRoot) throws IOException {
        try (InputStream in = PiHostRuntime.class.getResourceAsStream(resourceRoot + "manifest.json")) {
            if (in == null) {
                throw new IOException("this panel jar does not bundle the Pi Agent Host (/pi-web/host)");
            }
            JsonElement parsed = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            if (!parsed.isJsonObject() || !parsed.getAsJsonObject().has("files")) {
                throw new IOException("invalid Pi Agent Host manifest");
            }
            return parsed.getAsJsonObject();
        }
    }

    private static void unpack(Path target, JsonArray files, String resourceRoot) throws IOException {
        Path staging = target.resolveSibling(target.getFileName() + ".tmp-" + ProcessHandle.current().pid());
        try {
            for (JsonElement element : files) {
                String name = safe(element.getAsString());
                try (InputStream in = PiHostRuntime.class.getResourceAsStream(resourceRoot + name)) {
                    if (in == null) {
                        throw new IOException("missing jar resource " + resourceRoot + name);
                    }
                    Path dest = staging.resolve(name);
                    Files.createDirectories(dest.getParent());
                    Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            Files.writeString(staging.resolve(".complete"), "ok\n", StandardCharsets.UTF_8);
            Files.createDirectories(target.getParent());
            try {
                Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicOrNonEmpty) {
                if (!Files.isRegularFile(target.resolve(".complete"))) {
                    deleteTree(target);
                    try {
                        Files.move(staging, target);
                    } catch (IOException moveFailed) {
                        if (!Files.isRegularFile(target.resolve(".complete"))) {
                            throw moveFailed;
                        }
                    }
                }
            }
        } finally {
            deleteTree(staging);
        }
    }

    private static String safe(String name) throws IOException {
        if (name.isBlank() || name.contains("/") || name.contains("\\") || name.contains("..")) {
            throw new IOException("unsafe Pi host file name: " + name);
        }
        return name;
    }

    private static void copyTree(Path source, Path target) throws IOException {
        try (var walk = Files.walk(source)) {
            for (Path item : walk.toList()) {
                Path dest = target.resolve(source.relativize(item).toString());
                if (Files.isDirectory(item)) {
                    Files.createDirectories(dest);
                } else if (Files.isRegularFile(item)) {
                    Files.createDirectories(dest.getParent());
                    Files.copy(item, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            for (Path item : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(item);
            }
        }
    }

    private static final class BrandHolder {
        static final String SDK = org.jackhuang.hmcl.web.brand.Brand.PI_SDK_PACKAGE;
    }
}
