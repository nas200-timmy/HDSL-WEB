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

import org.jackhuang.hmcl.util.platform.OSVersion;
import org.jackhuang.hmcl.web.terminal.pty.ConPty;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.List;

/// 程序自己的安装位置，以及运行时有没有被裁剪过——为「自带运行时的可执行包」做准备
/// （jpackage 那类：一个 exe 带着自己的 `runtime/`，不依赖宿主装没装 JDK）。
///
/// 回答三个问题：
///
/// 1. **程序在哪**：jar 所在的目录；开发时是 `build/classes/...`，返回 `null`
///    （源码树不是「程序所在位置」，拿它当便携根会在仓库里生出 `data/`）。
/// 2. **是不是自包含包**：`<install>/app/x.jar` 旁边有 `<install>/runtime/` 就是
///    jpackage 布局。是的话数据目录默认放到 `<install>/data`，整个目录拷走就是一次
///    迁移——这正是便携版要的行为。
/// 3. **运行时缺不缺模块**：jlink 裁剪靠手工模块表，漏一个只会在用到时才炸
///    （缩略图、SQLite、TLS 各炸各的），所以启动时先点一遍名。
///
/// 打包本身（gradle 的 jpackage 配置）还没写；这个类是让它将来能落地的地基，
/// 也让「用普通 jar 跑便携版」今天就能用（放一个 [MARKER] 文件即可）。
@NotNullByDefault
public final class PortableInstall {

    /// 便携标记：程序目录下放一个这个空文件，普通 jar 也按便携模式跑（数据放旁边）。
    public static final String MARKER = "hdsl-portable";

    /// 面板与 Studio 两个 jar 需要的 java 模块。
    ///
    /// 前两段是 `jdeps --print-module-deps` 的真实输出（面板 jar 与 studio.jar 的并集）：
    ///
    /// <pre>
    /// 面板：java.base, java.desktop, java.instrument, java.net.http, java.rmi,
    ///       java.security.jgss, java.sql, java.xml.crypto, jdk.management, jdk.security.auth
    /// Studio：java.base, java.desktop, java.naming, java.net.http, java.security.jgss, java.sql
    /// </pre>
    ///
    /// 后面三项 jdeps 看不见，因为它们是被**反射 / 服务提供者**加载的，静态分析抓不到：
    ///
    /// - `java.logging`：Studio 的 slf4j 绑定是 slf4j-jdk14，运行时才绑定到 JUL
    /// - `jdk.crypto.ec`：ACME 签发的证书多是 ECDSA，握手时才加载 EC provider
    /// - `jdk.locatedata`：日期/数字的本地化；缺了中文界面会退化成英文格式
    ///
    /// 这份表是 jlink 的 `--add-modules` 依据。**jdeps 是静态分析**，改依赖后要重跑，
    /// 而且这张表还得用真实包做一次冒烟（启动 + 出一张缩略图 + 连一次 TLS）才算数。
    /// jlink 的 `--add-modules` 依据：**面板自己要的 + 能当通用 JRE 跑第三方程序**。
    ///
    /// 前半（`java.se` 之前那批之外的所有 `java.*`）是两个 jar 的
    /// `jdeps --multi-release 21 --print-module-deps` 实测并集，加上 jdeps 看不见的
    /// 反射/服务提供者加载项（`java.logging`、`jdk.crypto.ec`、`jdk.localedata`）。
    ///
    /// 后半是**故意放宽**的：自带运行时的包要能在离线环境里兜底跑 Minecraft 服务端。
    /// 这不是理论——用最小清单（只有前半那 15 个）裁出来的 runtime 起 MC 1.21.11
    /// 直接死在 `No jar file system provider found`（缺 `jdk.zipfs`），报错里
    /// 一个字都没提「模块」；换成这份清单（86 MB，比最小清单大 17 MB）同一张
    /// 服务端正常跑到 `Done`。Netty 要 `jdk.unsupported`、log4j 的 XML 配置要
    /// `java.xml`、中文 Windows 的日志要 `jdk.charsets`，都是同一类坑。
    ///
    /// **这份清单必须用真包冒烟过才算数**：启动 + 出一张缩略图（`java.desktop`）+
    /// 连一次 TLS（`jdk.crypto.ec`）+ 开一次 Studio（`java.sql`）+ 起一个 MC 服务端。
    /// 启动时面板会点一遍名（[missingModules]），缺哪个直接 WARN 出来。
    ///
    /// 注意版本：包内 runtime 跟着打包用的 JDK 走。JDK 21 的 runtime 跑不了要
    /// Java 25 的 MC 26.x——那不是清单的问题，是版本。联网环境仍然该走托管 JRE。
    public static final List<String> REQUIRED_MODULES = List.of(
            // 面板（jdeps 实测 + 反射加载的三项）
            "java.base", "java.desktop", "java.instrument", "java.logging", "java.management",
            "java.naming", "java.net.http", "java.rmi", "java.security.jgss", "java.sql",
            "java.xml.crypto", "jdk.crypto.ec", "jdk.localedata", "jdk.management",
            "jdk.security.auth",
            // 通用 JRE：第三方程序（Minecraft 服务端、整合包）会用到的那部分。
            // 不写 `java.se`：它是聚合模块、自己没有包，在 classpath 启动的 JVM 里不一定
            // 在 boot layer，会让 [missingModules] 误报——把它的成员逐个列出来更准。
            "java.compiler", "java.management.rmi", "java.prefs", "java.scripting",
            "java.security.sasl", "java.smartcardio", "java.sql.rowset", "java.transaction.xa",
            "java.xml",
            "jdk.attach", "jdk.charsets", "jdk.compiler", "jdk.crypto.cryptoki", "jdk.dynalink",
            "jdk.httpserver", "jdk.jartool", "jdk.jdwp.agent", "jdk.jfr", "jdk.jsobject",
            "jdk.management.agent", "jdk.management.jfr", "jdk.naming.dns", "jdk.naming.rmi",
            "jdk.net", "jdk.nio.mapmode", "jdk.random", "jdk.sctp", "jdk.security.jgss",
            "jdk.unsupported", "jdk.unsupported.desktop", "jdk.xml.dom", "jdk.zipfs");

    /// 浏览器终端能用的最低 Windows build：10 1809（17763），`CreatePseudoConsole` 从那
    /// 一版才有（[ConPty#REQUIRED_BUILD]）。
    ///
    /// **这不是面板的地板**：低版本系统上面板照常跑，只是终端不可用。Win7 装了能用的
    /// JVM 就该让 jar 跑起来——拦在启动那一步是错的，会为了一个用不上的功能拖垮整台
    /// 面板。exe 那边保证不了是另一回事：自带 Java 21 的包继承 JDK 21 自己的
    /// Windows 10 地板，在 Win7 上可能连 JVM 都起不来，那时用户看到的是 JVM/Windows
    /// 的报错，轮不到我们说话。
    public static final int MIN_TERMINAL_WINDOWS_BUILD = ConPty.REQUIRED_BUILD;

    private PortableInstall() {
    }

    /// 这个系统上浏览器终端不可用时返回一句说明（原因 + 面板其余功能照常），否则 `null`。
    ///
    /// 只在**确定**太旧时说话：major < 10 一定没有 ConPTY；major == 10 且报得出 build
    /// 才按 build 判。报不出 build（`os.version` 只有 major.minor）时不说——终端自己会
    /// 在用到时报 [ConPty#UNSUPPORTED_MESSAGE]，不必在这里猜。
    ///
    /// Windows 11 报的是 10.0.22000，所以 `major == 10` 这一路同时覆盖 10 和 11。
    ///
    /// @param version 当前操作系统版本
    /// @return 说明文案，或 `null`（终端可用，或非 Windows）
    public static @Nullable String terminalUnavailableOnWindows(@Nullable OSVersion version) {
        if (!(version instanceof OSVersion.Windows windows)) {
            return null;
        }
        boolean tooOld = windows.major() < 10
                || (windows.major() == 10 && windows.build() > 0
                    && windows.build() < MIN_TERMINAL_WINDOWS_BUILD);
        if (!tooOld) {
            return null;
        }
        return "这个系统低于 Windows 10 1809（build " + MIN_TERMINAL_WINDOWS_BUILD + "），"
                + "浏览器终端不可用——它依赖 CreatePseudoConsole，1809 才引入。"
                + "面板其余功能照常。这台机器报告的是 Windows " + windows.version()
                + (windows.build() > 0 ? "（build " + windows.build() + "）" : "");
    }

    /// 程序所在的目录：jar 的父目录。开发时是 classes 目录，返回 `null`。
    ///
    /// @return 程序目录，或 `null`（开发环境 / 拿不到 CodeSource）
    public static @Nullable Path programDirectory() {
        try {
            CodeSource source = PortableInstall.class.getProtectionDomain().getCodeSource();
            if (source == null || source.getLocation() == null) {
                return null;
            }
            Path location = Path.of(source.getLocation().toURI());
            // build/classes/java/main 这种目录不是「程序所在位置」：拿它当便携根，
            // 会在源码树里生出 data/，而且每个模块一个。
            if (Files.isDirectory(location)) {
                return null;
            }
            return location.toAbsolutePath().normalize().getParent();
        } catch (Exception e) {
            return null;
        }
    }

    /// 自包含包的安装目录：`<install>/app/hdsl-web.jar` 旁边有 `<install>/runtime/` 时
    /// 返回 `<install>`，否则 `null`。
    ///
    /// macOS 的 jpackage 布局是 `<App>.app/Contents/{app,runtime}`；往签过名的 bundle 里
    /// 写数据会破坏签名，所以那种情况返回 `.app` 的父目录（数据落在 .app 旁边）。
    ///
    /// @param programDir 程序目录，可为 `null`
    /// @return 安装目录，或 `null`（不是自包含包）
    public static @Nullable Path bundleHome(@Nullable Path programDir) {
        if (programDir == null) {
            return null;
        }
        Path install = programDir.getParent();
        if (install == null || !Files.isDirectory(install.resolve("runtime"))) {
            return null;
        }
        Path parent = install.getParent();
        if ("Contents".equals(String.valueOf(install.getFileName()))
                && parent != null
                && String.valueOf(parent.getFileName()).endsWith(".app")
                && parent.getParent() != null) {
            return parent.getParent();
        }
        return install;
    }

    /// 便携根目录：自包含包的安装目录优先，其次带 [MARKER] 的程序目录。
    ///
    /// @return 便携根，或 `null`（不是便携安装）
    public static @Nullable Path portableRoot() {
        Path programDir = programDirectory();
        Path bundle = bundleHome(programDir);
        if (bundle != null) {
            return bundle;
        }
        if (programDir != null && Files.exists(programDir.resolve(MARKER))) {
            return programDir;
        }
        return null;
    }

    /// 当前是不是跑在**自带运行时**里（jpackage 布局：`<install>/app/*.jar` 旁边有
    /// `<install>/runtime/`）。
    ///
    /// 那时的 `java.home` 指向包内 `runtime/`，而它是 jlink 按**面板自己**的依赖裁出来的
    /// （见 [REQUIRED_MODULES]），不是通用 JRE：拿它启动第三方程序（Minecraft 服务端、
    /// 整合包）可能因为缺模块失败，而那种报错跟「模块」两个字毫无关系（Netty 找不到
    /// `jdk.unsupported`、log4j 读不了 XML 配置之类）。所以启动第三方程序时不该把它
    /// 当默认 java——见 `McRuntime.resolveJava`。
    ///
    /// 面板自己的子进程（socket 查询 helper、Studio）**该**用它：那些代码只依赖面板
    /// 已有的模块，用包内 runtime 反而保证了版本一致。
    ///
    /// @return 是自包含包里的运行时则为 true
    public static boolean isBundledRuntime() {
        return bundleHome(programDirectory()) != null;
    }

    /// 便携根下的数据目录（`<root>/data`）。
    ///
    /// @return 数据目录，或 `null`（不是便携安装）
    public static @Nullable Path portableDataDir() {
        Path root = portableRoot();
        return root == null ? null : root.resolve("data");
    }

    /// 当前运行时里**缺**的模块（[REQUIRED_MODULES] 中不在启动模块层里的那些）。
    ///
    /// 完整 JDK 上永远是空表；只有被 jlink 裁剪过的运行时才会缺，而那正是要在启动时
    /// 喊出来的场合——等用到才炸的话，报错会出现在「生成缩略图」「连 TLS」这种
    /// 八竿子打不着的地方。
    ///
    /// @return 缺失的模块名，按名字排序
    public static List<String> missingModules() {
        ModuleLayer layer = ModuleLayer.boot();
        List<String> missing = new ArrayList<>();
        for (String name : REQUIRED_MODULES) {
            if (layer.findModule(name).isEmpty()) {
                missing.add(name);
            }
        }
        return List.copyOf(missing);
    }
}
