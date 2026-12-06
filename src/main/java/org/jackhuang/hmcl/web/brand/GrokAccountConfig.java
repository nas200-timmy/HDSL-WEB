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

/// Grok Build's `config.toml`, managed for the duration of one launch.
///
/// Grok's model catalog is `[model.*]` tables (config) on top of the built-in
/// `grok-4.6` / `grok-4.5`, so an account from any other vendor is invisible to
/// `/model` until the panel writes it down. This class writes that block into
/// the **instance's** `$GROK_HOME/config.toml` (`~/.grok` by default, and the
/// instance home in this panel), keeping the key out of the file:
///
/// - one `[model."hdsl"]` for the account's model, plus one per id the
///   endpoint's catalog listed, all with `env_key = "XAI_API_KEY"`;
/// - the default model is **not** written here: `[models] default` would need a
///   second `[models]` header, and TOML forbids redefining a table the user may
///   already have. The panel puts it in a `GROK_CONFIG` overlay instead
///   (`{"models":{"default":"hdsl"}}`), which grok merges above the user file.
///
/// The file is stashed before the edit and put back when the instance stops; a
/// crash leaves the stash behind and the next prepare restores it first, so an
/// old run can never compound.
@NotNullByDefault
public final class GrokAccountConfig {

    private static final String CONFIG = "config.toml";
    private static final String BACKUP = "config.toml.hdsl-orig";
    private static final String MARKER = "config.toml.hdsl-state";
    private static final String BEGIN = "# >>> hdsl account injection";
    private static final String END = "# <<< hdsl account injection";

    /// The variable the model blocks read their key from.
    public static final String KEY_ENV = "XAI_API_KEY";

    /// The catalog key the account's own model is written under.
    static final String DEFAULT_KEY = "hdsl";

    private static final Map<String, Path> HOMES = new ConcurrentHashMap<>();

    private GrokAccountConfig() {
    }

    /// Writes the managed block and returns the environment the launch needs.
    ///
    /// @param instanceId the instance, for the later [restore]
    /// @param home       the instance HOME
    /// @param account    the bound account
    /// @param catalog    the ids the account's endpoint listed
    /// @return the key variable and the default-model overlay, or an empty map
    ///         when there is no model to write
    public static Map<String, String> prepare(String instanceId, Path home,
                                              DshAccount account, List<String> catalog) {
        String model = account.modelOrDefault();
        if (model.isBlank() && !catalog.isEmpty()) {
            model = catalog.get(0);
        }
        if (model.isBlank()) {
            return Map.of();
        }
        Path directory = home.resolve(".grok");
        Path config = directory.resolve(CONFIG);
        Path backup = directory.resolve(BACKUP);
        Path marker = directory.resolve(MARKER);
        try {
            // Same split as Kimi/Pi: the panel writes as root, grok runs as the
            // agent and rewrites this file (login, model). The directory must be
            // the agent's before anything is written into it.
            Privileges.prepareAgentDirectory(directory, Privileges.AGENT_SHARED_DIRECTORY);
            restoreMarker(backup, marker, config);

            String original = Files.isRegularFile(config)
                    ? Files.readString(config, StandardCharsets.UTF_8) : "";
            if (Files.isRegularFile(config)) {
                Files.copy(config, backup, StandardCopyOption.REPLACE_EXISTING);
                Files.writeString(marker, "backup\n", StandardCharsets.UTF_8);
            } else {
                Files.writeString(marker, "created\n", StandardCharsets.UTF_8);
            }

            Files.writeString(config, compose(original, account, model, catalog), StandardCharsets.UTF_8);
            handOver(config, backup, marker);
            HOMES.put(instanceId, home);
            LOG.info("Injected Grok models for " + instanceId + " (default " + DEFAULT_KEY + ")");
            Map<String, String> environment = new LinkedHashMap<>();
            environment.put(KEY_ENV, account.apiKey());
            environment.put("GROK_CONFIG", "{\"models\":{\"default\":\"" + DEFAULT_KEY + "\"}}");
            return Map.copyOf(environment);
        } catch (IOException e) {
            LOG.warning("Could not write the Grok config for " + instanceId, e);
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
        Path directory = home.resolve(".grok");
        Path backup = directory.resolve(BACKUP);
        Path marker = directory.resolve(MARKER);
        Path config = directory.resolve(CONFIG);
        try {
            restoreMarker(backup, marker, config);
            handOver(config, backup, marker);
        } catch (IOException e) {
            LOG.warning("Could not restore the Grok config for " + instanceId, e);
        }
    }

    /// Hands the files the panel touched to the agent; grok rewrites the config
    /// on login/model changes and keeps its own state beside it.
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
            Files.deleteIfExists(config);
        }
        Files.deleteIfExists(marker);
    }

    /// Builds the document: the user's text with our previous block removed,
    /// then the managed model tables.
    static String compose(String original, DshAccount account, String model, List<String> catalog) {
        List<String> ids = new ArrayList<>();
        ids.add(model);
        for (String id : catalog) {
            if (!ids.contains(id)) {
                ids.add(id);
            }
        }
        String base = baseOf(account);
        String backend = apiBackendOf(account);
        String label = account.label() == null || account.label().isBlank() ? "HDSL" : account.label();

        StringBuilder out = new StringBuilder(stripManaged(original));
        if (!out.isEmpty() && !out.toString().endsWith("\n")) {
            out.append("\n");
        }
        out.append("\n").append(BEGIN).append("\n");
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            String key = i == 0 ? DEFAULT_KEY : DEFAULT_KEY + "-" + (i + 1);
            out.append("[model.").append(quote(key)).append("]\n");
            out.append("model = ").append(quote(id)).append("\n");
            out.append("name = ").append(quote(i == 0 ? "HDSL · " + label : id)).append("\n");
            if (base != null) {
                out.append("base_url = ").append(quote(base)).append("\n");
            }
            out.append("env_key = ").append(quote(KEY_ENV)).append("\n");
            out.append("api_backend = ").append(quote(backend)).append("\n");
            out.append("context_window = ").append(ModelContexts.contextOf(id)).append("\n\n");
        }
        out.append(END).append("\n");
        return out.toString();
    }

    /// Drops the block a previous launch wrote, if it is still there.
    private static String stripManaged(String text) {
        int begin = text.indexOf(BEGIN);
        if (begin < 0) {
            return text;
        }
        int end = text.indexOf(END, begin);
        if (end < 0) {
            return text;
        }
        String rest = (text.substring(0, begin) + text.substring(end + END.length())).stripTrailing();
        return rest.isEmpty() ? "" : rest + "\n";
    }

    /// The endpoint the account talks to: its own, else the vendor's default.
    private static @Nullable String baseOf(DshAccount account) {
        if (account.baseUrl() != null && !account.baseUrl().isBlank()) {
            return account.baseUrl().trim();
        }
        DshVendor vendor = DshVendor.byId(account.vendorId());
        String base = vendor == null ? null : vendor.baseUrl();
        return base == null || base.isBlank() ? null : base.trim();
    }

    /// Grok's `api_backend` for the vendor's protocol.
    private static String apiBackendOf(DshAccount account) {
        DshVendor vendor = DshVendor.byId(account.vendorId());
        String api = vendor == null ? "" : vendor.api().toLowerCase(Locale.ROOT);
        if (api.contains("anthropic")) {
            return "messages";
        }
        if (api.contains("responses")) {
            return "responses";
        }
        return "chat_completions";
    }

    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /// The ids a launch would offer for an account, for tests and callers that
    /// do not have the endpoint's catalog at hand.
    static List<String> idsFor(DshAccount account) {
        List<String> ids = new ArrayList<>();
        String model = account.modelOrDefault();
        if (!model.isBlank()) {
            ids.add(model);
        }
        for (String id : AccountModels.list(account.key())) {
            if (!ids.contains(id)) {
                ids.add(id);
            }
        }
        return ids;
    }
}
