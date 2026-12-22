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
package org.jackhuang.hmcl.dsh;

import kala.compress.archivers.ar.ArArchiveEntry;
import kala.compress.archivers.ar.ArArchiveOutputStream;
import kala.compress.archivers.tar.TarArchiveEntry;
import kala.compress.archivers.tar.TarArchiveOutputStream;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocaleRuntimeManagerTest {

    @TempDir
    Path temp;

    @Test
    void installsCompilesLocalesAndPublishesBundle() throws Exception {
        Path deb = temp.resolve("fake-locales.deb");
        String localedef = "#!/bin/sh\n"
                + "prefix=\"\"\n"
                + "name=\"\"\n"
                + "for arg in \"$@\"; do\n"
                + "  case \"$arg\" in --prefix=*) prefix=\"${arg#--prefix=}\" ;; esac\n"
                + "  name=\"$arg\"\n"
                + "done\n"
                + "dir=\"$prefix/usr/lib/locale/$(echo \"$name\" | sed 's/UTF-8/utf8/')\"\n"
                + "mkdir -p \"$dir\"\n"
                + "echo compiled > \"$dir/LC_CTYPE\"\n";
        byte[] gzipCharmap;
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             GZIPOutputStream gz = new GZIPOutputStream(bytes)) {
            gz.write("<U0000>".getBytes(StandardCharsets.UTF_8));
            gz.finish();
            gzipCharmap = bytes.toByteArray();
        }
        writeDeb(deb, List.of(
                new Member("usr/bin/localedef", localedef.getBytes(StandardCharsets.UTF_8), 0755),
                new Member("usr/share/i18n/charmaps/UTF-8.gz", gzipCharmap, 0644),
                new Member("usr/share/i18n/locales/en_US", "LC_CTYPE\n".getBytes(StandardCharsets.UTF_8), 0644),
                new Member("lib/terminfo/x/xterm-256color", new byte[]{1, 2, 3}, 0644)));

        String sha = BootstrapRuntimeManager.sha256(deb);
        BootstrapCatalog.ToolchainArtifact artifact = new BootstrapCatalog.ToolchainArtifact(
                "fake", "deb", "https://example.com/fake.deb", sha, Files.size(deb),
                List.of(
                        new BootstrapCatalog.Include("usr/bin/localedef", "bin"),
                        new BootstrapCatalog.Include("usr/share/i18n/", "i18n"),
                        new BootstrapCatalog.Include("lib/terminfo/", "terminfo")));
        BootstrapCatalog.Locales locales = new BootstrapCatalog.Locales(
                "test-1", List.of("en_US.UTF-8"), List.of(artifact));
        BootstrapCatalog.Catalog catalog = new BootstrapCatalog.Catalog(2, "", null, List.of(),
                null, null, null, locales, null);
        LocaleRuntimeManager manager = new LocaleRuntimeManager(temp.resolve("store"), catalog,
                (url, target) -> Files.copy(deb, target));

        LocaleRuntimeManager.Installed installed = manager.ensure(BootstrapRuntimeManager.Progress.NONE);

        assertEquals("test-1", installed.version());
        assertNotNull(installed.localePath());
        assertTrue(Files.isRegularFile(installed.localePath().resolve("en_US.utf8/LC_CTYPE")));
        assertTrue(Files.isRegularFile(installed.terminfoPath().resolve("x/xterm-256color")));
        assertFalse(Files.exists(installed.directory().resolve("usr")), "temporary prefix must be cleaned");
        assertFalse(Files.exists(installed.directory().resolve("i18n/charmaps/UTF-8.gz")));
        assertEquals(installed.version(), manager.current().version());
    }

    @Test
    void failedInstallLeavesNothingBehind(@TempDir Path dir) throws Exception {
        BootstrapCatalog.ToolchainArtifact artifact = new BootstrapCatalog.ToolchainArtifact(
                "fake", "deb", "https://example.com/fake.deb", "a".repeat(64), 10,
                List.of(new BootstrapCatalog.Include("usr/bin/localedef", "bin")));
        BootstrapCatalog.Catalog catalog = new BootstrapCatalog.Catalog(2, "", null, List.of(),
                null, null, null,
                new BootstrapCatalog.Locales("bad-1", List.of("C.UTF-8"), List.of(artifact)), null);
        LocaleRuntimeManager manager = new LocaleRuntimeManager(dir.resolve("store"), catalog,
                (url, target) -> Files.writeString(target, "not a deb"));

        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
                () -> manager.ensure(BootstrapRuntimeManager.Progress.NONE));
        assertNull(manager.current());
        try (var entries = Files.list(dir.resolve("store"))) {
            assertEquals(0, entries.count(), "staging and failed target must be removed");
        }
    }

    @Test
    void hostDetectionRecognizesLocalesAndTerminfo(@TempDir Path dir) throws Exception {
        Path localeDir = dir.resolve("locale");
        Path terminfo = dir.resolve("terminfo");
        Files.createDirectories(localeDir);
        assertFalse(LocaleRuntimeManager.hostHasUtf8Locale(List.of(localeDir), Files::exists));
        Files.createDirectories(localeDir.resolve("C.utf8"));
        assertTrue(LocaleRuntimeManager.hostHasUtf8Locale(List.of(localeDir), Files::exists));

        assertFalse(LocaleRuntimeManager.hostHasXterm256Color(List.of(terminfo), Files::exists));
        Files.createDirectories(terminfo.resolve("78"));
        Files.writeString(terminfo.resolve("78/xterm-256color"), "x");
        assertTrue(LocaleRuntimeManager.hostHasXterm256Color(List.of(terminfo), Files::exists));
    }

    private record Member(String path, byte[] body, int mode) {
    }

    private static void writeDeb(Path target, List<Member> members) throws Exception {
        ByteArrayOutputStream tarBytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(tarBytes);
             TarArchiveOutputStream tar = new TarArchiveOutputStream(gz)) {
            for (Member member : members) {
                TarArchiveEntry entry = new TarArchiveEntry("./" + member.path());
                entry.setSize(member.body().length);
                entry.setMode(member.mode());
                tar.putArchiveEntry(entry);
                tar.write(member.body());
                tar.closeArchiveEntry();
            }
        }
        byte[] control = "2.0\n".getBytes(StandardCharsets.US_ASCII);
        try (ArArchiveOutputStream ar = new ArArchiveOutputStream(Files.newOutputStream(target))) {
            ArArchiveEntry debian = new ArArchiveEntry("debian-binary", control.length);
            ar.putArchiveEntry(debian);
            ar.write(control);
            ar.closeArchiveEntry();
            ArArchiveEntry data = new ArArchiveEntry("data.tar.gz", tarBytes.size());
            ar.putArchiveEntry(data);
            ar.write(tarBytes.toByteArray());
            ar.closeArchiveEntry();
        }
    }
}
