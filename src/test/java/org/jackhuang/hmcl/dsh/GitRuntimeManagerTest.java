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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GitRuntimeManagerTest {

    @TempDir
    Path temp;

    @Test
    void installsLinuxGitWrapperAndFindsItOnCurrent(@TempDir Path dir) throws Exception {
        Path deb = dir.resolve("fake-git.deb");
        byte[] script = "#!/bin/sh\necho 'git version 2.30.2'\n".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream tarBytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(tarBytes);
             TarArchiveOutputStream tar = new TarArchiveOutputStream(gz)) {
            for (String path : List.of("./usr/bin/git", "./usr/lib/git-core/git")) {
                TarArchiveEntry entry = new TarArchiveEntry(path);
                entry.setSize(script.length);
                entry.setMode(0755);
                tar.putArchiveEntry(entry);
                tar.write(script);
                tar.closeArchiveEntry();
            }
        }
        try (ArArchiveOutputStream ar = new ArArchiveOutputStream(Files.newOutputStream(deb))) {
            byte[] control = "2.0\n".getBytes(StandardCharsets.US_ASCII);
            ar.putArchiveEntry(new ArArchiveEntry("debian-binary", control.length));
            ar.write(control);
            ar.closeArchiveEntry();
            ar.putArchiveEntry(new ArArchiveEntry("data.tar.gz", tarBytes.size()));
            ar.write(tarBytes.toByteArray());
            ar.closeArchiveEntry();
        }
        String sha = BootstrapRuntimeManager.sha256(deb);
        BootstrapCatalog.ToolchainArtifact artifact = new BootstrapCatalog.ToolchainArtifact(
                "git", "deb", "https://example.com/git.deb", sha, Files.size(deb),
                List.of(
                        new BootstrapCatalog.Include("usr/bin/git", "bin"),
                        new BootstrapCatalog.Include("usr/lib/git-core/", "lib/git-core")));
        BootstrapCatalog.Git git = new BootstrapCatalog.Git("test-1", null,
                new BootstrapCatalog.Linux("2.30.2-test", java.util.Map.of("x64", List.of(artifact))));
        BootstrapCatalog.Catalog catalog = new BootstrapCatalog.Catalog(2, "", null, List.of(),
                null, null, null, null, git);
        GitRuntimeManager manager = new GitRuntimeManager(dir.resolve("store"), catalog,
                (url, target) -> Files.copy(deb, target));

        GitRuntimeManager.Installed installed = manager.ensure(BootstrapRuntimeManager.Progress.NONE);

        assertNotNull(installed);
        String wrapper = Files.readString(installed.binDir().resolve("git"));
        assertTrue(wrapper.startsWith("#!/bin/sh"));
        assertTrue(wrapper.contains("GIT_EXEC_PATH="));
        assertNotNull(manager.current());
        assertEquals(installed.directory(), manager.current().directory());
    }
}
