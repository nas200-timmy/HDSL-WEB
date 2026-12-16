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
package org.jackhuang.hmcl.dsh;

import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.platform.Executables;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// A Bun runtime the panel manages for itself, beside the Node.js runtimes.
///
/// Bun is **not** provisioned through the bootstrap chain: it is a build tool,
/// not a runtime every instance needs. The one caller today is the OpenCode
/// source build (`packages/app` is a Vite project, and the suite is built with
/// Bun). Keeping it under `runtimes/bun/<version>` means the Node.js page owns
/// its lifecycle: install, list, uninstall, and nothing else depends on it.
///
/// The install goes through `npm install bun@<version>` rather than the GitHub
/// release zip: npm already has the platform package npm's own resolution
/// picks, the operator's registry mirror applies, and the tarball is what the
/// source-build spike was verified against. Node.js is therefore a prerequisite
/// for installing Bun, which is acceptable because a machine that cannot run
/// `npm` cannot build the OpenCode frontend either.
@NotNullByDefault
public final class BunRuntimeManager {

    /// The Bun version the panel's OpenCode source build is verified against.
    ///
    /// `packageManager` in the OpenCode repository pins the same version; a
    /// mismatch is not fatal, but the build script's `bun install` is only
    /// tested on this one.
    public static final String PINNED = "1.4.4";

    /// Root of the managed Bun runtimes, beside the Node.js ones.
    public static final Path ROOT = DshPaths.RUNTIMES.resolve("bun");

    private BunRuntimeManager() {
    }

    /// One installed Bun runtime.
    ///
    /// @param version   the version without a leading `v`
    /// @param directory the runtime directory, whose `bin/` holds the executable
    public record BunRuntime(String version, Path directory) {

        /// The Bun executable, or `null` when this runtime is incomplete.
        public @Nullable Path executable() {
            for (String name : List.of("bun.exe", "bun")) {
                Path candidate = directory.resolve("bin").resolve(name);
                if (Files.isRegularFile(candidate)) {
                    return candidate;
                }
            }
            return null;
        }

        /// Whether the runtime directory holds a runnable executable.
        public boolean isUsable() {
            Path executable = executable();
            return executable != null && Files.isExecutable(executable);
        }
    }

    /// Lists the Bun runtimes installed under [#ROOT], newest first.
    ///
    /// @return the installed runtimes
    public static List<BunRuntime> listInstalled() {
        List<BunRuntime> runtimes = new ArrayList<>();
        if (!Files.isDirectory(ROOT)) {
            return runtimes;
        }
        try (Stream<Path> entries = Files.list(ROOT)) {
            for (Path directory : entries.filter(Files::isDirectory).toList()) {
                String name = directory.getFileName().toString();
                if (name.startsWith(".")) {
                    continue;
                }
                BunRuntime runtime = new BunRuntime(name, directory);
                if (runtime.isUsable()) {
                    runtimes.add(runtime);
                }
            }
        } catch (IOException e) {
            LOG.warning("Failed to enumerate installed Bun runtimes in " + ROOT, e);
        }
        runtimes.sort(Comparator.comparing(BunRuntime::version, DshVersionManager::compareVersions).reversed());
        return runtimes;
    }

    /// Finds an installed Bun runtime by version.
    ///
    /// @param version the version, with or without a leading `v`
    /// @return the runtime, or `null` when it is not installed
    public static @Nullable BunRuntime findInstalled(@Nullable String version) {
        if (version == null || version.isBlank()) {
            return null;
        }
        String normalized = normalize(version);
        for (BunRuntime runtime : listInstalled()) {
            if (runtime.version().equals(normalized)) {
                return runtime;
            }
        }
        return null;
    }

    /// The executable of an installed version, or `null`.
    ///
    /// @param version the version, with or without a leading `v`
    /// @return the executable
    public static @Nullable Path executable(@Nullable String version) {
        BunRuntime runtime = findInstalled(version);
        return runtime == null ? null : runtime.executable();
    }

    /// Installs one Bun version through npm.
    ///
    /// The install is staged: npm writes into `<ROOT>/.<version>.installing`,
    /// and only a runnable `bin/bun` is moved into place. An interrupted
    /// install therefore leaves no half-usable runtime behind.
    ///
    /// @param version the version to install, with or without a leading `v`
    /// @param stage   receives a short progress description, or `null`
    /// @return the installed runtime
    /// @throws DshException when npm is missing, exits non-zero, or produced no executable
    public static BunRuntime install(String version, @Nullable Consumer<String> stage) throws DshException {
        String normalized = normalize(version);
        BunRuntime existing = findInstalled(normalized);
        if (existing != null) {
            return existing;
        }

        Path target = ROOT.resolve(normalized);
        Path staging = ROOT.resolve("." + normalized + ".installing");
        Optional<DshNodeRuntime> managedNode = DshNodeRuntime.detectManaged();
        Optional<Path> npm = Executables.resolve("npm")
                .or(() -> managedNode.map(DshNodeRuntime::npm));
        if (npm.isEmpty()) {
            throw new DshException("npm was not found on PATH; install Node.js first"
                    + " (设置 → Node.js), then download Bun again");
        }

        try {
            Files.createDirectories(ROOT);
            FileUtils.deleteQuietly(staging);
            Files.createDirectories(staging);
            // npm's postinstall is third-party code: run it as the agent, not
            // as the panel. The panel only copies the resulting binary into a
            // tree it owns.
            Privileges.prepareAgentDirectory(staging, Privileges.AGENT_SHARED_DIRECTORY);
        } catch (IOException e) {
            throw new DshException("Failed to prepare " + staging, e);
        }

        try {
            stage(stage, "Downloading Bun " + normalized + " from npm");
            List<String> command = new ArrayList<>(Executables.startable(Privileges.asAgent(List.of(
                    npm.get().toString(),
                    "install",
                    "bun@" + normalized,
                    "--prefix", staging.toString(),
                    "--no-audit",
                    "--no-fund",
                    "--loglevel=error"))));
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            String registry = NpmRegistry.effective().registry();
            if (registry != null && !registry.isBlank()) {
                builder.environment().put("npm_config_registry", registry);
            }
            builder.environment().putIfAbsent("npm_config_cache", staging.resolve(".npm-cache").toString());
            if (managedNode.isPresent()) {
                builder.environment().putAll(managedNode.get().pathEnvironment());
            }
            BootstrapEnvironment.apply(builder, false);
            Process process = builder.start();
            int code = process.waitFor();
            if (code != 0) {
                throw new DshException("npm install bun@" + normalized + " exited with " + code);
            }

            stage(stage, "Installing Bun " + normalized);
            Path source = null;
            for (String name : List.of("bun.exe", "bun")) {
                Path candidate = staging.resolve("node_modules").resolve("bun").resolve("bin").resolve(name);
                if (Files.isRegularFile(candidate)) {
                    source = candidate;
                    break;
                }
            }
            if (source == null) {
                throw new DshException("npm finished but left no bun executable under "
                        + staging.resolve("node_modules/bun/bin"));
            }

            Path bin = target.resolve("bin");
            Files.createDirectories(bin);
            Path destination = bin.resolve(source.getFileName().toString());
            Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING);
            destination.toFile().setExecutable(true, false);

            Privileges.keepRootOwnedDirectory(ROOT);
            Privileges.keepRootExecutable(target);
            BunRuntime runtime = new BunRuntime(normalized, target);
            if (!runtime.isUsable()) {
                throw new DshException("Bun " + normalized + " was installed but " + destination
                        + " is not executable");
            }
            return runtime;
        } catch (IOException e) {
            throw new DshException("Failed to install Bun " + normalized + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DshException("Interrupted while installing Bun " + normalized, e);
        } finally {
            FileUtils.deleteQuietly(staging);
        }
    }

    /// Removes an installed Bun runtime.
    ///
    /// @param version the version to remove
    /// @throws DshException when the directory cannot be removed
    public static void uninstall(String version) throws DshException {
        BunRuntime runtime = findInstalled(version);
        if (runtime == null) {
            throw new DshException("Bun " + normalize(version) + " is not installed");
        }
        try {
            FileUtils.deleteDirectory(runtime.directory());
        } catch (IOException e) {
            throw new DshException("Failed to remove " + runtime.directory(), e);
        }
    }

    private static String normalize(String version) {
        String normalized = version.trim();
        if (normalized.startsWith("v") || normalized.startsWith("V")) {
            normalized = normalized.substring(1);
        }
        return normalized;
    }

    private static void stage(@Nullable Consumer<String> stage, String message) {
        if (stage != null) {
            stage.accept(message);
        }
    }
}
