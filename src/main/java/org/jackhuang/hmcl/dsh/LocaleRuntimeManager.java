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
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.zip.GZIPInputStream;

/// Precompiled UTF-8 locales and terminfo for images that ship neither.
///
/// A minimal image without `/usr/lib/locale/locale-archive` or `C.utf8` drops
/// `setlocale(LC_ALL, "")` back to ASCII: Python opens files as ASCII, Java
/// rejects non-ASCII paths, and a terminal without `xterm-256color` falls back
/// to a dumb TERM.
///
/// The bundle lives under `<data>/toolchains/locales/<version>/`:
///
/// ```text
///   bin/localedef              from Debian's libc-bin
///   i18n/locales, i18n/charmaps  from Debian's locales (UTF-8 ungzipped)
///   locale/C.utf8, en_US.utf8, zh_CN.utf8   compiled with --no-archive
///   terminfo/x/xterm-256color  from Debian's ncurses-base
///   locales.json               provenance of every artifact
/// ```
@NotNullByDefault
public final class LocaleRuntimeManager {

    private static final Logger LOG = Logger.LOG;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    static final String RECORD = "locales.json";
    static final String POINTER = "current.json";

    /// What `locales.json` records.
    public static final class LocaleRecord {
        public int schema = 1;
        public String version = "";
        public List<String> names = List.of();
        public String installedAt = "";
        public List<BootstrapRuntimeManager.ArtifactRecord> artifacts = List.of();
    }

    /// An installed locale bundle.
    public record Installed(String version, Path directory, @Nullable Path localePath,
                            @Nullable Path terminfoPath, LocaleRecord record) {
    }

    private final Path root;
    private final BootstrapCatalog.Catalog catalog;
    private final BootstrapRuntimeManager.ArtifactSource source;
    private final Object lock = new Object();

    public LocaleRuntimeManager(Path root, BootstrapCatalog.Catalog catalog,
                                BootstrapRuntimeManager.ArtifactSource source) {
        this.root = root.toAbsolutePath().normalize();
        this.catalog = catalog;
        this.source = source;
    }

    public LocaleRuntimeManager(Path root, BootstrapCatalog.Catalog catalog) {
        this(root, catalog, new BootstrapRuntimeManager.HttpSource());
    }

    public static Path defaultRoot() {
        return BootstrapRuntimeManager.toolchainsRoot().resolve("locales");
    }

    private static final Object DEFAULT_LOCK = new Object();
    private static volatile @Nullable LocaleRuntimeManager defaultManager;

    private static LocaleRuntimeManager defaultManager() {
        LocaleRuntimeManager manager = defaultManager;
        if (manager == null) {
            synchronized (DEFAULT_LOCK) {
                manager = defaultManager;
                if (manager == null) {
                    manager = new LocaleRuntimeManager(defaultRoot(), BootstrapCatalog.current());
                    defaultManager = manager;
                }
            }
        }
        return manager;
    }

    /// The active installed bundle, or `null`.
    public @Nullable Installed current() {
        String version = BootstrapRuntimeManager.pointer(root);
        if (version != null) {
            Path directory = BootstrapRuntimeManager.safeChild(root, version);
            Installed installed = read(directory, version);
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

    /// Installs the pinned locale bundle if absent.
    public Installed ensure(BootstrapRuntimeManager.Progress progress) throws IOException {
        Installed existing = current();
        if (existing != null) {
            return existing;
        }
        BootstrapCatalog.Locales pinned = catalog.locales();
        if (pinned == null) {
            throw new IOException("bootstrap_locales_unavailable: the catalog pins no locales bundle");
        }
        if (OperatingSystem.CURRENT_OS != OperatingSystem.LINUX) {
            throw new IOException("bootstrap_locales_unavailable: locales are only needed on Linux");
        }
        if (PythonRuntimeManager.isMusl()) {
            throw new IOException("bootstrap_locales_unavailable: musl provides UTF-8 natively"
                    + " without glibc locale archives");
        }
        synchronized (lock) {
            existing = current();
            if (existing != null) {
                return existing;
            }
            Path target = BootstrapRuntimeManager.safeChild(root, pinned.version());
            BootstrapRuntimeManager.ensureToolchainsRoot();
            Privileges.keepRootOwnedDirectory(root);
            BootstrapRuntimeManager.deleteStaleStaging(root);
            BootstrapRuntimeManager.deleteTree(target);
            Path staging = root.resolve("." + pinned.version() + ".installing-" + UUID.randomUUID());
            boolean activated = false;
            try {
                Files.createDirectories(staging);
                Privileges.keepRootOwnedDirectory(staging);
                List<BootstrapRuntimeManager.ArtifactRecord> records = new ArrayList<>();
                int index = 0;
                for (BootstrapCatalog.ToolchainArtifact artifact : pinned.artifacts()) {
                    index++;
                    progress.stage("downloading " + artifact.name(),
                            0.1 + 0.4 * index / pinned.artifacts().size());
                    Path download = staging.resolve("." + artifact.name() + ".deb");
                    try {
                        source.fetch(artifact.url(), download);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("bootstrap_locales_interrupted", e);
                    }
                    BootstrapRuntimeManager.verify(download, artifact.sha256(), artifact.size());
                    BootstrapArchive.extractTree(download, "deb", artifact.includes(), staging);
                    Files.deleteIfExists(download);
                    BootstrapRuntimeManager.ArtifactRecord record =
                            new BootstrapRuntimeManager.ArtifactRecord();
                    record.name = artifact.name();
                    record.archive = artifact.archive();
                    record.url = artifact.url();
                    record.sha256 = artifact.sha256();
                    record.size = artifact.size();
                    records.add(record);
                }

                progress.stage("preparing UTF-8 charmap", 0.55);
                Path i18n = staging.resolve("i18n");
                ungzipCharmap(i18n.resolve("charmaps/UTF-8.gz"), i18n.resolve("charmaps/UTF-8"));

                Path localeOut = staging.resolve("usr/lib/locale");
                Files.createDirectories(localeOut);
                Path localedef = staging.resolve("bin/localedef");
                for (String name : pinned.names()) {
                    progress.stage("compiling locale " + name, 0.65);
                    compileLocale(localedef, staging, i18n, name);
                }
                moveCompiledLocales(localeOut, staging.resolve("locale"));
                BootstrapRuntimeManager.deleteTree(staging.resolve("usr"));

                LocaleRecord record = new LocaleRecord();
                record.version = pinned.version();
                record.names = pinned.names();
                record.installedAt = Instant.now().toString();
                record.artifacts = List.copyOf(records);
                BootstrapRuntimeManager.writeJson(staging.resolve(RECORD), GSON.toJson(record));

                progress.stage("publishing locales", 0.95);
                Privileges.keepRootExecutable(staging);
                BootstrapRuntimeManager.move(staging, target);
                activate(target);
                Installed installed = read(target, pinned.version());
                if (installed == null) {
                    throw new IOException("bootstrap_locales_failed: installed bundle is incomplete");
                }
                for (BootstrapRuntimeManager.ArtifactRecord artifact : records) {
                    BootstrapTrace.installed("locales", artifact.name, artifact.url,
                            "snapshot-sha256:" + artifact.sha256, target);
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

    /// Installs the pinned bundle through the default manager.
    public static Installed ensureShared(BootstrapRuntimeManager.Progress progress)
            throws IOException {
        return defaultManager().ensure(progress);
    }

    /// The active bundle, or `null` when none is installed.
    public static @Nullable Installed currentShared() {
        try {
            return defaultManager().current();
        } catch (RuntimeException e) {
            LOG.warning("Could not read installed locales: " + e.getMessage());
            return null;
        }
    }

    private static void ungzipCharmap(Path gz, Path target) throws IOException {
        if (!Files.isRegularFile(gz)) {
            if (Files.isRegularFile(target)) {
                return;
            }
            throw new IOException("bootstrap_locales_failed: no UTF-8 charmap in " + gz);
        }
        try (InputStream in = new GZIPInputStream(Files.newInputStream(gz))) {
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        }
        Files.deleteIfExists(gz);
    }

    private static void compileLocale(Path localedef, Path staging, Path i18n, String name)
            throws IOException {
        if (!Files.isExecutable(localedef)) {
            localedef.toFile().setExecutable(true, false);
        }
        int dot = name.indexOf('.');
        String source = dot > 0 ? name.substring(0, dot) : name;
        if (name.startsWith("C.") && !Files.isRegularFile(i18n.resolve("locales").resolve(name))) {
            source = "en_US";
        }
        ProcessBuilder builder = new ProcessBuilder(localedef.toString(),
                "--no-archive", "--prefix=" + staging, "-i", source, "-f", "UTF-8", name)
                .redirectErrorStream(true);
        builder.environment().put("I18NPATH", i18n.toString());
        builder.environment().put("LC_ALL", "C");
        try {
            Process process = builder.start();
            byte[] output = process.getInputStream().readAllBytes();
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("bootstrap_locales_failed: localedef timed out for " + name);
            }
            if (process.exitValue() != 0) {
                throw new IOException("bootstrap_locales_failed: localedef " + name + " exited "
                        + process.exitValue() + ": "
                        + new String(output, StandardCharsets.UTF_8).trim());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("bootstrap_locales_interrupted", e);
        }
    }

    private static void moveCompiledLocales(Path from, Path to) throws IOException {
        Files.createDirectories(to);
        if (!Files.isDirectory(from)) {
            throw new IOException("bootstrap_locales_failed: localedef produced no locales");
        }
        try (var entries = Files.list(from)) {
            for (Path entry : entries.toList()) {
                Files.move(entry, to.resolve(entry.getFileName().toString()),
                        StandardCopyOption.REPLACE_EXISTING);
            }
        }
        if (!Files.isDirectory(to.resolve("C.utf8"))
                && !Files.isDirectory(to.resolve("en_US.utf8"))) {
            throw new IOException("bootstrap_locales_failed: no UTF-8 locale was compiled");
        }
    }

    private void activate(Path target) throws IOException {
        com.google.gson.JsonObject pointer = new com.google.gson.JsonObject();
        pointer.addProperty("version", target.getFileName().toString());
        BootstrapRuntimeManager.writeJson(root.resolve(POINTER), pointer.toString());
    }

    private static @Nullable Installed read(Path directory, String version) {
        Path file = directory.resolve(RECORD);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            LocaleRecord record = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8),
                    LocaleRecord.class);
            if (record == null) {
                return null;
            }
            Path locale = directory.resolve("locale");
            Path terminfo = directory.resolve("terminfo");
            return new Installed(version, directory,
                    Files.isDirectory(locale) ? locale : null,
                    Files.isDirectory(terminfo) ? terminfo : null, record);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------- host inspection --

    /// Host directories glibc searches for compiled locales.
    public static List<Path> hostLocaleDirectories() {
        List<Path> dirs = new ArrayList<>();
        String triplet = switch (org.jackhuang.hmcl.util.platform.Architecture.CURRENT_ARCH) {
            case X86_64 -> "x86_64-linux-gnu";
            case ARM64 -> "aarch64-linux-gnu";
            default -> "";
        };
        if (!triplet.isEmpty()) {
            dirs.add(Path.of("/usr/lib", triplet, "locale"));
        }
        dirs.add(Path.of("/usr/lib/locale"));
        dirs.add(Path.of("/usr/local/lib/locale"));
        return dirs;
    }

    /// Host directories terminfo is searched in.
    public static List<Path> hostTerminfoDirectories() {
        List<Path> dirs = new ArrayList<>();
        String configured = System.getenv("TERMINFO");
        if (configured != null && !configured.isBlank()) {
            dirs.add(Path.of(configured));
        }
        dirs.add(Path.of("/etc/terminfo"));
        dirs.add(Path.of("/lib/terminfo"));
        dirs.add(Path.of("/usr/share/terminfo"));
        return dirs;
    }

    /// Whether the host already provides a UTF-8 locale (archive or `C.utf8`).
    public static boolean hostHasUtf8Locale(List<Path> directories, Predicate<Path> exists) {
        for (Path directory : directories) {
            if (exists.test(directory.resolve("locale-archive"))
                    || exists.test(directory.resolve("C.utf8"))
                    || exists.test(directory.resolve("C.UTF-8"))) {
                return true;
            }
        }
        return false;
    }

    /// Whether the host already provides `xterm-256color`.
    public static boolean hostHasXterm256Color(List<Path> directories, Predicate<Path> exists) {
        for (Path directory : directories) {
            if (exists.test(directory.resolve("x/xterm-256color"))
                    || exists.test(directory.resolve("78/xterm-256color"))) {
                return true;
            }
        }
        return false;
    }
}
