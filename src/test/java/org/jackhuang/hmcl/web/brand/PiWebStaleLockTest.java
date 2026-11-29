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
package org.jackhuang.hmcl.web.brand;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// pi-web guards its ownership marker with a `mkdir`-based mutex. A daemon
/// killed inside that window leaves the directory behind and upstream never
/// reclaims it, so every later start fails with `EEXIST`.
class PiWebStaleLockTest {

    private static Path lock(Path dir) {
        return dir.resolve("sessiond-owner.json.lock");
    }

    @Test
    void removesTheEmptyMutexAKilledDaemonLeftBehind(@TempDir Path dir) throws IOException {
        Path mutex = lock(dir);
        Files.createDirectory(mutex);

        assertTrue(BrandRuntime.removeStaleOwnershipLock(mutex, false));
        assertFalse(Files.exists(mutex));
    }

    @Test
    void keepsAFreshMutexWhenTheOwnerIsUnknown(@TempDir Path dir) throws IOException {
        Path mutex = lock(dir);
        Files.createDirectory(mutex);

        assertFalse(BrandRuntime.removeStaleOwnershipLock(mutex, true));
        assertTrue(Files.isDirectory(mutex));
    }

    @Test
    void removesAnOldMutexWhenTheOwnerIsUnknown(@TempDir Path dir) throws IOException {
        Path mutex = lock(dir);
        Files.createDirectory(mutex);
        Files.setLastModifiedTime(mutex, FileTime.fromMillis(System.currentTimeMillis() - 60_000));

        assertTrue(BrandRuntime.removeStaleOwnershipLock(mutex, true));
        assertFalse(Files.exists(mutex));
    }

    @Test
    void leavesANonEmptyDirectoryAlone(@TempDir Path dir) throws IOException {
        Path mutex = lock(dir);
        Files.createDirectory(mutex);
        Files.writeString(mutex.resolve("claim"), "x");

        assertFalse(BrandRuntime.removeStaleOwnershipLock(mutex, false));
        assertTrue(Files.exists(mutex.resolve("claim")));
    }

    @Test
    void ignoresAMissingLock(@TempDir Path dir) {
        assertFalse(BrandRuntime.removeStaleOwnershipLock(lock(dir), false));
    }
}
