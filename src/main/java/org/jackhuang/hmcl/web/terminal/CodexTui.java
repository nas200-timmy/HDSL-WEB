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

import org.jackhuang.hmcl.dsh.DshNodeRuntime;
import org.jackhuang.hmcl.web.brand.Brand;
import org.jackhuang.hmcl.web.codex.CodexSource;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/// Codex's interactive TUI: the native `codex` binary itself — no Node.js in
/// the loop (`@openai/codex` ships a musl-static binary per platform).
///
/// `CODEX_HOME` is pinned to the instance home (it must live under the
/// instance volume; Codex refuses one below `/tmp`), so accounts, sessions and
/// the seeded `config.toml` are the instance's — the same home the Web 工作台
/// runs against. The first launch seeds danger-full-access + on-request (the
/// container has no usable bubblewrap); see [CodexSource].
///
/// When a release lacks the platform binary (a skipped optionalDependency),
/// the fallback is the package's JS launcher through the brand's Node.js.
@NotNullByDefault
public final class CodexTui implements BrandTui {

    @Override
    public TerminalTarget target(Path packageDir, Path home, Path workspace,
                                 String instanceId, @Nullable String resumeSession) throws IOException {
        CodexSource.ensureHome(home);

        Map<String, String> environment = new HashMap<>(BrandTui.environment(home));
        environment.put("CODEX_HOME", CodexSource.codexHome(home).toString());

        List<String> command = new ArrayList<>();
        Path binary = CodexSource.resolveBinary(packageDir);
        if (binary != null) {
            command.add(binary.toString());
            // The agent spawns tools of its own (MCP servers, formatters);
            // give them the same Node.js the panel would pick, without making
            // the TUI itself depend on it.
            DshNodeRuntime runtime = BrandTui.node(packageDir, Brand.CODEX);
            BrandTui.applyNode(environment, runtime);
        } else {
            Path launcher = packageDir.resolve("node_modules/@openai/codex/bin/codex.js");
            if (!Files.isRegularFile(launcher)) {
                throw new IOException("codex entry point missing under " + packageDir
                        + " (neither a platform binary nor node_modules/@openai/codex/bin/codex.js)");
            }
            DshNodeRuntime runtime = BrandTui.node(packageDir, Brand.CODEX);
            BrandTui.applyNode(environment, runtime);
            command.add(runtime.node().toString());
            command.add(launcher.toString());
        }
        if (resumeSession != null && !resumeSession.isBlank()) {
            command.add("resume");
            command.add(resumeSession);
        }
        return new TerminalTarget("codex", instanceId, command, workspace, Map.copyOf(environment));
    }
}
