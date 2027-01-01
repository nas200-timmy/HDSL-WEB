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

import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/// Codex 实例的共享约定：`CODEX_HOME` 的位置、首次创建时的默认配置，以及
/// release 里原生 `codex` 二进制的解析。
///
/// 两条硬性约束都来自实测：
///
/// - `CODEX_HOME` 必须在实例卷内（`<home>/.codex`）。Codex 拒绝 `/tmp` 下的
///   home（无法为 helper 二进制建 PATH 别名），而实例卷正是面板备份与隔离的
///   单位。
/// - 容器里 bubblewrap 不可用（seccomp 禁止非特权 user namespace）,
///   `workspace-write` 沙箱会让每条命令以 bwrap 错误告终。因此首次创建实例
///   时写入 `sandbox_mode = "danger-full-access"` + `approval_policy =
///   "on-request"`：普通命令直接执行，需要提权的命令仍然弹审批。**已存在的
///   配置永不覆盖**——用户改了就是用户的。
@NotNullByDefault
public final class CodexSource {

    private CodexSource() {
    }

    /// The instance-local Codex home: credentials (`auth.json`), sessions and
    /// the WebUI settings all live here.
    public static Path codexHome(Path home) {
        return home.resolve(".codex");
    }

    /// Creates the instance Codex home and seeds the two defaults the panel
    /// ships, never overwriting anything that already exists:
    ///
    /// - `config.toml`: danger-full-access + on-request（见类注释的 bwrap 说明）;
    /// - `web-ui/settings.json`: codex-webui-lite 的权限预设 `config`（跟随
    ///   `config.toml`，而不是它默认的 `ask` —— 那会每回合发 workspaceWrite
    ///   沙箱，在容器里同样踩 bwrap）。
    public static void ensureHome(Path home) throws IOException {
        Path codexHome = codexHome(home);
        Privileges.prepareAgentDirectory(codexHome, Privileges.AGENT_PRIVATE_DIRECTORY);

        Path config = codexHome.resolve("config.toml");
        if (!Files.exists(config)) {
            writeAgentFile(config, """
                    # 面板首次创建实例时写入的默认值；可自由修改，面板不会覆盖。
                    # 容器内 bubblewrap 不可用（seccomp 禁止非特权 user namespace），
                    # workspace-write 沙箱会让每条命令失败，因此默认 danger-full-access；
                    # 需要提权的命令仍按 approval_policy 弹审批。
                    sandbox_mode = "danger-full-access"
                    approval_policy = "on-request"
                    """);
        }

        Path webUi = codexHome.resolve("web-ui");
        Privileges.prepareAgentDirectory(webUi, Privileges.AGENT_PRIVATE_DIRECTORY);
        Path settings = webUi.resolve("settings.json");
        if (!Files.exists(settings)) {
            writeAgentFile(settings, "{\"permission\":\"config\",\"revision\":1}\n");
        }
    }

    /// Whether the instance carries a Codex login (`auth.json` is written by
    /// `codex login`, whatever the flow).
    public static boolean loggedIn(Path home) {
        return Files.isRegularFile(codexHome(home).resolve("auth.json"));
    }

    /// Resolves the native `codex` executable inside an installed release.
    ///
    /// `@openai/codex` is a JS launcher; the real binary arrives as a platform
    /// optionalDependency. Upstream publishes them as **npm aliases**
    /// (`@openai/codex-linux-x64` → `npm:@openai/codex@0.180.0-linux-x64`), so
    /// two layouts have to work:
    ///
    /// - pnpm isolated: `.pnpm/@openai+codex@<ver>-<os>-<arch>/node_modules/
    ///   @openai/codex/vendor/<triple>/bin/codex`（内层包名就是 `codex`);
    /// - hoisted:`node_modules/@openai/codex-<os>-<arch>/vendor/<triple>/
    ///   bin/codex`（别名目录本身就是包根）。
    ///
    /// @param packageDir the installed release directory
    /// @return the binary for the current OS/arch, or `null` when the release
    ///         does not carry one (the caller falls back to the JS launcher)
    public static @Nullable Path resolveBinary(Path packageDir) {
        String osToken = switch (OperatingSystem.CURRENT_OS) {
            case LINUX -> "linux";
            case MACOS -> "darwin";
            case WINDOWS -> "win32";
            default -> "";
        };
        if (osToken.isEmpty()) {
            return null;
        }
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String archToken = (arch.equals("x86_64") || arch.equals("amd64")) ? "x64"
                : (arch.equals("aarch64") || arch.equals("arm64")) ? "arm64" : "";
        String executable = OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS
                ? "codex.exe" : "codex";

        List<Path> candidates = new ArrayList<>();
        Path nodeModules = packageDir.resolve("node_modules");
        collectPnpmBinaries(nodeModules.resolve(".pnpm"), osToken, executable, candidates);
        collectHoistedBinaries(nodeModules.resolve("@openai"), osToken, executable, candidates);
        if (candidates.isEmpty()) {
            return null;
        }
        // Prefer the exact arch; a release normally carries only the current
        // platform anyway, the sort is for an install that kept several.
        String platformToken = osToken + "-" + archToken;
        candidates.sort(Comparator.comparing(path -> path.toString().contains(platformToken) ? 0 : 1));
        return candidates.get(0);
    }

    /// pnpm isolated layout: `.pnpm` entries whose name carries the platform
    /// (`@openai+codex@<ver>-<os>-<arch>`，别名包的真实版本号后缀）。包根是
    /// 条目下 `node_modules/@openai/` 里的唯一目录。
    private static void collectPnpmBinaries(Path pnpmStore, String osToken, String executable,
                                            List<Path> into) {
        if (!Files.isDirectory(pnpmStore)) {
            return;
        }
        try (Stream<Path> entries = Files.list(pnpmStore)) {
            entries.filter(Files::isDirectory).forEach(entry -> {
                String name = entry.getFileName().toString();
                if (!name.startsWith("@openai+codex@") || !name.contains("-" + osToken + "-")) {
                    return;
                }
                Path scope = entry.resolve("node_modules/@openai");
                if (!Files.isDirectory(scope)) {
                    return;
                }
                try (Stream<Path> packages = Files.list(scope)) {
                    packages.filter(Files::isDirectory)
                            .forEach(pkg -> collectVendorBin(pkg, executable, into));
                } catch (IOException ignored) {
                    // A half-installed entry simply has no binary to offer.
                }
            });
        } catch (IOException ignored) {
            // No readable pnpm store — the hoisted pass still applies.
        }
    }

    /// Hoisted layout:`node_modules/@openai/codex-<os>-<arch>` 别名目录本身就是包根。
    private static void collectHoistedBinaries(Path scopeDir, String osToken, String executable,
                                               List<Path> into) {
        if (!Files.isDirectory(scopeDir)) {
            return;
        }
        try (Stream<Path> entries = Files.list(scopeDir)) {
            entries.filter(Files::isDirectory).forEach(entry -> {
                if (entry.getFileName().toString().startsWith("codex-" + osToken + "-")) {
                    collectVendorBin(entry, executable, into);
                }
            });
        } catch (IOException ignored) {
            // Nothing hoisted to offer.
        }
    }

    private static void collectVendorBin(Path packageRoot, String executable, List<Path> into) {
        Path vendor = packageRoot.resolve("vendor");
        if (!Files.isDirectory(vendor)) {
            return;
        }
        try (Stream<Path> triples = Files.list(vendor)) {
            triples.filter(Files::isDirectory).forEach(triple -> {
                Path binary = triple.resolve("bin").resolve(executable);
                if (Files.isRegularFile(binary)) {
                    into.add(binary);
                }
            });
        } catch (IOException ignored) {
            // A half-installed package simply has no binary to offer.
        }
    }

    private static void writeAgentFile(Path file, String content) throws IOException {
        Files.writeString(file, content, StandardCharsets.UTF_8);
        Privileges.handToAgent(file, Privileges.AGENT_PRIVATE_FILE);
    }
}
