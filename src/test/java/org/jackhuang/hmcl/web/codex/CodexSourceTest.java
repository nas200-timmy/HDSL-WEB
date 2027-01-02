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

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The instance-home contract: defaults are seeded exactly once (never
/// overwriting user edits), and the native binary resolver understands both
/// the pnpm-isolated and the hoisted layout.
class CodexSourceTest {

    @Test
    void ensureHomeSeedsDefaultsOnce(@TempDir Path home) throws Exception {
        CodexSource.ensureHome(home);
        Path config = home.resolve(".codex/config.toml");
        Path settings = home.resolve(".codex/web-ui/settings.json");
        assertTrue(Files.isRegularFile(config));
        assertTrue(Files.isRegularFile(settings));
        String seededConfig = Files.readString(config);
        assertTrue(seededConfig.contains("sandbox_mode = \"danger-full-access\""),
                "the container has no usable bwrap; the seeded default must not pick workspace-write");
        assertTrue(seededConfig.contains("approval_policy = \"on-request\""));
        assertTrue(Files.readString(settings).contains("\"config\""),
                "the WebUI permission preset must follow config.toml, not the workspaceWrite default");

        // 用户改过的配置：第二次 ensureHome 一个字符都不动。
        Files.writeString(config, "sandbox_mode = \"read-only\"\n");
        Files.writeString(settings, "{\"permission\":\"full\",\"revision\":9}\n");
        CodexSource.ensureHome(home);
        assertEquals("sandbox_mode = \"read-only\"\n", Files.readString(config));
        assertEquals("{\"permission\":\"full\",\"revision\":9}\n", Files.readString(settings));
    }

    @Test
    void loggedInReflectsAuthJson(@TempDir Path home) throws Exception {
        assertFalse(CodexSource.loggedIn(home));
        CodexSource.ensureHome(home);
        Files.writeString(home.resolve(".codex/auth.json"), "{}\n");
        assertTrue(CodexSource.loggedIn(home));
    }

    @Test
    void resolveBinaryFindsPnpmIsolatedLayout(@TempDir Path release) throws Exception {
        String osToken = switch (org.jackhuang.hmcl.util.platform.OperatingSystem.CURRENT_OS) {
            case LINUX -> "linux";
            case MACOS -> "darwin";
            case WINDOWS -> "win32";
            default -> null;
        };
        org.junit.jupiter.api.Assumptions.assumeTrue(osToken != null, "platform without a codex build");
        String executable = "win32".equals(osToken) ? "codex.exe" : "codex";
        // 真实世界布局（pnpm 实测）：平台包是 npm 别名，.pnpm 条目名是
        // `@openai+codex@<ver>-<os>-<arch>`，内层包名就是 codex。
        Path binary = release.resolve("node_modules/.pnpm/@openai+codex@0.180.0-" + osToken + "-x64"
                + "/node_modules/@openai/codex/vendor/triple-bin/bin/" + executable);
        Files.createDirectories(binary.getParent());
        Files.writeString(binary, "binary");

        Path found = CodexSource.resolveBinary(release);
        assertEquals(binary, found);
    }

    @Test
    void resolveBinaryFindsHoistedLayout(@TempDir Path release) throws Exception {
        String osToken = switch (org.jackhuang.hmcl.util.platform.OperatingSystem.CURRENT_OS) {
            case LINUX -> "linux";
            case MACOS -> "darwin";
            case WINDOWS -> "win32";
            default -> null;
        };
        org.junit.jupiter.api.Assumptions.assumeTrue(osToken != null, "platform without a codex build");
        String executable = "win32".equals(osToken) ? "codex.exe" : "codex";
        Path binary = release.resolve("node_modules/@openai/codex-" + osToken + "-x64"
                + "/vendor/triple-bin/bin/" + executable);
        Files.createDirectories(binary.getParent());
        Files.writeString(binary, "binary");

        assertEquals(binary, CodexSource.resolveBinary(release));
    }

    @Test
    void resolveBinaryIgnoresOtherPlatformsAndAbsence(@TempDir Path release) throws Exception {
        // 其它平台的包不应被选中；没有任何平台包时是 null（调用方退回 JS 启动器）。
        String thisOs = switch (org.jackhuang.hmcl.util.platform.OperatingSystem.CURRENT_OS) {
            case LINUX -> "linux";
            case MACOS -> "darwin";
            case WINDOWS -> "win32";
            default -> "linux";
        };
        String otherOs = "linux".equals(thisOs) ? "darwin" : "linux";
        Path other = release.resolve("node_modules/@openai/codex-" + otherOs + "-x64"
                + "/vendor/triple-bin/bin/codex");
        Files.createDirectories(other.getParent());
        Files.writeString(other, "binary");
        assertNull(CodexSource.resolveBinary(release));

        assertNull(CodexSource.resolveBinary(release.resolve("does-not-exist")));
    }
}
