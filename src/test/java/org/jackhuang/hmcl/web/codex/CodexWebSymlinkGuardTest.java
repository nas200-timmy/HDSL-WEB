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
package org.jackhuang.hmcl.web.codex;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Agent-writable `.hdsl-codex` must never let a root panel follow pre-planted
/// symlinks when materialising Codex Web host launch directories or `.revision`
/// markers — the same contract as `PiHostSymlinkGuardTest`.
class CodexWebSymlinkGuardTest {

    @Test
    void materializeRefusesSymlinkLaunchDir(@TempDir Path data) throws Exception {
        Path home = data.resolve("home");
        Path victim = data.resolve("victim");
        Files.createDirectories(victim);
        Files.writeString(victim.resolve("keep.txt"), "keep");
        Files.setPosixFilePermissions(victim, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.createDirectories(home.resolve(".hdsl-codex"));
        Files.createSymbolicLink(home.resolve(".hdsl-codex/web-host"), victim);

        assertThrows(IOException.class, () -> CodexWebRuntime.materialize(data, home));
        assertEquals(PosixFilePermissions.fromString("rwxr-xr-x"), Files.getPosixFilePermissions(victim));
        try (Stream<Path> list = Files.list(victim)) {
            assertEquals(1L, list.count(), "victim dir must not receive host files");
        }
    }

    @Test
    void materializeRefusesSymlinkParent(@TempDir Path data) throws Exception {
        Path home = data.resolve("home");
        Path victim = data.resolve("victim");
        Files.createDirectories(victim);
        Files.createDirectories(home);
        Files.createSymbolicLink(home.resolve(".hdsl-codex"), victim);

        assertThrows(IOException.class, () -> CodexWebRuntime.materialize(data, home));
        try (Stream<Path> list = Files.list(victim)) {
            assertEquals(0L, list.count(), "victim dir must not receive host files");
        }
    }

    @Test
    void materializeProducesEntryFromBundledResources(@TempDir Path data) throws Exception {
        Path home = data.resolve("home");
        Files.createDirectories(home);
        Path entry = CodexWebRuntime.materialize(data, home);
        assertTrue(Files.isRegularFile(entry), "entry script must exist after materialize");
        assertTrue(entry.endsWith("server/codex-web-host.mjs"));
        assertTrue(Files.isRegularFile(entry.getParent().getParent().resolve("dist/index.html")),
                "the Vite dist must be materialised beside the server bundle");
        // 第二次物化是幂等的（revision 相同不重拷）。
        assertEquals(entry, CodexWebRuntime.materialize(data, home));
    }
}
