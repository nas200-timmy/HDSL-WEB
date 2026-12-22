/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.core;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/// The system package manager, abstracted over the common Linux families.
///
/// The rescue agent runs with the panel's own (root) identity when it calls
/// `pkg`: a bare Debian container missing Node or gcc is fixed with
/// `apt-get install -y`, Alpine with `apk add`, Fedora/RHEL with `dnf`, and so
/// on. This class owns the per-manager knowledge — detection, source file
/// locations and the exact argv for each action — so the tool never builds a
/// shell command and the model never passes raw flags.
///
/// Supported managers: apt (Debian/Ubuntu), apk (Alpine), dnf and yum
/// (Fedora/RHEL family), zypper (openSUSE/SLES) and pacman (Arch).
@NotNullByDefault
public final class PackageManager {

    /// One package manager family and the commands that drive it.
    public enum Kind {
        APT("apt", "apt-get", "Debian/Ubuntu apt"),
        APK("apk", "apk", "Alpine apk"),
        DNF("dnf", "dnf", "Fedora/RHEL dnf"),
        YUM("yum", "yum", "RHEL/CentOS yum"),
        ZYPPER("zypper", "zypper", "openSUSE zypper"),
        PACMAN("pacman", "pacman", "Arch pacman"),
        FREEBSD_PKG("freebsd-pkg", "pkg", "FreeBSD pkg"),
        OPENBSD_PKG("openbsd-pkg", "pkg_add", "OpenBSD pkg_add"),
        BREW("brew", "brew", "macOS Homebrew");

        private final String id;
        private final String executable;
        private final String displayName;

        Kind(String id, String executable, String displayName) {
            this.id = id;
            this.executable = executable;
            this.displayName = displayName;
        }

        public String id() {
            return id;
        }

        public String executable() {
            return executable;
        }

        public String displayName() {
            return displayName;
        }
    }

    /// What `/etc/os-release` says about the distribution.
    public record Distro(String id, String versionId, String prettyName) {
        public String label() {
            StringBuilder out = new StringBuilder();
            if (prettyName != null && !prettyName.isBlank()) {
                out.append(prettyName);
            } else {
                out.append(id == null ? "unknown" : id);
            }
            if (versionId != null && !versionId.isBlank()
                    && (prettyName == null || !prettyName.contains(versionId))) {
                out.append(" (").append(versionId).append(')');
            }
            return out.toString();
        }

        @Override
        public String toString() {
            return label();
        }
    }

    /// A detected manager bound to the executable that was found.
    public record Detected(Kind kind, String executable, String auxiliary, String statusTool) {
    }

    private static final Pattern PACKAGE_NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9.+:_~=-]{0,127}$");
    private static final Pattern QUERY = Pattern.compile("^[^\\s\\x00-\\x1f][^\\x00-\\x1f]{0,127}$");
    private static final Pattern BINARY_NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._+-]{0,127}$");

    private final Kind kind;
    private final String executable;
    private final String auxiliary;
    private final String statusTool;
    private final Distro distro;

    /// Builds a manager from an explicit executable (used by detection and by
    /// tests that do not want to depend on the host's PATH).
    public PackageManager(Kind kind, String executable, Distro distro) {
        this(kind, executable, auxiliaryName(kind), distro);
    }

    public PackageManager(Kind kind, String executable, String auxiliary, Distro distro) {
        this(kind, executable, auxiliary, statusName(kind), distro);
    }

    public PackageManager(Kind kind, String executable, String auxiliary, String statusTool, Distro distro) {
        this.kind = kind;
        this.executable = executable;
        this.auxiliary = auxiliary;
        this.statusTool = statusTool;
        this.distro = distro;
    }

    private static String auxiliaryName(Kind kind) {
        return switch (kind) {
            case APT -> "apt-cache";
            case DNF, YUM, ZYPPER -> "rpm";
            case OPENBSD_PKG -> "pkg_info";
            default -> kind.executable;
        };
    }

    private static String statusName(Kind kind) {
        return switch (kind) {
            case APT -> "dpkg-query";
            case DNF, YUM, ZYPPER -> "rpm";
            case OPENBSD_PKG -> "pkg_info";
            default -> kind.executable;
        };
    }

    /// 该系统包管理器是否必须以非 root 用户身份执行（macOS Homebrew 拒绝 root）。
    public boolean runsAsNonRootUser() {
        return kind == Kind.BREW;
    }

    /// 是否允许面板非 root 时注册 pkg 工具（macOS Homebrew 走当前用户身份）。
    public static boolean allowWithoutPanelRoot() {
        return HostPlatform.current() == HostPlatform.Kind.MACOS;
    }

    public Kind kind() {
        return kind;
    }

    public String executable() {
        return executable;
    }

    /// The secondary binary the family needs: `apt-cache` for apt search/info,
    /// `rpm` for the RPM families (may be the bare name when it was not found
    /// — the command will then say what is missing).
    public String auxiliary() {
        return auxiliary;
    }

    /// The binary that answers installed-status queries: `dpkg-query`, `rpm`,
    /// or the manager itself.
    public String statusTool() {
        return statusTool;
    }

    public Distro distro() {
        return distro;
    }

    // ------------------------------------------------------------ detection

    /// Detects the host's package manager from `/etc/os-release` and PATH.
    public static Optional<PackageManager> detect() {
        return detectFor(HostPlatform.current(), readOsRelease(Path.of("/etc/os-release")),
                PackageManager::findTrustedExecutable);
    }

    /// 根据宿主 OS 限定原生包管理器，避免在 BSD/macOS 上误配 Linux 工具。
    public static Optional<PackageManager> detectFor(HostPlatform.Kind hostOs, Distro distro,
                                                     java.util.function.Function<String, Optional<String>> finder) {
        switch (hostOs) {
            case MACOS -> { return findKind(Kind.BREW, new Distro("macos", "", "macOS"), finder); }
            case FREEBSD -> { return findKind(Kind.FREEBSD_PKG, new Distro("freebsd", "", "FreeBSD"), finder); }
            case OPENBSD -> { return findKind(Kind.OPENBSD_PKG, new Distro("openbsd", "", "OpenBSD"), finder); }
            case WINDOWS -> { return Optional.empty(); }
            default -> { return detect(distro, finder); }
        }
    }

    private static Optional<PackageManager> findKind(Kind kind, Distro distro,
                                                     java.util.function.Function<String, Optional<String>> finder) {
        if (kind == Kind.BREW) {
            for (String candidate : List.of("/opt/homebrew/bin/brew", "/usr/local/bin/brew")) {
                Path p = Path.of(candidate);
                if (Files.isRegularFile(p) && Files.isExecutable(p)) {
                    return Optional.of(new PackageManager(kind, candidate, distro));
                }
            }
        }
        return tryFamily(kind, distro, finder);
    }

    /// The detection with its inputs named so a test can drive every branch.
    ///
    /// @param distro the parsed distribution
    /// @param finder resolves an executable name to a path
    /// @return the first manager whose executable exists
    static Optional<PackageManager> detect(Distro distro,
                                           java.util.function.Function<String, Optional<String>> finder) {
        Optional<PackageManager> found = tryFamily(Kind.APT, distro, finder);
        if (found.isPresent()) {
            return found;
        }
        found = tryFamily(Kind.APK, distro, finder);
        if (found.isPresent()) {
            return found;
        }
        for (Kind kind : List.of(Kind.DNF, Kind.YUM, Kind.ZYPPER, Kind.PACMAN)) {
            found = tryFamily(kind, distro, finder);
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    private static Optional<PackageManager> tryFamily(Kind kind, Distro distro,
                                                      java.util.function.Function<String, Optional<String>> finder) {
        Optional<String> exe = finder.apply(kind.executable());
        if (exe.isEmpty()) {
            return Optional.empty();
        }
        String auxName = auxiliaryName(kind);
        String aux = auxName.equals(kind.executable())
                ? exe.get() : finder.apply(auxName).orElse(auxName);
        String statusName = statusName(kind);
        String status = statusName.equals(kind.executable())
                ? exe.get() : finder.apply(statusName).orElse(statusName);
        return Optional.of(new PackageManager(kind, exe.get(), aux, status, distro));
    }

    /// Resolves an executable on PATH, but only from directories the agent uid
    /// cannot have tampered with: when running as root, a PATH entry that is
    /// group- or world-writable (or owned by somebody else) is skipped, so an
    /// agent-writable bin directory earlier in PATH cannot shadow `apt-get`.
    ///
    /// @param name the executable name
    /// @return the resolved absolute path, or empty
    public static Optional<String> findTrustedExecutable(String name) {
        String path = System.getenv("PATH");
        if (path == null || path.isBlank()) {
            path = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";
        }
        for (String dir : path.split(java.io.File.pathSeparator)) {
            if (dir.isBlank()) {
                continue;
            }
            Path candidate = Path.of(dir).resolve(name);
            if (!Files.isRegularFile(candidate) || !Files.isExecutable(candidate)) {
                continue;
            }
            if (!trustedDirectory(Path.of(dir))) {
                continue;
            }
            return Optional.of(candidate.toAbsolutePath().normalize().toString());
        }
        return Optional.empty();
    }

    /// Whether a directory on PATH is safe to resolve system binaries from:
    /// root-owned and not group/other writable. On non-POSIX filesystems the
    /// check passes (there is no mode to judge).
    static boolean trustedDirectory(Path dir) {
        try {
            if (!Files.getFileStore(dir).supportsFileAttributeView("posix")) {
                return true;
            }
            Object uid = Files.getAttribute(dir, "unix:uid");
            Object gid = Files.getAttribute(dir, "unix:gid");
            java.util.Set<java.nio.file.attribute.PosixFilePermission> perms = Files.getPosixFilePermissions(dir);
            if (uid instanceof Integer owner && owner != 0) {
                return false;
            }
            if (gid instanceof Integer group && group != 0) {
                // A root-owned directory in a non-root group is fine only when
                // the group cannot write to it.
                return !perms.contains(java.nio.file.attribute.PosixFilePermission.GROUP_WRITE)
                        && !perms.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE);
            }
            return !perms.contains(java.nio.file.attribute.PosixFilePermission.GROUP_WRITE)
                    && !perms.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /// Reads `/etc/os-release` (or `/usr/lib/os-release`).
    public static Distro readOsRelease(Path file) {
        String text = null;
        try {
            text = Files.readString(file);
        } catch (IOException | RuntimeException e) {
            try {
                text = Files.readString(Path.of("/usr/lib/os-release"));
            } catch (IOException | RuntimeException ignored) {
            }
        }
        return parseOsRelease(text);
    }

    /// Parses os-release contents (`KEY=VALUE`, quotes stripped).
    static Distro parseOsRelease(@Nullable String text) {
        String id = null;
        String versionId = null;
        String pretty = null;
        if (text != null) {
            for (String raw : text.split("\\R")) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = line.substring(0, eq).trim();
                String value = unquote(line.substring(eq + 1).trim());
                switch (key) {
                    case "ID" -> id = value;
                    case "VERSION_ID" -> versionId = value;
                    case "PRETTY_NAME" -> pretty = value;
                    default -> {
                    }
                }
            }
        }
        if (pretty == null) {
            if (id != null) {
                pretty = id;
            } else {
                pretty = "unknown";
            }
        }
        return new Distro(id == null ? "unknown" : id, versionId == null ? "" : versionId, pretty);
    }

    private static String unquote(String value) {
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                String inner = value.substring(1, value.length() - 1);
                return inner.replace("\\\"", "\"").replace("\\\\", "\\");
            }
        }
        return value;
    }

    // ------------------------------------------------------------ validation

    /// Validates one package name (optionally with a version suffix).
    ///
    /// Allowed: `[A-Za-z0-9][A-Za-z0-9.+:_~=-]`, at most 128 characters. No
    /// leading `-` (would be read as an option), no whitespace, no shell
    /// metacharacters, no path separators.
    ///
    /// @param name the package name
    /// @return the trimmed name
    /// @throws ToolException when the name is not acceptable
    public static String validatePackage(String name) throws ToolException {
        if (name == null) {
            throw new ToolException("package name is required");
        }
        String trimmed = name.trim();
        if (!PACKAGE_NAME.matcher(trimmed).matches()
                || trimmed.startsWith("-") || trimmed.contains("..")) {
            throw new ToolException("invalid package name '" + name
                    + "': use a plain package name such as nodejs or gcc (letters, digits, . + _ - : ~ =)");
        }
        return trimmed;
    }

    /// Validates a search query: non-blank, no leading `-`, no control chars.
    public static String validateQuery(@Nullable String query) throws ToolException {
        if (query == null || query.isBlank()) {
            throw new ToolException("query is required");
        }
        String trimmed = query.trim();
        if (!QUERY.matcher(trimmed).matches() || trimmed.startsWith("-")) {
            throw new ToolException("invalid query '" + query + "': pass a plain search word, not an option");
        }
        return trimmed;
    }

    /// Validates a binary name used by `verify` (e.g. `node`, `gcc`).
    public static String validateBinary(@Nullable String binary) throws ToolException {
        if (binary == null || binary.isBlank()) {
            throw new ToolException("binary name is required");
        }
        String trimmed = binary.trim();
        if (!BINARY_NAME.matcher(trimmed).matches()) {
            throw new ToolException("invalid binary name '" + binary + "'");
        }
        return trimmed;
    }

    // ------------------------------------------------------------ commands

    public List<String> searchCommand(String query) {
        return switch (kind) {
            case APT -> List.of(auxiliary, "search", query);
            case APK -> List.of(executable, "search", "-v", query);
            case DNF, YUM -> List.of(executable, "-q", "search", query);
            case ZYPPER -> List.of(executable, "--non-interactive", "--no-refresh", "search", query);
            case PACMAN -> List.of(executable, "-Ss", query);
            case FREEBSD_PKG -> List.of(executable, "search", query);
            case OPENBSD_PKG -> List.of(statusTool, "-Q", query);
            case BREW -> List.of(executable, "search", "--quiet", query);
        };
    }

    public List<String> infoCommand(String pkg) {
        return switch (kind) {
            case APT -> List.of(auxiliary, "show", pkg);
            case APK -> List.of(executable, "info", "-a", pkg);
            case DNF, YUM -> List.of(executable, "-q", "info", pkg);
            case ZYPPER -> List.of(executable, "--non-interactive", "info", pkg);
            case PACMAN -> List.of(executable, "-Si", pkg);
            case FREEBSD_PKG -> List.of(executable, "search", "--raw", pkg);
            case OPENBSD_PKG -> List.of(statusTool, "-Q", pkg);
            case BREW -> List.of(executable, "info", pkg);
        };
    }

    public List<String> statusCommand(List<String> pkgs) {
        List<String> base = switch (kind) {
            case APT -> List.of(statusTool, "-W",
                    "-f=${binary:Package}\\t${Status}\\t${Version}\\n");
            case APK -> List.of(executable, "info", "-e", "-v");
            case DNF, YUM, ZYPPER -> List.of(statusTool, "-q");
            case PACMAN -> List.of(executable, "-Q");
            case FREEBSD_PKG -> List.of(executable, "info");
            case OPENBSD_PKG -> List.of(statusTool, "-e");
            case BREW -> List.of(executable, "list", "--versions");
        };
        List<String> out = new ArrayList<>(base);
        out.addAll(pkgs);
        return out;
    }

    /// The command that checks one package and whose exit code tells whether
    /// it is installed (used by `verify`).
    public List<String> singleStatusCommand(String pkg) {
        return switch (kind) {
            case APT -> List.of(statusTool, "-W", "-f=${Status}\\t${Version}\\n", pkg);
            case APK -> List.of(executable, "info", "-e", "-v", pkg);
            case DNF, YUM, ZYPPER -> List.of(statusTool, "-q", pkg);
            case PACMAN -> List.of(executable, "-Q", pkg);
            case FREEBSD_PKG -> List.of(executable, "info", "-e", pkg);
            case OPENBSD_PKG -> List.of(statusTool, "-e", pkg);
            case BREW -> List.of(executable, "list", "--versions", pkg);
        };
    }

    public List<String> updateCommand() {
        return switch (kind) {
            case APT -> List.of(executable, "update");
            case APK -> List.of(executable, "update");
            case DNF, YUM -> List.of(executable, "-q", "makecache");
            case ZYPPER -> List.of(executable, "--non-interactive", "refresh");
            case PACMAN -> List.of(executable, "-Sy", "--noconfirm");
            case FREEBSD_PKG -> List.of(executable, "update", "-q");
            case OPENBSD_PKG -> List.of(executable, "-U");
            case BREW -> List.of(executable, "update", "--quiet");
        };
    }

    public List<String> installCommand(List<String> pkgs) {
        List<String> out = switch (kind) {
            case APT -> List.of(executable, "install", "-y", "--no-install-recommends");
            case APK -> List.of(executable, "add", "--no-cache");
            case DNF, YUM -> List.of(executable, "install", "-y");
            case ZYPPER -> List.of(executable, "--non-interactive", "install");
            case PACMAN -> List.of(executable, "-S", "--noconfirm", "--needed");
            case FREEBSD_PKG -> List.of(executable, "install", "-y");
            case OPENBSD_PKG -> List.of(executable, "-I");
            case BREW -> List.of(executable, "install");
        };
        List<String> cmd = new ArrayList<>(out);
        cmd.addAll(pkgs);
        return cmd;
    }

    public List<String> removeCommand(List<String> pkgs) {
        List<String> out = switch (kind) {
            case APT -> List.of(executable, "remove", "-y");
            case APK -> List.of(executable, "del");
            case DNF, YUM -> List.of(executable, "remove", "-y");
            case ZYPPER -> List.of(executable, "--non-interactive", "remove");
            case PACMAN -> List.of(executable, "-R", "--noconfirm");
            case FREEBSD_PKG -> List.of(executable, "delete", "-y");
            case OPENBSD_PKG -> List.of(pkgDeleteExecutable(), "-I");
            case BREW -> List.of(executable, "uninstall");
        };
        List<String> cmd = new ArrayList<>(out);
        cmd.addAll(pkgs);
        return cmd;
    }

    private String pkgDeleteExecutable() {
        int slash = executable.lastIndexOf('/');
        return slash >= 0 ? executable.substring(0, slash + 1) + "pkg_delete" : "pkg_delete";
    }

    // ------------------------------------------------------------ sources

    /// The package source files of this manager under `root`.
    ///
    /// @param root filesystem root (`/` in production; a temp dir in tests)
    /// @return existing source files, sorted
    public List<Path> sourceFiles(Path root) {
        return switch (kind) {
            case APT -> aptSourceFiles(root);
            case APK -> existing(List.of(root.resolve("etc/apk/repositories")));
            case DNF, YUM -> repoFiles(root.resolve("etc/yum.repos.d"));
            case ZYPPER -> repoFiles(root.resolve("etc/zypp/repos.d"));
            case PACMAN -> existing(List.of(root.resolve("etc/pacman.d/mirrorlist")));
            case FREEBSD_PKG -> existing(List.of(root.resolve("etc/pkg/FreeBSD.conf"),
                    root.resolve("usr/local/etc/pkg/repos/FreeBSD.conf")));
            case OPENBSD_PKG -> existing(List.of(root.resolve("etc/installurl")));
            case BREW -> List.of(); // Homebrew tap 源由 brew/git remote 管理，不走改 URL 主机流程
        };
    }

    public List<Path> sourceFiles() {
        return sourceFiles(Path.of("/"));
    }

    private static List<Path> aptSourceFiles(Path root) {
        List<Path> out = new ArrayList<>();
        Path list = root.resolve("etc/apt/sources.list");
        if (Files.isRegularFile(list)) {
            out.add(list);
        }
        Path dir = root.resolve("etc/apt/sources.list.d");
        if (Files.isDirectory(dir)) {
            try (var stream = Files.list(dir)) {
                stream.filter(Files::isRegularFile)
                        .filter(p -> {
                            String n = p.getFileName().toString();
                            return n.endsWith(".list") || n.endsWith(".sources");
                        })
                        .sorted()
                        .forEach(out::add);
            } catch (IOException ignored) {
            }
        }
        return out;
    }

    private static List<Path> repoFiles(Path dir) {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (var stream = Files.list(dir)) {
            List<Path> out = new ArrayList<>(stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".repo"))
                    .sorted().toList());
            out.sort(Comparator.naturalOrder());
            return out;
        } catch (IOException e) {
            return List.of();
        }
    }

    private static List<Path> existing(List<Path> candidates) {
        List<Path> out = new ArrayList<>();
        for (Path p : candidates) {
            if (Files.isRegularFile(p)) {
                out.add(p);
            }
        }
        return out;
    }

    // ------------------------------------------------------------ PATH binary lookup

    /// Every executable named `binary` on `pathVar`, in PATH order.
    ///
    /// Used by `verify`: the first entry is what a shell would run, the rest
    /// are shadowed (for example a panel-managed `/opt/node/bin/node` ahead of
    /// `/usr/bin/node` installed by apt).
    ///
    /// @param binary  the binary name (already validated)
    /// @param pathVar the PATH value
    /// @return absolute paths of matching executables, in PATH order
    public static List<String> resolveInPath(String binary, @Nullable String pathVar) {
        List<String> out = new ArrayList<>();
        if (pathVar == null || pathVar.isBlank()) {
            return out;
        }
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (String dir : pathVar.split(java.io.File.pathSeparator)) {
            if (dir.isBlank()) {
                continue;
            }
            Path candidate = Path.of(dir).resolve(binary).toAbsolutePath().normalize();
            if (!seen.add(candidate.toString())) {
                continue;
            }
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                out.add(candidate.toString());
            }
        }
        return out;
    }

    /// A one-line human description for diagnostics/self-check.
    public String describe() {
        return kind.displayName() + " (" + kind.executable() + ", " + executable + ") — " + distro.label();
    }
}
