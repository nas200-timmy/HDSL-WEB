/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.archive;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import org.apache.commons.compress.archivers.ar.ArArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Unified ArchiveEngine coverage across 7z/zip/tar variants/deb/rpm and security policies. */
class ArchiveEngineTest {

    @TempDir
    Path dir;

    private Path makeSampleSources() throws IOException {
        Path src = Files.createDirectories(dir.resolve("payload")).resolve("tool-v1");
        Path binDir = Files.createDirectories(src.resolve("bin"));
        Path bin = Files.writeString(binDir.resolve("hello.sh"), "#!/bin/sh\necho hello-统一引擎\n");
        if (Files.getFileStore(bin).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(bin, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        Files.writeString(src.resolve("README.md"), "中文测试内容\n");
        return dir.resolve("payload");
    }

    @Test
    void packsAndUnpacksZip7zAndAllTarVariants() throws Exception {
        Path payload = makeSampleSources();
        String[] exts = {"zip", "7z", "tar", "tar.gz", "tar.xz", "tar.bz2"};
        for (String ext : exts) {
            Path out = dir.resolve("pack." + ext);
            int n = ArchiveEngine.create(out, List.of(payload), ext);
            assertEquals(2, n, ext + " should contain two regular files");

            List<ArchiveEngine.EntryInfo> listed = ArchiveEngine.list(out, null);
            assertTrue(listed.stream().anyMatch(e -> e.name().contains("hello.sh")), ext + " list: " + listed);

            Path dest = dir.resolve("unpacked-" + ext);
            var report = ArchiveEngine.extract(out, dest, ArchiveEngine.Options.agentDefault(), null);
            assertEquals(2, report.filesWritten(), ext + " files written");
            Path unpackedScript = dest.resolve("payload/tool-v1/bin/hello.sh");
            assertTrue(Files.exists(unpackedScript), ext + " must preserve top folder");
            assertEquals("#!/bin/sh\necho hello-统一引擎\n", Files.readString(unpackedScript));
        }
        // 验证 tar.gz 的可执行位保留（与引擎内的 SKIP_LINKS 无关）
        Path script = dir.resolve("unpacked-tar.gz/payload/tool-v1/bin/hello.sh");
        assertTrue(Files.isExecutable(script), "tar.gz executable permission must be restored");
    }

    @Test
    void stripTopRemovesTopFolderForEasyRuntimeInstall() throws Exception {
        Path payload = makeSampleSources();
        Path out = dir.resolve("runtime.tar.xz");
        ArchiveEngine.create(out, List.of(payload), "tar.xz");

        Path dest = dir.resolve("flattened");
        var report = ArchiveEngine.extract(out, dest,
                ArchiveEngine.Options.agentDefault().withStripTop("1"), null);
        assertEquals(2, report.filesWritten());
        assertTrue(Files.exists(dest.resolve("tool-v1/bin/hello.sh")), "stripTop=1 去掉的是 payload，保留 tool-v1");

        Path dest2 = dir.resolve("flattened2");
        ArchiveEngine.extract(out, dest2, ArchiveEngine.Options.agentDefault().withStripTop("2"), null);
        assertTrue(Files.exists(dest2.resolve("bin/hello.sh")), "stripTop=2 直接把 hello.sh 提到目标根目录");
    }

    @Test
    void rejectsZipSlipAndLimitsSymlinkPolicies() throws Exception {
        // 构造带 ../ 越界条目的 tar 包（绕过正常 create 工具造样本）
        Path evilTar = dir.resolve("evil.tar");
        try (TarArchiveOutputStream tos = new TarArchiveOutputStream(Files.newOutputStream(evilTar))) {
            tos.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            byte[] data = "pwn".getBytes(StandardCharsets.UTF_8);
            TarArchiveEntry bad = new TarArchiveEntry("../escape.txt");
            bad.setSize(data.length);
            tos.putArchiveEntry(bad);
            tos.write(data);
            tos.closeArchiveEntry();
            tos.finish();
        }
        Path dest = dir.resolve("safe-dest");
        assertThrows(ArchiveEngine.ArchiveException.class,
                () -> ArchiveEngine.extract(evilTar, dest, ArchiveEngine.Options.agentDefault(), null));
        assertFalse(Files.exists(dir.resolve("escape.txt")), "Zip Slip entry must never be written");

        // 带软链接的 tar：SKIP_LINKS 跳过并记录，ALLOW_SAFE_LINKS 允许根内相对软链、拒绝越界软链
        Path linkTar = dir.resolve("links.tar");
        try (TarArchiveOutputStream tos = new TarArchiveOutputStream(Files.newOutputStream(linkTar))) {
            tos.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            TarArchiveEntry file = new TarArchiveEntry("real.txt");
            byte[] d = "ok".getBytes(StandardCharsets.UTF_8);
            file.setSize(d.length);
            tos.putArchiveEntry(file);
            tos.write(d);
            tos.closeArchiveEntry();

            TarArchiveEntry sym = new TarArchiveEntry("link.txt", org.apache.commons.compress.archivers.tar.TarConstants.LF_SYMLINK);
            sym.setLinkName("real.txt");
            tos.putArchiveEntry(sym);
            tos.closeArchiveEntry();

            TarArchiveEntry evilSym = new TarArchiveEntry("bad-link", org.apache.commons.compress.archivers.tar.TarConstants.LF_SYMLINK);
            evilSym.setLinkName("../../outside");
            tos.putArchiveEntry(evilSym);
            tos.closeArchiveEntry();
            tos.finish();
        }
        Path skipDest = dir.resolve("skip-links");
        var skipRep = ArchiveEngine.extract(linkTar, skipDest, ArchiveEngine.Options.agentDefault(), null);
        assertEquals(1, skipRep.filesWritten());
        assertFalse(Files.exists(skipDest.resolve("link.txt")));
        assertEquals(2, skipRep.skippedSymlinks().size());

        Path allowDest = dir.resolve("allow-links");
        assertThrows(ArchiveEngine.ArchiveException.class, () -> ArchiveEngine.extract(linkTar, allowDest,
                ArchiveEngine.Options.agentDefault().withSymlinkPolicy(ArchiveEngine.SymlinkPolicy.ALLOW_SAFE_LINKS)
                        .withOverwrite(true), null));
    }

    @Test
    void zipSymlinksAreSkippedByDefaultAndMappedNamesMatchExtraction() throws Exception {
        Path zip = dir.resolve("with-link.zip");
        byte[] content = "bin".getBytes(StandardCharsets.UTF_8);
        byte[] linkBytes = "bin".getBytes(StandardCharsets.UTF_8);
        try (org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream zos =
                     new org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(zip.toFile())) {
            org.apache.commons.compress.archivers.zip.ZipArchiveEntry file =
                    new org.apache.commons.compress.archivers.zip.ZipArchiveEntry("pkg/bin");
            file.setSize(content.length);
            file.setUnixMode(0100755);
            zos.putArchiveEntry(file);
            zos.write(content);
            zos.closeArchiveEntry();

            org.apache.commons.compress.archivers.zip.ZipArchiveEntry sym =
                    new org.apache.commons.compress.archivers.zip.ZipArchiveEntry("pkg/alias");
            sym.setSize(linkBytes.length);
            sym.setUnixMode(0120777);
            zos.putArchiveEntry(sym);
            zos.write(linkBytes);
            zos.closeArchiveEntry();
            zos.finish();
        }

        List<ArchiveEngine.EntryInfo> listed = ArchiveEngine.list(zip, null);
        assertTrue(listed.stream().anyMatch(e -> "pkg/alias".equals(e.name()) && e.linkTarget() != null),
                "zip symlink must be reported as a link in list(): " + listed);

        Path dest = dir.resolve("zip-skip");
        var report = ArchiveEngine.extract(zip, dest, ArchiveEngine.Options.agentDefault(), null);
        assertEquals(1, report.filesWritten());
        assertFalse(Files.exists(dest.resolve("pkg/alias")), "SKIP_LINKS must not write link text as a file");
        assertTrue(Files.isExecutable(dest.resolve("pkg/bin")));

        assertEquals("a/b.txt", ArchiveEngine.mapEntryName("/./a/b.txt", null));
        assertEquals("b.txt", ArchiveEngine.mapEntryName("./a/b.txt", "1"));
    }

    @Test
    void readsAndExtractsDebPackagesWithControlMetadata() throws Exception {
        // 用纯 Java 组装标准 Debian ar 结构：debian-binary + control.tar.gz + data.tar.xz
        Path controlTar = dir.resolve("control.tar.gz");
        try (TarArchiveOutputStream tos = new TarArchiveOutputStream(
                new GzipCompressorOutputStream(Files.newOutputStream(controlTar)))) {
            byte[] ctrl = "Package: hdsl-test-pkg\nVersion: 1.2.3\nArchitecture: amd64\nDepends: libc6\nDescription: Test package\n".getBytes(StandardCharsets.UTF_8);
            TarArchiveEntry e = new TarArchiveEntry("control");
            e.setSize(ctrl.length);
            tos.putArchiveEntry(e);
            tos.write(ctrl);
            tos.closeArchiveEntry();
            tos.finish();
        }
        Path dataTar = dir.resolve("data.tar.xz");
        try (TarArchiveOutputStream tos = new TarArchiveOutputStream(Files.newOutputStream(dataTar))) {
            byte[] d = "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8);
            TarArchiveEntry e = new TarArchiveEntry("./usr/bin/mytool");
            e.setMode(0755);
            e.setSize(d.length);
            tos.putArchiveEntry(e);
            tos.write(d);
            tos.closeArchiveEntry();
            tos.finish();
        }
        Path deb = dir.resolve("test.deb");
        try (ArArchiveOutputStream ar = new ArArchiveOutputStream(Files.newOutputStream(deb))) {
            for (var spec : List.of(Map.entry("debian-binary", "2.0\n".getBytes(StandardCharsets.UTF_8)),
                    Map.entry("control.tar.gz", Files.readAllBytes(controlTar)),
                    Map.entry("data.tar.xz", Files.readAllBytes(dataTar)))) {
                org.apache.commons.compress.archivers.ar.ArArchiveEntry entry =
                        new org.apache.commons.compress.archivers.ar.ArArchiveEntry(spec.getKey(), spec.getValue().length);
                ar.putArchiveEntry(entry);
                ar.write(spec.getValue());
                ar.closeArchiveEntry();
            }
            ar.finish();
        }

        Map<String, String> ctrl = ArchiveEngine.debControl(deb);
        assertEquals("hdsl-test-pkg", ctrl.get("package"));
        assertEquals("1.2.3", ctrl.get("version"));
        assertEquals("amd64", ctrl.get("architecture"));

        Path out = dir.resolve("deb-out");
        var rep = ArchiveEngine.extract(deb, out, ArchiveEngine.Options.agentDefault(), null);
        assertEquals("DEB", rep.format());
        assertEquals(1, rep.filesWritten());
        Path tool = out.resolve("usr/bin/mytool");
        assertTrue(Files.exists(tool), "data.tar entry './usr/bin/mytool' must be extracted to usr/bin/mytool");
        assertTrue(Files.isExecutable(tool));
    }

    @Test
    void parsesRpmHeaderAndExtractsGzipAndXzPayloads() throws Exception {
        for (boolean xz : new boolean[]{false, true}) {
            Path payloadTar = dir.resolve("rpm-payload-" + xz + ".tar");
            byte[] tgz;
            try (TarArchiveOutputStream tos = new TarArchiveOutputStream(Files.newOutputStream(payloadTar))) {
                byte[] d = "binary-content".getBytes(StandardCharsets.UTF_8);
                TarArchiveEntry e = new TarArchiveEntry("./usr/lib/test.so");
                e.setSize(d.length);
                tos.putArchiveEntry(e);
                tos.write(d);
                tos.closeArchiveEntry();
                tos.finish();
            }
            tgz = compressBytes(Files.readAllBytes(payloadTar), xz);

            Path rpm = writeValidRpm(dir.resolve("valid-" + xz + ".rpm"), tgz);
            byte[] extractedPayload = ArchiveEngine.readRpmPayload(rpm);
            assertArrayEquals(tgz, extractedPayload);

            Path dest = dir.resolve("rpm-out-" + xz);
            var report = ArchiveEngine.extract(rpm, dest, ArchiveEngine.Options.agentDefault(), null);
            assertEquals("RPM", report.format());
            assertEquals(1, report.filesWritten());
            assertEquals("binary-content", Files.readString(dest.resolve("usr/lib/test.so")));
        }
    }

    private static Path writeValidRpm(Path outPath, byte[] payload) throws IOException {
        byte[] sig = rpmHeaderSection(5);
        byte[] main = rpmHeaderSection(7);
        long sigTotal = 16 + 16 * 0 + 5; // indexSize=0 -> dataLen=5
        long pad = (8 - (sigTotal % 8)) % 8;
        try (var out = Files.newOutputStream(outPath)) {
            byte[] lead = new byte[96];
            lead[0] = (byte) 0xed; lead[1] = (byte) 0xab; lead[2] = (byte) 0xee; lead[3] = (byte) 0xdb;
            out.write(lead);
            out.write(sig);
            out.write(new byte[(int) pad]);
            out.write(main);
            out.write(payload);
        }
        return outPath;
    }

    private static byte[] rpmHeaderSection(int dataLen) {
        // magic 8e ad e8 01 + reserved(4B) + indexCount(4B=0) + dataLen(4B) + dataLen 字节数据
        byte[] b = new byte[16 + dataLen];
        b[0] = (byte) 0x8e; b[1] = (byte) 0xad; b[2] = (byte) 0xe8; b[3] = 1;
        int dl = dataLen;
        b[12] = (byte) (dl >>> 24); b[13] = (byte) (dl >>> 16); b[14] = (byte) (dl >>> 8); b[15] = (byte) dl;
        return b;
    }

    private static byte[] compressBytes(byte[] data, boolean xz) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        if (xz) {
            try (var out = new org.tukaani.xz.XZOutputStream(bos, new org.tukaani.xz.LZMA2Options(6))) { out.write(data); }
        } else {
            try (var out = new java.util.zip.GZIPOutputStream(bos)) { out.write(data); }
        }
        return bos.toByteArray();
    }

    @Test
    void singleFileCompressAndDecompressRoundTrips() throws Exception {
        Path f = Files.writeString(dir.resolve("data.sql"), "INSERT INTO t VALUES (1);\n".repeat(100));
        for (String ext : new String[]{".gz", ".xz", ".bz2"}) {
            Path packed = dir.resolve("data.sql" + ext);
            ArchiveEngine.compressFile(f, packed);
            Path unpacked = dir.resolve("out-" + ext + ".sql");
            ArchiveEngine.decompressSingleTo(packed, unpacked, false);
            assertEquals(Files.readString(f), Files.readString(unpacked));
        }
    }
}
