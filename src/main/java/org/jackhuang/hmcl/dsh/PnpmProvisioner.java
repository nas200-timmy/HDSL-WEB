/*
 * HDSL
 * Copyright (C) 2026  HDSL contributors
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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.jackhuang.hmcl.util.ProcessTree;
import org.jackhuang.hmcl.util.logging.Logger;
import org.jackhuang.hmcl.util.platform.Executables;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/// Installs a panel-private pnpm when the chosen Node's pnpm is absent or too old.
///
/// Distribution Node packages (notably Alpine's `nodejs` + `pnpm` 9.x) carry a
/// pnpm below DeepSeek Harness's floor of 10.9, while the system Node itself is
/// perfectly usable — on musl it is the *only* Node available. Rather than
/// failing the install or running `npm install -g` over the operator's system
/// directories, this installs the pinned pnpm into
/// `<data>/toolchains/pnpm/<version>/` with that runtime's own `npm`, and hands
/// back a descriptor pointing at it. Works identically on glibc and musl.
@NotNullByDefault
public final class PnpmProvisioner {

    private static final Logger LOG = Logger.LOG;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /// The pnpm release provisioned for runtimes whose own pnpm is missing or old.
    public static final String VERSION = "11.28.2";

    private static final Object LOCK = new Object();
    private static final Duration INSTALL_TIMEOUT = Duration.ofMinutes(5);

    private PnpmProvisioner() {
    }

    /// What `pnpm.json` records beside the installed package.
    public static final class Record {
        public String version = VERSION;
        public String node = "";
        public String registry = "";
        public String installedAt = "";
    }

    public static Path root() {
        return BootstrapRuntimeManager.toolchainsRoot().resolve("pnpm");
    }

    /// The provisioned pnpm executable, or `null` when not installed yet.
    public static @Nullable Path installedBinary() {
        return installedBinary(root());
    }

    private static @Nullable Path installedBinary(Path root) {
        Path binary = binaryIn(root.resolve(VERSION));
        return Files.isRegularFile(binary) ? binary : null;
    }

    /// Returns a runtime whose pnpm satisfies [DshNodeRuntime#MINIMUM_PNPM].
    ///
    /// A runtime that already has a new enough pnpm, or has no usable npm to
    /// install one with, is returned unchanged. Installation failures throw
    /// [DshException] naming the reason rather than silently leaving the old pnpm.
    public static DshNodeRuntime ensure(DshNodeRuntime runtime) throws DshException {
        return ensure(runtime, null);
    }

    public static DshNodeRuntime ensure(DshNodeRuntime runtime, @Nullable Consumer<String> onStage)
            throws DshException {
        return ensure(runtime, root(), onStage);
    }

    static DshNodeRuntime ensure(DshNodeRuntime runtime, Path root, @Nullable Consumer<String> onStage)
            throws DshException {
        if (runtime == null || !runtime.isNodeSupported() || !runtime.canInstall()) {
            return runtime;
        }
        if (runtime.canManagePlugins() && isUsablePnpmVersion(runtime.pnpmVersion())) {
            return runtime;
        }
        java.util.Map<String, String> probeEnv = new java.util.HashMap<>();
        probeEnv.put("PATH", runtime.node().getParent() + java.io.File.pathSeparator
                + String.valueOf(System.getenv("PATH")));
        BootstrapEnvironment.apply(probeEnv);
        Privileges.prepareRootInstallerEnvironment(probeEnv);
        Path binary = installedBinary(root);
        String probed = binary == null ? null : probeVersionRetrying(binary, probeEnv);
        if (!isUsablePnpmVersion(probed)) {
            synchronized (LOCK) {
                binary = installedBinary(root);
                probed = binary == null ? null : probeVersionRetrying(binary, probeEnv);
                if (!isUsablePnpmVersion(probed)) {
                    binary = install(runtime, root, onStage);
                    probed = probeVersionRetrying(binary, probeEnv);
                }
            }
        }
        if (binary == null || !isUsablePnpmVersion(probed)) {
            throw new DshException("panel-private pnpm " + VERSION + " did not become usable"
                    + (probed == null ? "（版本探测无有效输出）" : "（探测到 " + probed + "）"));
        }
        return new DshNodeRuntime(runtime.node(), runtime.nodeVersion(), runtime.npm(),
                runtime.npmVersion(), binary, probed);
    }

    static boolean isUsablePnpmVersion(@Nullable String version) {
        return version != null && !version.isBlank() && !DshVersionManager.isPnpmTooOld(version);
    }

    /// Process spawn / stdout read on a loaded host can fail transiently; a
    /// single null probe must not trigger a redundant install or slip a null
    /// version past `isPnpmTooOld(null) == false`.
    private static @Nullable String probeVersionRetrying(Path binary, java.util.Map<String, String> env)
            throws DshException {
        for (int attempt = 1; attempt <= 3; attempt++) {
            String probed = DshNodeRuntime.versionOf(binary, env);
            if (probed != null) return probed;
            if (attempt < 3) {
                try {
                    // 若在 ensure() 的 synchronized (LOCK) 内被调用，wait 会在睡眠期间释放
                    // 监视器锁让其他安装/探测线程进入，醒来后再自动重新获取锁。
                    synchronized (LOCK) {
                        LOCK.wait(150L * attempt);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new DshException("pnpm version probe was interrupted", e);
                }
            }
        }
        return null;
    }

    private static Path install(DshNodeRuntime runtime, Path root, @Nullable Consumer<String> onStage)
            throws DshException {
        Path npm = runtime.npm();
        Path target = root.resolve(VERSION);
        Path staging = root.resolve("." + VERSION + ".installing-" + UUID.randomUUID());
        String registry = NpmRegistry.effective().registry();
        stage(onStage, "System pnpm " + (runtime.pnpmVersion() == null ? "missing" : runtime.pnpmVersion())
                + " is below " + DshNodeRuntime.MINIMUM_PNPM
                + "; installing pnpm " + VERSION + " into " + target);
        Privileges.keepRootOwnedDirectory(root);
        try {
            Files.createDirectories(staging);
            Privileges.keepRootOwnedDirectory(staging);
            List<String> command = List.of(npm.toString(), "install", "--prefix", staging.toString(),
                    "pnpm@" + VERSION, "--registry=" + registry, "--no-audit", "--no-fund");
            ProcessBuilder builder = new ProcessBuilder(Executables.startable(command))
                    .redirectErrorStream(true);
            builder.environment().put("PATH", runtime.node().getParent()
                    + java.io.File.pathSeparator
                    + builder.environment().getOrDefault("PATH", ""));
            builder.environment().put("npm_config_registry", registry);
            BootstrapEnvironment.apply(builder);
            Privileges.prepareRootInstallerEnvironment(builder.environment());
            Process process = builder.start();
            try (var reader = process.inputReader()) {
                String line;
                while ((line = reader.readLine()) != null) {
                    stage(onStage, line);
                }
            }
            if (!process.waitFor(INSTALL_TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
                ProcessTree.terminate(process, 2);
                throw new DshException("timed out installing pnpm " + VERSION);
            }
            if (process.exitValue() != 0) {
                throw new DshException("npm exited with " + process.exitValue()
                        + " while installing pnpm " + VERSION + " into " + staging);
            }
            Path stagedBinary = binaryIn(staging);
            if (!Files.isRegularFile(stagedBinary)) {
                throw new DshException("npm finished without producing " + stagedBinary);
            }
            Record record = new Record();
            record.node = runtime.node().toString();
            record.registry = registry;
            record.installedAt = Instant.now().toString();
            BootstrapRuntimeManager.writeJson(staging.resolve("pnpm.json"), GSON.toJson(record));
            Privileges.keepRootExecutable(staging);
            BootstrapRuntimeManager.deleteTree(target);
            try {
                Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(staging, target);
            }
            BootstrapTrace.installed("pnpm", VERSION, registry, "npm-lock", target);
            return binaryIn(target);
        } catch (IOException e) {
            throw new DshException("Failed to provision pnpm " + VERSION + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DshException("pnpm provisioning was interrupted", e);
        } finally {
            BootstrapRuntimeManager.deleteTree(staging);
        }
    }

    private static Path binaryIn(Path directory) {
        return directory.resolve("node_modules/.bin")
                .resolve(OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS ? "pnpm.cmd" : "pnpm");
    }

    private static void stage(@Nullable Consumer<String> onStage, String message) {
        LOG.info("pnpm: " + message);
        if (onStage != null) {
            onStage.accept(message);
        }
    }
}
