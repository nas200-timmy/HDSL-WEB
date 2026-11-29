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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Pi's `~/.pi/agent` files, managed for the duration of one launch.
///
/// The Pi Coding Agent reads custom providers from `$PI_CODING_AGENT_DIR/models.json`
/// (`~/.pi/agent/models.json` otherwise). A provider there has the same shape
/// as the documentation describes (see `pidocs.seepine.com/models.html`):
/// `baseUrl`, `api`, `apiKey`, `compat`, and a `models` array whose entries
/// carry `contextWindow`, `maxTokens`, `reasoning` and `thinkingLevelMap`.
///
/// The panel writes one provider called `hdsl` whose key is
/// `$HDSL_ACCOUNT_KEY` — the key itself stays in the child's environment and
/// never reaches the file. `settings.json` gets `defaultProvider` /
/// `defaultModel`, which is what a new session starts on.
///
/// Both files are **stashed** before the edit and put back when the instance
/// stops (`settings.json` only for the two keys, and only when the value is
/// still ours: the TUI rewrites that file when the person picks a model).
/// A crash leaves the stash behind; the next prepare restores it first, so an
/// old run can never compound.
@NotNullByDefault
public final class PiAccountConfig {

    private static final String AGENT = ".pi/agent";
    private static final String MODELS = "models.json";
    private static final String MODELS_BACKUP = "models.json.hdsl-orig";
    private static final String MODELS_MARKER = "models.json.hdsl-state";
    private static final String SETTINGS = "settings.json";
    private static final String SETTINGS_STATE = "settings.json.hdsl-state";

    /// The environment variable the provider reads its key from.
    public static final String KEY_ENV = "HDSL_ACCOUNT_KEY";

    /// Pi's own thinking levels, in the order its picker shows them.
    private static final List<String> LEVELS =
            List.of("off", "minimal", "low", "medium", "high", "xhigh", "max");

    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .serializeNulls()
            .disableHtmlEscaping()
            .create();

    private static final Map<String, Path> HOMES = new ConcurrentHashMap<>();

    private PiAccountConfig() {
    }

    /// Writes the managed provider and returns the environment the launch needs.
    ///
    /// @param instanceId the instance, for the later [restore]
    /// @param home       the instance HOME
    /// @param account    the bound account
    /// @param catalog    the ids the account's endpoint listed, possibly empty
    /// @return the key variable, or an empty map when nothing can be written
    public static Map<String, String> prepare(String instanceId, Path home,
                                              DshAccount account, List<String> catalog) {
        String model = account.modelOrDefault();
        if (model.isBlank() && !catalog.isEmpty()) {
            model = catalog.get(0);
        }
        if (model.isBlank()) {
            return Map.of();
        }
        String base = baseOf(account);
        if (base == null) {
            LOG.warning("Pi account " + account.key() + " has no base URL; nothing to inject");
            return Map.of();
        }
        Path directory = home.resolve(AGENT);
        try {
            // Pi creates `~/.pi/agent` itself, as the agent. Pre-create both
            // levels so the file the panel writes is readable by that uid and
            // the agent directory stays private to it.
            Privileges.prepareAgentDirectory(home.resolve(".pi"), Privileges.AGENT_SHARED_DIRECTORY);
            Privileges.prepareAgentDirectory(directory, Privileges.AGENT_PRIVATE_DIRECTORY);
            List<String> ids = idsOf(model, catalog);
            writeModels(directory, account, ids, base);
            try {
                writeSettings(directory, model, ids);
            } catch (IOException | RuntimeException e) {
                // The catalogue is what makes the account usable at all; a
                // default model that could not be written only costs one pick
                // in `/model`.
                LOG.warning("Could not write the Pi default model for " + instanceId, e);
            }
            HOMES.put(instanceId, home);
            LOG.info("Injected " + ids.size()
                    + " Pi models for " + instanceId + " through " + MODELS);
            return Map.of(KEY_ENV, account.apiKey());
        } catch (IOException | RuntimeException e) {
            LOG.warning("Could not write the Pi config for " + instanceId, e);
            return Map.of();
        }
    }

    /// Puts back any stash left in a home, even when this panel process never
    /// prepared it (a restart between the crash and the next launch).
    ///
    /// @param home the instance HOME
    public static void restoreFromHome(Path home) {
        Path directory = home.resolve(AGENT);
        try {
            restoreModels(directory);
            restoreSettings(directory);
        } catch (IOException e) {
            LOG.warning("Could not restore the Pi config in " + home, e);
        }
    }

    /// Puts the stashed files back when the instance stops.
    ///
    /// @param instanceId the instance
    public static void restore(String instanceId) {
        Path home = HOMES.remove(instanceId);
        if (home == null) {
            return;
        }
        Path directory = home.resolve(AGENT);
        try {
            restoreModels(directory);
            restoreSettings(directory);
        } catch (IOException e) {
            LOG.warning("Could not restore the Pi config for " + instanceId, e);
        }
    }

    private static void writeModels(Path directory, DshAccount account,
                                    List<String> ids, String base) throws IOException {
        Path file = directory.resolve(MODELS);
        Path backup = directory.resolve(MODELS_BACKUP);
        Path marker = directory.resolve(MODELS_MARKER);
        // A previous run that never restored leaves its marker; put the
        // person's file back before stashing again.
        restoreModels(directory);

        JsonObject root;
        if (Files.isRegularFile(file)) {
            root = readObject(file);
            Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING);
            Files.writeString(marker, "backup\n", StandardCharsets.UTF_8);
        } else {
            root = new JsonObject();
            Files.writeString(marker, "created\n", StandardCharsets.UTF_8);
        }

        JsonElement existing = root.get("providers");
        JsonObject providers = existing != null && existing.isJsonObject()
                ? existing.getAsJsonObject() : new JsonObject();
        providers.add("hdsl", provider(account, ids, base));
        root.add("providers", providers);

        writeObject(file, root);
        handToAgent(file);
    }

    private static void writeSettings(Path directory, String model, List<String> ids) throws IOException {
        Path file = directory.resolve(SETTINGS);
        Path state = directory.resolve(SETTINGS_STATE);
        // Recover from a run that never got to restore.
        restoreSettings(directory);

        JsonObject root = Files.isRegularFile(file) ? readObject(file) : new JsonObject();
        String current = string(root, "defaultModel");
        if ("hdsl".equals(string(root, "defaultProvider"))
                && current != null && ids.contains(current)) {
            // The person picked one of the injected models (the TUI writes this
            // file). Keep that choice while it still names a model we wrote;
            // an account switch whose catalogue lacks it falls through.
            return;
        }

        JsonObject previous = new JsonObject();
        copyKey(root, previous, "defaultProvider");
        copyKey(root, previous, "defaultModel");
        JsonObject stateJson = new JsonObject();
        stateJson.addProperty("existed", Files.isRegularFile(file));
        stateJson.add("previous", previous);
        stateJson.addProperty("model", model);

        root.addProperty("defaultProvider", "hdsl");
        root.addProperty("defaultModel", model);
        writeObject(file, root);
        handToAgent(file);
        Files.writeString(state, GSON.toJson(stateJson) + "\n", StandardCharsets.UTF_8);
        handToAgent(state);
    }

    private static void restoreModels(Path directory) throws IOException {
        Path file = directory.resolve(MODELS);
        Path backup = directory.resolve(MODELS_BACKUP);
        Path marker = directory.resolve(MODELS_MARKER);
        if (!Files.isRegularFile(marker)) {
            return;
        }
        if (Files.isRegularFile(backup)) {
            Files.move(backup, file, StandardCopyOption.REPLACE_EXISTING);
        } else {
            Files.deleteIfExists(file);
        }
        Files.deleteIfExists(marker);
    }

    /// Restores `defaultProvider` / `defaultModel` when they still carry the
    /// values this launch wrote. A model the person picked in the TUI during
    /// the run is left alone.
    private static void restoreSettings(Path directory) throws IOException {
        Path state = directory.resolve(SETTINGS_STATE);
        if (!Files.isRegularFile(state)) {
            return;
        }
        Path file = directory.resolve(SETTINGS);
        JsonObject stateJson = readObject(state);
        String injected = string(stateJson, "model");
        boolean existed = stateJson.has("existed") && stateJson.get("existed").getAsBoolean();
        JsonObject root = Files.isRegularFile(file) ? readObject(file) : null;
        if (root != null && injected != null
                && "hdsl".equals(string(root, "defaultProvider"))
                && injected.equals(string(root, "defaultModel"))) {
            JsonObject previous = stateJson.has("previous") && stateJson.get("previous").isJsonObject()
                    ? stateJson.getAsJsonObject("previous") : new JsonObject();
            replaceKey(root, previous, "defaultProvider");
            replaceKey(root, previous, "defaultModel");
            if (!existed && root.size() == 0) {
                Files.deleteIfExists(file);
            } else {
                writeObject(file, root);
                handToAgent(file);
            }
        }
        Files.deleteIfExists(state);
    }

    private static JsonObject provider(DshAccount account, List<String> ids, String base) {
        String api = apiOf(account);
        JsonObject provider = new JsonObject();
        provider.addProperty("baseUrl", base);
        provider.addProperty("api", api);
        provider.addProperty("apiKey", "$" + KEY_ENV);
        JsonObject compat = compatOf(account, api, base);
        if (compat != null) {
            provider.add("compat", compat);
        }

        com.google.gson.JsonArray models = new com.google.gson.JsonArray();
        for (String id : ids) {
            models.add(model(id));
        }
        provider.add("models", models);
        return provider;
    }

    /// The default model first when the catalogue does not list it, otherwise
    /// the catalogue order; duplicates collapse.
    private static List<String> idsOf(String model, List<String> catalog) {
        LinkedHashSet<String> ids = new LinkedHashSet<>(catalog);
        if (!ids.contains(model)) {
            List<String> all = new ArrayList<>(ids.size() + 1);
            all.add(model);
            all.addAll(ids);
            ids = new LinkedHashSet<>(all);
        }
        return List.copyOf(ids);
    }

    private static JsonObject model(String id) {
        JsonObject entry = new JsonObject();
        entry.addProperty("id", id);
        entry.addProperty("name", id);
        entry.addProperty("contextWindow", ModelContexts.contextOf(id));
        entry.addProperty("maxTokens", ModelContexts.outputOf(id));

        ModelTraits.Traits traits = ModelTraits.of(id);
        if (traits.thinking()) {
            entry.addProperty("reasoning", true);
            JsonObject map = thinkingMap(traits);
            if (map != null) {
                entry.add("thinkingLevelMap", map);
            }
        }
        return entry;
    }

    /// The per-level values Pi sends. A level the vendor did not declare is
    /// `null`, which hides it rather than sending a value that may be rejected.
    private static @Nullable JsonObject thinkingMap(ModelTraits.Traits traits) {
        List<String> efforts = traits.efforts();
        if (efforts.isEmpty()) {
            if (!traits.alwaysThinking()) {
                return null;
            }
            JsonObject offOnly = new JsonObject();
            offOnly.add("off", JsonNull.INSTANCE);
            return offOnly;
        }
        JsonObject map = new JsonObject();
        if (efforts.contains("none")) {
            map.addProperty("off", "none");
        } else if (traits.alwaysThinking()) {
            map.add("off", JsonNull.INSTANCE);
        }
        for (String level : LEVELS) {
            if ("off".equals(level)) {
                continue;
            }
            if (efforts.contains(level)) {
                map.addProperty(level, level);
            } else {
                map.add(level, JsonNull.INSTANCE);
            }
        }
        return map;
    }

    /// The OpenAI-compatibility switches the Chinese providers' own entries in
    /// Pi use. Without `maxTokensField: max_tokens` Pi sends
    /// `max_completion_tokens`, which Alibaba rejects outside its range — the
    /// same 400 the Kimi and OpenCode writers already work around.
    private static @Nullable JsonObject compatOf(DshAccount account, String api, String base) {
        if (!"openai-completions".equals(api)) {
            return null;
        }
        Family family = familyOf(account, base);
        if (family == Family.NONE) {
            return null;
        }
        JsonObject compat = new JsonObject();
        compat.addProperty("supportsDeveloperRole", false);
        compat.addProperty("supportsStore", false);
        compat.addProperty("maxTokensField", "max_tokens");
        switch (family) {
            case ALIBABA -> {
                compat.addProperty("thinkingFormat", "qwen");
                // DashScope takes `enable_thinking`; an extra `reasoning_effort`
                // is the kind of unadvertised field that comes back as 400.
                compat.addProperty("supportsReasoningEffort", false);
            }
            case DEEPSEEK -> {
                compat.addProperty("thinkingFormat", "deepseek");
                compat.addProperty("requiresReasoningContentOnAssistantMessages", true);
                compat.addProperty("supportsStrictMode", true);
            }
            case MOONSHOT -> {
                compat.addProperty("thinkingFormat", "deepseek");
                compat.addProperty("supportsReasoningEffort", false);
                compat.addProperty("supportsStrictMode", false);
                compat.addProperty("supportsMidConvoSystemMessages", true);
            }
            case ZAI -> {
                compat.addProperty("thinkingFormat", "zai");
                compat.addProperty("supportsReasoningEffort", false);
                compat.addProperty("supportsStrictMode", true);
                compat.addProperty("zaiToolStream", true);
            }
            case NONE -> {
            }
        }
        return compat;
    }

    private enum Family {
        ALIBABA, DEEPSEEK, MOONSHOT, ZAI, NONE
    }

    private static Family familyOf(DshAccount account, String base) {
        String id = account.vendorId() == null ? "" : account.vendorId().toLowerCase(Locale.ROOT);
        String address = base.toLowerCase(Locale.ROOT);
        if (id.startsWith("alibaba") || id.startsWith("qwen-token-plan")
                || address.contains("aliyuncs")) {
            return Family.ALIBABA;
        }
        if (id.startsWith("deepseek") || address.contains("deepseek.com")) {
            return Family.DEEPSEEK;
        }
        if (id.startsWith("moonshotai") || address.contains("moonshot")) {
            return Family.MOONSHOT;
        }
        if (id.startsWith("zai") || address.contains("z.ai")
                || address.contains("bigmodel.cn")) {
            return Family.ZAI;
        }
        return Family.NONE;
    }

    private static String apiOf(DshAccount account) {
        DshVendor vendor = DshVendor.byId(account.vendorId());
        String api = vendor == null ? "" : vendor.api().toLowerCase(Locale.ROOT);
        if (api.contains("anthropic")) {
            return "anthropic-messages";
        }
        if (api.contains("responses")) {
            return "openai-responses";
        }
        return "openai-completions";
    }

    private static @Nullable String baseOf(DshAccount account) {
        if (account.baseUrl() != null && !account.baseUrl().isBlank()) {
            return account.baseUrl().trim();
        }
        DshVendor vendor = DshVendor.byId(account.vendorId());
        String base = vendor == null ? null : vendor.baseUrl();
        return base == null || base.isBlank() ? null : base.trim();
    }

    private static JsonObject readObject(Path file) throws IOException {
        String text = Files.readString(file, StandardCharsets.UTF_8).strip();
        if (text.isEmpty()) {
            return new JsonObject();
        }
        try {
            JsonElement parsed = JsonParser.parseString(text);
            if (!parsed.isJsonObject()) {
                throw new IOException(file + " is not a JSON object");
            }
            return parsed.getAsJsonObject();
        } catch (JsonSyntaxException e) {
            throw new IOException(file + " is not valid JSON", e);
        }
    }

    private static void writeObject(Path file, JsonObject object) throws IOException {
        Files.writeString(file, GSON.toJson(object) + "\n", StandardCharsets.UTF_8);
    }

    private static void handToAgent(Path file) {
        Privileges.handToAgent(file, Privileges.AGENT_SHARED_FILE);
    }

    private static @Nullable String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    }

    private static void copyKey(JsonObject from, JsonObject to, String key) {
        JsonElement value = from.get(key);
        if (value != null) {
            to.add(key, value.deepCopy());
        }
    }

    private static void replaceKey(JsonObject root, JsonObject previous, String key) {
        JsonElement value = previous.get(key);
        if (value == null) {
            root.remove(key);
        } else {
            root.add(key, value.deepCopy());
        }
    }
}
