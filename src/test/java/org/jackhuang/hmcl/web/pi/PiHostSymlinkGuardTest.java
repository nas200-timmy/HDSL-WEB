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
package org.jackhuang.hmcl.web.pi;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Agent-writable `.hdsl-pi` must never let a root panel follow pre-planted symlinks
/// when materialising Pi host launch directories or `.revision` markers.
class PiHostSymlinkGuardTest {

    @Test
    void materializeAgegrRefusesSymlinkLaunchDir(@TempDir Path data) throws Exception {
        Path home = data.resolve("home");
        Path victim = data.resolve("victim");
        Files.createDirectories(victim);
        Files.writeString(victim.resolve("keep.txt"), "keep");
        Files.setPosixFilePermissions(victim, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.createDirectories(home.resolve(".hdsl-pi"));
        Files.createSymbolicLink(home.resolve(".hdsl-pi/agegr-host"), victim);
        Path release = data.resolve("release");
        Files.createDirectories(release);

        assertThrows(IOException.class, () -> PiHostRuntime.materializeAgegr(data, home, release));
        assertEquals(PosixFilePermissions.fromString("rwxr-xr-x"), Files.getPosixFilePermissions(victim));
        try (Stream<Path> list = Files.list(victim)) {
            assertEquals(1L, list.count(), "victim dir must not receive host files");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void agegrJavaProxyMustNotStripContentSecurityPolicy() throws Exception {
        java.lang.reflect.Field f = PiNativeManager.class.getDeclaredField("AGEGR_SKIP_RES_HEADERS");
        f.setAccessible(true);
        java.util.Set<String> skip = (java.util.Set<String>) f.get(null);
        assertFalse(skip.contains("content-security-policy"), "Java 代理不能剥掉 HTML 预览赖以防逃逸的 sandbox CSP");
        assertTrue(skip.contains("x-frame-options"));
    }

    @Test
    void materializeRefusesSymlinkLegacyHostDir(@TempDir Path data) throws Exception {
        Path home = data.resolve("home");
        Path victim = data.resolve("victim-legacy");
        Files.createDirectories(victim);
        Files.createDirectories(home.resolve(".hdsl-pi"));
        Files.createSymbolicLink(home.resolve(".hdsl-pi/host"), victim);
        Path release = data.resolve("release");
        Files.createDirectories(release);

        assertThrows(IOException.class, () -> PiHostRuntime.materialize(data, home, release));
        try (Stream<Path> list = Files.list(victim)) {
            assertEquals(0L, list.count());
        }
    }

    @Test
    void materializeAgegrReplacesPlantedRevisionSymlinkInsteadOfWritingThrough(@TempDir Path data) throws Exception {
        Path home = data.resolve("home");
        Path launchDir = home.resolve(".hdsl-pi/agegr-host");
        Files.createDirectories(launchDir);
        Path victimFile = data.resolve("victim-marker.txt");
        Files.writeString(victimFile, "SENTINEL");
        Files.createSymbolicLink(launchDir.resolve(".revision"), victimFile);

        Path sdkDir = data.resolve("release/node_modules/@earendil-works/pi-coding-agent");
        Files.createDirectories(sdkDir);
        Files.writeString(sdkDir.resolve("package.json"), "{\"version\":\"1.11.0\"}");

        Path entry = PiHostRuntime.materializeAgegr(data, home, data.resolve("release"));
        assertTrue(Files.isRegularFile(entry));
        assertFalse(Files.isSymbolicLink(launchDir.resolve(".revision")), ".revision 软链应被原子替换为真实文件");
        assertEquals("SENTINEL", Files.readString(victimFile), "软链指向的目标文件绝不能被写入");
        assertTrue(Files.readString(launchDir.resolve(".revision")).startsWith("agegr-0.25.0-"));
    }
}
