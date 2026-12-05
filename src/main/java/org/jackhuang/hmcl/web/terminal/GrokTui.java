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

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jackhuang.hmcl.dsh.DshNodeRuntime;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.web.brand.Brand;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/// Grok Build's interactive TUI: the platform binary when the instance already
/// has it, otherwise the npm launcher that fetches and decompresses it.
///
/// The published package is a launcher, not the agent: `bin/grok` is a Node
/// script that resolves `@xai-official/grok-<platform>` and decompresses its
/// brotli-compressed binary into `$GROK_HOME/bin/grok-<version>` on install (or
/// first run), then execs it. `GROK_HOME` is what keeps that binary, the
/// `config.toml`, the credentials and the sessions inside the instance — the
/// same reason Qwen Code gets `$QWEN_HOME`.
///
/// Two copies of the binary can exist: one the installer put in the **release**
/// (`<release>/.grok/bin`, by pointing `GROK_HOME` there) and one an older
/// panel, or a manual run, left in the instance home. The release copy is
/// preferred — it is the 200 MB this version already paid for and every
/// instance of it can share — and the instance copy stays as the fallback for
/// installs from before that.
///
/// The canonical `$GROK_HOME/bin/grok` link is only re-pointed by the package's
/// `postinstall`, which a package manager is free to skip (pnpm blocks
/// dependency build scripts by default). So the adapter starts the **versioned**
/// binary this release installed and falls back to the launcher only when it is
/// missing; a canonical link left over from an older release is removed first,
/// otherwise the launcher would keep returning it and the instance would run
/// the version it was upgraded away from.
@NotNullByDefault
public final class GrokTui implements BrandTui {

    @Override
    public TerminalTarget target(Path packageDir, Path home, Path workspace,
                                 String instanceId, @Nullable String resumeSession) throws IOException {
        Path packageRoot = packageDir.resolve("node_modules/@xai-official/grok");
        Path launcher = packageRoot.resolve("bin/grok");
        if (!Files.isRegularFile(launcher)) {
            throw new IOException("grok entry point missing under " + packageDir
                    + " (expected node_modules/@xai-official/grok/bin/grok)");
        }

        DshNodeRuntime runtime = BrandTui.node(packageDir, Brand.GROK);
        Map<String, String> environment = new HashMap<>(BrandTui.environment(home));
        Path grokHome = home.resolve(".grok");
        environment.put("GROK_HOME", grokHome.toString());
        BrandTui.applyNode(environment, runtime);

        Path binDir = grokHome.resolve("bin");
        boolean windows = OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS;
        String exe = windows ? ".exe" : "";
        String version = version(packageRoot);
        Path binary = version == null ? null : existing(
                packageDir.resolve(".grok").resolve("bin").resolve("grok-" + version + exe),
                binDir.resolve("grok-" + version + exe));

        List<String> command;
        if (binary != null && Files.isRegularFile(binary)) {
            command = new ArrayList<>(List.of(binary.toString()));
        } else {
            forgetStaleLink(binDir.resolve("grok" + exe));
            command = new ArrayList<>(List.of(runtime.node().toString(), launcher.toString()));
        }
        if (resumeSession != null && !resumeSession.isBlank()) {
            command.add("--resume");
            command.add(resumeSession);
        }
        return new TerminalTarget("grok", instanceId, command, workspace, Map.copyOf(environment));
    }

    /// The first of the two copies that is actually there, or `null`.
    private static @Nullable Path existing(Path release, Path instance) {
        if (Files.isRegularFile(release)) {
            return release;
        }
        return Files.isRegularFile(instance) ? instance : null;
    }

    /// The installed package's own version — the suffix the launcher gave the
    /// binary it decompressed — or `null` when the manifest cannot be read, in
    /// which case the launcher stays in charge of resolving the binary.
    private static @Nullable String version(Path packageRoot) {
        Path manifest = packageRoot.resolve("package.json");
        try {
            JsonObject document = JsonParser.parseString(
                    Files.readString(manifest, StandardCharsets.UTF_8)).getAsJsonObject();
            String version = document.has("version") ? document.get("version").getAsString() : "";
            return version.isBlank() ? null : version;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /// Removes the canonical launcher link when it is only a link, so the
    /// launcher re-creates it for the version this release installed. A real
    /// file is left alone: on Windows the launcher copies the binary there and
    /// deleting it would be a destructive guess.
    private static void forgetStaleLink(Path canonical) {
        try {
            if (Files.isSymbolicLink(canonical)) {
                Files.deleteIfExists(canonical);
            }
        } catch (IOException e) {
            // A link we cannot remove only costs the upgrade; the launch goes on.
        }
    }
}
