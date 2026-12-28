/*
 * HDSL
 * Copyright (C) 2026  HDSL contributors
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
package org.jackhuang.hmcl.web.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jackhuang.hmcl.dsh.BootstrapCatalog;
import org.jackhuang.hmcl.dsh.BootstrapRuntimeManager;
import org.jackhuang.hmcl.dsh.BuildToolchainManager;
import org.jackhuang.hmcl.dsh.GitRuntimeManager;
import org.jackhuang.hmcl.dsh.LocaleRuntimeManager;
import org.jackhuang.hmcl.dsh.PythonResolver;
import org.jackhuang.hmcl.dsh.PythonRuntimeManager;
import org.jackhuang.hmcl.dsh.UvRuntime;
import org.jackhuang.hmcl.util.platform.Architecture;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.web.audit.AuditLog;
import org.jackhuang.hmcl.web.auth.AuthFilter;
import org.jackhuang.hmcl.web.task.TaskService;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/// The runtime-environment page: what the panel can provide, what is already
/// here, and what it would fetch.
///
/// - `GET  /api/bootstrap`          — `{catalog, bundles: [...], generatedAt}`
/// - `POST /api/bootstrap/install`  — `{bundle}` → `{taskId}`
///
/// Every bundle names four things, because "missing libatomic" alone does not
/// tell anyone what to do: what is missing, why it will be needed, where the
/// bytes come from (URL and digest), and where they land. Installing is always
/// an explicit request; nothing here runs on a timer or on page load.
@NotNullByDefault
public final class BootstrapApiServlet extends HttpServlet {

    /// Bundles this page can provision.
    private static final List<String> BUNDLES = List.of("closure", "ca", "python",
            "toolchain", "toolchain-portable", "toolchain-gcc", "locales", "git", "uv");

    private final TaskService tasks;

    public BootstrapApiServlet(TaskService tasks) {
        this.tasks = tasks;
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        Json.write(response, report());
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if ("/preference".equals(request.getPathInfo())) {
            updatePreference(request, response);
            return;
        }
        String bundle = bundleOf(request);
        if (bundle == null || !BUNDLES.contains(bundle)) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST, "unknown_bundle: " + bundle);
            return;
        }
        if ("python".equals(bundle) && !PythonResolver.managedAllowed()) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST,
                    "python_runtime_disabled: HDSL_PYTHON_POLICY=" + PythonResolver.policy().name()
                            .toLowerCase(java.util.Locale.ROOT)
                            + " forbids downloading a shared CPython; install python3 or set"
                            + " HDSL_PYTHON");
            return;
        }
        TaskService.Task task = submit(bundle);
        AuditLog.log(AuditLog.Channel.WEB, "bootstrap.install", bundle, "submitted",
                actorOf(request), request.getRemoteAddr());
        Json.write(response, Map.of("taskId", task.id()));
    }

    private TaskService.Task submit(String bundle) {
        return switch (bundle) {
            case "closure" -> tasks.submit("bootstrap-closure", null, live -> {
                live.update("下载并校验运行时闭包", -1);
                BootstrapRuntimeManager.ensureRuntimeClosure();
                return "运行时闭包已就绪";
            });
            case "ca" -> tasks.submit("bootstrap-ca", null, live -> {
                live.update("下载并校验 CA 证书", -1);
                BootstrapRuntimeManager.ensureCaBundle();
                return "CA 证书已就绪";
            });
            case "python" -> tasks.submit("bootstrap-python", null, live -> {
                live.update("准备共享 CPython（无预编译包的平台将从官方源码编译）", -1);
                PythonRuntimeManager.Installed installed = PythonRuntimeManager.defaultManager()
                        .ensureDefault((message, fraction) -> live.update(message, fraction));
                return "CPython " + installed.version() + " 已就绪";
            });
            case "toolchain" -> tasks.submit("bootstrap-toolchain", null, live -> {
                live.update("准备构建工具链", -1);
                BuildToolchainManager.Toolchain toolchain = BuildToolchainManager.defaultManager()
                        .ensureForBuild((message, fraction) -> live.update(message, fraction),
                                live::isCancelled);
                return toolchain.portable() ? "便携构建工具链已就绪" : "宿主构建工具链可用";
            });
            case "toolchain-portable" -> tasks.submit("bootstrap-toolchain-portable", null, live -> {
                live.update("下载便携工具链", -1);
                BuildToolchainManager.Toolchain toolchain = BuildToolchainManager.defaultManager()
                        .installPortable((message, fraction) -> live.update(message, fraction),
                                live::isCancelled);
                return toolchain.portable() ? "便携工具链已就绪" : "便携工具链已是宿主工具链";
            });
            case "toolchain-gcc" -> tasks.submit("bootstrap-toolchain-gcc", null, live -> {
                live.update("下载并组装完整 GCC 工具链（含 sysroot）", -1);
                BuildToolchainManager.Toolchain toolchain = BuildToolchainManager.defaultManager()
                        .installGcc((message, fraction) -> live.update(message, fraction),
                                live::isCancelled);
                return "完整 GCC 工具链已就绪";
            });
            case "locales" -> tasks.submit("bootstrap-locales", null, live -> {
                live.update("下载并编译 UTF-8 locales 与 terminfo", -1);
                LocaleRuntimeManager.Installed installed = LocaleRuntimeManager.ensureShared(
                        (message, fraction) -> live.update(message, fraction));
                return "Locales " + installed.version() + " 已就绪";
            });
            case "git" -> tasks.submit("bootstrap-git", null, live -> {
                live.update("下载并校验原生 Git 运行时", -1);
                GitRuntimeManager.Installed installed = GitRuntimeManager.ensureShared(
                        (message, fraction) -> live.update(message, fraction));
                return "原生 Git " + installed.version() + " 已就绪";
            });
            case "uv" -> tasks.submit("bootstrap-uv", null, live -> {
                live.update("下载并校验 uv", -1);
                org.jackhuang.hmcl.web.brand.BrandInstaller.ensureSharedUv(
                        message -> live.update(message, -1));
                return "uv " + UvRuntime.version() + " 已就绪";
            });
            default -> throw new IllegalArgumentException("unknown bundle: " + bundle);
        };
    }

    private void updatePreference(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        String body = request.getReader().lines().collect(Collectors.joining("\n"));
        String portable;
        try {
            JsonObject object = JsonParser.parseString(body).getAsJsonObject();
            portable = object.get("portable").getAsString();
        } catch (RuntimeException e) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST, "invalid_preference");
            return;
        }
        if (!"zig".equals(portable) && !"gcc".equals(portable)) {
            Json.error(response, HttpServletResponse.SC_BAD_REQUEST, "invalid_preference");
            return;
        }
        if ("gcc".equals(portable) && BuildToolchainManager.defaultManager().installedGcc() == null) {
            Json.error(response, HttpServletResponse.SC_CONFLICT, "gcc_not_installed: 请先安装完整 GCC 工具链");
            return;
        }
        try {
            BuildToolchainManager.defaultManager().setPortablePreference(portable);
        } catch (IOException e) {
            Json.error(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, e.getMessage());
            return;
        }
        AuditLog.log(AuditLog.Channel.WEB, "bootstrap.preference", portable, "updated",
                actorOf(request), request.getRemoteAddr());
        Json.write(response, report());
    }

    /// The whole page in one response.
    ///
    /// @return the JSON body
    public static JsonObject report() {
        JsonObject body = new JsonObject();
        body.addProperty("catalog", BootstrapCatalog.origin().describe());
        body.addProperty("pythonPolicy",
                PythonResolver.policy().name().toLowerCase(java.util.Locale.ROOT));
        body.addProperty("portablePreference",
                BuildToolchainManager.defaultManager().portablePreference());
        JsonArray bundles = new JsonArray();
        bundles.add(closure());
        bundles.add(ca());
        bundles.add(python());
        bundles.add(locales());
        bundles.add(git());
        bundles.add(toolchain());
        bundles.add(portableToolchain());
        bundles.add(gccToolchain());
        bundles.add(uv());
        body.add("bundles", bundles);
        body.addProperty("generatedAt", Instant.now().toString());
        return body;
    }

    static JsonObject closure() {
        String why = "安装或运行 Node.js 时需要：Node 的二进制链接这些库。";
        if (OperatingSystem.CURRENT_OS != OperatingSystem.LINUX) {
            return bundle("closure", "运行时闭包", "not-applicable",
                    "此系统的 Node.js 不链接 glibc 闭包", why, null, null, null, false);
        }
        if (org.jackhuang.hmcl.dsh.PythonRuntimeManager.isMusl()) {
            boolean hasSetpriv = org.jackhuang.hmcl.dsh.BootstrapRuntimeManager.currentMuslSetprivDir() != null
                    || org.jackhuang.hmcl.util.platform.Privileges.hasUsableSetpriv();
            boolean hasNodeLibraries = org.jackhuang.hmcl.dsh.BootstrapRuntimeManager.muslNodeLibrariesAvailable()
                    || org.jackhuang.hmcl.dsh.BootstrapRuntimeManager.muslBundleHasNodeLibraries();
            boolean ready = hasSetpriv && hasNodeLibraries;
            String detail;
            if (ready) {
                detail = hasNodeLibraries
                        ? "musl：libstdc++ / libgcc 与 setpriv 已就绪"
                        : "musl：setpriv 已就绪";
            } else if (!hasNodeLibraries) {
                detail = "musl 缺少 libstdc++ / libgcc，首次安装 Node.js 时会自动补齐"
                        + "（或执行 apk add libstdc++ libgcc）";
            } else {
                detail = "musl setpriv 将在首次需要时自动安装";
            }
            return bundle("closure", "运行时闭包", ready ? "ready" : "not-applicable",
                    detail, why, null, null, null, false);
        }
        BootstrapRuntimeManager.Installed installed = BootstrapRuntimeManager.currentRuntimeClosure();
        List<String> missing = BootstrapRuntimeManager.missingNodeLibraries();
        if (missing.isEmpty()) {
            return bundle("closure", "运行时闭包", "ready",
                    installed == null
                            ? "宿主提供 libstdc++ / libgcc / libatomic，无需下载"
                            : "面板闭包 " + installed.version(),
                    why, null, null, installed == null ? null : installed.directory(), false);
        }
        BootstrapCatalog.Runtime pinned = BootstrapCatalog.current().runtime("linux", archTag());
        BootstrapCatalog.Artifact first = pinned == null || pinned.artifacts().isEmpty()
                ? null : pinned.artifacts().get(0);
        return bundle("closure", "运行时闭包", "missing",
                "缺 " + String.join(", ", missing), why,
                first == null ? null : first.url(),
                first == null ? null : first.sha256(),
                installed == null ? null : installed.directory(), first != null);
    }

    static JsonObject ca() {
        String why = "子进程走 HTTPS 时需要：npm、git、uv 和各个 agent 都读它。";
        BootstrapRuntimeManager.CaInstalled installed = BootstrapRuntimeManager.currentCaBundle();
        if (installed != null) {
            return bundle("ca", "CA 证书", "ready",
                    "cacert " + installed.version() + " · " + installed.file(),
                    why, null, null, installed.file(), false);
        }
        BootstrapCatalog.Ca pinned = BootstrapCatalog.current().ca();
        return bundle("ca", "CA 证书", "missing",
                "未安装（子进程目前依赖 JVM 自带的信任库）", why,
                pinned == null ? null : pinned.url(),
                pinned == null ? null : pinned.sha256(), null, pinned != null);
    }

    static JsonObject python() {
        String why = "品牌源码安装、node-gyp 编译原生模块时需要解释器。";
        String policy = PythonResolver.policy().name().toLowerCase(java.util.Locale.ROOT);
        PythonResolver.Interpreter python = PythonResolver.resolve();
        if (python.usable()) {
            String detail = python.version() + " · " + originLabel(python.origin())
                    + (python.origin() == PythonResolver.Origin.SYSTEM ? "（不下载共享 CPython）" : "")
                    + " · 策略 " + policy;
            return bundle("python", "Python", "ready", detail,
                    why, null, null, python.executable(), false);
        }
        PythonRuntimeManager.Artifact pinned = PythonRuntimeManager.defaultArtifact();
        boolean canInstall = pinned != null && PythonResolver.managedAllowed();
        String detail = canInstall
                ? "没有可用的解释器（面板可提供 CPython "
                + PythonRuntimeManager.defaultVersion() + "，策略 " + policy + "）"
                : "没有可用的解释器；策略为 " + policy
                + "，请安装 python3 或设置 HDSL_PYTHON";
        return bundle("python", "Python", "missing", detail, why,
                canInstall ? pinned.url() : null,
                canInstall ? pinned.sha256() : null,
                PythonRuntimeManager.defaultRoot().resolve(PythonRuntimeManager.defaultVersion()),
                canInstall);
    }

    static JsonObject toolchain() {
        boolean windows = OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS;
        String label = windows ? "构建工具链（w64devkit，可选）" : "构建工具链（Zig，可选）";
        String why = "只在源码构建需要时安装：ffmpeg 源码/全编码构建、品牌源码安装。"
                + "系统已有完整的 cc / c++ / make（Windows 还需要 POSIX sh）时不需要它；"
                + "选择「系统工具链」也不会下载。";
        BuildToolchainManager.Toolchain toolchain = BuildToolchainManager.defaultManager().detect();
        if (toolchain.usable()) {
            String detail = toolchain.portable() && toolchain.directory() != null
                    ? (windows ? "w64devkit " : "Zig ")
                    + toolchain.os() + "-" + toolchain.arch() + " · " + toolchain.directory()
                    : "宿主提供（cc=" + String.valueOf(toolchain.pathOf("cc")) + "）";
            return bundle("toolchain", label, "ready", detail, why, null, null,
                    toolchain.directory(), false);
        }
        if (org.jackhuang.hmcl.dsh.PythonRuntimeManager.isMusl()) {
            if (!BuildToolchainManager.muslAvailable()) {
                return bundle("toolchain", "构建工具链（静态 musl GCC）", "not-applicable",
                        "此 musl 平台未固定工具链；请用系统包安装（Alpine: apk add build-base）",
                        why, null, null, null, false);
            }
            return bundle("toolchain", "构建工具链（静态 musl GCC）", "missing",
                    "未安装；点击下载 " + BuildToolchainManager.muslVersion()
                            + "（Alpine GCC 14.2 + binutils + make + pkgconf + musl sysroot，"
                            + "SHA-256 校验）",
                    why, null, null, null, true);
        }
        return bundle("toolchain", label, "missing",
                toolchain.missing().isEmpty() ? "没有可用的编译器"
                        : "缺 " + String.join(", ", toolchain.missing())
                        + "；点击后从官方源与内置镜像测速下载",
                why, null, null, null, canInstallToolchain());
    }

    /// The portable compiler as an **optional** bundle: installing it even when the
/// host already provides gcc is a supported choice (reproducible builds, or a
/// host whose compiler is incomplete). `auto` still prefers the system toolchain,
/// so this never changes a build behind the operator's back.
static JsonObject portableToolchain() {
        if (org.jackhuang.hmcl.dsh.PythonRuntimeManager.isMusl()) {
            String why = "musl 系统（如 Alpine）不运行 glibc 工具链；此静态 musl GCC + binutils + make"
                    + " + pkgconf + musl sysroot 供 node-gyp、ffmpeg 源码/全编码构建使用；"
                    + "原生模块需要 Python 时可用面板 CPython 3.12（或宿主 python3）。";
            BuildToolchainManager.Toolchain installed =
                    BuildToolchainManager.defaultManager().installedMusl();
            if (installed != null && installed.usable()) {
                return bundle("toolchain-portable", "静态 musl GCC 工具链", "ready",
                        installed.describe(), why, null, null, installed.directory(), false);
            }
            if (!BuildToolchainManager.muslAvailable()) {
                return bundle("toolchain-portable", "静态 musl GCC 工具链", "not-applicable",
                        "此 musl 平台未固定工具链；请用 apk add build-base", why,
                        null, null, null, false);
            }
            return bundle("toolchain-portable", "静态 musl GCC 工具链", "missing",
                    "未安装；点击下载 GCC " + BuildToolchainManager.muslVersion()
                            + "（官方 CDN + 镜像测速，SHA-256 校验）",
                    why, null, null, null, true);
        }
        boolean windows = OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS;
        String kind = windows
                ? "w64devkit " + BuildToolchainManager.windowsPortableVersion()
                : "Zig " + BuildToolchainManager.zigVersion();
        String label = windows ? "便携工具链（w64devkit，可选）" : "便携工具链（Zig，可选）";
        String why = "系统工具链可用时不需要；安装后可在转码源码构建里选「"
                + (windows ? "w64devkit" : "Zig") + "（便携）」。"
                + "「自动」仍优先系统工具链，不会因为装了就切换。";
        BuildToolchainManager.Toolchain installed =
                BuildToolchainManager.defaultManager().installed();
        if (installed != null && installed.usable()) {
            return bundle("toolchain-portable", label, "ready",
                    kind + " · " + installed.directory(), why, null, null,
                    installed.directory(), false);
        }
        if (!canInstallToolchain()) {
            String reason = org.jackhuang.hmcl.dsh.PythonRuntimeManager.isMusl()
                    ? "musl 系统不运行 glibc 版 Zig 工具链（Alpine: apk add build-base）"
                    : "此平台没有固定版本的便携工具链";
            return bundle("toolchain-portable", label, "not-applicable",
                    reason, why, null, null, null, false);
        }
        return bundle("toolchain-portable", label, "missing",
                "未安装；点击下载 " + kind + "（官方源 + 内置镜像，安装前测速）",
                why, null, null, null, true);
    }

    static JsonObject locales() {
        String why = "精简镜像缺 locale 时子进程退回 ASCII（中文路径/文件乱码），缺 terminfo 时终端能力受限。"
                + "提供 C.UTF-8、en_US.UTF-8、zh_CN.UTF-8 与 xterm-256color；宿主已有 UTF-8 locale 时不会注入。";
        LocaleRuntimeManager.Installed installed = LocaleRuntimeManager.currentShared();
        if (installed != null) {
            return bundle("locales", "Locales 与 terminfo", "ready",
                    installed.version() + " · " + String.join(", ", installed.record().names),
                    why, null, null, installed.directory(), false);
        }
        if (OperatingSystem.CURRENT_OS != OperatingSystem.LINUX) {
            return bundle("locales", "Locales 与 terminfo", "not-applicable",
                    "仅 Linux 需要", why, null, null, null, false);
        }
        if (org.jackhuang.hmcl.dsh.PythonRuntimeManager.isMusl()) {
            return bundle("locales", "Locales 与 terminfo", "not-applicable",
                    "musl 系统内建 UTF-8，无需 glibc locales", why, null, null, null, false);
        }
        boolean hostOk = LocaleRuntimeManager.hostHasUtf8Locale(
                LocaleRuntimeManager.hostLocaleDirectories(), Files::exists)
                && LocaleRuntimeManager.hostHasXterm256Color(
                        LocaleRuntimeManager.hostTerminfoDirectories(), Files::exists);
        BootstrapCatalog.Locales pinned = BootstrapCatalog.current().locales();
        BootstrapCatalog.ToolchainArtifact first = pinned == null || pinned.artifacts().isEmpty()
                ? null : pinned.artifacts().get(0);
        return bundle("locales", "Locales 与 terminfo", hostOk ? "ready" : "missing",
                hostOk ? "宿主已提供 UTF-8 locale 与 terminfo，无需下载"
                        : "未安装（点击下载并预编译 C.UTF-8 / en_US.UTF-8 / zh_CN.UTF-8）",
                why, hostOk || first == null ? null : first.url(),
                hostOk || first == null ? null : first.sha256(), null, !hostOk && pinned != null);
    }

    static JsonObject git() {
        String why = "面板自身的补丁与解析已走进程内 JGit；此原生 Git 供 agent 终端、node-gyp、"
                + "pnpm git 依赖使用。仅当宿主 PATH 没有 git 时才会注入，不覆盖宿主配置。";
        GitRuntimeManager.Installed installed = GitRuntimeManager.currentShared();
        if (installed != null) {
            return bundle("git", "原生 Git 运行时（可选）", "ready",
                    installed.version() + " · " + installed.directory(),
                    why, null, null, installed.directory(), false);
        }
        if (!GitRuntimeManager.portableAvailable()) {
            String reason = org.jackhuang.hmcl.dsh.PythonRuntimeManager.isMusl()
                    ? "musl 系统请用系统包安装 git（Alpine: apk add git），面板不注入 glibc 版"
                    : "此平台没有固定版本的原生 Git";
            return bundle("git", "原生 Git 运行时（可选）", "not-applicable",
                    reason, why, null, null, null, false);
        }
        boolean hostGit = GitRuntimeManager.hostHasGit(System.getenv("PATH"));
        BootstrapCatalog.Git pinned = BootstrapCatalog.current().git();
        String url = null;
        String sha = null;
        if (!hostGit && pinned != null) {
            if (OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS && pinned.windows() != null) {
                url = pinned.windows().url();
                sha = pinned.windows().sha256();
            } else if (OperatingSystem.CURRENT_OS == OperatingSystem.LINUX
                    && pinned.linux() != null && !pinned.linux().artifacts(archTag()).isEmpty()) {
                BootstrapCatalog.ToolchainArtifact first = pinned.linux().artifacts(archTag()).get(0);
                url = first.url();
                sha = first.sha256();
            }
        }
        return bundle("git", "原生 Git 运行时（可选）", hostGit ? "ready" : "missing",
                hostGit ? "宿主已提供 git（可不安装）" : "未安装（宿主无 git，点击下载）",
                why, url, sha, null, !hostGit);
    }

    static JsonObject gccToolchain() {
        String why = "完整 GNU GCC 10 + binutils + glibc sysroot（含 OpenMP、ASan/UBSan/TSan、"
                + "编译器自举与内核构建依赖）。宿主已有可用 GCC 时优先使用宿主 GCC，无需下载；"
                + "安装元包后可在此切换默认便携工具链。";
        BuildToolchainManager manager = BuildToolchainManager.defaultManager();
        BuildToolchainManager.Toolchain installed = manager.installedGcc();
        if (installed != null && installed.usable()) {
            return bundle("toolchain-gcc", "完整 GCC 工具链（可选）", "ready",
                    installed.describe(), why, null, null, installed.directory(), false);
        }
        if (OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS) {
            return bundle("toolchain-gcc", "完整 GCC 工具链（可选）", "not-applicable",
                    "Windows 请使用 w64devkit（MinGW GCC）", why, null, null, null, false);
        }
        BuildToolchainManager.Toolchain hostGcc = manager.hostGcc();
        if (hostGcc.usable()) {
            BuildToolchainManager.Tool tool = hostGcc.tools().stream()
                    .filter(t -> t.name().equals("gcc")).findFirst().orElse(null);
            String detail = "宿主已提供 " + (tool == null ? "GCC" : tool.version())
                    + "（" + hostGcc.pathOf("gcc") + "），构建时优先使用，无需下载";
            return bundle("toolchain-gcc", "完整 GCC 工具链（可选）", "ready",
                    detail, why, null, null, null, false);
        }
        BootstrapCatalog.Linux gcc = BootstrapCatalog.current().toolchain() == null
                ? null : BootstrapCatalog.current().toolchain().gcc();
        if (!BuildToolchainManager.gccAvailable() || gcc == null) {
            String reason = org.jackhuang.hmcl.dsh.PythonRuntimeManager.isMusl()
                    ? "musl 系统不运行 glibc sysroot（Alpine: apk add build-base）"
                    : "此平台没有固定版本的 GCC 元包（缺 " + String.join(", ", hostGcc.missing()) + "）";
            return bundle("toolchain-gcc", "完整 GCC 工具链（可选）", "not-applicable",
                    reason, why, null, null, null, false);
        }
        BootstrapCatalog.ToolchainArtifact first = gcc.artifacts(archTag()).get(0);
        return bundle("toolchain-gcc", "完整 GCC 工具链（可选）", "missing",
                "未安装，且宿主缺 " + String.join(", ", hostGcc.missing())
                        + "；点击下载并组装完整 GCC（约 90MB 下载，含 sysroot）",
                why, first.url(), first.sha256(), null, true);
    }

    static JsonObject uv() {
        String why = "品牌源码安装用它装 Python 依赖；面板会先校验它的 SHA-256。";
        Path binary = UvRuntime.sharedBinary();
        if (Files.isRegularFile(binary) && UvRuntime.verifiedCached(binary)) {
            return bundle("uv", "uv", "ready",
                    "uv " + UvRuntime.version() + " · SHA-256 校验通过",
                    why, null, null, binary, false);
        }
        String sha = UvRuntime.binarySha256();
        if (sha == null) {
            return bundle("uv", "uv", "not-applicable",
                    "此平台没有固定摘要，面板拒绝安装未校验的 uv",
                    why, null, null, binary, false);
        }
        return bundle("uv", "uv", "missing",
                "未安装（uv " + UvRuntime.version() + "，" + UvRuntime.platformTag() + "）",
                why,
                "https://github.com/astral-sh/uv/releases/tag/" + UvRuntime.version(),
                sha, binary, true);
    }

    private static JsonObject bundle(String id, String label, String state, String detail,
                                     String why, @Nullable String source, @Nullable String sha256,
                                     @Nullable Path destination, boolean canInstall) {
        JsonObject object = new JsonObject();
        object.addProperty("id", id);
        object.addProperty("label", label);
        object.addProperty("state", state);
        object.addProperty("detail", detail);
        object.addProperty("why", why);
        if (source != null) {
            object.addProperty("source", source);
        }
        if (sha256 != null) {
            object.addProperty("sha256", sha256);
        }
        if (destination != null) {
            object.addProperty("destination", destination.toString());
        }
        object.addProperty("canInstall", canInstall);
        return object;
    }

    private static String originLabel(PythonResolver.Origin origin) {
        return switch (origin) {
            case OPERATOR -> "操作者指定";
            case SYSTEM -> "宿主提供";
            case MANAGED -> "面板托管";
            case NONE -> "无";
        };
    }

    static boolean canInstallToolchain() {
        return switch (OperatingSystem.CURRENT_OS) {
            case LINUX -> Architecture.CURRENT_ARCH == Architecture.X86_64
                    || Architecture.CURRENT_ARCH == Architecture.ARM64;
            case WINDOWS -> Architecture.CURRENT_ARCH == Architecture.X86_64;
            default -> false;
        };
    }

    /// `x64`, `arm64`, or the enum name — the keys the catalogue uses.
    static String archTag() {
        return switch (Architecture.CURRENT_ARCH) {
            case X86_64 -> "x64";
            case ARM64 -> "arm64";
            default -> Architecture.CURRENT_ARCH.name().toLowerCase(Locale.ROOT);
        };
    }

    private static @Nullable String bundleOf(HttpServletRequest request) throws IOException {
        String body = request.getReader().lines().collect(Collectors.joining("\n"));
        if (body.isBlank()) {
            return null;
        }
        try {
            JsonObject object = JsonParser.parseString(body).getAsJsonObject();
            return object.has("bundle") && object.get("bundle").isJsonPrimitive()
                    ? object.get("bundle").getAsString() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static @Nullable String actorOf(HttpServletRequest request) {
        Object session = request.getAttribute(AuthFilter.SESSION_ATTRIBUTE);
        return session instanceof org.jackhuang.hmcl.web.auth.AuthService.Session s
                ? s.username() : null;
    }
}