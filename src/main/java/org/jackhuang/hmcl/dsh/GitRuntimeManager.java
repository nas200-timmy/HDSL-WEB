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
import org.jackhuang.hmcl.util.logging.Logger;
import org.jackhuang.hmcl.util.platform.Architecture;
import org.jackhuang.hmcl.util.platform.Executables;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/// A native `git` for child processes on hosts that have none.
///
/// Panel-internal git calls already run in-process through [GitService]; this
/// bundle is for what the panel spawns: an agent terminal running `git clone`,
/// `node-gyp` fetching a git dependency, or `pnpm install github:...`.
///
/// - **Windows x64**: pinned MinGit zip, published with `cmd/` on `PATH`.
/// - **Linux x64**: Debian 11 `git` (`lib/git-core`) plus its pinned shared
///   libraries under `lib/`, behind a `bin/git` wrapper that sets
///   `LD_LIBRARY_PATH`, `GIT_EXEC_PATH` and `GIT_TEMPLATE_DIR`.
///
/// [BootstrapEnvironment] only prepends this directory when the host's own
/// `PATH` has no `git`, so an operator's credential helpers and git config are
/// never shadowed.
@NotNullByDefault
public final class GitRuntimeManager {

    private static final Logger LOG = Logger.LOG;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    static final String RECORD = "git.json";
    static final String POINTER = "current.json";

    /// What `git.json` records.
    public static final class GitRecord {
        public int schema = 1;
        public String version = "";
        public String os = "";
        public String arch = "";
        public String installedAt = "";
        public List<BootstrapRuntimeManager.ArtifactRecord> artifacts = List.of();
    }

    /// An installed native git bundle.
    public record Installed(String version, Path directory, Path binDir, GitRecord record) {
    }

    private final Path root;
    private final BootstrapCatalog.Catalog catalog;
    private final BootstrapRuntimeManager.ArtifactSource source;
    private final Object lock = new Object();

    public GitRuntimeManager(Path root, BootstrapCatalog.Catalog catalog,
                             BootstrapRuntimeManager.ArtifactSource source) {
        this.root = root.toAbsolutePath().normalize();
        this.catalog = catalog;
        this.source = source;
    }

    public GitRuntimeManager(Path root, BootstrapCatalog.Catalog catalog) {
        this(root, catalog, new BootstrapRuntimeManager.HttpSource());
    }

    public static Path defaultRoot() {
        return BootstrapRuntimeManager.toolchainsRoot().resolve("git");
    }

    private static final Object DEFAULT_LOCK = new Object();
    private static volatile @Nullable GitRuntimeManager defaultManager;

    /// The shared manager. Reused rather than re-created per child process:
    /// each instance owns a [org.jackhuang.hmcl.util.io.DownloadSourcePicker],
    /// whose `HttpClient` starts selector threads holding `eventpoll`/`eventfd`.
    private static GitRuntimeManager defaultManager() {
        GitRuntimeManager manager = defaultManager;
        if (manager == null) {
            synchronized (DEFAULT_LOCK) {
                manager = defaultManager;
                if (manager == null) {
                    manager = new GitRuntimeManager(defaultRoot(), BootstrapCatalog.current());
                    defaultManager = manager;
                }
            }
        }
        return manager;
    }

    /// The version directory name for this host.
    public static String versionForHost() {
        if (OperatingSystem.CURRENT_OS == OperatingSystem.LINUX && PythonRuntimeManager.isMusl()) {
            return "git-musl-" + hostArch();
        }
        BootstrapCatalog.Git git = BootstrapCatalog.current().git();
        if (git == null) {
            return "git-unavailable";
        }
        if (OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS) {
            return "mingit-" + git.version();
        }
        return "git-" + (git.linux() == null ? git.version() : git.linux().version())
                + "-" + hostArch();
    }

    /// Whether this platform has a pinned native git bundle.
    public static boolean portableAvailable() {
        BootstrapCatalog.Git git = BootstrapCatalog.current().git();
        if (git == null) {
            return false;
        }
        if (OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS) {
            return git.windows() != null && Architecture.CURRENT_ARCH == Architecture.X86_64;
        }
        if (OperatingSystem.CURRENT_OS == OperatingSystem.LINUX) {
            if (PythonRuntimeManager.isMusl()) {
                return muslGitSupported();
            }
            return git.linux() != null && !git.linux().artifacts(hostArch()).isEmpty();
        }
        return false;
    }

    /// The active bundle, or `null`.
    public @Nullable Installed current() {
        String version = BootstrapRuntimeManager.pointer(root);
        if (version != null) {
            Installed installed = read(BootstrapRuntimeManager.safeChild(root, version), version);
            if (installed != null) {
                return installed;
            }
        }
        if (!Files.isDirectory(root)) {
            return null;
        }
        try (var entries = Files.list(root)) {
            return entries.filter(Files::isDirectory)
                    .filter(path -> !path.getFileName().toString().startsWith("."))
                    .sorted(Comparator.comparing((Path path) -> path.getFileName().toString(),
                            BootstrapRuntimeManager.versionOrder()).reversed())
                    .map(path -> read(path, path.getFileName().toString()))
                    .filter(java.util.Objects::nonNull)
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    /// Installs the pinned bundle if absent.
    public Installed ensure(BootstrapRuntimeManager.Progress progress) throws IOException {
        Installed existing = current();
        if (existing != null) {
            return existing;
        }
        if (!portableAvailable()) {
            throw new IOException("bootstrap_git_unavailable: no native git is pinned for "
                    + OperatingSystem.CURRENT_OS.name().toLowerCase(java.util.Locale.ROOT)
                    + "/" + hostArch());
        }
        BootstrapCatalog.Git git = catalog.git();
        synchronized (lock) {
            existing = current();
            if (existing != null) {
                return existing;
            }
            String version = versionForHost();
            Path target = BootstrapRuntimeManager.safeChild(root, version);
            BootstrapRuntimeManager.ensureToolchainsRoot();
            Privileges.keepRootOwnedDirectory(root);
            BootstrapRuntimeManager.deleteStaleStaging(root);
            BootstrapRuntimeManager.deleteTree(target);
            Path staging = root.resolve("." + version + ".installing-" + UUID.randomUUID());
            boolean activated = false;
            try {
                Files.createDirectories(staging);
                Privileges.keepRootOwnedDirectory(staging);
                List<BootstrapRuntimeManager.ArtifactRecord> records = new ArrayList<>();
                if (OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS) {
                    BootstrapCatalog.Windows windows = git.windows();
                    progress.stage("downloading MinGit " + windows.version(), 0.1);
                    Path download = staging.resolve(".mingit.zip");
                    fetchWithMirrors(windows.url(), windows.mirrors(), download);
                    BootstrapRuntimeManager.verify(download, windows.sha256(), 0);
                    progress.stage("unpacking MinGit", 0.6);
                    BootstrapArchive.extractAll(download, "zip", staging);
                    Files.deleteIfExists(download);
                    records.add(record("mingit", windows.url(), windows.sha256(), 0, "zip"));
                } else if (PythonRuntimeManager.isMusl()) {
                    try {
                        installMusl(staging, progress, records);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("bootstrap_git_interrupted", e);
                    }
                } else {
                    List<BootstrapCatalog.ToolchainArtifact> artifacts =
                            git.linux().artifacts(hostArch());
                    int index = 0;
                    for (BootstrapCatalog.ToolchainArtifact artifact : artifacts) {
                        index++;
                        progress.stage("downloading " + artifact.name(),
                                0.05 + 0.75 * index / artifacts.size());
                        Path download = staging.resolve("." + artifact.name() + ".deb");
                        try {
                            source.fetch(artifact.url(), download);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException("bootstrap_git_interrupted", e);
                        }
                        BootstrapRuntimeManager.verify(download, artifact.sha256(), artifact.size());
                        BootstrapArchive.extractTree(download, "deb", artifact.includes(), staging);
                        Files.deleteIfExists(download);
                        records.add(record(artifact.name(), artifact.url(), artifact.sha256(),
                                artifact.size(), "deb"));
                    }
                    writeLinuxWrapper(staging);
                }

                GitRecord record = new GitRecord();
                record.version = version;
                record.os = OperatingSystem.CURRENT_OS.name().toLowerCase(java.util.Locale.ROOT);
                record.arch = hostArch();
                record.installedAt = Instant.now().toString();
                record.artifacts = List.copyOf(records);
                BootstrapRuntimeManager.writeJson(staging.resolve(RECORD), GSON.toJson(record));

                progress.stage("publishing native git", 0.95);
                Privileges.keepRootExecutable(staging);
                BootstrapRuntimeManager.move(staging, target);
                com.google.gson.JsonObject pointer = new com.google.gson.JsonObject();
                pointer.addProperty("version", version);
                BootstrapRuntimeManager.writeJson(root.resolve(POINTER), pointer.toString());
                Installed installed = read(target, version);
                if (installed == null) {
                    throw new IOException("bootstrap_git_failed: installed git is incomplete");
                }
                String failure = smoke(installed);
                if (failure != null) {
                    throw new IOException("bootstrap_git_failed: " + failure);
                }
                for (BootstrapRuntimeManager.ArtifactRecord artifact : records) {
                    BootstrapTrace.installed("git", artifact.name, artifact.url,
                            "sha256:" + artifact.sha256, target);
                }
                activated = true;
                return installed;
            } finally {
                BootstrapRuntimeManager.deleteTree(staging);
                if (!activated) {
                    BootstrapRuntimeManager.deleteTree(target);
                }
            }
        }
    }

    public static Installed ensureShared(BootstrapRuntimeManager.Progress progress)
            throws IOException {
        return defaultManager().ensure(progress);
    }

    public static @Nullable Installed currentShared() {
        try {
            return defaultManager().current();
        } catch (RuntimeException e) {
            LOG.warning("Could not read the native git runtime: " + e.getMessage());
            return null;
        }
    }

    /// Whether the host's `PATH` already provides `git`.
    public static boolean hostHasGit(@Nullable String path) {
        return Executables.resolve("git", path).isPresent();
    }

    static boolean muslGitSupported() {
        return OperatingSystem.CURRENT_OS == OperatingSystem.LINUX
                && (Architecture.CURRENT_ARCH == Architecture.X86_64
                || Architecture.CURRENT_ARCH == Architecture.ARM64);
    }

    private void installMusl(Path staging, BootstrapRuntimeManager.Progress progress,
                             List<BootstrapRuntimeManager.ArtifactRecord> records)
            throws IOException, InterruptedException {
        String archDir = Architecture.CURRENT_ARCH == Architecture.ARM64 ? "aarch64" : "x86_64";
        Path downloads = staging.resolve(".downloads");
        Files.createDirectories(downloads);
        progress.stage("下载 musl Alpine 软件包索引", 0.08);
        Path indexTar = downloads.resolve("APKINDEX.tar.gz");
        String indexMirror = fetchFromMirrors(mirrorUrlsFor(MuslGitPackages.BRANCH, archDir, "APKINDEX.tar.gz"),
                indexTar, 0.1);
        MuslGitPackages.Index index = readApkIndex(indexTar);
        List<String> packages = MuslGitPackages.resolveGitSet(index);
        List<String> apkNames = MuslGitPackages.apkNames(index, packages);
        List<String> mirrors = new ArrayList<>();
        mirrors.add(indexMirror);
        for (String m : MuslGitPackages.MIRRORS) {
            if (!m.equals(indexMirror)) {
                mirrors.add(m);
            }
        }
        for (int i = 0; i < packages.size(); i++) {
            String pkg = packages.get(i);
            String apk = apkNames.get(i);
            MuslGitPackages.Pkg meta = index.pkgs.get(pkg);
            Path file = downloads.resolve(apk);
            progress.stage("下载 musl git 依赖包 " + pkg + "（" + (i + 1) + "/" + packages.size() + "）",
                    0.15 + 0.55 * (i + 1) / packages.size());
            fetchWithRetry(mirrors, MuslGitPackages.BRANCH, archDir, apk, file, meta.size());
            records.add(record(apk, indexMirror + "/" + MuslGitPackages.BRANCH
                    + "/main/" + archDir + "/" + apk, "", meta.size(), "apk"));
        }
        progress.stage("组装 musl git 与依赖库", 0.76);
        for (int i = 0; i < packages.size(); i++) {
            Path file = downloads.resolve(apkNames.get(i));
            MuslGitPackages.unpackApk(file, packages.get(i).equals("git"), staging);
        }
        BootstrapRuntimeManager.deleteTree(downloads);
        writeMuslWrapper(staging);
        progress.stage("校验 musl git 可执行", 0.88);
    }

    private String fetchFromMirrors(List<String> urls, Path target, double fraction)
            throws IOException, InterruptedException {
        IOException failure = null;
        for (String url : urls) {
            Files.deleteIfExists(target);
            try {
                source.fetch(url, target);
                return url.substring(0, url.indexOf("/" + MuslGitPackages.BRANCH + "/"));
            } catch (IOException e) {
                failure = e;
            }
        }
        throw new IOException("bootstrap_git_index_failed: "
                + (failure == null ? "no mirror answered" : failure.getMessage()), failure);
    }

    private void fetchWithRetry(List<String> mirrors, String branch, String archDir,
                                String apk, Path target, long expectedSize)
            throws IOException, InterruptedException {
        IOException failure = null;
        for (String mirror : mirrors) {
            Files.deleteIfExists(target);
            String url = mirror + "/" + branch + "/main/" + archDir + "/" + apk;
            try {
                source.fetch(url, target);
                if (expectedSize > 0 && Files.size(target) != expectedSize) {
                    throw new IOException("size mismatch: expected " + expectedSize
                            + " got " + Files.size(target));
                }
                return;
            } catch (IOException e) {
                failure = e;
            }
        }
        throw new IOException("bootstrap_git_download_failed for " + apk + ": "
                + (failure == null ? "all mirrors failed" : failure.getMessage()), failure);
    }

    private static List<String> mirrorUrlsFor(String branch, String archDir, String file) {
        List<String> urls = new ArrayList<>();
        for (String mirror : MuslGitPackages.MIRRORS) {
            urls.add(mirror + "/" + branch + "/main/" + archDir + "/" + file);
        }
        return urls;
    }

    private static MuslGitPackages.Index readApkIndex(Path archive) throws IOException {
        try (java.io.InputStream file = new java.io.BufferedInputStream(Files.newInputStream(archive));
             java.util.zip.GZIPInputStream data = new java.util.zip.GZIPInputStream(file);
             kala.compress.archivers.tar.TarArchiveInputStream tar =
                     new kala.compress.archivers.tar.TarArchiveInputStream(data)) {
            kala.compress.archivers.tar.TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                if ("APKINDEX".equals(entry.getName())) {
                    String text = new String(tar.readNBytes((int) entry.getSize()),
                            StandardCharsets.UTF_8);
                    return MuslGitPackages.parseIndex(text);
                }
            }
        }
        throw new IOException("APKINDEX.tar.gz has no APKINDEX entry");
    }

    private static void writeMuslWrapper(Path staging) throws IOException {
        Path bin = staging.resolve("bin");
        Files.createDirectories(bin);
        Path core = staging.resolve("libexec/git-core/git");
        if (!Files.isRegularFile(core)) {
            throw new IOException("bootstrap_git_failed: musl git binary was not unpacked");
        }
        String script = "#!/bin/sh\n"
                + "here=$(CDPATH= cd -- \"$(dirname -- \"$0\")\" && pwd)\n"
                + "root=$(CDPATH= cd -- \"$here/..\" && pwd)\n"
                + "LD_LIBRARY_PATH=\"$root/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}\" \\\n"
                + "GIT_EXEC_PATH=\"$root/libexec/git-core\" \\\n"
                + "GIT_TEMPLATE_DIR=\"$root/share/git-core/templates\" \\\n"
                + "exec \"$root/libexec/git-core/git\" \"$@\"\n";
        Path wrapper = bin.resolve("git");
        Files.deleteIfExists(wrapper);
        Files.writeString(wrapper, script, StandardCharsets.UTF_8);
        wrapper.toFile().setExecutable(true, false);
        core.toFile().setExecutable(true, false);
    }

    private static void writeLinuxWrapper(Path staging) throws IOException {
        Path bin = staging.resolve("bin");
        Files.createDirectories(bin);
        Path core = staging.resolve("lib/git-core/git");
        if (!Files.isRegularFile(core)) {
            throw new IOException("bootstrap_git_failed: git package has no lib/git-core/git");
        }
        String script = "#!/bin/sh\n"
                + "here=$(CDPATH= cd -- \"$(dirname -- \"$0\")\" && pwd)\n"
                + "root=$(CDPATH= cd -- \"$here/..\" && pwd)\n"
                + "LD_LIBRARY_PATH=\"$root/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}\" \\\n"
                + "GIT_EXEC_PATH=\"$root/lib/git-core\" \\\n"
                + "GIT_TEMPLATE_DIR=\"$root/share/git-core/templates\" \\\n"
                + "exec \"$root/lib/git-core/git\" \"$@\"\n";
        Files.writeString(bin.resolve("git"), script, StandardCharsets.UTF_8);
        bin.resolve("git").toFile().setExecutable(true, false);
        core.toFile().setExecutable(true, false);
    }

    private static @Nullable String smoke(Installed installed) {
        Path git = installed.binDir().resolve(
                OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS ? "git.exe" : "git");
        try {
            ProcessBuilder builder = new ProcessBuilder(git.toString(), "--version")
                    .redirectErrorStream(true);
            Process process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!process.waitFor(20, TimeUnit.SECONDS) || process.exitValue() != 0) {
                process.destroyForcibly();
                return "git --version failed: " + output.trim();
            }
            return null;
        } catch (IOException e) {
            return "git --version could not start: " + e.getMessage();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrupted";
        }
    }

    private final org.jackhuang.hmcl.util.io.DownloadSourcePicker sourcePicker =
            new org.jackhuang.hmcl.util.io.DownloadSourcePicker();

    private void fetchWithMirrors(String url, List<String> mirrors, Path target) throws IOException {
        org.jackhuang.hmcl.util.io.DownloadSourcePicker.Choice choice =
                sourcePicker.choose(url, mirrors, 0, new byte[]{'P', 'K', 3, 4});
        java.util.LinkedHashSet<String> ordered = new java.util.LinkedHashSet<>();
        ordered.add(choice.url());
        ordered.addAll(org.jackhuang.hmcl.util.io.DownloadSourcePicker.candidates(url, mirrors));
        IOException failure = null;
        for (String candidate : ordered) {
            try {
                source.fetch(candidate, target);
                sourcePicker.recordOutcome(candidate, true, null);
                return;
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    throw new IOException("bootstrap_git_interrupted", e);
                }
                Files.deleteIfExists(target);
                sourcePicker.recordOutcome(candidate, false, e.getMessage());
                failure = (IOException) e;
            }
        }
        throw new IOException("bootstrap_git_download_failed: "
                + (failure == null ? "every mirror failed" : failure.getMessage()), failure);
    }

    private static BootstrapRuntimeManager.ArtifactRecord record(String name, String url,
            String sha256, long size, String archive) {
        BootstrapRuntimeManager.ArtifactRecord record = new BootstrapRuntimeManager.ArtifactRecord();
        record.name = name;
        record.url = url;
        record.sha256 = sha256;
        record.size = size;
        record.archive = archive;
        return record;
    }

    private static @Nullable Installed read(Path directory, String version) {
        Path file = directory.resolve(RECORD);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            GitRecord record = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8),
                    GitRecord.class);
            if (record == null || !Privileges.useAsRoot(directory, directory.resolve("bin"))) {
                return null;
            }
            Path binDir = OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS
                    ? directory.resolve("cmd") : directory.resolve("bin");
            if (!Files.isDirectory(binDir)) {
                return null;
            }
            return new Installed(version, directory, binDir, record);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static String hostArch() {
        return switch (Architecture.CURRENT_ARCH) {
            case X86_64 -> "x64";
            case ARM64 -> "arm64";
            default -> Architecture.CURRENT_ARCH.name().toLowerCase(java.util.Locale.ROOT);
        };
    }
}
