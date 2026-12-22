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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Package manager detection, command shapes and validation across the
/// supported Linux families.
class PackageManagerTest {

    private static final PackageManager.Distro DEBIAN =
            new PackageManager.Distro("debian", "13", "Debian GNU/Linux 13 (trixie)");

    private static java.util.function.Function<String, Optional<String>> finder(Map<String, String> present) {
        return name -> Optional.ofNullable(present.get(name));
    }

    private static PackageManager manager(PackageManager.Kind kind) {
        return new PackageManager(kind, kind.executable(), DEBIAN);
    }

    @Test
    void osReleaseIsParsedIntoIdVersionAndPrettyName() {
        String text = """
                PRETTY_NAME="Debian GNU/Linux 13 (trixie)"
                NAME="Debian GNU/Linux"
                VERSION_ID="13"
                VERSION_CODENAME=trixie
                ID=debian
                """;
        PackageManager.Distro d = PackageManager.parseOsRelease(text);
        assertEquals("debian", d.id());
        assertEquals("13", d.versionId());
        assertEquals("Debian GNU/Linux 13 (trixie)", d.prettyName());
        assertEquals("Debian GNU/Linux 13 (trixie)", d.label());

        PackageManager.Distro alpine = PackageManager.parseOsRelease("ID=alpine\nVERSION_ID=3.20\nPRETTY_NAME='Alpine Linux v3.20'\n");
        assertEquals("alpine", alpine.id());
        assertEquals("3.20", alpine.versionId());
        assertEquals("Alpine Linux v3.20", alpine.prettyName());

        PackageManager.Distro empty = PackageManager.parseOsRelease(null);
        assertEquals("unknown", empty.id());
    }

    @Test
    void detectionPicksTheFirstSupportedManagerPresent() {
        Optional<PackageManager> apt = PackageManager.detect(DEBIAN, finder(Map.of(
                "apt-get", "/usr/bin/apt-get", "apt-cache", "/usr/bin/apt-cache", "dpkg-query", "/usr/bin/dpkg-query")));
        assertTrue(apt.isPresent());
        assertEquals(PackageManager.Kind.APT, apt.get().kind());
        assertEquals("/usr/bin/apt-get", apt.get().executable());
        assertEquals("/usr/bin/apt-cache", apt.get().auxiliary());
        assertEquals("/usr/bin/dpkg-query", apt.get().statusTool());

        Optional<PackageManager> apk = PackageManager.detect(DEBIAN, finder(Map.of("apk", "/sbin/apk")));
        assertEquals(PackageManager.Kind.APK, apk.orElseThrow().kind());
        assertEquals("/sbin/apk", apk.get().auxiliary(), "apk is its own auxiliary");
        assertEquals("/sbin/apk", apk.get().statusTool());

        for (Map.Entry<PackageManager.Kind, String> caseOf : List.of(
                Map.entry(PackageManager.Kind.DNF, "dnf"),
                Map.entry(PackageManager.Kind.YUM, "yum"),
                Map.entry(PackageManager.Kind.ZYPPER, "zypper"),
                Map.entry(PackageManager.Kind.PACMAN, "pacman"))) {
            Optional<PackageManager> found = PackageManager.detect(DEBIAN, finder(Map.of(
                    caseOf.getValue(), "/usr/bin/" + caseOf.getValue(),
                    "rpm", "/usr/bin/rpm")));
            assertTrue(found.isPresent(), "expected " + caseOf.getKey());
            assertEquals(caseOf.getKey(), found.get().kind());
            if (caseOf.getKey() != PackageManager.Kind.PACMAN) {
                assertEquals("/usr/bin/rpm", found.get().statusTool());
            }
        }

        assertTrue(PackageManager.detect(DEBIAN, finder(Map.of())).isEmpty(),
                "no manager at all is reported as empty, not guessed");
    }

    @Test
    void packageNamesQueriesAndBinariesAreValidated() throws Exception {
        assertEquals("nodejs", PackageManager.validatePackage(" nodejs "));
        assertEquals("libstdc++6", PackageManager.validatePackage("libstdc++6"));
        assertEquals("g++", PackageManager.validatePackage("g++"));
        assertEquals("python3-pip", PackageManager.validatePackage("python3-pip"));
        assertEquals("pkg=1:2.3~beta", PackageManager.validatePackage("pkg=1:2.3~beta"));
        for (String bad : List.of("-rf", "--allow-downgrades", "a b", "a;rm -rf /", "../x",
                "foo/bar", "", "pkg\nrm", "a&&b")) {
            assertThrows(ToolException.class, () -> PackageManager.validatePackage(bad), "should reject: " + bad);
        }
        assertThrows(ToolException.class, () -> PackageManager.validatePackage(null));

        assertEquals("node", PackageManager.validateQuery("node"));
        assertEquals("gcc build-essential", PackageManager.validateQuery("gcc build-essential"));
        assertThrows(ToolException.class, () -> PackageManager.validateQuery("-y"));
        assertThrows(ToolException.class, () -> PackageManager.validateQuery("a\nb"));
        assertThrows(ToolException.class, () -> PackageManager.validateQuery("  "));

        assertEquals("node", PackageManager.validateBinary("node"));
        assertEquals("mkfs.ext4", PackageManager.validateBinary("mkfs.ext4"));
        assertThrows(ToolException.class, () -> PackageManager.validateBinary("-x"));
        assertThrows(ToolException.class, () -> PackageManager.validateBinary("/usr/bin/node"));
    }

    @Test
    void everyFamilyBuildsFixedArgvForEveryAction() {
        PackageManager apt = manager(PackageManager.Kind.APT);
        assertEquals(List.of("apt-cache", "search", "nodejs"), apt.searchCommand("nodejs"));
        assertEquals(List.of("apt-cache", "show", "gcc"), apt.infoCommand("gcc"));
        assertEquals(List.of("dpkg-query", "-W", "-f=${binary:Package}\\t${Status}\\t${Version}\\n", "gcc"),
                apt.statusCommand(List.of("gcc")));
        assertEquals(List.of("apt-get", "update"), apt.updateCommand());
        assertEquals(List.of("apt-get", "install", "-y", "--no-install-recommends", "nodejs", "gcc"),
                apt.installCommand(List.of("nodejs", "gcc")));
        assertEquals(List.of("apt-get", "remove", "-y", "nodejs"), apt.removeCommand(List.of("nodejs")));

        PackageManager apk = manager(PackageManager.Kind.APK);
        assertEquals(List.of("apk", "search", "-v", "nodejs"), apk.searchCommand("nodejs"));
        assertEquals(List.of("apk", "add", "--no-cache", "nodejs"), apk.installCommand(List.of("nodejs")));
        assertEquals(List.of("apk", "del", "nodejs"), apk.removeCommand(List.of("nodejs")));
        assertEquals(List.of("apk", "update"), apk.updateCommand());
        assertEquals(List.of("apk", "info", "-e", "-v", "nodejs"), apk.singleStatusCommand("nodejs"));

        PackageManager dnf = manager(PackageManager.Kind.DNF);
        assertEquals(List.of("dnf", "-q", "search", "nodejs"), dnf.searchCommand("nodejs"));
        assertEquals(List.of("dnf", "install", "-y", "nodejs"), dnf.installCommand(List.of("nodejs")));
        assertEquals(List.of("dnf", "-q", "makecache"), dnf.updateCommand());
        assertEquals(List.of("dnf", "remove", "-y", "nodejs"), dnf.removeCommand(List.of("nodejs")));

        PackageManager yum = manager(PackageManager.Kind.YUM);
        assertEquals(List.of("yum", "install", "-y", "nodejs"), yum.installCommand(List.of("nodejs")));

        PackageManager zypper = manager(PackageManager.Kind.ZYPPER);
        assertEquals(List.of("zypper", "--non-interactive", "install", "nodejs"),
                zypper.installCommand(List.of("nodejs")));
        assertEquals(List.of("zypper", "--non-interactive", "refresh"), zypper.updateCommand());
        assertEquals(List.of("zypper", "--non-interactive", "remove", "nodejs"),
                zypper.removeCommand(List.of("nodejs")));
        assertEquals(List.of("zypper", "--non-interactive", "--no-refresh", "search", "nodejs"),
                zypper.searchCommand("nodejs"));

        PackageManager pacman = manager(PackageManager.Kind.PACMAN);
        assertEquals(List.of("pacman", "-Ss", "nodejs"), pacman.searchCommand("nodejs"));
        assertEquals(List.of("pacman", "-S", "--noconfirm", "--needed", "nodejs"),
                pacman.installCommand(List.of("nodejs")));
        assertEquals(List.of("pacman", "-R", "--noconfirm", "nodejs"), pacman.removeCommand(List.of("nodejs")));
        assertEquals(List.of("pacman", "-Sy", "--noconfirm"), pacman.updateCommand());
        assertEquals(List.of("pacman", "-Q", "nodejs"), pacman.singleStatusCommand("nodejs"));
    }

    @Test
    void sourceFilesAreLocatedPerDistributionLayout(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("etc/apt/sources.list.d"));
        Files.writeString(root.resolve("etc/apt/sources.list"), "deb http://deb.debian.org/debian trixie main\n");
        Files.writeString(root.resolve("etc/apt/sources.list.d/debian.sources"), "Types: deb\nURIs: http://deb.debian.org/debian\n");
        Files.writeString(root.resolve("etc/apt/sources.list.d/old.list"), "deb http://deb.debian.org/debian bookworm main\n");
        Files.writeString(root.resolve("etc/apt/sources.list.d/ignore.txt"), "not a source\n");
        List<Path> apt = manager(PackageManager.Kind.APT).sourceFiles(root);
        assertEquals(3, apt.size(), apt.toString());
        assertTrue(apt.contains(root.resolve("etc/apt/sources.list.d/debian.sources")));
        assertTrue(apt.contains(root.resolve("etc/apt/sources.list.d/old.list")));
        assertFalse(apt.contains(root.resolve("etc/apt/sources.list.d/ignore.txt")));

        Files.createDirectories(root.resolve("etc/apk"));
        Files.writeString(root.resolve("etc/apk/repositories"), "https://dl-cdn.alpinelinux.org/alpine/v3.20/main\n");
        assertEquals(List.of(root.resolve("etc/apk/repositories")),
                manager(PackageManager.Kind.APK).sourceFiles(root));

        Files.createDirectories(root.resolve("etc/yum.repos.d"));
        Files.writeString(root.resolve("etc/yum.repos.d/fedora.repo"), "[fedora]\nbaseurl=http://dl.fedoraproject.org/pub/fedora\n");
        assertEquals(List.of(root.resolve("etc/yum.repos.d/fedora.repo")),
                manager(PackageManager.Kind.DNF).sourceFiles(root));
        assertEquals(List.of(root.resolve("etc/yum.repos.d/fedora.repo")),
                manager(PackageManager.Kind.YUM).sourceFiles(root));

        Files.createDirectories(root.resolve("etc/zypp/repos.d"));
        Files.writeString(root.resolve("etc/zypp/repos.d/oss.repo"), "[oss]\nbaseurl=http://download.opensuse.org/distribution\n");
        assertEquals(List.of(root.resolve("etc/zypp/repos.d/oss.repo")),
                manager(PackageManager.Kind.ZYPPER).sourceFiles(root));

        Files.createDirectories(root.resolve("etc/pacman.d"));
        Files.writeString(root.resolve("etc/pacman.d/mirrorlist"), "Server = https://geo.mirror.pkgbuild.com/$repo/os/$arch\n");
        assertEquals(List.of(root.resolve("etc/pacman.d/mirrorlist")),
                manager(PackageManager.Kind.PACMAN).sourceFiles(root));
    }

    @Test
    void pathResolutionReportsTheFirstMatchAndEveryShadowedCopy(@TempDir Path dir) throws Exception {
        Path first = Files.createDirectories(dir.resolve("first"));
        Path second = Files.createDirectories(dir.resolve("second"));
        Path bin1 = first.resolve("node");
        Path bin2 = second.resolve("node");
        Files.writeString(bin1, "#!/bin/sh\n");
        Files.writeString(bin2, "#!/bin/sh\n");
        Files.setPosixFilePermissions(bin1, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.setPosixFilePermissions(bin2, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.writeString(second.resolve("not-executable"), "x");

        List<String> matches = PackageManager.resolveInPath("node", first + ":" + second);
        assertEquals(List.of(bin1.toAbsolutePath().normalize().toString(),
                bin2.toAbsolutePath().normalize().toString()), matches);
        assertTrue(PackageManager.resolveInPath("not-executable", second.toString()).isEmpty());
        assertTrue(PackageManager.resolveInPath("node", null).isEmpty());
    }

    @Test
    void describeNamesTheManagerAndDistro() {
        String text = manager(PackageManager.Kind.APT).describe();
        assertTrue(text.contains("Debian/Ubuntu apt"), text);
        assertTrue(text.contains("Debian GNU/Linux 13"), text);
    }

    @Test
    void detectsBsdAndBrewManagersPerHostOsWithoutCrossMatching() {
        java.util.function.Function<String, java.util.Optional<String>> finder = name -> {
            if (name.equals("pkg") || name.equals("pkg_add") || name.equals("pkg_info")
                    || name.equals("apt-get")) {
                return java.util.Optional.of("/usr/bin/" + name);
            }
            return java.util.Optional.empty();
        };
        var bsd = PackageManager.detectFor(HostPlatform.Kind.FREEBSD,
                new PackageManager.Distro("unknown", "", "unknown"), finder);
        assertTrue(bsd.isPresent());
        assertEquals(PackageManager.Kind.FREEBSD_PKG, bsd.get().kind());
        assertFalse(PackageManager.detectFor(HostPlatform.Kind.FREEBSD,
                new PackageManager.Distro("unknown", "", "unknown"),
                name -> name.equals("apt-get") ? java.util.Optional.of("/usr/bin/apt-get") : java.util.Optional.empty()).isPresent(),
                "FreeBSD 上绝不能把 PATH 里的 apt-get 认成包管理器");

        var obsd = PackageManager.detectFor(HostPlatform.Kind.OPENBSD,
                new PackageManager.Distro("unknown", "", "unknown"), finder);
        assertTrue(obsd.isPresent());
        assertEquals(PackageManager.Kind.OPENBSD_PKG, obsd.get().kind());
        assertEquals(List.of("/usr/bin/pkg_info", "-e", "node"), obsd.get().singleStatusCommand("node"));
        assertTrue(obsd.get().removeCommand(List.of("node")).get(0).endsWith("pkg_delete"));
    }

    @Test
    void freeBsdAndBrewCommandMappingsAreNonInteractive() {
        PackageManager fbsd = new PackageManager(PackageManager.Kind.FREEBSD_PKG, "/usr/local/sbin/pkg",
                new PackageManager.Distro("freebsd", "14", "FreeBSD"));
        assertEquals(List.of("/usr/local/sbin/pkg", "install", "-y", "nodejs"), fbsd.installCommand(List.of("nodejs")));
        assertEquals(List.of("/usr/local/sbin/pkg", "info", "-e", "nodejs"), fbsd.singleStatusCommand("nodejs"));

        PackageManager brew = new PackageManager(PackageManager.Kind.BREW, "/opt/homebrew/bin/brew",
                new PackageManager.Distro("macos", "", "macOS"));
        assertTrue(brew.runsAsNonRootUser());
        assertEquals(List.of("/opt/homebrew/bin/brew", "install", "ffmpeg"), brew.installCommand(List.of("ffmpeg")));
        assertEquals(List.of(), brew.sourceFiles(java.nio.file.Path.of("/")));
    }
}
