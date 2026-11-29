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
package org.jackhuang.hmcl.web.terminal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/// Where the OpenCode TUI's native binary is, across the layouts the npm
/// packages have used.
class OpencodeTuiTest {

    private static Path touch(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "");
        return file;
    }

    @Test
    void findsTheOneXBinary(@TempDir Path packageDir) throws IOException {
        Path expected = touch(packageDir.resolve("node_modules/opencode-ai/bin/opencode.exe"));
        assertEquals(expected, OpencodeTui.resolveBinary(packageDir));
    }

    @Test
    void findsTheTwoXBinaryInTheScopedCliPackage(@TempDir Path packageDir) throws IOException {
        Path expected = touch(packageDir.resolve("node_modules/@opencode/cli/bin/opencode.exe"));
        assertEquals(expected, OpencodeTui.resolveBinary(packageDir));
    }

    @Test
    void findsThePlatformPackageInsidePnpmStore(@TempDir Path packageDir) throws IOException {
        // pnpm's isolated layout does not link optional platform packages at
        // the top level; the binary lives under `.pnpm/<name>@<version>/...`.
        String os = switch (org.jackhuang.hmcl.util.platform.OperatingSystem.CURRENT_OS) {
            case LINUX -> "linux";
            case MACOS -> "darwin";
            case WINDOWS -> "windows";
            default -> null;
        };
        org.junit.jupiter.api.Assumptions.assumeTrue(os != null);
        String arch = switch (System.getProperty("os.arch", "").toLowerCase(java.util.Locale.ROOT)) {
            case "x86_64", "amd64" -> "x64";
            case "aarch64", "arm64" -> "arm64";
            default -> "x64";
        };
        Path expected = touch(packageDir.resolve(
                "node_modules/.pnpm/@opencode+cli-" + os + "-" + arch + "@2.4.2/node_modules"
                        + "/@opencode/cli-" + os + "-" + arch + "/bin/opencode"));
        assertEquals(expected, OpencodeTui.resolveBinary(packageDir));
    }

    @Test
    void reportsTheLayoutsItTried(@TempDir Path packageDir) {
        IOException error = assertThrows(IOException.class, () -> OpencodeTui.resolveBinary(packageDir));
        org.junit.jupiter.api.Assertions.assertTrue(error.getMessage().contains("native binary missing"));
    }
}
