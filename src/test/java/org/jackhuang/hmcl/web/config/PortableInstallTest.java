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
package org.jackhuang.hmcl.web.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.jackhuang.hmcl.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/// 自带运行时的包（jpackage 布局）怎么认、数据目录怎么跟着程序走、裁剪过的运行时缺什么。
class PortableInstallTest {

    @TempDir
    Path dir;

    @Test
    void aJpackageLayoutIsRecognisedByItsRuntimeDirectory() throws Exception {
        // <install>/app/hdsl-web.jar + <install>/runtime/ —— exe 就是 <install>/<name>.exe。
        Path install = Files.createDirectories(dir.resolve("HDSL"));
        Files.createDirectories(install.resolve("app"));
        Files.createDirectories(install.resolve("runtime").resolve("bin"));
        Path jar = Files.writeString(install.resolve("app").resolve("hdsl-web.jar"), "");

        assertEquals(install, PortableInstall.bundleHome(jar.getParent()));
        assertEquals(install.resolve("data"), PortableInstall.bundleHome(jar.getParent())
                .resolve("data"));
    }

    @Test
    void aPlainJarDirectoryIsNotABundle() throws Exception {
        Path programDir = Files.createDirectories(dir.resolve("plain"));
        Files.writeString(programDir.resolve("hdsl-web.jar"), "");

        assertNull(PortableInstall.bundleHome(programDir),
                "没有 runtime/ 就只是个放着 jar 的目录，不该把数据目录抢过去");
    }

    @Test
    void aMacBundlePutsDataBesideTheAppNotInsideIt() throws Exception {
        // <App>.app/Contents/{app,runtime}：往签过名的 bundle 里写数据会破坏签名。
        Path apps = Files.createDirectories(dir.resolve("Applications"));
        Path app = Files.createDirectories(apps.resolve("HDSL.app"));
        Path contents = Files.createDirectories(app.resolve("Contents"));
        Files.createDirectories(contents.resolve("runtime"));
        Path programDir = Files.createDirectories(contents.resolve("app"));

        assertEquals(apps, PortableInstall.bundleHome(programDir));
    }

    /// 离线兜底开关的显示条件里，「自包含包」这一条只能由布局判定——普通 jar
    /// （哪怕加了 hdsl-portable 标记）都不算，因为那时 java.home 是完整 JDK。
    @Test
    void onlyTheJpackageLayoutCountsAsABundledRuntime(@TempDir Path dir) throws Exception {
        Path plain = Files.createDirectories(dir.resolve("plain"));
        Files.writeString(plain.resolve("hdsl-web.jar"), "");
        assertNull(PortableInstall.bundleHome(plain), "普通 jar 目录不是自包含包");

        // Windows 布局：<install>/{app,runtime}
        Path install = Files.createDirectories(dir.resolve("HDSL"));
        Files.createDirectories(install.resolve("app"));
        Files.createDirectories(install.resolve("runtime"));
        assertEquals(install, PortableInstall.bundleHome(install.resolve("app")),
                "app/ 旁边有 runtime/ 才算自包含包");

        // Linux 布局：<install>/lib/{app,runtime} + <install>/bin —— 数据要落在
        // <install>/data，不能钻进 lib/ 里（那里会被当成程序文件一起删）。
        Path linux = Files.createDirectories(dir.resolve("HDSL-linux"));
        Files.createDirectories(linux.resolve("bin"));
        Files.createDirectories(linux.resolve("lib/app"));
        Files.createDirectories(linux.resolve("lib/runtime"));
        assertEquals(linux, PortableInstall.bundleHome(linux.resolve("lib/app")),
                "Linux 的 lib 层要往上走一级");
    }

    @Test
    void aFullJdkIsMissingNothing() {
        assertEquals(List.of(), PortableInstall.missingModules(),
                "开发/服务器上是完整 JDK，一个模块都不该缺");
    }

    @Test
    void theModuleListCoversWhatTheTwoJarsActuallyNeed() {
        // jdeps --print-module-deps 对 studio.jar 的输出里有这四项，裁剪时必须都在。
        for (String module : List.of("java.desktop", "java.sql", "java.net.http", "java.naming")) {
            assertTrue(PortableInstall.REQUIRED_MODULES.contains(module),
                    "studio.jar 需要 " + module);
        }
        // 实测教训：最小清单裁出来的 runtime 起 MC 1.21.11 死在
        // `No jar file system provider found`——缺的就是 jdk.zipfs，报错里没「模块」二字。
        // 这几个是第三方程序（MC / 整合包）真正会踩到的，少一个都可能在离线兜底时炸。
        for (String module : List.of("jdk.zipfs", "jdk.unsupported", "java.xml", "jdk.charsets",
                "jdk.crypto.ec", "jdk.localedata")) {
            assertTrue(PortableInstall.REQUIRED_MODULES.contains(module),
                    "通用 JRE 那一半缺了 " + module);
        }
        // 聚合模块自己没有包，在 classpath 启动的 JVM 里不一定在 boot layer，
        // 列进来只会让 missingModules 误报。
        assertFalse(PortableInstall.REQUIRED_MODULES.contains("java.se"),
                "java.se 是聚合模块，逐个列成员更准");
        // jdeps 看不见、靠反射/服务提供者加载的三项。
        for (String module : List.of("java.logging", "jdk.crypto.ec", "jdk.localedata")) {
            assertTrue(PortableInstall.REQUIRED_MODULES.contains(module),
                    "运行时才会加载的 " + module + " 漏了就只能等用到才炸");
        }
    }

    @Test
    void windowsBelow1809OnlyLosesTheTerminalAndTheReasonSaysSo() {
        // Win7 / Win8.1 / Win10 早期：终端不可用，但**面板照常跑**——文案必须这么说，
        // 否则读起来像「整个面板不能用了」，那就成了拦启动的理由。
        for (String old : List.of("6.1", "6.3", "6.1.7601", "10.0.17134")) {
            String reason = PortableInstall.terminalUnavailableOnWindows(
                    org.jackhuang.hmcl.util.platform.OSVersion.Windows.parse(old));
            assertNotNull(reason, old + " 没有 CreatePseudoConsole");
            assertTrue(reason.contains("17763"), "要说清地板在哪：" + reason);
            assertTrue(reason.contains("其余功能照常"), "不能读成「面板不能用」：" + reason);
        }
        // 把机器报的实际版本说回去，方便远程诊断。
        String early = PortableInstall.terminalUnavailableOnWindows(
                org.jackhuang.hmcl.util.platform.OSVersion.Windows.parse("10.0.17134"));
        assertNotNull(early);
        assertTrue(early.contains("17134"), early);
    }

    @Test
    void windows1809AndLaterAndNonWindowsSayNothing() {
        for (String ok : List.of("10.0.17763", "10.0.19045", "10.0.22000", "10.0.22631")) {
            assertNull(PortableInstall.terminalUnavailableOnWindows(
                    org.jackhuang.hmcl.util.platform.OSVersion.Windows.parse(ok)), ok);
        }
        // 报不出 build 时不猜：终端会在用到时自己报。
        assertNull(PortableInstall.terminalUnavailableOnWindows(
                org.jackhuang.hmcl.util.platform.OSVersion.Windows.parse("10.0")));
        assertNull(PortableInstall.terminalUnavailableOnWindows(null));
    }

    @Test
    void anExplicitDataDirAlwaysWins() throws Exception {
        Path explicit = Files.createDirectories(dir.resolve("elsewhere"));
        assertEquals(explicit.toAbsolutePath().normalize(),
                ServerConfigLoader.resolveDataDir(
                        Map.of(ServerConfigLoader.ENV_DATA_DIR, explicit.toString()), Logger.LOG));
        // 空白值不算设了：继续往下走（测试里是 classes 目录，所以落到工作目录）。
        assertEquals(Path.of("./data").toAbsolutePath().normalize(),
                ServerConfigLoader.resolveDataDir(
                        Map.of(ServerConfigLoader.ENV_DATA_DIR, "   "), Logger.LOG));
    }
}
