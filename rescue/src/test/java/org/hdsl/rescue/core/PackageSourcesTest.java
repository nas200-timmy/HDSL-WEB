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

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Mirror host rewriting for every source layout, with paths and options kept.
class PackageSourcesTest {

    @Test
    void mirrorHostsAreNormalisedAndValidated() {
        assertEquals("mirrors.tuna.tsinghua.edu.cn", PackageSources.normalizeHost("mirrors.tuna.tsinghua.edu.cn"));
        assertEquals("mirrors.tuna.tsinghua.edu.cn", PackageSources.normalizeHost("  HTTPS://Mirrors.Tuna.Tsinghua.edu.cn/  "));
        assertEquals("deb.debian.org", PackageSources.normalizeHost("http://deb.debian.org"));
        assertNull(PackageSources.normalizeHost(null));
        assertNull(PackageSources.normalizeHost(""));
        assertNull(PackageSources.normalizeHost("mirrors.example.com/path"));
        assertNull(PackageSources.normalizeHost("mirrors.example.com:8080"));
        assertNull(PackageSources.normalizeHost("http://"));
        assertNull(PackageSources.normalizeHost("bad host"));
        assertNull(PackageSources.normalizeHost("foo..bar"));
        assertNull(PackageSources.normalizeHost("user@host"));
        assertNotNull(PackageSources.normalizeHost("localhost"));
    }

    @Test
    void deb822SourcesRewriteOnlyUrisHosts() {
        String content = """
                Types: deb
                URIs: http://deb.debian.org/debian
                Suites: trixie
                Components: main contrib non-free-firmware
                Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg

                Types: deb
                URIs: http://deb.debian.org/debian-security https://deb.debian.org/debian-security
                Suites: trixie-security
                Components: main
                """;
        String out = PackageSources.rewriteHost("debian.sources", content, "mirrors.tuna.tsinghua.edu.cn");
        assertNotNull(out);
        assertTrue(out.contains("URIs: http://mirrors.tuna.tsinghua.edu.cn/debian\n"), out);
        assertTrue(out.contains("URIs: http://mirrors.tuna.tsinghua.edu.cn/debian-security "
                + "https://mirrors.tuna.tsinghua.edu.cn/debian-security\n"), out);
        assertTrue(out.contains("Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg"), out);
        assertTrue(out.contains("Components: main contrib non-free-firmware"), out);
        assertNull(PackageSources.rewriteHost("debian.sources", content, "deb.debian.org"),
                "already on the target host: nothing to rewrite");
    }

    @Test
    void aptOneLineListKeepsOptionsAndComponents() {
        String content = """
                # comment
                deb [arch=amd64 signed-by=/usr/share/keyrings/x.gpg] http://deb.debian.org/debian trixie main
                deb-src http://deb.debian.org/debian trixie main
                """;
        String out = PackageSources.rewriteHost("debian.list", content, "mirrors.ustc.edu.cn");
        assertNotNull(out);
        assertTrue(out.contains("# comment"), out);
        assertTrue(out.contains("deb [arch=amd64 signed-by=/usr/share/keyrings/x.gpg] "
                + "http://mirrors.ustc.edu.cn/debian trixie main"), out);
        assertTrue(out.contains("deb-src http://mirrors.ustc.edu.cn/debian trixie main"), out);
    }

    @Test
    void alpineRepositoriesRewriteOneUrlPerLine() {
        String content = """
                # https://dl-cdn.alpinelinux.org
                https://dl-cdn.alpinelinux.org/alpine/v3.20/main
                https://dl-cdn.alpinelinux.org/alpine/v3.20/community
                """;
        String out = PackageSources.rewriteHost("repositories", content, "mirrors.aliyun.com");
        assertNotNull(out);
        assertTrue(out.contains("https://mirrors.aliyun.com/alpine/v3.20/main"), out);
        assertTrue(out.contains("https://mirrors.aliyun.com/alpine/v3.20/community"), out);
        assertTrue(out.contains("# https://dl-cdn.alpinelinux.org"), "comments stay untouched");
    }

    @Test
    void repoFilesRewriteBaseurlButLeaveMirrorlistAlone() {
        String fedora = """
                [fedora]
                name=Fedora $releasever
                #baseurl=http://dl.fedoraproject.org/pub/fedora/linux/releases/$releasever/Everything/$basearch/os/
                metalink=https://mirrors.fedoraproject.org/metalink?repo=fedora-$releasever
                """;
        assertNull(PackageSources.rewriteHost("fedora.repo", fedora, "mirrors.tuna.tsinghua.edu.cn"),
                "mirrorlist/metalink only: reported instead of mangled");

        String baseUrl = """
                [base]
                name=Base
                baseurl=http://download.opensuse.org/distribution/leap/$releasever/repo/oss/
                enabled=1
                """;
        String out = PackageSources.rewriteHost("oss.repo", baseUrl, "mirrors.tuna.tsinghua.edu.cn");
        assertNotNull(out);
        assertTrue(out.contains("baseurl=http://mirrors.tuna.tsinghua.edu.cn/distribution/leap/$releasever/repo/oss/"), out);
        assertTrue(out.contains("enabled=1"), out);

        String multi = "[a]\nbaseurl=https://a.example/one http://b.example/two\n";
        String multiOut = PackageSources.rewriteHost("multi.repo", multi, "mirror.example");
        assertNotNull(multiOut);
        assertTrue(multiOut.contains("baseurl=https://mirror.example/one http://mirror.example/two"), multiOut);
    }

    @Test
    void pacmanMirrorlistRewritesServerUrls() {
        String content = """
                ## Arch Linux repository mirrorlist
                Server = https://geo.mirror.pkgbuild.com/$repo/os/$arch
                Server = http://mirror.example.org/archlinux/$repo/os/$arch
                """;
        String out = PackageSources.rewriteHost("mirrorlist", content, "mirrors.ustc.edu.cn");
        assertNotNull(out);
        assertTrue(out.contains("Server = https://mirrors.ustc.edu.cn/$repo/os/$arch"), out);
        assertTrue(out.contains("Server = http://mirrors.ustc.edu.cn/archlinux/$repo/os/$arch"), out);
        assertTrue(out.contains("## Arch Linux repository mirrorlist"), out);
    }

    @Test
    void unknownFilesAnswerNull() {
        assertNull(PackageSources.rewriteHost("notes.txt", "http://deb.debian.org/debian\n", "mirror.example"));
        assertNull(PackageSources.rewriteHost(null, "x", "mirror.example"));
        assertNull(PackageSources.rewriteHost("debian.list", "deb http://deb.debian.org/debian trixie main\n", null));
    }

    @Test
    void suggestedMirrorsMatchTheDistro() {
        List<String> debian = PackageSources.suggestedMirrors(new PackageManager.Distro("debian", "13", "Debian"));
        assertTrue(debian.contains("mirrors.tuna.tsinghua.edu.cn"));
        assertTrue(debian.contains("deb.debian.org"));
        List<String> alpine = PackageSources.suggestedMirrors(new PackageManager.Distro("alpine", "3.20", "Alpine"));
        assertTrue(alpine.contains("dl-cdn.alpinelinux.org"));
        assertTrue(alpine.contains("mirrors.aliyun.com"));
        List<String> arch = PackageSources.suggestedMirrors(new PackageManager.Distro("arch", "", "Arch"));
        assertFalse(arch.isEmpty());
        assertTrue(arch.contains("geo.mirror.pkgbuild.com"));
        assertFalse(PackageSources.suggestedMirrors(null).isEmpty());
    }
}
