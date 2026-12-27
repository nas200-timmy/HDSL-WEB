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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// When the panel drops its children to the image's uid, and when it must not.
///
/// The rule that matters is the "must not" half: on a bare host uid 1000 belongs
/// to whoever the administrator made it, so dropping an agent to that number
/// would hand it somebody else's account. The decision therefore requires a
/// container **and** root, and both are named as inputs here so the tests do not
/// depend on the machine they run on.
class PrivilegesTest {

    @Test
    void aMarkerFileSaysContainer(@TempDir Path directory) throws Exception {
        Path marker = Files.createFile(directory.resolve("dockerenv"));
        assertTrue(Privileges.detect(marker, directory.resolve("absent"), directory.resolve("no-cgroup")));
    }

    @Test
    void podmansMarkerCountsToo(@TempDir Path directory) throws Exception {
        Path marker = Files.createFile(directory.resolve("containerenv"));
        assertTrue(Privileges.detect(directory.resolve("absent"), marker, directory.resolve("no-cgroup")));
    }

    @Test
    void aCgroupPathThatNamesARuntimeSaysContainer(@TempDir Path directory) throws Exception {
        Path cgroup = Files.writeString(directory.resolve("cgroup"),
                "0::/docker/0123456789abcdef\n");
        assertTrue(Privileges.detect(directory.resolve("absent"), directory.resolve("absent"), cgroup));

        Path systemd = Files.writeString(directory.resolve("cgroup-systemd"),
                "0::/system.slice/hdsl-web.service\n");
        assertFalse(Privileges.detect(directory.resolve("absent"), directory.resolve("absent"), systemd));
    }

    @Test
    void nothingReadableMeansNotAContainer(@TempDir Path directory) {
        assertFalse(Privileges.detect(directory.resolve("absent"), directory.resolve("absent"),
                directory.resolve("absent")));
    }

    @Test
    void droppingPrefixesSetprivAndKeepsTheCommandIntact() {
        List<String> command = List.of("/opt/node/bin/node", "--version");

        List<String> wrapped = Privileges.wrap(command, true, List.of(44, 109), "/usr/bin/setpriv");

        assertEquals("--reuid=" + Privileges.AGENT_UID, wrapped.get(1), wrapped.toString());
        assertEquals("--regid=" + Privileges.AGENT_UID, wrapped.get(2), wrapped.toString());
        assertEquals("--groups=44,109", wrapped.get(3), wrapped.toString());
        assertEquals("--", wrapped.get(4), wrapped.toString());
        assertEquals(command, wrapped.subList(5, wrapped.size()),
                "the agent's argv must arrive unchanged after the separator");
        assertEquals("/usr/bin/setpriv", wrapped.get(0), wrapped.get(0));
    }

    /// A BusyBox-only container that never provisioned the util-linux closure:
    /// the busybox `setpriv` applet rejects `--reuid=`, so prefixing a bare
    /// `setpriv` would fail every launch with `unrecognized option`. With no
    /// usable program the command runs undropped (and one warning records it),
    /// instead of being wrapped by something that cannot work.
    @Test
    void withoutAUsableSetprivTheCommandRunsUndropped() {
        List<String> command = List.of("/bin/sh", "-c", "id");

        assertEquals(command, Privileges.wrap(command, true, List.of(), null));
        assertEquals(command, Privileges.wrap(command, true, List.of(44), null));
        assertFalse(Privileges.dropActive() && Privileges.hasUsableSetpriv() == false
                        && Privileges.inContainer() && Privileges.euid() == 0,
                "a container without setpriv must report the drop as inactive");
    }

    /// A busybox applet named `setpriv` understands none of the options the
    /// panel passes (`--reuid`/`--regid`/`--groups`), so a `PATH` that links
    /// every busybox applet — the "complete busybox" image layout — breaks
    /// every agent launch unless the shadow is skipped.
    @Test
    void aBusyboxSetprivIsNotASystemSetpriv(@TempDir Path directory) throws IOException {
        assertTrue(Files.writeString(directory.resolve("busybox"), "fake") != null);
        Path shadow = Files.createSymbolicLink(directory.resolve("setpriv"),
                Path.of("busybox"));
        assertFalse(Privileges.isRealSetpriv(shadow),
                "a busybox multicall link is not util-linux's setpriv");

        Path real = Files.writeString(directory.resolve("setpriv.real"), "fake");
        assertTrue(Privileges.isRealSetpriv(real), "an ordinary file is kept");

        Path chain = Files.createSymbolicLink(directory.resolve("link"),
                Path.of("setpriv.real"));
        assertTrue(Privileges.isRealSetpriv(chain), "a link to a real file is kept");
    }

    @Test
    void noSupplementaryGroupsLeavesOnlyTheClearGroupsFlag() {
        List<String> command = List.of("/opt/node/bin/node", "--version");

        List<String> wrapped = Privileges.wrap(command, true, List.of(), "/usr/bin/setpriv");

        assertEquals("--clear-groups", wrapped.get(3), wrapped.toString());
        assertEquals("--", wrapped.get(4), wrapped.toString());
        assertEquals(command, wrapped.subList(5, wrapped.size()));
    }

    @Test
    void supplementaryGroupsComeFromTheGroupFile() {
        String groups = """
                root:x:0:
                hdsl:x:1000:
                video:x:44:hdsl
                render:x:109:hdsl
                docker:x:998:someone-else
                """;
        assertEquals(List.of(44, 109),
                Privileges.supplementaryGids(groups, "hdsl", 1000, "Groups:\t0 1000 44 109"));
    }

    @Test
    void anUnrelatedGroupRootCarriesDoesNotTravelToTheAgent() {
        String groups = """
                hdsl:x:1000:
                video:x:44:hdsl
                """;
        // The group file exists and does not name 998; root's membership is not a
        // reason to hand the agent a group the image never granted it.
        assertEquals(List.of(44),
                Privileges.supplementaryGids(groups, "hdsl", 1000, "Groups:\t0 1000 44 998"));
    }

    @Test
    void withNoGroupFileTheContainersOwnGroupsAreTheOnlyEvidence() {
        assertEquals(List.of(44, 109),
                Privileges.supplementaryGids(null, null, 1000, "Groups:\t0 1000 44 109"));
        assertEquals(List.of(),
                Privileges.supplementaryGids("", "hdsl", 1000, "Groups:\t0 1000"));
    }

    @Test
    void theAgentsNameIsReadFromPasswd() {
        String passwd = """
                root:x:0:0:root:/root:/bin/bash
                hdsl:x:1001:1001::/home/hdsl:/bin/bash
                """;
        assertEquals("hdsl", Privileges.userNameForUid(passwd, 1001));
        assertNull(Privileges.userNameForUid(passwd, 1002));
        assertNull(Privileges.userNameForUid(null, 1000));
    }

    @Test
    void notDroppingHandsTheCommandBackUntouched() {
        List<String> command = List.of("/opt/node/bin/node", "--version");
        assertEquals(command, Privileges.wrap(command, false));
        assertEquals(List.of(), Privileges.wrap(List.of(), true));
    }

    @Test
    void theAgentUidIsConfigurableBecauseSomeStorageProtectsOnlyOtherNumbers() {
        assertEquals(1000, Privileges.agentUid(null));
        assertEquals(1000, Privileges.agentUid("  "));
        assertEquals(1001, Privileges.agentUid("1001"));
        assertEquals(1000, Privileges.agentUid("not-a-number"), "a typo must not become uid 0");
        assertEquals(1000, Privileges.agentUid("0"));
        assertEquals(1000, Privileges.agentUid("70000"));
    }

    @Test
    void handingAFileToTheAgentDoesNothingWhereNobodyWasDropped(@TempDir Path directory) throws Exception {
        // The rule under test is the side effect nobody expects: on a bare deployment the panel
        // is the same person the agent is, so an ownership change here would be the panel taking
        // somebody's file. Handing over only has meaning where children were dropped.
        Path file = Files.writeString(directory.resolve("config.yaml"), "registry: https://a.example\n");
        java.util.Optional<java.util.Set<java.nio.file.attribute.PosixFilePermission>> before =
                org.jackhuang.hmcl.util.PosixPermissions.of(file);

        boolean handed = Privileges.handToAgent(
                file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-r--"));

        if (Privileges.dropsChildren()) {
            assertTrue(handed, "inside the container the file goes to the agent");
            return;
        }
        assertFalse(handed, "outside the container nothing is handed over");
        assertEquals(before, org.jackhuang.hmcl.util.PosixPermissions.of(file),
                "and the mode is left as it was");
    }

    @Test
    void handingOverChangesTheModeAsWellAsTheOwner(@TempDir Path directory) throws Exception {
        // The container's numbers are out of a test's reach, but the two calls they turn into
        // are not: chown to a uid, then chmod. Driving it with the uid the test already is keeps
        // it legal without privileges and still covers the part that can be got wrong — the
        // order. `chown` clears the setgid bit, so a mode set before it is a mode lost.
        Path file = Files.writeString(directory.resolve("config.yaml"), "registry: https://a.example\n");
        if (org.jackhuang.hmcl.util.PosixPermissions.of(file).isEmpty()) {
            return; // no mode bits on this platform: nothing this test can assert
        }
        int uid = Privileges.euid();
        int gid = egid();
        if (uid < 0 || gid < 0) {
            return;
        }

        assertTrue(Privileges.handTo(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-r--"),
                uid, gid));

        assertEquals(java.util.Set.of(
                        java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                        java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                        java.nio.file.attribute.PosixFilePermission.GROUP_READ,
                        java.nio.file.attribute.PosixFilePermission.GROUP_WRITE,
                        java.nio.file.attribute.PosixFilePermission.OTHERS_READ),
                org.jackhuang.hmcl.util.PosixPermissions.of(file).orElseThrow(),
                "the agent's pnpm has to be able to read it, and `pnpm config set` to rewrite it");
        assertEquals(uid, ((Number) Files.getAttribute(file, "unix:uid")).intValue());
        assertEquals(gid, ((Number) Files.getAttribute(file, "unix:gid")).intValue());
    }

    @Test
    void handToRefusesSymlinkWithoutTouchingTargetMode(@TempDir Path dir) throws Exception {
        Path target = dir.resolve("target.txt");
        Files.writeString(target, "secret");
        Files.setPosixFilePermissions(target, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
        Path link = dir.resolve("link");
        Files.createSymbolicLink(link, target);

        int uid = Privileges.euid();
        int gid = ((Number) Files.getAttribute(target, "unix:gid")).intValue();
        assertFalse(Privileges.handTo(link, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"), uid, gid));
        assertTrue(Files.isSymbolicLink(link));
        assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"),
                Files.getPosixFilePermissions(target));
    }

    /// The group id of this process, for the test above.
    ///
    /// @return the gid, or `-1` where the platform has no such notion
    private static int egid() {
        try {
            return (int) Files.getAttribute(Path.of("/proc/self"), "unix:gid");
        } catch (Exception e) {
            try {
                return (int) new com.sun.security.auth.module.UnixSystem().getGid();
            } catch (Exception | LinkageError ignored) {
                return -1;
            }
        }
    }

    /// The banner note exists for the two ways the UID split can be off, and
    /// they are different sentences. A machine that is neither says nothing —
    /// that is the case the note must not fire on, or operators learn to skip it.
    @Test
    void theBannerNoteSpeaksForBothWaysTheSplitCanBeOff() {
        String note = Privileges.bannerNote();
        if (Privileges.rootOutsideContainer()) {
            assertNotNull(note);
            assertTrue(note.contains("root"));
        } else if (Privileges.inContainer() && Privileges.euid() > 0) {
            // An image with `USER`, or a compose file with `user:`: everything
            // still starts, and every child shares the panel's uid.
            assertNotNull(note);
            assertTrue(note.contains("NOT active"), note);
        } else {
            assertNull(note);
        }
    }

    /// The "create it, then hand it over" pairing the three brands share. What a
    /// test can pin here is the part every caller relies on: the directory exists
    /// afterwards, nested parents included, and calling it again is a no-op rather
    /// than a failure — an instance is created once and launched many times.
    @Test
    void preparingAnAgentDirectoryCreatesItAndKeepsWorkingWhenCalledAgain(@TempDir Path directory)
            throws Exception {
        Path home = directory.resolve("instances/abc/home");
        Privileges.prepareAgentDirectory(home, Privileges.AGENT_SHARED_DIRECTORY);
        assertTrue(Files.isDirectory(home), "nested parents are created too: " + home);

        Path panel = home.resolve("panel");
        Privileges.prepareAgentDirectory(panel, Privileges.AGENT_PRIVATE_DIRECTORY);
        assertTrue(Files.isDirectory(panel));

        Path marker = Files.writeString(home.resolve("state.db"), "kept\n");
        Privileges.prepareAgentDirectory(home, Privileges.AGENT_SHARED_DIRECTORY);
        assertTrue(Files.isRegularFile(marker), "a second pass must not clear what is already there");

        // Inside the container the mode is the one asked for; outside nobody is
        // dropped, so nothing is changed (see handToAgent).
        if (Privileges.dropsChildren()) {
            assertEquals(java.util.Set.of(
                            java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                            java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE,
                            java.nio.file.attribute.PosixFilePermission.GROUP_READ,
                            java.nio.file.attribute.PosixFilePermission.GROUP_WRITE,
                            java.nio.file.attribute.PosixFilePermission.GROUP_EXECUTE,
                            java.nio.file.attribute.PosixFilePermission.OTHERS_READ,
                            java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE),
                    org.jackhuang.hmcl.util.PosixPermissions.of(home).orElseThrow(),
                    "0775: the agent writes inside it, the panel may too");
            assertEquals(Privileges.AGENT_UID,
                    ((Number) Files.getAttribute(home, "unix:uid")).intValue());
        }
    }

    /// A path that cannot be created is logged, not thrown: the caller is always a
    /// start-up path, and the tool that needs the directory reports the same thing
    /// better than an exception from here would.
    @Test
    void aDirectoryThatCannotBeCreatedDoesNotThrow(@TempDir Path directory) throws Exception {
        Path blocker = Files.writeString(directory.resolve("not-a-directory"), "x");
        Privileges.prepareAgentDirectory(blocker.resolve("below"), Privileges.AGENT_SHARED_DIRECTORY);
        assertTrue(Files.isRegularFile(blocker), "the blocker is untouched");
        assertFalse(Files.exists(blocker.resolve("below")), "and nothing was created under it");
    }

    /// Handing a whole tree over must not touch modes: such a tree holds executables
    /// (`.venv/bin/octop`), and a file mode applied to those takes the execute bit away. It
    /// must also skip symlinks — `chown` follows them, and a link inside an instance may point
    /// anywhere.
    @Test
    void handingATreeKeepsEveryModeAndFollowsNoLink(@TempDir Path directory) throws Exception {
        Path root = Files.createDirectories(directory.resolve("home"));
        Path script = Files.writeString(root.resolve("run.sh"), "#!/bin/sh\n");
        Files.setPosixFilePermissions(script, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        Path data = Files.createDirectories(root.resolve("plugins"));
        Path outside = Files.writeString(directory.resolve("outside.txt"), "x");
        Path link = root.resolve("escape");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | java.io.IOException e) {
            link = null; // no symlinks on this filesystem: the rest still holds
        }
        var before = org.jackhuang.hmcl.util.PosixPermissions.of(script);

        Privileges.handTreeToAgent(root);

        assertEquals(before, org.jackhuang.hmcl.util.PosixPermissions.of(script),
                "a tree hand-over changes owners, never modes");
        assertTrue(Files.isDirectory(data));
        if (link != null) {
            assertTrue(Files.isSymbolicLink(link), "the link itself stays a link");
        }
        assertEquals(Files.exists(outside), true, "and the file it points at is untouched");
    }

    /// The file the panel just wrote has to change hands, together with the directory that holds
    /// it — the failure this repairs is `EACCES` on the file *beside* it: the harness composes
    /// `cordis.yml` next to the `cordis.patch.yml` the panel wrote, and it runs as the agent.
    @Test
    void aWrittenFileInsideTheDataRootGoesToTheAgent(@TempDir Path directory) throws Exception {
        Path dataRoot = Files.createDirectories(directory.resolve("data"));
        Path profile = Files.createDirectories(dataRoot.resolve("instances/abc/home/profiles/web"));
        Path patch = Files.writeString(profile.resolve("cordis.patch.yml"), "[]\n");
        int fileOwner = Privileges.ownerOf(patch);
        int directoryOwner = Privileges.ownerOf(profile);

        Privileges.handWrittenFile(patch, dataRoot);

        if (!Privileges.dropsChildren()) {
            // Outside the container nobody was dropped, so nothing may move: the panel and the
            // agent are the same person and an ownership change would be taking their file.
            assertEquals(fileOwner, Privileges.ownerOf(patch));
            assertEquals(directoryOwner, Privileges.ownerOf(profile));
            return;
        }
        assertEquals(Privileges.AGENT_UID, Privileges.ownerOf(patch),
                "the agent has to be able to rewrite the patch layer");
        assertEquals(Privileges.AGENT_UID, Privileges.ownerOf(profile),
                "and to write the composed profile beside it");
    }

    /// An instance may point its home at the operator's own directory (`DshHomeMode.CUSTOM`).
    /// The hand-over is therefore limited to the panel's data root, or the first launch would
    /// take ownership of someone's files.
    @Test
    void aWrittenFileOutsideTheDataRootIsLeftAlone(@TempDir Path directory) throws Exception {
        Path dataRoot = Files.createDirectories(directory.resolve("data"));
        Path operator = Files.createDirectories(directory.resolve("operator"));
        Path file = Files.writeString(operator.resolve("settings.yaml"), "provider: x\n");
        int owner = Privileges.ownerOf(file);
        int parentOwner = Privileges.ownerOf(operator);

        Privileges.handWrittenFile(file, dataRoot);

        assertEquals(owner, Privileges.ownerOf(file));
        assertEquals(parentOwner, Privileges.ownerOf(operator));
    }

    @Test
    void exactlyOneGroupOptionIsEverEmitted() {
        // setpriv(1): --clear-groups / --keep-groups / --init-groups / --groups
        // are mutually exclusive. Passing two makes every agent launch fail, and
        // only a host whose supplementary groups are non-empty reaches the
        // combination that used to do it.
        java.util.List<java.util.List<Integer>> cases = java.util.List.of(
                java.util.List.of(), java.util.List.of(44), java.util.List.of(44, 109));
        for (java.util.List<Integer> groups : cases) {
            java.util.List<String> wrapped = Privileges.wrap(
                    java.util.List.of("true"), true, groups, "/usr/bin/setpriv");
            long options = wrapped.stream().filter(argument ->
                    argument.equals("--clear-groups") || argument.equals("--keep-groups")
                            || argument.equals("--init-groups") || argument.startsWith("--groups="))
                    .count();
            assertEquals(1, options, groups + " -> " + wrapped);
        }
    }

    /// The mode transform behind [Privileges#keepRootExecutable]: the agent may
    /// still read and run a sealed tool, but never rewrite it.
    @Test
    void sealingKeepsToolsUsableButNotRewritable() {
        assertEquals(
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"),
                Privileges.sealed(java.nio.file.attribute.PosixFilePermissions
                        .fromString("rwxrwxrwx"), false),
                "an executable stays executable, group/other write goes");
        assertEquals(
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"),
                Privileges.sealed(java.nio.file.attribute.PosixFilePermissions
                        .fromString("rw-rw-r--"), false),
                "a readable file stays readable");
        assertEquals(
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"),
                Privileges.sealed(java.nio.file.attribute.PosixFilePermissions
                        .fromString("rwxrwxr-x"), true),
                "a directory stays traversable");
        assertEquals(
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
                Privileges.sealed(java.nio.file.attribute.PosixFilePermissions
                        .fromString("rw-------"), false),
                "an owner-only file is not widened");
    }

    @Test
    void busyboxHardLinkCopyIsNotAMistakenForUtilLinuxSetpriv(@TempDir Path dir) throws Exception {
        Path busybox = dir.resolve("busybox");
        byte[] image = new byte[1_200_000];
        byte[] banner = "BusyBox v1.36.1 (2026-01-01) multi-call binary\0".getBytes(
                java.nio.charset.StandardCharsets.ISO_8859_1);
        System.arraycopy(banner, 0, image, 1_090_484, banner.length);
        Files.write(busybox, image);
        Path hardLink = dir.resolve("setpriv");
        Files.createLink(hardLink, busybox);
        assertFalse(Privileges.isRealSetpriv(hardLink),
                "a hard-linked BusyBox applet whose banner sits past 1 MB must be rejected");

        Path real = dir.resolve("real-setpriv");
        Files.writeString(real, "\u007fELF util-linux setpriv from util-linux 2.40\0--reuid\0");
        assertTrue(Privileges.isRealSetpriv(real));
    }

    @Test
    void droppedChildWithRootHomeIsRedirectedToAgentCache(@TempDir Path dataDir) {
        int otherUid = 999_999;
        var env = new java.util.HashMap<String, String>();
        env.put("HOME", "/root");
        env.put("HDSL_DATA", dataDir.toString());

        Privileges.prepareDroppedChildEnvironment(env, true, otherUid, dataDir,
                dataDir.resolve("missing-passwd-home"), List.of());

        assertEquals(dataDir.resolve("cache/agent-home").toString(), env.get("HOME"));
        assertEquals(dataDir.resolve("cache/npm").toString(), env.get("npm_config_cache"));
        assertEquals(dataDir.resolve("cache/npm").toString(), env.get("NPM_CONFIG_CACHE"));
        assertEquals(dataDir.resolve("cache/agent-home/.cache").toString(), env.get("XDG_CACHE_HOME"));
        assertEquals(dataDir.resolve("corepack").toString(), env.get("COREPACK_HOME"));
        assertTrue(Files.isDirectory(dataDir.resolve("cache/agent-home/.cache")));
        assertTrue(Files.isDirectory(dataDir.resolve("cache/npm")));
        assertTrue(Files.isDirectory(dataDir.resolve("corepack")));
    }

    @Test
    void droppedChildKeepsAnAgentWritableInstanceHome(@TempDir Path dataDir) throws Exception {
        Path instanceHome = Files.createDirectories(dataDir.resolve("instance-home"));
        Files.setPosixFilePermissions(instanceHome,
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"));
        var env = new java.util.HashMap<String, String>();
        env.put("HOME", instanceHome.toString());

        Privileges.prepareDroppedChildEnvironment(env, true, 999_999, dataDir, null, List.of());

        assertEquals(instanceHome.toString(), env.get("HOME"),
                "an instance home the agent can write must not be replaced");
        assertNull(env.get("npm_config_cache"),
                "a valid HOME needs no npm cache override unless one was set to an unwritable path");
    }

    @Test
    void noDropLeavesEnvironmentUntouched(@TempDir Path dataDir) {
        var env = new java.util.HashMap<String, String>();
        env.put("HOME", "/root");
        Privileges.prepareDroppedChildEnvironment(env, false, 999_999, dataDir, null, List.of());
        assertEquals(java.util.Map.of("HOME", "/root"), env);
    }

    @Test
    void bundledSetprivGetsItsOwnLibDirectoryBeforeChildStarts() {
        // bundled setpriv 旁边有 ../lib/libcap-ng.so.0：拼入 LD_LIBRARY_PATH 最前面
        java.util.Set<Path> existing = java.util.Set.of();
        java.util.function.Predicate<Path> fs = p -> existing.contains(p)
                || p.getFileName().toString().equals("libcap-ng.so.0");
        String bundled = "/data/toolchains/runtime-musl/musl-v1/bin/setpriv";
        String expectedLib = Path.of("/data/toolchains/runtime-musl/musl-v1/lib").toString();
        assertEquals(expectedLib, Privileges.setprivLibraryPath(bundled, null, fs));
        // 已有的 LD_LIBRARY_PATH 保留在后，不覆盖也不重复追加
        assertEquals(expectedLib + java.io.File.pathSeparator + "/usr/lib",
                Privileges.setprivLibraryPath(bundled, "/usr/lib", fs));
        assertEquals(expectedLib, Privileges.setprivLibraryPath(bundled, expectedLib, fs));
        // 系统 setpriv 旁边没有 libcap-ng.so.0 时不改动环境
        assertNull(Privileges.setprivLibraryPath("/usr/bin/setpriv", null,
                p -> p.getFileName().toString().equals("libcap-ng.so.0") && p.startsWith("/other")));

        var env = new java.util.HashMap<String, String>();
        Privileges.prepareSetprivLibraryPath(env, bundled, fs);
        assertEquals(expectedLib, env.get("LD_LIBRARY_PATH"));
    }

    @Test
    void droppedChildWithRootHomeGetsAgentXdgDirsStoreAndTmp(@TempDir Path dataDir) {
        int otherUid = 999_999;
        var env = new java.util.HashMap<String, String>();
        env.put("HOME", "/root");
        env.put("TMPDIR", "/root/tmp");
        env.put("PIP_CACHE_DIR", "/root/.cache/pip");
        env.put("UV_CACHE_DIR", "/root/.cache/uv");

        Privileges.prepareDroppedChildEnvironment(env, true, otherUid, dataDir,
                dataDir.resolve("missing-passwd-home"), List.of());

        Path agentHome = dataDir.resolve("cache/agent-home");
        assertEquals(agentHome.toString(), env.get("HOME"));
        assertEquals(dataDir.resolve("config").toString(), env.get("XDG_CONFIG_HOME"),
                "pnpm's config.yaml must live where PnpmConfigFile writes it, not /root/.config");
        assertEquals(agentHome.resolve(".local/share").toString(), env.get("XDG_DATA_HOME"));
        assertEquals(agentHome.resolve(".local/state").toString(), env.get("XDG_STATE_HOME"));
        assertEquals(dataDir.resolve("pnpm-store").toString(), env.get("PNPM_STORE_DIR"));
        assertEquals(dataDir.resolve("cache/tmp").toString(), env.get("TMPDIR"));
        assertEquals(dataDir.resolve("cache/pip").toString(), env.get("PIP_CACHE_DIR"));
        assertEquals(dataDir.resolve("cache/uv").toString(), env.get("UV_CACHE_DIR"));
        assertTrue(Files.isDirectory(dataDir.resolve("config")));
        assertTrue(Files.isDirectory(dataDir.resolve("pnpm-store")));
        assertTrue(Files.isDirectory(agentHome.resolve(".local/share")));
    }

    @Test
    void droppedChildKeepsWritableOverridesAndRedirectsRootOnes(@TempDir Path dataDir) throws Exception {
        int otherUid = 999_999;
        Path instanceHome = Files.createDirectories(dataDir.resolve("instance-home"));
        Files.setPosixFilePermissions(instanceHome,
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"));
        Path customConfig = Files.createDirectories(dataDir.resolve("custom-config"));
        Files.setPosixFilePermissions(customConfig,
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"));
        var env = new java.util.HashMap<String, String>();
        env.put("HOME", instanceHome.toString());
        env.put("XDG_CONFIG_HOME", customConfig.toString());
        env.put("XDG_DATA_HOME", "/root/.local/share");
        env.put("TMPDIR", "/tmp");

        Privileges.prepareDroppedChildEnvironment(env, true, otherUid, dataDir, null, List.of());

        assertEquals(customConfig.toString(), env.get("XDG_CONFIG_HOME"),
                "an operator's writable XDG_CONFIG_HOME is left alone");
        assertEquals(instanceHome.resolve(".local/share").toString(), env.get("XDG_DATA_HOME"),
                "a /root XDG_DATA_HOME is moved under the instance home");
        assertEquals("/tmp", env.get("TMPDIR"), "a writable system temp dir is kept");
        assertEquals(instanceHome.resolve(".config").toString(),
                Privileges.effectiveAgentHome(env, otherUid, dataDir, null).resolve(".config").toString());
    }

    @Test
    void effectiveAgentHomePrefersWritableHomeThenPasswdHomeThenDataCache(@TempDir Path dataDir)
            throws Exception {
        int otherUid = 999_999;
        Path fallback = dataDir.resolve("cache/agent-home");
        assertEquals(fallback, Privileges.effectiveAgentHome(
                java.util.Map.of("HOME", "/root"), otherUid, dataDir, dataDir.resolve("absent")));

        Path passwdHome = Files.createDirectories(dataDir.resolve("home/hdsl"));
        Files.setPosixFilePermissions(passwdHome,
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"));
        assertEquals(passwdHome, Privileges.effectiveAgentHome(
                java.util.Map.of("HOME", "/root"), otherUid, dataDir, passwdHome));

        Path explicit = Files.createDirectories(dataDir.resolve("explicit"));
        Files.setPosixFilePermissions(explicit,
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"));
        assertEquals(explicit, Privileges.effectiveAgentHome(
                java.util.Map.of("HOME", explicit.toString()), otherUid, dataDir, passwdHome));
    }

    @Test
    void writabilityIsJudgedFromModeBitsNotRootPrivilege(@TempDir Path dir) throws Exception {
        int self = (Integer) Files.getAttribute(dir, "unix:uid");
        Path privateDir = Files.createDirectory(dir.resolve("private"));
        Files.setPosixFilePermissions(privateDir,
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        assertTrue(Privileges.isWritableBy(privateDir.toString(), self, List.of()));
        assertFalse(Privileges.isWritableBy(privateDir.toString(), 999_999, List.of()),
                "0700 owned by somebody else is not writable even when the panel runs as root");
        assertFalse(Privileges.isWritableBy(dir.resolve("private/child").toString(), 999_999, List.of()),
                "a missing child inherits its nearest existing ancestor's mode");
    }

    /// Two layers that both drop (e.g. the rescue terminal built with asAgent
    /// and then PosixPty.spawn wrapping every PTY command) must not produce
    /// `setpriv … setpriv …`: the second runs as uid 1000 and its setgroups
    /// dies with "Operation not permitted". asAgent is idempotent.
    @Test
    void asAgentIsIdempotentSoLayersDoNotDoubleDrop() {
        List<String> command = List.of("/usr/bin/java", "-version");
        List<String> once = Privileges.wrap(command, true, List.of(105), "/usr/bin/setpriv");
        assertTrue(once.size() > command.size());

        assertEquals(once, Privileges.wrap(once, true, List.of(105), "/usr/bin/setpriv"),
                "an argv that already starts with the resolved setpriv is left alone");
        // Same shape spelled with a bare name / another path: recognised too.
        List<String> bare = List.of("setpriv", "--reuid=1000", "--regid=1000", "--clear-groups",
                "--", "/bin/id");
        assertEquals(bare, Privileges.wrap(bare, true, List.of(105), "/usr/bin/setpriv"));
        List<String> elsewhere = List.of("/opt/closure/bin/setpriv", "--reuid=1000", "--", "/bin/id");
        assertEquals(elsewhere, Privileges.wrap(elsewhere, true, List.of(), "/usr/bin/setpriv"));
    }

    @Test
    void asAgentStillWrapsOrdinaryCommandsAndBusyboxSetprivIsNotMistakenForADrop() {
        List<String> command = List.of("/bin/sh", "-c", "id");
        assertEquals(command, Privileges.wrap(command, true, List.of(), null),
                "no usable setpriv: command runs undropped");

        // A busybox `setpriv` (or any prefix without --reuid before --) is not a drop.
        List<String> busybox = List.of("setpriv", "-d", "--", "/bin/id");
        assertFalse(Privileges.alreadyWrapped(busybox, "/usr/bin/setpriv"));
        List<String> afterSeparator = List.of("setpriv", "--", "--reuid=1000", "/bin/id");
        assertFalse(Privileges.alreadyWrapped(afterSeparator, "/usr/bin/setpriv"),
                "--reuid after `--` is a command argument, not our prefix");
    }

    @Test
    void identityTextNamesTheAgentUserAndGroups() {
        assertEquals("hdsl", Privileges.groupNameForGid("root:x:0:\nhdsl:x:1000:\nrender:x:105:hdsl\n", 1000));
        assertEquals("render", Privileges.groupNameForGid("root:x:0:\nhdsl:x:1000:\nrender:x:105:hdsl\n", 105));
        assertNull(Privileges.groupNameForGid("hdsl:x:1000:\n", 999));
        assertNull(Privileges.groupNameForGid(null, 1000));

        assertTrue(Privileges.agentIdentityText().startsWith("uid " + Privileges.AGENT_UID),
                Privileges.agentIdentityText());
        assertTrue(Privileges.agentIdentityText().contains("gid " + Privileges.AGENT_UID),
                Privileges.agentIdentityText());
        assertTrue(Privileges.panelIdentityText().startsWith("uid "),
                Privileges.panelIdentityText());
    }

    @Test
    void aProbeBuilderDropsAndPreparesTheChildEnvironment(@TempDir Path dataDir) {
        // The builder itself wraps only when the host can drop; either way the
        // command must survive intact at the end of the argv.
        ProcessBuilder builder = Privileges.agentProcessBuilder(
                List.of("/bin/sh", "-c", "echo probe"));
        List<String> argv = builder.command();
        assertTrue(argv.size() >= 3);
        assertEquals("/bin/sh", argv.get(argv.size() - 3));
        assertEquals("-c", argv.get(argv.size() - 2));
        assertEquals("echo probe", argv.get(argv.size() - 1));
    }
}
