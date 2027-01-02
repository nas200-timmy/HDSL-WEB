/*
 * HDSL-web
 * Copyright (C) 2026 HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 */
package org.jackhuang.hmcl.dsh;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MuslGitPackagesTest {

    @Test
    void resolvesTransitiveSharedLibrariesAndVersionedPackageDeps() throws Exception {
        String index = """
                P:git
                V:2.47.3-r0
                S:1000
                D:so:libc.musl-x86_64.so.1 so:libcurl.so.4 so:libpcre2-8.so.0 cmd:git=2.47.3-r0

                P:libcurl
                V:8.10.0-r0
                D:libssl3>=3.3.0 so:libz.so.1
                p:so:libcurl.so.4=8.10.0-r0

                P:libssl3
                V:3.3.7-r2
                D:so:libcrypto.so.3

                P:libcrypto3
                V:3.3.7-r2
                p:so:libcrypto.so.3=3.3.7-r2

                P:pcre2
                V:10.43-r0
                p:so:libpcre2-8.so.0=10.43-r0

                P:zlib
                V:1.3.1-r2
                p:so:libz.so.1=1.3.1-r2
                """;
        MuslGitPackages.Index idx = MuslGitPackages.parseIndex(index);
        List<String> set = MuslGitPackages.resolveGitSet(idx);
        assertEquals("git", set.get(0));
        assertTrue(set.containsAll(List.of("git", "libcurl", "libcrypto3", "pcre2", "zlib", "libssl3")), set.toString());
        assertFalse(set.contains("musl"), set.toString());
        List<String> apks = MuslGitPackages.apkNames(idx, List.of("git", "libcrypto3"));
        assertEquals(List.of("git-2.47.3-r0.apk", "libcrypto3-3.3.7-r2.apk"), apks);
    }

    @Test
    void unpacksApkAcrossConcatenatedGzipSegmentsIntoMuslLayout(@TempDir Path dir) throws Exception {
        Path root = dir.resolve("bundle");
        Path apk = dir.resolve("git.apk");
        try (var out = Files.newOutputStream(apk)) {
            byte[] seg1 = tarOf(List.of(new Entry(".PKGINFO", '0', "pkg".getBytes(StandardCharsets.UTF_8), "")));
            byte[] seg2 = tarOf(List.of(
                    new Entry("usr/bin/git", '0', "ELF-GIT".getBytes(StandardCharsets.UTF_8), ""),
                    new Entry("usr/libexec/git-core/git", '2', new byte[0], "../../bin/git"),
                    new Entry("usr/libexec/git-core/git-remote-https", '0',
                            "REMOTE".getBytes(StandardCharsets.UTF_8), ""),
                    new Entry("usr/share/git-core/templates/info", '5', new byte[0], "")
            ));
            out.write(gzip(seg1));
            out.write(gzip(seg2));
        }
        MuslGitPackages.unpackApk(apk, true, root);
        assertEquals("ELF-GIT", Files.readString(root.resolve("libexec/git-core/git")));
        assertTrue(Files.isExecutable(root.resolve("libexec/git-core/git")));
        assertFalse(Files.isSymbolicLink(root.resolve("libexec/git-core/git")),
                "usr/bin/git is materialised as the real binary at libexec/git-core/git");
        assertEquals("REMOTE", Files.readString(root.resolve("libexec/git-core/git-remote-https")));
        assertFalse(Files.exists(root.resolve("bin/git")));

        Path depApk = dir.resolve("pcre.tar.gz");
        byte[] libSeg = tarOf(List.of(
                new Entry("usr/lib/libpcre2-8.so.0.11.2", '0', "SO".getBytes(StandardCharsets.UTF_8), ""),
                new Entry("usr/lib/libpcre2-8.so.0", '2', new byte[0], "libpcre2-8.so.0.11.2"),
                new Entry("usr/share/man/man1/x", '0', "DOC".getBytes(StandardCharsets.UTF_8), "")
        ));
        Files.write(depApk, gzip(libSeg));
        MuslGitPackages.unpackApk(depApk, false, root);
        assertEquals("SO", Files.readString(root.resolve("lib/libpcre2-8.so.0.11.2")));
        assertEquals("libpcre2-8.so.0.11.2",
                Files.readSymbolicLink(root.resolve("lib/libpcre2-8.so.0")).toString());
        assertFalse(Files.exists(root.resolve("share/man")), "man pages stay out of the bundle");
    }

    private record Entry(String name, char type, byte[] body, String link) {
    }

    private static byte[] tarOf(List<Entry> entries) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Entry e : entries) {
            byte[] hdr = new byte[512];
            byte[] nb = e.name().getBytes(StandardCharsets.UTF_8);
            System.arraycopy(nb, 0, hdr, 0, nb.length);
            writeOctal(hdr, 100, 8, e.type() == '5' ? 0755 : 0644);
            writeOctal(hdr, 124, 12, e.body().length);
            hdr[156] = (byte) e.type();
            byte[] lb = e.link().getBytes(StandardCharsets.UTF_8);
            System.arraycopy(lb, 0, hdr, 157, Math.min(100, lb.length));
            for (int i = 148; i < 156; i++) {
                hdr[i] = (byte) ' ';
            }
            long sum = 0;
            for (byte b : hdr) {
                sum += (b & 0xff);
            }
            byte[] ch = String.format("%06o", sum).getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(ch, 0, hdr, 148, ch.length);
            hdr[154] = 0;
            hdr[155] = ' ';
            out.write(hdr);
            out.write(e.body());
            int pad = (512 - (e.body().length % 512)) % 512;
            out.write(new byte[pad]);
        }
        out.write(new byte[1024]);
        return out.toByteArray();
    }

    private static void writeOctal(byte[] hdr, int off, int len, long value) {
        byte[] s = String.format("%0" + (len - 1) + "o", value).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(s, 0, hdr, off, s.length);
        hdr[off + len - 1] = 0;
    }

    private static byte[] gzip(byte[] data) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(data);
        }
        return out.toByteArray();
    }
}
