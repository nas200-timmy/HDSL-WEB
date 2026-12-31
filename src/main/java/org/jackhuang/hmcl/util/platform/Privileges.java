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
package org.jackhuang.hmcl.util.platform;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/// Who a child process runs as, and when the panel is allowed to answer that
/// question differently from "whoever I am".
///
/// **Only inside a container.** There the image owns uid 1000 as `hdsl` and the
/// panel is its PID 1, so dropping agent work to 1000 is a name the image
/// defines. On a bare host the same number belongs to whoever the machine's
/// administrator made it — handing an agent another person's uid would be a
/// privilege bug in either direction, so the drop is not attempted there at all.
///
/// The reason the panel runs as root in the container is narrow: the files that
/// must stay out of an agent's reach (`auth/`, `certs/`, `server.yaml`, the audit
/// log) can only be protected by ownership, and a single uid cannot own what it
/// must not touch. Everything else the panel does — writing instance files,
/// installing runtimes — keeps working because it writes into directories that
/// belong to uid 1000 with a group both sides share. The one place that is not
/// enough is a file the panel writes with a mode of its own choosing, which is
/// what [#handToAgent] is for: a shared group does not make a `0600` file
/// readable by anyone.
///
/// On a bare deployment this class is inert: [#inContainer()] is false, so
/// [#asAgent] returns its argument unchanged and a panel started by systemd as
/// `hdsl` behaves exactly as it always did. A panel started as root on a host is
/// the operator's own decision (the panel logs it and the security notes say
/// what it means); it is not refused, because refusing would only start an
/// argument with whoever chose it.
@NotNullByDefault
public final class Privileges {

    /// The uid and gid the image gives to `hdsl`, and therefore the identity
    /// everything that acts for an instance runs as.
    ///
    /// It is a build argument (`HDSL_AGENT_UID`) rather than a constant because
    /// some storage refuses to be protected by mode bits for one particular
    /// number: a QNAP ACL-managed share treats its owner (usually 1000) as an
    /// administrator and lets it through 0700. There the only lever inside the
    /// image is "be a different uid", so the image can be built as 1001 instead.
    /// The entrypoint reads the same variable, so the two cannot drift.
    public static final int AGENT_UID = agentUid(System.getenv("HDSL_AGENT_UID"));

    /// Parses the configured uid, falling back to 1000.
    ///
    /// @param configured the raw value, or `null`
    /// @return a usable uid
    static int agentUid(@Nullable String configured) {
        if (configured == null || configured.isBlank()) {
            return 1000;
        }
        try {
            int parsed = Integer.parseInt(configured.trim());
            if (parsed > 0 && parsed < 65536) {
                return parsed;
            }
        } catch (NumberFormatException ignored) {
            // fall through to the warning
        }
        org.jackhuang.hmcl.util.logging.Logger.LOG.warning(
                "HDSL_AGENT_UID='" + configured + "' is not a uid; using 1000");
        return 1000;
    }

    /// Set once at startup: whether this JVM is the root inside a container.
    private static final boolean DROP_CHILDREN = inContainer() && euid() == 0;

    private Privileges() {
    }

    /// Whether this process runs inside a container.
    ///
    /// Three facts, any of which is enough: Docker's marker file, podman's, or a
    /// cgroup path that names a container runtime. They are all present without
    /// privileges, which is what makes this usable from a process that may not
    /// be root.
    public static boolean inContainer() {
        return detect(Path.of("/.dockerenv"), Path.of("/run/.containerenv"), Path.of("/proc/self/cgroup"));
    }

    /// The container marker test, with its inputs named so a test can drive it.
    ///
    /// @param dockerEnv    `/ .dockerenv`
    /// @param containerEnv `/run/.containerenv` (podman)
    /// @param cgroup       `/proc/self/cgroup`
    /// @return whether any of them says "container"
    static boolean detect(Path dockerEnv, Path containerEnv, Path cgroup) {
        if (Files.exists(dockerEnv) || Files.exists(containerEnv)) {
            return true;
        }
        try {
            String text = Files.readString(cgroup);
            return text.contains("docker") || text.contains("kubepods")
                    || text.contains("libpod") || text.contains("lxc");
        } catch (Exception e) {
            return false;
        }
    }

    /// The effective uid, or `-1` where the platform has no such notion.
    /// Covers Linux, macOS and BSDs (no `/proc` on macOS/FreeBSD/OpenBSD).
    static int euid() {
        return org.hdsl.rescue.core.HostPlatform.effectiveUid();
    }

    /// Whether a file or directory is one the agent reads *and* the panel writes with a
    /// mode of its own: pnpm's `config.yaml`, a generated settings file.
    ///
    /// 0664 with the agent as owner. This is what the panel writes when it owns a file
    /// that is not a secret but is consumed by a process running as uid 1000 — the
    /// pair `PnpmConfigFile` used to keep privately, promoted here because a second
    /// caller (the Hermes runtime) needs the same answer.
    public static final Set<PosixFilePermission> AGENT_SHARED_FILE =
            PosixFilePermissions.fromString("rw-rw-r--");

    /// A directory with the same rule: the agent writes inside it, the panel may too.
    public static final Set<PosixFilePermission> AGENT_SHARED_DIRECTORY =
            PosixFilePermissions.fromString("rwxrwxr-x");

    /// A secret the panel writes and only the agent may read: an `.env` carrying an API
    /// key. 0600 with the agent as owner — the panel is root and gets in anyway.
    public static final Set<PosixFilePermission> AGENT_PRIVATE_FILE =
            PosixFilePermissions.fromString("rw-------");

    /// A directory only the agent may enter: the pid and lock files of a supervised
    /// process.
    public static final Set<PosixFilePermission> AGENT_PRIVATE_DIRECTORY =
            PosixFilePermissions.fromString("rwx------");

    /// An executable only the agent may run: a generated launcher script.
    public static final Set<PosixFilePermission> AGENT_PRIVATE_EXECUTABLE =
            PosixFilePermissions.fromString("rwx------");

    /// Whether child processes are dropped to [#AGENT_UID] on this machine.
    public static boolean dropsChildren() {
        return DROP_CHILDREN;
    }

    /// Makes sure a child that is about to be dropped to [#AGENT_UID] does not
    /// inherit root's unwritable `$HOME` (`/root`) or cache directories.
    ///
    /// A minimal container started as root has `HOME=/root` (mode 0700) and no
    /// `hdsl` user. `setpriv` drops npm to uid 1000, which then fails with
    /// `EACCES mkdir /root/.npm/_cacache/tmp` — and npm's own hint to
    /// `chown -R 1000:1000 /root/.npm` would hand root's directory to the agent
    /// without fixing `/root` itself. Instead, point HOME and the tool caches
    /// at an agent-owned directory. Explicit instance homes that are already
    /// writable by the agent are left untouched.
    ///
    /// @param environment the mutable child environment
    public static void prepareDroppedChildEnvironment(java.util.Map<String, String> environment) {
        Path dataDir = resolveDataDir(environment);
        prepareDroppedChildEnvironment(environment, DROP_CHILDREN, AGENT_UID,
                dataDir, Path.of("/home/hdsl"), DROP_CHILDREN ? agentGroups() : List.of());
        prepareSetprivLibraryPath(environment, setpriv(), Files::isRegularFile);
    }

    /// 给 bundled `setpriv` 本身准备好 `LD_LIBRARY_PATH`。
    ///
    /// BootstrapEnvironment 会给降权后的子进程补 `LD_LIBRARY_PATH`，但那是给 `setpriv`
    /// 执行完并 exec 出来的 shell/node 用的；musl 的动态链接器在加载 `setpriv` 二进制
    /// 自身的那一刻就要读 `libcap-ng.so.0`。当系统 `/usr/lib` 没有装 `libcap-ng`（例如
    /// 容器层重建后 apk 包丢失），`setpriv` 会在进入子进程前直接 exit 127。这里把
    /// bundled `setpriv` 同级的 `../lib`（含 `libcap-ng.so.0`）加到传给 builder 的
    /// `LD_LIBRARY_PATH` 前面；只在本次实际使用的 `setpriv` 对应这个 bundle 时追加，
    /// 系统自带 `setpriv` 不受影响。
    static void prepareSetprivLibraryPath(java.util.Map<String, String> environment,
                                          @Nullable String setprivExecutable,
                                          java.util.function.Predicate<Path> exists) {
        if (environment == null || setprivExecutable == null) {
            return;
        }
        String value = setprivLibraryPath(setprivExecutable,
                environment.get("LD_LIBRARY_PATH"), exists);
        if (value != null) {
            environment.put("LD_LIBRARY_PATH", value);
        }
    }

    static @Nullable String setprivLibraryPath(String setprivExecutable,
                                               @Nullable String existingLibraryPath,
                                               java.util.function.Predicate<Path> exists) {
        try {
            Path bin = Path.of(setprivExecutable);
            Path parent = bin.getParent();
            if (parent == null) {
                return null;
            }
            Path libDir = parent.resolve("../lib").normalize();
            if (!exists.test(libDir.resolve("libcap-ng.so.0"))) {
                return null;
            }
            String lib = libDir.toString();
            if (existingLibraryPath == null || existingLibraryPath.isBlank()) {
                return lib;
            }
            for (String entry : existingLibraryPath.split(java.io.File.pathSeparator)) {
                if (lib.equals(entry)) {
                    return existingLibraryPath;
                }
            }
            return lib + java.io.File.pathSeparator + existingLibraryPath;
        } catch (RuntimeException e) {
            return null;
        }
    }

    static void prepareDroppedChildEnvironment(java.util.Map<String, String> environment,
                                               boolean drop, int uid, Path dataDir,
                                               @Nullable Path passwdHome, List<Integer> groups) {
        if (!drop || environment == null || dataDir == null) {
            return;
        }
        String currentHome = environment.get("HOME");
        boolean redirectedHome = false;
        if (!isUsableBy(currentHome, uid, groups)) {
            Path fallback = passwdHome != null && !isUnderRootHome(passwdHome.toString())
                    && isWritableBy(passwdHome.toString(), uid, groups)
                    ? passwdHome
                    : dataDir.resolve("cache").resolve("agent-home");
            prepareOwnedDirectory(fallback, uid);
            environment.put("HOME", fallback.toString());
            redirectedHome = true;
        }
        Path agentHome = Path.of(environment.get("HOME"));

        String npmCache = firstNonBlank(environment.get("npm_config_cache"),
                environment.get("NPM_CONFIG_CACHE"));
        if (npmCache == null ? redirectedHome : !isUsableBy(npmCache, uid, groups)) {
            Path cache = dataDir.resolve("cache").resolve("npm");
            prepareSharedCache(cache, uid);
            environment.put("npm_config_cache", cache.toString());
            environment.put("NPM_CONFIG_CACHE", cache.toString());
        }

        String xdg = environment.get("XDG_CACHE_HOME");
        if (!isUsableBy(xdg, uid, groups)) {
            Path cache = agentHome.resolve(".cache");
            prepareOwnedDirectory(cache, uid);
            environment.put("XDG_CACHE_HOME", cache.toString());
        }

        String config = environment.get("XDG_CONFIG_HOME");
        if (!isUsableBy(config, uid, groups)) {
            Path dir = redirectedHome ? dataDir.resolve("config") : agentHome.resolve(".config");
            prepareSharedCache(dir, uid);
            environment.put("XDG_CONFIG_HOME", dir.toString());
        }

        String data = environment.get("XDG_DATA_HOME");
        if (!isUsableBy(data, uid, groups)) {
            Path dir = agentHome.resolve(".local").resolve("share");
            prepareOwnedDirectory(dir, uid);
            environment.put("XDG_DATA_HOME", dir.toString());
        }

        String state = environment.get("XDG_STATE_HOME");
        if (!isUsableBy(state, uid, groups)) {
            Path dir = agentHome.resolve(".local").resolve("state");
            prepareOwnedDirectory(dir, uid);
            environment.put("XDG_STATE_HOME", dir.toString());
        }

        for (String key : List.of("TMPDIR", "TEMP", "TMP")) {
            String tmp = environment.get(key);
            if (tmp != null && !tmp.isBlank() && !isUsableBy(tmp, uid, groups)) {
                Path dir = dataDir.resolve("cache").resolve("tmp");
                prepareSharedCache(dir, uid);
                environment.put(key, dir.toString());
            }
        }

        String corepack = environment.get("COREPACK_HOME");
        if (!isUsableBy(corepack, uid, groups)) {
            Path home = dataDir.resolve("corepack");
            prepareSharedCache(home, uid);
            environment.put("COREPACK_HOME", home.toString());
        }

        String pipCache = environment.get("PIP_CACHE_DIR");
        if (pipCache != null && !pipCache.isBlank() && !isUsableBy(pipCache, uid, groups)) {
            Path cache = dataDir.resolve("cache").resolve("pip");
            prepareSharedCache(cache, uid);
            environment.put("PIP_CACHE_DIR", cache.toString());
        }

        String uvCache = environment.get("UV_CACHE_DIR");
        if (uvCache != null && !uvCache.isBlank() && !isUsableBy(uvCache, uid, groups)) {
            Path cache = dataDir.resolve("cache").resolve("uv");
            prepareSharedCache(cache, uid);
            environment.put("UV_CACHE_DIR", cache.toString());
        }

        String pnpmStore = environment.get("PNPM_STORE_DIR");
        if (!isUsableBy(pnpmStore, uid, groups)) {
            Path store = dataDir.resolve("pnpm-store");
            prepareSharedCache(store, uid);
            environment.put("PNPM_STORE_DIR", store.toString());
        }
    }

    /// The data directory resolved from the panel's environment.
    public static Path dataDirectory() {
        return resolveDataDir(System.getenv());
    }

    /// The home directory agent children actually get when [#dropsChildren()] is on.
    ///
    /// A bare root container (`debian:trixie` without the image's entrypoint) has
    /// `HOME=/root` (0700) and no `/home/hdsl`; resolving the default workspace or
    /// inherited dotfiles from the panel's own `HOME` would point uid 1000 into a
    /// directory it cannot even traverse.
    public static Path effectiveAgentHome() {
        if (!DROP_CHILDREN) {
            return UserHome.directory();
        }
        return effectiveAgentHome(System.getenv(), AGENT_UID, dataDirectory(), Path.of("/home/hdsl"));
    }

    static Path effectiveAgentHome(java.util.Map<String, String> environment, int uid,
                                   Path dataDir, @Nullable Path passwdHome) {
        List<Integer> groups = uid == euid() ? List.of() : agentGroups();
        String currentHome = environment.get("HOME");
        if (isUsableBy(currentHome, uid, groups)) {
            return Path.of(currentHome);
        }
        if (passwdHome != null && !isUnderRootHome(passwdHome.toString())
                && isWritableBy(passwdHome.toString(), uid, groups)) {
            return passwdHome;
        }
        Path fallback = dataDir.resolve("cache").resolve("agent-home");
        prepareOwnedDirectory(fallback, uid);
        return fallback;
    }

    /// The XDG config home dropped children read; [PnpmConfigFile] writes here.
    public static Path effectiveAgentConfigHome() {
        if (!DROP_CHILDREN) {
            String xdg = System.getenv("XDG_CONFIG_HOME");
            return xdg != null && !xdg.isBlank()
                    ? Path.of(xdg.trim())
                    : UserHome.directory().resolve(".config");
        }
        List<Integer> groups = agentGroups();
        String xdg = System.getenv("XDG_CONFIG_HOME");
        if (isUsableBy(xdg, AGENT_UID, groups)) {
            return Path.of(xdg);
        }
        String home = System.getenv("HOME");
        if (isUsableBy(home, AGENT_UID, groups)) {
            return Path.of(home).resolve(".config");
        }
        return dataDirectory().resolve("config");
    }

    /// Gives a child that intentionally keeps running as root (a panel toolchain
    /// or brand installer) private cache/home directories instead of `/root` or
    /// the agent's shared caches.
    ///
    /// Without this, `BootstrapEnvironment.apply` redirects an unwritable
    /// `HOME=/root` to the agent's home even for a root-run `npm install` /
    /// `uv sync`; root's `0022` umask then leaves `0755 root:root`
    /// subdirectories inside the very cache the dropped agent must write to.
    ///
    /// Call **after** `BootstrapEnvironment.apply`.
    ///
    /// @param environment the mutable child environment
    public static void prepareRootInstallerEnvironment(java.util.Map<String, String> environment) {
        if (!DROP_CHILDREN || environment == null || euid() != 0) {
            return;
        }
        Path dataDir = resolveDataDir(environment);
        Path rootHome = dataDir.resolve("cache").resolve("root").resolve("home");
        prepareRootDirectory(rootHome);
        environment.put("HOME", rootHome.toString());
        environment.put("XDG_CACHE_HOME", rootHome.resolve(".cache").toString());
        environment.put("XDG_CONFIG_HOME", rootHome.resolve(".config").toString());
        environment.put("XDG_DATA_HOME", rootHome.resolve(".local").resolve("share").toString());
        Path npmCache = dataDir.resolve("cache").resolve("root").resolve("npm");
        prepareRootDirectory(npmCache);
        environment.put("npm_config_cache", npmCache.toString());
        environment.put("NPM_CONFIG_CACHE", npmCache.toString());
        Path corepack = dataDir.resolve("cache").resolve("root").resolve("corepack");
        prepareRootDirectory(corepack);
        environment.put("COREPACK_HOME", corepack.toString());
    }

    private static void prepareRootDirectory(Path dir) {
        try {
            Files.createDirectories(dir);
            Files.setAttribute(dir, "unix:uid", 0, LinkOption.NOFOLLOW_LINKS);
            Files.setAttribute(dir, "unix:gid", 0, LinkOption.NOFOLLOW_LINKS);
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        } catch (IOException | RuntimeException e) {
            org.jackhuang.hmcl.util.logging.Logger.LOG.warning(
                    "Could not prepare root cache directory " + dir + ": " + e.getMessage());
        }
    }

    private static boolean isUsableBy(@Nullable String path, int uid, List<Integer> groups) {
        return path != null && !path.isBlank() && !isUnderRootHome(path)
                && isWritableBy(path, uid, groups);
    }

    private static boolean isUnderRootHome(String path) {
        return path.equals("/root") || path.startsWith("/root/");
    }

    private static void prepareOwnedDirectory(Path dir, int uid) {
        try {
            Files.createDirectories(dir);
            if (uid != euid()) {
                handTo(dir, AGENT_SHARED_DIRECTORY, uid, uid);
            }
        } catch (IOException | RuntimeException e) {
            org.jackhuang.hmcl.util.logging.Logger.LOG.warning(
                    "Could not prepare agent cache directory " + dir + ": " + e.getMessage());
        }
    }

    private static final Set<Path> REPAIRED_AGENT_CACHES =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void prepareSharedCache(Path dir, int uid) {
        prepareOwnedDirectory(dir, uid);
        if (uid != euid() || !REPAIRED_AGENT_CACHES.add(dir) || !Files.isDirectory(dir)) {
            return;
        }
        // An earlier root-run installer (or a manual `docker exec … npm`) may
        // have populated this shared cache with `0755 root:root` subdirectories
        // under a `0022` umask. Handing only the top directory over leaves uid
        // 1000 unable to write inside those; repair the tree once per JVM.
        handTreeToAgent(dir);
    }

    private static Path resolveDataDir(java.util.Map<String, String> environment) {
        String configured = firstNonBlank(environment.get("HDSL_DATA"), System.getenv("HDSL_DATA"));
        if (configured != null) {
            return Path.of(configured).toAbsolutePath().normalize();
        }
        String launcherHome = firstNonBlank(System.getProperty("hdsl.home"), System.getenv("HDSL_USER_HOME"));
        if (launcherHome != null) {
            Path parent = Path.of(launcherHome).toAbsolutePath().normalize().getParent();
            if (parent != null) {
                return parent;
            }
        }
        return Path.of("data").toAbsolutePath().normalize();
    }

    private static @Nullable String firstNonBlank(@Nullable String first, @Nullable String second) {
        if (first != null && !first.isBlank()) return first;
        if (second != null && !second.isBlank()) return second;
        return null;
    }

    /// Whether `uid` can write inside `path` (or its nearest existing ancestor),
    /// judged from POSIX owner/group/other write bits — never from
    /// `Files.isWritable`, which is always true when the panel itself is root.
    static boolean isWritableBy(String path, int uid, List<Integer> groups) {
        try {
            Path current = Path.of(path);
            while (current != null && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                current = current.getParent();
            }
            if (current == null) {
                return false;
            }
            Object ownerUid = Files.getAttribute(current, "unix:uid", LinkOption.NOFOLLOW_LINKS);
            Object ownerGid = Files.getAttribute(current, "unix:gid", LinkOption.NOFOLLOW_LINKS);
            Set<PosixFilePermission> mode = Files.getPosixFilePermissions(current, LinkOption.NOFOLLOW_LINKS);
            if (ownerUid instanceof Integer owner && owner == uid) {
                return mode.contains(PosixFilePermission.OWNER_WRITE);
            }
            if (ownerGid instanceof Integer group && (group == uid || groups.contains(group))) {
                return mode.contains(PosixFilePermission.GROUP_WRITE);
            }
            return mode.contains(PosixFilePermission.OTHERS_WRITE);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /// The `setpriv` the panel's bootstrap closure provided, if any.
    ///
    /// Set by the bootstrap manager when it finds or installs a closure. It is a
    /// registration rather than a lookup because `util` must not depend on
    /// `dsh`, and because the answer only changes when that manager changes it.
    private static volatile @Nullable Path bootstrapSetpriv;

    /// Registers (or clears) the closure's `setpriv`.
    ///
    /// @param path the executable, or `null`
    public static void registerBootstrapSetpriv(@Nullable Path path) {
        bootstrapSetpriv = path;
    }

    /// Whether the host `PATH` provides a real util-linux `setpriv` (not BusyBox).
    public static boolean hasUsableSetpriv() {
        return Executables.resolve("setpriv").filter(Privileges::isRealSetpriv).isPresent();
    }

    /// Whether this process is root.
    ///
    /// Public because the bootstrap runtime manager needs the same question
    /// before it writes the passwd/group entries a minimal image may lack: the
    /// panel is the only process that can, and it must not try otherwise.
    ///
    /// @return whether the effective uid is 0
    public static boolean isRoot() {
        return euid() == 0;
    }

    /// Hands a file or directory to the agent, so that the uid its children run
    /// as can read — and where it needs to, rewrite — what the panel put there.
    ///
    /// The split exists to keep some files out of an agent's reach; it also
    /// catches the files an agent has to read, and those are what this is for.
    /// `pnpm` is a child process, so a `config.yaml` the panel wrote as root is
    /// one the agent's pnpm cannot open, and a `0600` one is how the first
    /// image with the split failed every instance install with `EACCES:
    /// /home/hdsl/.config/pnpm/config.yaml`. Handing over the mode alone is not
    /// enough either: pnpm's own `config set` rewrites the file, which needs the
    /// directory writable by the same uid.
    ///
    /// A no-op outside a container: there the panel already runs as whoever the
    /// agent runs as, and changing an owner would be changing somebody's file.
    ///
    /// @param path        the file or directory
    /// @param permissions the mode to give it, e.g. `rw-rw-r--`
    /// @return whether the file was handed over
    public static boolean handToAgent(Path path, Set<PosixFilePermission> permissions) {
        return DROP_CHILDREN && handTo(path, permissions, AGENT_UID, AGENT_UID);
    }

    /**
     * 非容器裸机以 root 运行面板时（例如 macOS / BSD 上有人 sudo 启动面板），
     * 不能降到固定 uid 1000（那可能是另一个真实用户或不存在），但也不能把
     * root 属主文件留在用户的项目目录里。这里把 root 新写的文件交还给它的
     * 父目录属主（仅当文件当前属主是 root 且父目录属主非 root 时）。
     *
     * @return 是否执行了属主交还
     */
    public static boolean handToDirectoryOwner(Path path) {
        if (!rootOutsideContainer() || path == null) {
            return false;
        }
        try {
            if (ownerOf(path) != 0) {
                return false;
            }
            Path parent = path.getParent();
            if (parent == null) return false;
            int parentUid = ownerOf(parent);
            if (parentUid <= 0) return false;
            Object gidAttr = Files.getAttribute(parent, "unix:gid", java.nio.file.LinkOption.NOFOLLOW_LINKS);
            int parentGid = gidAttr instanceof Integer value ? value : parentUid;
            Files.setAttribute(path, "unix:uid", parentUid, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            Files.setAttribute(path, "unix:gid", parentGid, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            return true;
        } catch (Exception | LinkageError e) {
            return false;
        }
    }

    /// The two calls handing over consists of, with the numbers named so a test
    /// can drive them: the container branch itself is out of a test's reach, but
    /// `chown` and `chmod` are not, and they are what the fix depends on.
    ///
    /// The order is not free. `chown` clears the setuid and setgid bits, so the
    /// mode has to come after it or the file ends up readable by nobody but
    /// root — the exact failure this exists to repair.
    ///
    /// @param path        the file or directory
    /// @param permissions the mode
    /// @param uid         the owner to set
    /// @param gid         the group to set
    /// @return whether both calls succeeded
    static boolean handTo(Path path, Set<PosixFilePermission> permissions, int uid, int gid) {
        try {
            if (Files.isSymbolicLink(path)) {
                org.jackhuang.hmcl.util.logging.Logger.LOG.warning(
                        "Refusing to hand ownership of symlink to uid " + uid + ": " + path);
                return false;
            }
            // 必须全部带 NOFOLLOW_LINKS：handTo 由 root 面板调用，目录可能被 agent
            // 预置成软链；跟随软链会把目标（如 /data/auth）chown/chmod 给 uid 1000。
            Files.setAttribute(path, "unix:uid", uid, LinkOption.NOFOLLOW_LINKS);
            Files.setAttribute(path, "unix:gid", gid, LinkOption.NOFOLLOW_LINKS);
            Files.setAttribute(path, "posix:permissions", permissions, LinkOption.NOFOLLOW_LINKS);
            return true;
        } catch (UnsupportedOperationException | IOException | IllegalArgumentException e) {
            org.jackhuang.hmcl.util.logging.Logger.LOG.warning(
                    "Could not hand " + path + " to uid " + uid + ": " + e);
            return false;
        }
    }

    /// Creates `dir` if it is missing, then hands it to the agent with `permissions`.
    ///
    /// "The panel makes a directory its agent will live in" is one rule, and it
    /// used to be spelled out at every such directory: a brand's `home/` and
    /// `workspace/`, Hermes' `panel/`, `locks/`, `run/`, `tools/`, a ZCode
    /// instance's `home/`. Written separately they drifted — the brand homes were
    /// created as root and handed over on launch, Hermes' own bootstrap then
    /// refused exactly that (`unsafe_control_path: …/home is owned by uid 0,
    /// expected uid 1000`) — so the pairing lives here once.
    ///
    /// Creation failures are logged, not thrown: every caller is on a path where
    /// the tool that needs the directory will report the same thing more loudly,
    /// and failing an install because a directory the tool creates anyway could
    /// not be pre-created helps nobody.
    ///
    /// A no-op half outside a container, where nobody was dropped: the directory
    /// is still created, but nobody's ownership is changed (see [#handToAgent]).
    ///
    /// @param dir         the directory; missing parents are created too
    /// @param permissions [#AGENT_SHARED_DIRECTORY] or [#AGENT_PRIVATE_DIRECTORY]
    public static void prepareAgentDirectory(Path dir, Set<PosixFilePermission> permissions) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            org.jackhuang.hmcl.util.logging.Logger.LOG.warning("Could not create " + dir, e);
            return;
        }
        handToAgent(dir, permissions);
    }

    /// Hands every entry under `root` to the agent, keeping each mode as it is.
    ///
    /// For state the panel created **before** the agent ever ran: `octop init` used to run as
    /// the panel user, which left a root-owned `octop.db` and `plugins/` behind, and the
    /// runtime — a different uid — then died on the first thing it does:
    /// `sqlite3.OperationalError: unable to open database file`. The cure is to run such an
    /// initializer as the agent (which is what the callers do now); this is the repair for
    /// the trees it already wrote.
    ///
    /// Ownership only, no mode: the tree may hold executables (`.venv/bin/octop`), and
    /// applying a file mode to them would take away the execute bit the runtime needs.
    /// Symlinks are skipped rather than followed — a link inside an instance may point
    /// anywhere, and `chown` through it would reach outside the instance.
    ///
    /// @param root the directory to hand over
    /// @return how many entries changed owner
    public static int handTreeToAgent(Path root) {
        if (!DROP_CHILDREN || !Files.isDirectory(root)) {
            return 0;
        }
        int[] handed = {0};
        try (java.util.stream.Stream<Path> entries = Files.walk(root)) {
            for (Path path : entries.toList()) {
                if (Files.isSymbolicLink(path) || ownerOf(path) == AGENT_UID) {
                    continue;
                }
                try {
                    // NOFOLLOW here as well: `setAttribute` follows links by default, and a
                    // symlinked entry would otherwise chown its target.
                    Files.setAttribute(path, "unix:uid", AGENT_UID, java.nio.file.LinkOption.NOFOLLOW_LINKS);
                    Files.setAttribute(path, "unix:gid", AGENT_UID, java.nio.file.LinkOption.NOFOLLOW_LINKS);
                    handed[0]++;
                } catch (UnsupportedOperationException | IOException | IllegalArgumentException e) {
                    org.jackhuang.hmcl.util.logging.Logger.LOG.warning(
                            "Could not hand " + path + " to uid " + AGENT_UID + ": " + e);
                }
            }
        } catch (IOException e) {
            org.jackhuang.hmcl.util.logging.Logger.LOG.warning("Could not walk " + root, e);
        }
        return handed[0];
    }

    /// Keeps a tree the panel starts programs from out of an agent's reach.
    ///
    /// `<data>` is group-writable on purpose: the image's `002` umask and the
    /// setgid volume are what let an agent maintain its own instance
    /// directories. The same default also applies to the runtime bundles the
    /// panel installs and later runs **as root** — the bootstrap closure's
    /// `setpriv`, the shared CPython, the portable build toolchain, the CA
    /// bundle root-run downloads trust. That is the one place the shared-group
    /// rule must not hold.
    ///
    /// The walk does not follow links. Every entry goes back to root and loses
    /// its group/other write bits; read and execute bits are kept, so an agent
    /// can still run the tools while being unable to rewrite them. A tree that
    /// already satisfies the rule is left exactly as it is.
    ///
    /// A no-op outside a container, where nobody was dropped and there is no
    /// boundary to keep: see [#handToAgent].
    ///
    /// @param root the tree the panel owns and executes from
    public static void keepRootExecutable(Path root) {
        if (!DROP_CHILDREN || root == null || !Files.isDirectory(root)) {
            return;
        }
        try (java.util.stream.Stream<Path> entries = Files.walk(root)) {
            for (Path path : entries.toList()) {
                if (Files.isSymbolicLink(path)) {
                    continue;
                }
                try {
                    Files.setAttribute(path, "unix:uid", 0, LinkOption.NOFOLLOW_LINKS);
                    Files.setAttribute(path, "unix:gid", 0, LinkOption.NOFOLLOW_LINKS);
                    Set<PosixFilePermission> current =
                            Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
                    Files.setPosixFilePermissions(path, sealed(current, Files.isDirectory(path)));
                } catch (UnsupportedOperationException | IOException | IllegalArgumentException e) {
                    org.jackhuang.hmcl.util.logging.Logger.LOG.warning(
                            "Could not keep " + path + " root-owned: " + e);
                }
            }
        } catch (IOException e) {
            org.jackhuang.hmcl.util.logging.Logger.LOG.warning("Could not walk " + root, e);
        }
    }

    /// Creates `directory` when needed and keeps it root-owned and `0755`.
    ///
    /// This is the non-recursive half of [#keepRootExecutable] for the
    /// directory *holding* a version tree: sealing the version alone would
    /// still let the agent replace it, because replacing an entry only needs
    /// write permission on its parent.
    ///
    /// @param directory the directory to create and keep
    public static void keepRootOwnedDirectory(Path directory) {
        if (!DROP_CHILDREN || directory == null) {
            return;
        }
        try {
            Files.createDirectories(directory);
            Files.setAttribute(directory, "unix:uid", 0, LinkOption.NOFOLLOW_LINKS);
            Files.setAttribute(directory, "unix:gid", 0, LinkOption.NOFOLLOW_LINKS);
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (UnsupportedOperationException | IOException | IllegalArgumentException e) {
            org.jackhuang.hmcl.util.logging.Logger.LOG.warning(
                    "Could not keep " + directory + " root-owned: " + e);
        }
    }

    /// Whether `directory` may still be used for programs the panel runs as root.
    ///
    /// The check is deliberately cheap: the directory and its parent must still
    /// belong to root and not be group/other-writable. Replacing a sealed
    /// version directory needs write permission on that parent, and a
    /// replacement would carry the writer's uid — so two `stat` calls catch the
    /// case that matters on every spawn.
    ///
    /// A tree installed before this rule existed (root-owned files at `0664`)
    /// is repaired once, then answered `true`. `probe` names a file the caller
    /// is about to run; its write bits are what tell the two apart.
    ///
    /// @param directory the version directory
    /// @param probe     a file the caller will execute or trust, or `null`
    /// @return whether the tree may be used as root
    public static boolean useAsRoot(Path directory, @Nullable Path probe) {
        if (!DROP_CHILDREN) {
            return true;
        }
        if (directory == null || directory.getParent() == null) {
            return false;
        }
        Path parent = directory.getParent();
        // Root-owned but group-writable is what every tree installed before
        // this rule looks like (the image's 002 umask); repair it once instead
        // of refusing the deployment's own working runtime. A tree owned by
        // somebody else is a replacement and is refused.
        if (!rootOwned(directory) || !rootOwned(parent)) {
            return false;
        }
        if (!sealedEntry(directory) || !sealedEntry(parent)) {
            keepRootExecutable(directory);
            keepRootOwnedDirectory(parent);
        }
        if (!sealedEntry(directory) || !sealedEntry(parent)) {
            return false;
        }
        if (probe == null) {
            return true;
        }
        // `bin/python3` and `cacert.pem`-style entries may be links. A symlink
        // always reports 0777 on Linux, so check its target — and only accept
        // a target that stays inside the sealed tree.
        Path checked = probe;
        if (Files.isSymbolicLink(probe)) {
            try {
                checked = probe.toRealPath();
                if (!checked.startsWith(directory.toRealPath())) {
                    return false;
                }
            } catch (IOException e) {
                return false;
            }
        }
        if (sealedEntry(checked)) {
            return true;
        }
        keepRootExecutable(directory);
        return sealedEntry(checked);
    }

    /// Creates a file only the panel can write, before its bytes arrive.
    ///
    /// A download that lands at `0664` is one the agent can rewrite between the
    /// digest check and the archive step; `0600` closes that window. On a
    /// platform without POSIX modes the file is created normally.
    ///
    /// @param file the target
    /// @throws IOException when the file cannot be created
    public static void createPrivateFile(Path file) throws IOException {
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(AGENT_PRIVATE_FILE));
        } catch (FileAlreadyExistsException ignored) {
            // The caller truncates it when it opens the stream.
        } catch (UnsupportedOperationException e) {
            if (!Files.exists(file)) {
                Files.createFile(file);
            }
        }
    }

    /// The modes a sealed entry keeps: everything but group/other write.
    ///
    /// Directories are widened to `0755` (owner write/execute plus group/other
    /// read/execute) so they stay traversable; files keep their execute bit and
    /// whatever read bits they had.
    ///
    /// @param current   the entry's current permissions
    /// @param directory whether the entry is a directory
    /// @return the permissions to set
    static Set<PosixFilePermission> sealed(Set<PosixFilePermission> current, boolean directory) {
        EnumSet<PosixFilePermission> result = current.isEmpty()
                ? EnumSet.of(PosixFilePermission.OWNER_READ)
                : EnumSet.copyOf(current);
        result.remove(PosixFilePermission.GROUP_WRITE);
        result.remove(PosixFilePermission.OTHERS_WRITE);
        if (directory) {
            result.add(PosixFilePermission.OWNER_READ);
            result.add(PosixFilePermission.OWNER_WRITE);
            result.add(PosixFilePermission.OWNER_EXECUTE);
            result.add(PosixFilePermission.GROUP_READ);
            result.add(PosixFilePermission.GROUP_EXECUTE);
            result.add(PosixFilePermission.OTHERS_READ);
            result.add(PosixFilePermission.OTHERS_EXECUTE);
        }
        return result;
    }

    /// Whether one entry belongs to root, without judging its mode.
    static boolean rootOwned(@Nullable Path path) {
        if (path == null || Files.isSymbolicLink(path)) {
            return false;
        }
        try {
            Object uid = Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS);
            return uid instanceof Integer && (Integer) uid == 0;
        } catch (UnsupportedOperationException | IOException | IllegalArgumentException e) {
            return false;
        }
    }

    /// Whether one entry is root-owned and not group/other-writable.
    static boolean sealedEntry(@Nullable Path path) {
        if (path == null) {
            return false;
        }
        try {
            Object uid = Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS);
            if (!(uid instanceof Integer) || (Integer) uid != 0) {
                return false;
            }
            Set<PosixFilePermission> permissions =
                    Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
            return !permissions.contains(PosixFilePermission.GROUP_WRITE)
                    && !permissions.contains(PosixFilePermission.OTHERS_WRITE);
        } catch (UnsupportedOperationException | IOException | IllegalArgumentException e) {
            return false;
        }
    }

    /// Hands a file the panel has just written — and the directory holding it — to the agent.
    ///
    /// The pattern this exists for has shipped three times. A panel that writes into a tree its
    /// agent also writes leaves a `0644` root-owned file in a `0755` root-owned directory, and the
    /// child running as [#AGENT_UID] then fails on the file **beside** it: `EACCES … cordis.yml`
    /// next to the `cordis.patch.yml` the panel wrote, `EACCES … settings.yaml` after the panel put
    /// the first line in it. That reads like an upstream bug and is not one.
    ///
    /// Called **after** the write, not before: the directory exists by then, and a directory an
    /// earlier panel created as root is repaired by the same call.
    ///
    /// Only entries under `dataRoot` are touched. An instance may point its home at the operator's
    /// own directory, and changing the owner of a file the operator made is not the panel's to do
    /// — the same limit [#prepareAgentDirectory]'s callers observe for their directories.
    ///
    /// A no-op outside a container, where nobody was dropped: see [#handToAgent].
    ///
    /// @param file     what was written
    /// @param dataRoot the panel's own data directory
    public static void handWrittenFile(Path file, Path dataRoot) {
        if (!DROP_CHILDREN) {
            return;
        }
        Path normalized = file.toAbsolutePath().normalize();
        if (!normalized.startsWith(dataRoot.toAbsolutePath().normalize())) {
            return;
        }
        Path parent = normalized.getParent();
        if (parent != null) {
            handToAgent(parent, AGENT_SHARED_DIRECTORY);
        }
        handToAgent(normalized, AGENT_SHARED_FILE);
    }

    /// The owner of a file or directory, or `-1` where the platform has no such notion.
    ///
    /// @param path the entry
    /// @return the uid, or `-1`
    public static int ownerOf(Path path) {
        try {
            Object uid = Files.getAttribute(path, "unix:uid", java.nio.file.LinkOption.NOFOLLOW_LINKS);
            return uid instanceof Integer value ? value : -1;
        } catch (UnsupportedOperationException | IOException | IllegalArgumentException e) {
            return -1;
        }
    }

    /// Whether this is a root process outside a container: the panel and every
    /// agent it starts share that identity, which the startup banner says out
    /// loud because nothing in the process can fix it.
    public static boolean rootOutsideContainer() {
        return euid() == 0 && !inContainer();
    }

    /// Names the data directories the agent has to write that still belong to the panel.
    ///
    /// The class of bug this exists for: the panel (root) creates a directory or a file that a
    /// child running as the agent then has to write, and nothing hands it over. It stays
    /// invisible while `/data` is a setgid volume (a root-created child inherits the agent's
    /// group and `0775`), and turns into "the server exited before it was ready (code 1)" the
    /// moment the data directory is a plain bind mount. Two of those shipped already — a brand
    /// initializer that wrote its SQLite database as root, and a Minecraft instance directory.
    ///
    /// One line per offender, at startup, instead of a thread dump later. The intent is a
    /// quick "is this deployment in that state", not a repair: the per-feature hand-overs do
    /// the repairing, and they run again on every launch.
    ///
    /// @param dataDir the panel's data directory
    public static void auditAgentRoots(Path dataDir) {
        if (!DROP_CHILDREN) {
            return;
        }
        // `hdsl/runtimes` is deliberately **not** on this list. A managed Node.js installation is
        // the agent's interpreter, and it only has to read and execute it; a tree the agent could
        // rewrite is one where tampering with `node` survives everything else. Root-owned `0755`
        // is the correct state there, not an offender — see `NodeRuntimeManager`.
        for (String relative : List.of("hdsl/instances", "brands",
                "zcode/instances", "minecraft/instances", "pnpm-store", "corepack", "config")) {
            Path root = dataDir.resolve(relative);
            if (!Files.isDirectory(root)) {
                continue;
            }
            int owner = ownerOf(root);
            if (owner >= 0 && owner != AGENT_UID) {
                org.jackhuang.hmcl.util.logging.Logger.LOG.warning(
                        "Agent-facing directory is owned by uid " + owner + " (expected " + AGENT_UID + "): "
                                + root + " — the panel creates these as root, and a child that runs as the agent"
                                + " has to write them; the per-feature hand-over repairs it on the next launch,"
                                + " but a data directory that is not setgid is how this bites");
            }
        }
    }

    /// The argv to run `command` with, as an agent.
    ///
    /// Inside a container running as root this is
    /// `setpriv --reuid=1000 --regid=1000 {--groups=…|--clear-groups} -- <command>`;
    /// anywhere else it is the command itself. `setpriv` execs in place, so the
    /// child still owns its process group and the PTY's session semantics are
    /// unchanged.
    ///
    /// An explicit numeric list replaced `--init-groups` because the latter
    /// reads `/etc/passwd` and `/etc/group`. A minimal image may ship neither,
    /// and then every agent launch failed with `setpriv: could not initialize
    /// groups`. The list keeps the image's supplementary groups — `render`,
    /// `video`, whatever the entrypoint granted — while never inheriting root's
    /// group 0: `--groups` replaces the whole supplementary set by itself, and
    /// setpriv(1) rejects it next to `--clear-groups`, so that flag only
    /// appears when there is nothing to grant.
    ///
    /// @param command the program and its arguments, program first
    /// @return the argv to hand to the process builder
    public static List<String> asAgent(List<String> command) {
        return wrap(command, DROP_CHILDREN);
    }

    /// A [ProcessBuilder] for a command that must run as the agent.
    ///
    /// Combines the two halves every caller otherwise has to remember:
    /// [asAgent] for the argv and [prepareDroppedChildEnvironment] for the
    /// child's HOME/cache variables. A short diagnostic probe (`node --version`,
    /// `git --version`) that skips this runs as the panel's own uid — root in a
    /// container — and can leave root-owned files in the agent's caches.
    ///
    /// @param command the program and its arguments
    /// @return a builder already wrapped and with an agent-usable environment
    public static ProcessBuilder agentProcessBuilder(List<String> command) {
        ProcessBuilder builder = new ProcessBuilder(asAgent(command));
        prepareDroppedChildEnvironment(builder.environment());
        return builder;
    }

    /// The wrapping itself, with the decision named so a test can drive both
    /// branches on any machine.
    ///
    /// @param command the program and its arguments
    /// @param drop    whether to prefix `setpriv`
    /// @return the argv to hand to the process builder
    static List<String> wrap(List<String> command, boolean drop) {
        return wrap(command, drop, drop ? agentGroups() : List.of());
    }

    /// The wrapping with the supplementary groups named, so the argv shape can
    /// be tested without reading this machine's `/etc/group`.
    ///
    /// @param command the program and its arguments
    /// @param drop    whether to prefix `setpriv`
    /// @param groups  the supplementary gids to grant
    /// @return the argv to hand to the process builder
    static List<String> wrap(List<String> command, boolean drop, List<Integer> groups) {
        return wrap(command, drop, groups, setpriv());
    }

    /// The wrapping with the `setpriv` chosen by the caller, so a test can drive
    /// the "no util-linux setpriv anywhere" branch on any machine.
    ///
    /// A `null` executable is the busybox-only container: the panel is root, but
    /// the image has only BusyBox's `setpriv` applet (which knows none of the
    /// `--reuid`/`--regid`/`--groups` options) and no registered bootstrap copy.
    /// Prefixing a bare `setpriv` would make every child die with
    /// `unrecognized option '--reuid=1000'`; instead the command runs without the
    /// drop and one loud warning records that the uid split is not active,
    /// because a stripped image that cannot drop must still be able to launch
    /// something — refusing every child would leave the panel unable to start
    /// anything at all.
    ///
    /// @param command the program and its arguments
    /// @param drop    whether to prefix `setpriv`
    /// @param groups  the supplementary gids to grant
    /// @param setpriv the util-linux `setpriv` to exec, or `null` when there is none
    /// @return the argv to hand to the process builder
    static List<String> wrap(List<String> command, boolean drop, List<Integer> groups,
                             @Nullable String setpriv) {
        if (!drop || command.isEmpty()) {
            return command;
        }
        if (setpriv == null) {
            warnNoSetprivOnce();
            return command;
        }
        // 已经是降权 argv（例如调用方先 asAgent 了一次，随后 PTY/ProcessBuilder
        // 这一层又 asAgent 一次）：再套一层 setpriv 会以非 root 身份执行
        // `setgroups`，直接 `setgroups failed: Operation not permitted`。幂等，
        // 让 `asAgent` 可以放心地用在每一层。
        if (alreadyWrapped(command, setpriv)) {
            return command;
        }
        List<String> wrapped = new ArrayList<>(command.size() + 6);
        wrapped.add(setpriv);
        wrapped.add("--reuid=" + AGENT_UID);
        wrapped.add("--regid=" + AGENT_UID);
        // setpriv(1) 的四个组选项互斥: --groups 自己就会整体替换附加组集合,
        // 与 --clear-groups 同传直接报 mutually exclusive arguments。
        if (groups.isEmpty()) {
            wrapped.add("--clear-groups");
        } else {
            StringBuilder list = new StringBuilder("--groups=");
            for (int i = 0; i < groups.size(); i++) {
                if (i > 0) {
                    list.append(',');
                }
                list.append(groups.get(i));
            }
            wrapped.add(list.toString());
        }
        wrapped.add("--");
        wrapped.addAll(command);
        return wrapped;
    }

    /// Whether `command` already starts with a setpriv drop, so [#asAgent] must
    /// not prefix a second one.
    ///
    /// Recognises the resolved program this host would use, and any argv whose
    /// first word is `setpriv` followed (before `--`) by `--reuid=…` — the
    /// exact shape [#wrap] produces. A bare BusyBox applet named `setpriv` is
    /// caught by the same rule, which is harmless: it never runs with `--reuid`
    /// through this class because [#wrap] refuses it.
    ///
    /// @param command the argv about to be prefixed
    /// @param setpriv the resolved util-linux setpriv, or `null`
    /// @return whether the prefix is already there
    static boolean alreadyWrapped(List<String> command, @Nullable String setpriv) {
        if (command.isEmpty()) {
            return false;
        }
        String first = command.get(0);
        if (setpriv != null && first.equals(setpriv)) {
            return true;
        }
        String name = Path.of(first).getFileName() == null ? first : Path.of(first).getFileName().toString();
        if (!"setpriv".equals(name)) {
            return false;
        }
        for (int i = 1; i < command.size(); i++) {
            String arg = command.get(i);
            if ("--".equals(arg)) {
                break;
            }
            if (arg.startsWith("--reuid=")) {
                return true;
            }
        }
        return false;
    }

    /// The identity an agent process actually runs with, for self-checks and
    /// diagnostics: `uid 1000 (hdsl) gid 1000 (hdsl) groups 105 (render)`.
    ///
    /// Names are looked up from `/etc/passwd` and `/etc/group`; a minimal image
    /// that ships neither still gets the bare numbers.
    ///
    /// @return a one-line description of [#AGENT_UID] and its groups
    public static String agentIdentityText() {
        return identityText(AGENT_UID);
    }

    /// The identity of the current panel process (`uid 0 (root) …`), or a note
    /// when the platform has no uid notion.
    ///
    /// @return a one-line description
    public static String panelIdentityText() {
        int uid = euid();
        return uid < 0 ? "(平台无 uid 概念)" : identityText(uid);
    }

    static String identityText(int uid) {
        StringBuilder out = new StringBuilder();
        out.append("uid ").append(uid);
        if (uid >= 0) {
            String passwd = readQuietly(Path.of("/etc/passwd"));
            String group = readQuietly(Path.of("/etc/group"));
            String user = userNameForUid(passwd, uid);
            if (user != null) {
                out.append(" (").append(user).append(')');
            }
            out.append(" gid ").append(uid);
            String groupName = groupNameForGid(group, uid);
            if (groupName != null) {
                out.append(" (").append(groupName).append(')');
            }
            List<Integer> groups = uid == AGENT_UID ? agentGroups() : List.of();
            if (!groups.isEmpty()) {
                out.append(" groups ");
                for (int i = 0; i < groups.size(); i++) {
                    if (i > 0) {
                        out.append(',');
                    }
                    int gid = groups.get(i);
                    out.append(gid);
                    String name = groupNameForGid(group, gid);
                    if (name != null) {
                        out.append(" (").append(name).append(')');
                    }
                }
            }
        }
        return out.toString();
    }

    static @Nullable String groupNameForGid(@Nullable String groupFile, int gid) {
        if (groupFile == null) {
            return null;
        }
        for (String line : groupFile.split("\\R")) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] fields = line.split(":", -1);
            if (fields.length >= 3 && fields[2].trim().equals(Integer.toString(gid))
                    && !fields[0].isBlank()) {
                return fields[0];
            }
        }
        return null;
    }

    private static final java.util.concurrent.atomic.AtomicBoolean NO_SETPRIV_WARNED =
            new java.util.concurrent.atomic.AtomicBoolean();

    private static void warnNoSetprivOnce() {
        if (NO_SETPRIV_WARNED.compareAndSet(false, true)) {
            org.jackhuang.hmcl.util.logging.Logger.LOG.warning(
                    "No util-linux setpriv is available (BusyBox's applet does not understand"
                            + " --reuid/--groups and the bootstrap closure registered none): child"
                            + " processes are NOT dropped to uid " + AGENT_UID
                            + " and run with the panel's own uid instead — the uid split is"
                            + " inactive; install util-linux or provision setpriv to restore it");
        }
    }

    /// Whether child processes can actually be dropped to the agent uid on this
    /// host: false outside a container (nobody to drop), or in a container when
    /// the panel is not root, or when no usable `setpriv` exists.
    public static boolean dropActive() {
        return DROP_CHILDREN && setpriv() != null;
    }

    /// The supplementary groups an agent process should keep.
    ///
    /// Two sources, both read-only: the groups `/etc/group` says `hdsl` belongs
    /// to, and the container's own supplementary groups when they name a group
    /// the image knows. Group 0 and the primary gid are never on the list; a
    /// missing or unreadable file is an empty list, not a failure.
    ///
    /// @return the gids, ascending
    static List<Integer> agentGroups() {
        if (OperatingSystem.CURRENT_OS != OperatingSystem.LINUX) {
            return List.of();
        }
        String groupFile = readQuietly(Path.of("/etc/group"));
        String passwdFile = readQuietly(Path.of("/etc/passwd"));
        String procStatus = readQuietly(Path.of("/proc/self/status"));
        String user = userNameForUid(passwdFile, AGENT_UID);
        if (user == null) {
            // The image's convention; a group may still name it even when the
            // passwd entry is the thing that is missing.
            user = "hdsl";
        }
        return supplementaryGids(groupFile, user, AGENT_UID, procStatus);
    }

    /// The pure group-selection rule.
    ///
    /// @param groupFile  `/etc/group` contents, or `null`
    /// @param userName   the account whose memberships to keep, or `null`
    /// @param primaryGid the gid already used for `--regid`
    /// @param procStatus `/proc/self/status` contents, or `null`
    /// @return the supplementary gids, ascending
    static List<Integer> supplementaryGids(@Nullable String groupFile, @Nullable String userName,
                                           int primaryGid, @Nullable String procStatus) {
        java.util.TreeSet<Integer> gids = new java.util.TreeSet<>();
        java.util.Set<Integer> known = new java.util.HashSet<>();
        if (groupFile != null) {
            for (String line : groupFile.split("\\R")) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] fields = line.split(":", -1);
                if (fields.length < 4) {
                    continue;
                }
                int gid;
                try {
                    gid = Integer.parseInt(fields[2].trim());
                } catch (NumberFormatException e) {
                    continue;
                }
                if (gid <= 0) {
                    continue;
                }
                known.add(gid);
                if (userName != null) {
                    for (String member : fields[3].split(",")) {
                        if (member.trim().equals(userName)) {
                            gids.add(gid);
                            break;
                        }
                    }
                }
            }
        }
        // With no group file there is no name to check a gid against; the
        // container's own supplementary groups are then the only evidence of
        // what the image meant to grant the agent (render, video, ...). When a
        // group file exists it decides, so an unrelated group root happens to
        // carry does not travel to the agent.
        boolean groupFileMissing = groupFile == null || groupFile.isBlank();
        if (procStatus != null) {
            for (String line : procStatus.split("\\R")) {
                if (!line.startsWith("Groups:")) {
                    continue;
                }
                for (String value : line.substring("Groups:".length()).trim().split("\\s+")) {
                    try {
                        int gid = Integer.parseInt(value);
                        // Only a group the image names, and never root's group.
                        if (gid > 0 && gid != primaryGid
                                && (groupFileMissing || known.contains(gid))) {
                            gids.add(gid);
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        gids.remove(primaryGid);
        gids.remove(0);
        return List.copyOf(gids);
    }

    /// The account name with `uid`, or `null` when the passwd file does not name it.
    static @Nullable String userNameForUid(@Nullable String passwdFile, int uid) {
        if (passwdFile == null) {
            return null;
        }
        for (String line : passwdFile.split("\\R")) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] fields = line.split(":", -1);
            if (fields.length >= 3 && fields[2].trim().equals(Integer.toString(uid))
                    && !fields[0].isBlank()) {
                return fields[0];
            }
        }
        return null;
    }

    private static String readQuietly(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /// The `setpriv` to exec, or `null` when this host has none that works.
    ///
    /// The system one is preferred: it is the version the image ships and was
    /// tested with. A minimal image has none, which is exactly what the bootstrap
    /// closure's `setpriv` is for — the child's `PATH` is not consulted by
    /// `ProcessBuilder` when it resolves a bare program name, so the absolute
    /// path has to be named here.
    ///
    /// A `PATH` hit that is really busybox is not a system `setpriv`: busybox
    /// ships a crippled applet that understands only `-d`/`--nnp`/`--inh-caps`/
    /// `--ambient-caps`, so `--reuid=…` reaches it as an unknown option and
    /// every agent launch dies before it starts. An image that links every
    /// busybox applet onto `PATH` (the "complete busybox" layout) does exactly
    /// that, so the shadow is skipped and the closure's util-linux build — the
    /// one the panel verified and registered — takes over.
    ///
    /// When neither exists (a busybox-only container that never provisioned the
    /// closure), the answer is `null`, **not** the bare name `setpriv`: that name
    /// resolves to the busybox applet and would fail every launch with
    /// `unrecognized option`. [wrap] handles the null by running the command
    /// without the drop and warning once.
    ///
    /// @return the program to exec, or `null` when there is no usable one
    private static @Nullable String setpriv() {
        java.util.Optional<String> fromPath = Executables.resolve("setpriv")
                .filter(Privileges::isRealSetpriv)
                .map(Path::toString);
        if (fromPath.isPresent()) {
            return fromPath.get();
        }
        Path bundled = bootstrapSetpriv;
        if (bundled != null && Files.isExecutable(bundled) && isRealSetpriv(bundled)) {
            return bundled.toString();
        }
        return null;
    }

    private static final java.util.Map<String, Boolean> SETPRIV_KIND_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /// Whether a `setpriv` found by name is not a multicall-binary applet.
    ///
    /// Follows the symlink chain to the file actually executed; a busybox
    /// multicall is rejected both when the target's name starts with `busybox`
    /// and when it is a *hard link* copy named `setpriv` (BusyBox images ship
    /// `/bin/setpriv` as a second link to `/bin/busybox`, which carries no
    /// symlink to follow and does not understand `--reuid=1000`). An unreadable
    /// path is kept: the caller asked for a startable program and the exec will
    /// say what is wrong better than a silent skip would.
    ///
    /// @param executable the `PATH` hit
    /// @return whether it may be run as util-linux's `setpriv`
    static boolean isRealSetpriv(Path executable) {
        Path target = executable;
        for (int depth = 0; depth < 8 && Files.isSymbolicLink(target); depth++) {
            try {
                Path next = Files.readSymbolicLink(target);
                target = next.isAbsolute() ? next : target.resolveSibling(next);
            } catch (IOException e) {
                return true;
            }
        }
        Path name = target.getFileName();
        if (name != null && name.toString().startsWith("busybox")) {
            return false;
        }
        try {
            Path real = target.toRealPath();
            String key = real + ":" + Files.size(real) + ":" + Files.getLastModifiedTime(real).toMillis();
            return SETPRIV_KIND_CACHE.computeIfAbsent(key, ignored -> !containsBusyboxBanner(real));
        } catch (IOException | RuntimeException e) {
            return true;
        }
    }

    private static boolean containsBusyboxBanner(Path file) {
        try {
            // The banner lives in .rodata, past 1 MB in BusyBox 1.36 (~1.09 MB
            // in a 1.2 MB binary), so scanning only the first 256 KB misses it.
            // The result is cached per path/size/mtime, so the whole read runs once.
            byte[] bytes = Files.readAllBytes(file);
            String text = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
            return text.contains("BusyBox v");
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /// One line for the startup banner, or `null` when there is nothing to say.
    ///
    /// Both directions are worth a line, and they are different failures. Root
    /// outside a container means the panel cannot separate an agent from its own
    /// files at all. A container whose main process is **not** root — an image
    /// that sets `USER`, or a compose file with `user:` — is the quieter one:
    /// everything still starts, but every child runs under the panel's own uid,
    /// so the split this class exists for is off and nothing else says so.
    ///
    /// @return the warning, or `null`
    public static String bannerNote() {
        if (rootOutsideContainer()) {
            return "running as root outside a container: every instance and every agent this panel "
                    + "starts runs as root too, and the panel cannot separate them from its own "
                    + "credential files (see docs/design-notes.md §7)";
        }
        if (inContainer() && euid() > 0) {
            return "this container does not run the panel as root (image USER, or `user:` in the "
                    + "compose file): instances and agents share uid " + euid() + " with the panel, "
                    + "so the UID split described in docs/security.md is NOT active — remove the "
                    + "override to get it back";
        }
        return null;
    }
}
