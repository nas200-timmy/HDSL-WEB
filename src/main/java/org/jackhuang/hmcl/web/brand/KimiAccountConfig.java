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
package org.jackhuang.hmcl.web.brand;

import org.jackhuang.hmcl.dsh.AccountModels;
import org.jackhuang.hmcl.dsh.DshAccount;
import org.jackhuang.hmcl.dsh.DshVendor;
import org.jackhuang.hmcl.dsh.ModelContexts;
import org.jackhuang.hmcl.dsh.ModelTraits;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Kimi Code's `config.toml`, managed for the duration of one launch.
///
/// Kimi reads providers and models from `$KIMI_CODE_HOME/config.toml`
/// (`~/.kimi-code` otherwise), and a `models` entry requires a
/// `max_context_size`. The panel therefore writes a marked block:
///
/// - `[providers.hdsl]` with `api_key_env = "HDSL_ACCOUNT_KEY"` — the key
///   stays in the child's environment and never reaches the file;
/// - one `[models."hdsl/<id>"]` per id the account's endpoint listed;
/// - `default_model = "hdsl/<first>"` at the top, because a TOML key cannot
///   follow a table.
///
/// The file is **stashed** before the edit and put back when the instance
/// stops. A crash leaves the stash behind; the next prepare restores it first,
/// so an old run can never compound.
@NotNullByDefault
public final class KimiAccountConfig {

    private static final String CONFIG = "config.toml";
    private static final String BACKUP = "config.toml.hdsl-orig";
    private static final String MARKER = "config.toml.hdsl-state";
    private static final String BEGIN = "# >>> hdsl account injection";
    private static final String END = "# <<< hdsl account injection";

    /// The environment variable the provider reads its key from.
    public static final String KEY_ENV = "HDSL_ACCOUNT_KEY";

    private static final Map<String, Path> HOMES = new ConcurrentHashMap<>();

    private KimiAccountConfig() {
    }

    /// Writes the managed block and returns the environment the launch needs.
    ///
    /// @param instanceId the instance, for the later [restore]
    /// @param home       the instance HOME
    /// @param account    the bound account
    /// @param catalog    the ids the account's endpoint listed
    /// @return the key variable, or an empty map when nothing can be written
    public static Map<String, String> prepare(String instanceId, Path home,
                                              DshAccount account, List<String> catalog) {
        if (catalog.isEmpty()) {
            return Map.of();
        }
        String model = account.modelOrDefault();
        if (model.isBlank()) {
            model = catalog.get(0);
        }
        Path directory = home.resolve(".kimi-code");
        Path config = directory.resolve(CONFIG);
        Path backup = directory.resolve(BACKUP);
        Path marker = directory.resolve(MARKER);
        try {
            // The panel writes this file as root in the container while the TUI
            // runs as the agent: without the handover the directory and the file
            // are root-owned, and the agent's own `config set` (a model picked
            // in `/model`) fails with EACCES.
            Privileges.prepareAgentDirectory(directory, Privileges.AGENT_SHARED_DIRECTORY);
            // A previous run that never restored leaves its marker; put the
            // user's file back before stashing again.
            restoreMarker(backup, marker, config);

            String original = Files.isRegularFile(config)
                    ? Files.readString(config, StandardCharsets.UTF_8) : "";
            if (Files.isRegularFile(config)) {
                Files.copy(config, backup, StandardCopyOption.REPLACE_EXISTING);
                Files.writeString(marker, "backup\n", StandardCharsets.UTF_8);
            } else {
                Files.writeString(marker, "created\n", StandardCharsets.UTF_8);
            }

            String updated = compose(original, account, model, catalog);
            Files.writeString(config, updated, StandardCharsets.UTF_8);
            handOver(config, backup, marker);
            HOMES.put(instanceId, home);
            LOG.info("Injected " + catalog.size() + " Kimi models for " + instanceId);
            return Map.of(KEY_ENV, account.apiKey());
        } catch (IOException e) {
            LOG.warning("Could not write the Kimi config for " + instanceId, e);
            return Map.of();
        }
    }

    /// Puts the stashed config back when the instance stops.
    ///
    /// @param instanceId the instance
    public static void restore(String instanceId) {
        Path home = HOMES.remove(instanceId);
        if (home == null) {
            return;
        }
        Path directory = home.resolve(".kimi-code");
        Path backup = directory.resolve(BACKUP);
        Path marker = directory.resolve(MARKER);
        Path config = directory.resolve(CONFIG);
        try {
            restoreMarker(backup, marker, config);
            handOver(config, backup, marker);
        } catch (IOException e) {
            LOG.warning("Could not restore the Kimi config for " + instanceId, e);
        }
    }

    /// Hands the files the panel touched to the agent. The config is the one
    /// the TUI rewrites; the marker and stash live beside it and must stay
    /// writable for the next launch.
    private static void handOver(Path config, Path backup, Path marker) {
        for (Path file : new Path[] {config, backup, marker}) {
            if (Files.isRegularFile(file)) {
                Privileges.handToAgent(file, Privileges.AGENT_SHARED_FILE);
            }
        }
    }

    private static void restoreMarker(Path backup, Path marker, Path config) throws IOException {
        if (!Files.isRegularFile(marker)) {
            return;
        }
        if (Files.isRegularFile(backup)) {
            Files.move(backup, config, StandardCopyOption.REPLACE_EXISTING);
        } else {
            // The file did not exist before the launch; leave nothing behind.
            Files.deleteIfExists(config);
        }
        Files.deleteIfExists(marker);
    }

    /// Builds the document: our `default_model` first, the user's top-level keys
    /// next, then the managed tables.
    static String compose(String original, DshAccount account, String model, List<String> catalog) {
        String stripped = stripManaged(original);
        StringBuilder out = new StringBuilder();
        out.append("default_model = ").append(quote("hdsl/" + model)).append("\n");
        out.append(stripDefaultModel(stripped));
        out.append("\n").append(BEGIN).append("\n");
        out.append("[providers.hdsl]\n");
        out.append("type = ").append(quote(typeOf(account))).append("\n");
        String base = baseOf(account);
        if (base != null) {
            out.append("base_url = ").append(quote(base)).append("\n");
        }
        out.append("api_key_env = ").append(quote(KEY_ENV)).append("\n\n");

        List<String> ids = new ArrayList<>(catalog);
        if (!ids.contains(model)) {
            ids.add(0, model);
        }
        for (String id : ids) {
            out.append("[models.").append(quote("hdsl/" + id)).append("]\n");
            out.append("provider = \"hdsl\"\n");
            out.append("model = ").append(quote(id)).append("\n");
            out.append("max_context_size = ").append(ModelContexts.contextOf(id)).append("\n");
            out.append("max_output_size = ").append(ModelContexts.outputOf(id)).append("\n");
            ModelTraits.Traits traits = ModelTraits.of(id);
            out.append("capabilities = ").append(capabilities(traits)).append("\n");
            if (!traits.efforts().isEmpty()) {
                out.append("support_efforts = [");
                for (int i = 0; i < traits.efforts().size(); i++) {
                    if (i > 0) {
                        out.append(", ");
                    }
                    out.append(quote(traits.efforts().get(i)));
                }
                out.append("]\n");
            }
            if (!traits.defaultEffort().isBlank()) {
                out.append("default_effort = ").append(quote(traits.defaultEffort())).append("\n");
            }
            out.append("display_name = ").append(quote(id)).append("\n\n");
        }
        out.append(END).append("\n");
        return out.toString();
    }

    /// The capability list Kimi reads: `tool_use` always, `thinking` when the
    /// provider declared reasoning, and `always_thinking` when it cannot be
    /// toggled off.
    private static String capabilities(ModelTraits.Traits traits) {
        StringBuilder out = new StringBuilder("[\"tool_use\"");
        if (traits.thinking()) {
            out.append(", \"thinking\"");
            if (traits.alwaysThinking()) {
                out.append(", \"always_thinking\"");
            }
        }
        return out.append("]").toString();
    }

    private static String stripManaged(String text) {
        int begin = text.indexOf(BEGIN);
        if (begin < 0) {
            return text;
        }
        int end = text.indexOf(END, begin);
        if (end < 0) {
            return text;
        }
        return (text.substring(0, begin) + text.substring(end + END.length())).stripTrailing() + "\n";
    }

    /// Removes top-level `default_model` lines: a key cannot appear after a
    /// table, so ours is prepended and the old one must go.
    private static String stripDefaultModel(String text) {
        StringBuilder out = new StringBuilder();
        boolean inTables = false;
        for (String line : text.split("\n", -1)) {
            String trimmed = line.stripLeading();
            if (!inTables && (trimmed.startsWith("[") || trimmed.startsWith("[["))) {
                inTables = true;
            }
            if (!inTables && trimmed.replace(" ", "").startsWith("default_model=")) {
                continue;
            }
            out.append(line).append("\n");
        }
        return out.toString();
    }

    private static String typeOf(DshAccount account) {
        DshVendor vendor = DshVendor.byId(account.vendorId());
        String api = vendor == null ? "" : vendor.api().toLowerCase(Locale.ROOT);
        if (api.contains("anthropic")) {
            return "anthropic";
        }
        if (api.contains("responses")) {
            return "openai_responses";
        }
        if (api.contains("openai")) {
            return "openai";
        }
        return "kimi";
    }

    private static @Nullable String baseOf(DshAccount account) {
        if (account.baseUrl() != null && !account.baseUrl().isBlank()) {
            return account.baseUrl().trim();
        }
        DshVendor vendor = DshVendor.byId(account.vendorId());
        String base = vendor == null ? null : vendor.baseUrl();
        return base == null || base.isBlank() ? null : base.trim();
    }

    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r") + "\"";
    }
}
