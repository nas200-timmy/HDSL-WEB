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
package org.jackhuang.hmcl.web;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import org.hdsl.rescue.core.HostPlatform;
import org.jackhuang.hmcl.util.platform.Architecture;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.util.platform.Platform;
import org.jackhuang.hmcl.web.brand.Brand;
import org.jackhuang.hmcl.web.brand.BrandInstaller;
import org.jackhuang.hmcl.web.minecraft.McJavaRuntimes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 外部下载源与平台识别在 BSD / macOS / arm64 边界上的矩阵回归测试。 */
class PlatformDownloadMatrixTest {

    @Test
    void openbsdIsParsedExplicitlyAndNeverFallsIntoLinuxNodeTag() throws Exception {
        assertEquals(OperatingSystem.OPENBSD, OperatingSystem.parseOSName("OpenBSD"));
        assertEquals(OperatingSystem.FREEBSD, OperatingSystem.parseOSName("FreeBSD-14.1"));

        Method tag = Class.forName("org.jackhuang.hmcl.dsh.NodeRuntimeManager")
                .getDeclaredMethod("platformTag", Platform.class);
        tag.setAccessible(true);
        var ex = assertThrows(java.lang.reflect.InvocationTargetException.class, () ->
                tag.invoke(null, new Platform(OperatingSystem.OPENBSD, Architecture.X86_64)));
        assertTrue(String.valueOf(ex.getCause().getMessage()).contains("OpenBSD")
                        || ex.getCause().getMessage().contains("node"),
                "错误文案应引导使用系统 node 包: " + ex.getCause().getMessage());

        Method dshSupported = Class.forName("org.jackhuang.hmcl.dsh.DshVersionManager")
                .getDeclaredMethod("installableOn", OperatingSystem.class);
        dshSupported.setAccessible(true);
        assertFalse((Boolean) dshSupported.invoke(null, OperatingSystem.OPENBSD));
        assertFalse((Boolean) dshSupported.invoke(null, OperatingSystem.FREEBSD));

        Method electron = Class.forName("org.jackhuang.hmcl.web.zcode.ZcodeBuilder")
                .getDeclaredMethod("electronPlatformSupported", OperatingSystem.class);
        electron.setAccessible(true);
        assertFalse((Boolean) electron.invoke(null, OperatingSystem.OPENBSD));
        assertTrue((Boolean) electron.invoke(null, OperatingSystem.LINUX));

        assertTrue(OperatingSystem.OPENBSD.isLinuxOrBSD());
    }

    @Test
    void brandInstallMatrixBlocksUnsupportedBsdAndWindowsSourceBuilds() {
        for (Brand b : new Brand[]{Brand.HERMES, Brand.OPENCODE, Brand.GROK, Brand.COMFY}) {
            assertFalse(b.installableOn(OperatingSystem.OPENBSD), b.id() + " must not be installable on OpenBSD");
        }
        assertFalse(Brand.HERMES.installableOn(OperatingSystem.FREEBSD));
        assertFalse(Brand.COMFY.installableOn(OperatingSystem.FREEBSD));
        // 常规纯 JS npm 品牌不应被误伤
        assertTrue(Brand.KIMI.installableOn(OperatingSystem.OPENBSD));
        assertTrue(Brand.OPENCODE.installableOn(OperatingSystem.MACOS));
    }

    @Test
    void macOsJdkUnpackLayoutIsRecognized(@TempDir Path dir) throws Exception {
        Method jb = McJavaRuntimes.class.getDeclaredMethod("javaBinOf", Path.class, OperatingSystem.class);
        jb.setAccessible(true);
        Path homeBin = dir.resolve("Contents/Home/bin");
        assertDoesNotThrow(() -> Files.createDirectories(homeBin));
        Path macJava = homeBin.resolve("java");
        assertDoesNotThrow(() -> Files.writeString(macJava, "#!/bin/sh\n"));
        assertEquals(macJava, (Path) jb.invoke(null, dir, OperatingSystem.MACOS));
        // Linux 目录下不应把 Contents/Home 当成 JDK
        assertNull((Path) jb.invoke(null, dir, OperatingSystem.LINUX));
    }

    @Test
    void jdkPlatformMappingRejectsBsdAndUnknownArchInsteadOfFallingBack() throws Exception {
        Method osM = McJavaRuntimes.class.getDeclaredMethod("platformOs", OperatingSystem.class, boolean.class);
        osM.setAccessible(true);
        assertEquals("alpine-linux", osM.invoke(null, OperatingSystem.LINUX, true));
        assertEquals("mac", osM.invoke(null, OperatingSystem.MACOS, false));
        var osEx = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> osM.invoke(null, OperatingSystem.FREEBSD, false));
        assertTrue(String.valueOf(osEx.getCause().getMessage()).contains("openjdk21"));

        Method archM = McJavaRuntimes.class.getDeclaredMethod("platformArch", Architecture.class);
        archM.setAccessible(true);
        assertEquals("aarch64", archM.invoke(null, Architecture.ARM64));
        assertEquals("x64", archM.invoke(null, Architecture.X86_64));
        assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> archM.invoke(null, Architecture.RISCV64));
    }

    @Test
    void octopPortableTagsMapBothArmAndX64WithoutSilentlyChangingCpu() throws Exception {
        Method m = BrandInstaller.class.getDeclaredMethod("octopPlatform", OperatingSystem.class, Architecture.class);
        m.setAccessible(true);
        assertEquals("darwin-arm64", m.invoke(null, OperatingSystem.MACOS, Architecture.ARM64));
        assertEquals("darwin-amd64", m.invoke(null, OperatingSystem.MACOS, Architecture.X86_64));
        assertEquals("windows-arm64", m.invoke(null, OperatingSystem.WINDOWS, Architecture.ARM64));
    }

    @Test
    void operatingSystemParserStillSeparatesDarwinFromWindows() {
        // 回归：Darwin 末尾含 "win"
        assertEquals(OperatingSystem.MACOS, OperatingSystem.parseOSName("Darwin"));
        assertEquals(HostPlatform.Kind.MACOS, HostPlatform.parse("Darwin"));
    }
}
