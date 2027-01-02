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
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jackhuang.hmcl.web.terminal.TerminalTarget;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Hands one panel account to a brand instance.
///
/// The account store is the launcher's (the same records dsh routes and the
/// chat page use); a brand instance only records which account it wants, in
/// `instance.json`. Most brands receive environment variables that exist for
/// the duration of one launch and disappear with the process. Two brands read
/// a config file instead: Kimi's `config.toml` and Pi's `models.json`; those
/// write into the instance home and are stashed/restored around the launch,
/// while the API key itself still only travels in the environment.
///
/// Only brands whose tool reads a documented environment override or config
/// file are listed here. Octop / Hermes / MiMo / MiniMax Code have no such
/// contract, so they answer "unsupported" rather than being half-wired; ZCode
/// has its own injected provider file and does not go through this class.
@NotNullByDefault
public final class BrandAccounts {

    private BrandAccounts() {
    }

    /// One way of handing the account over, as the UI names it.
    ///
    /// @param state     one of `unsupported` / `none` / `missing_account` /
    ///                  `offline_account` / `needs_model` / `pending_start` /
    ///                  `pending_restart` / `applied`
    /// @param mechanism `env` for the brands here, or `null` when unsupported
    /// @param target    a short human description of what the variables are
    public record Status(String state, @Nullable String mechanism, @Nullable String target) {
    }

    /// The mechanism a brand supports, or `null` when it has none.
    ///
    /// @param brand the brand
    /// @return `env`, `file`, or `null`
    public static @Nullable String mechanism(Brand brand) {
        return switch (brand) {
            // Kimi Code synthesizes a temporary provider from KIMI_MODEL_*;
            // Qwen Code selects its protocol from OPENAI_* / ANTHROPIC_*;
            // Grok Build takes the key from XAI_API_KEY and an optional
            // endpoint from GROK_XAI_API_BASE_URL.
            case KIMI, QWEN, CLAUDE_WEB, OPENCODE -> "env";
            // PI WEB's Pi SDK reads ~/.pi/agent/models.json; Grok Build's
            // catalog only learns a non-xAI model from $GROK_HOME/config.toml.
            case PI_WEB, GROK, CODEX -> "file";
            default -> null;
        };
    }

    /// Whether this brand can take an account at all.
    ///
    /// @param brand the brand
    /// @return whether [environment] can produce anything
    public static boolean supports(Brand brand) {
        return mechanism(brand) != null;
    }

    /// Looks up the account a binding names.
    ///
    /// @param accountId the account key stored in `instance.json`
    /// @return the account, or `null` when it is unset or gone
    public static @Nullable DshAccount find(@Nullable String accountId) {
        if (accountId == null || accountId.isBlank()) {
            return null;
        }
        try {
            for (DshAccount account : SettingsManager.settings().getAccounts()) {
                if (account.key().equals(accountId)) {
                    return account;
                }
            }
        } catch (RuntimeException e) {
            // Settings that cannot be read carry no accounts; saying "missing"
            // is more useful to the operator than failing the launch.
            LOG.warning("Could not read accounts for brand injection", e);
        }
        return null;
    }

    /// The environment a launch adds for the instance's bound account.
    ///
    /// Empty when the instance has no binding, the brand is unsupported, the
    /// account disappeared, or the account does not name a model: Kimi's
    /// `KIMI_MODEL_*` family needs all three values to synthesize a provider.
    /// Pi has no environment contract at all — [attach] writes its files and
    /// returns only the key variable.
    ///
    /// @param brand    the brand being launched
    /// @param instance the instance
    /// @return the variables to add, never `null`
    public static Map<String, String> environment(Brand brand, BrandInstance instance) {
        if (!supports(brand)) {
            return Map.of();
        }
        DshAccount account = find(instance.accountId());
        if (account == null || account.kind() == DshAccount.AccountKind.OFFLINE) {
            return Map.of();
        }
        return environmentFor(brand, instance.baseUrl(), account, instance.version());
    }

    /// The variables one account yields for a brand, without looking anything up.
    ///
    /// @param brand      the brand
    /// @param instanceBaseUrl the endpoint chosen on the instance, or `null`
    /// @param account    the account
    /// @return the variables, empty when the account cannot drive this brand
    static Map<String, String> environmentFor(Brand brand, @Nullable String instanceBaseUrl,
                                              DshAccount account) {
        return environmentFor(brand, instanceBaseUrl, account, null);
    }

    /// The variables one account yields for a brand, with the instance version
    /// known so OpenCode can write the schema its major line reads.
    static Map<String, String> environmentFor(Brand brand, @Nullable String instanceBaseUrl,
                                              DshAccount account, @Nullable String version) {
        if (brand == Brand.GROK) {
            // Grok needs no model here: it starts on its own default and the
            // model picker inside the TUI is the tool's own. Requiring one
            // would silently drop the key for an account that has none.
            return grokEnvironment(account);
        }
        java.util.List<String> catalog = AccountModels.list(account.key());
        if (brand == Brand.KIMI && !catalog.isEmpty()) {
            // The config file carries the whole catalogue; the env route can
            // only synthesise one model.
            return Map.of();
        }
        String model = account.modelOrDefault();
        if (model.isBlank() && !catalog.isEmpty()) {
            // Pulling a list is the save; the first id is the launch default
            // until the operator picks another one.
            model = catalog.get(0);
        }
        if (model.isBlank()) {
            return Map.of();
        }
        // Fall back to the vendor's default endpoint (`account.endpoint()`):
        // accounts created through the REST API without an explicit `endpoint`
        // store a null baseUrl, and leaving Kimi/Qwen without a base URL hangs
        // or fails auth even though the vendor's address is known.
        String base = account.endpoint() == null || account.endpoint().isBlank()
                ? null : account.endpoint().trim();
        Map<String, String> env = new LinkedHashMap<>();
        switch (brand) {
            case KIMI -> {
                env.put("KIMI_MODEL_NAME", model);
                env.put("KIMI_MODEL_API_KEY", account.apiKey());
                env.put("KIMI_MODEL_PROVIDER_TYPE", kimiProviderType(account));
                if (base != null) {
                    env.put("KIMI_MODEL_BASE_URL", base);
                }
            }
            case QWEN -> {
                boolean anthropic = anthropic(account);
                String prefix = anthropic ? "ANTHROPIC" : "OPENAI";
                env.put(prefix + "_API_KEY", account.apiKey());
                env.put(prefix + "_MODEL", model);
                if (base != null) {
                    env.put(prefix + "_BASE_URL", base);
                }
            }
            case OPENCODE -> {
                String endpoint = account.baseUrl() == null || account.baseUrl().isBlank()
                        ? vendorBase(account) : account.baseUrl().trim();
                env.put("OPENCODE_CONFIG_CONTENT",
                        openCodeConfig(account, model, endpoint, catalog,
                                version != null && OpenCodeSource.isV2(version)));
            }
            case CLAUDE_WEB -> {
                env.put("ANTHROPIC_AUTH_TOKEN", account.apiKey());
                env.put("ANTHROPIC_MODEL", model);
                // An endpoint chosen on the instance is the operator's explicit
                // answer and wins; the account's own endpoint is the fallback.
                String endpoint = instanceBaseUrl == null || instanceBaseUrl.isBlank()
                        ? base : instanceBaseUrl.trim();
                if (endpoint != null) {
                    env.put("ANTHROPIC_BASE_URL", anthropicBaseUrl(endpoint));
                }
            }
            // Pi reads one config file per agent directory; there is no
            // environment variable that declares a provider. Its launch and
            // terminal paths call PiAccountConfig and only add the key here.
            case PI_WEB -> {
            }
            case CODEX -> {
                env.put(org.jackhuang.hmcl.web.codex.CodexAccountConfig.KEY_ENV, account.apiKey());
            }
            default -> {
            }
        }
        return env;
    }

    /// What the instance's binding currently amounts to.
    ///
    /// @param brand    the brand
    /// @param instance the instance
    /// @param active   whether the instance is running (web) or has a terminal open
    /// @return the state the UI draws
    public static Status status(Brand brand, BrandInstance instance, boolean active) {
        String mechanism = mechanism(brand);
        if (mechanism == null) {
            return new Status("unsupported", null, null);
        }
        String target = targetOf(brand);
        String accountId = instance.accountId();
        if (accountId == null || accountId.isBlank()) {
            return new Status("none", mechanism, target);
        }
        DshAccount account = find(accountId);
        if (account == null) {
            return new Status("missing_account", mechanism, target);
        }
        if (account.kind() == DshAccount.AccountKind.OFFLINE) {
            return new Status("offline_account", mechanism, target);
        }
        if (brand == Brand.CODEX && org.jackhuang.hmcl.web.codex.CodexAccountConfig.isAnthropic(account)) {
            return new Status("unsupported_protocol", mechanism, target);
        }
        if (brand != Brand.GROK
                && account.modelOrDefault().isBlank()
                && AccountModels.list(account.key()).isEmpty()) {
            return new Status("needs_model", mechanism, target);
        }
        if (!active) {
            return new Status("pending_start", mechanism, target);
        }
        return new Status(accountId.equals(APPLIED.get(instance.id())) ? "applied" : "pending_restart",
                mechanism, target);
    }

    /// Records that the instance was started with this binding.
    ///
    /// @param instanceId the instance
    /// @param accountId  the account the launch used, or `null` to forget it
    public static void markApplied(String instanceId, @Nullable String accountId) {
        if (accountId == null || accountId.isBlank()) {
            APPLIED.remove(instanceId);
        } else {
            APPLIED.put(instanceId, accountId);
        }
    }

    /// Forgets a binding when an instance is deleted.
    ///
    /// @param instanceId the instance
    public static void forget(String instanceId) {
        APPLIED.remove(instanceId);
    }

    /// Adds the account variables to a terminal target.
    ///
    /// @param brand    the brand
    /// @param instance the instance
    /// @param target   the target the brand's TUI adapter built
    /// @return the same target, or one whose environment carries the account
    public static TerminalTarget attach(Brand brand, BrandInstance instance, TerminalTarget target) {
        return attach(brand, instance, target, null);
    }

    /// [attach] with the instance HOME, so Kimi and Pi can write their config
    /// files.
    public static TerminalTarget attach(Brand brand, BrandInstance instance, TerminalTarget target,
                                        @Nullable java.nio.file.Path home) {
        Map<String, String> extra;
        if ((brand == Brand.KIMI || brand == Brand.PI_WEB || brand == Brand.GROK || brand == Brand.CODEX) && home != null) {
            if (brand == Brand.PI_WEB) {
                // /undo lives in a tiny Pi extension the panel owns; install it
                // before the TUI starts so both surfaces behave the same.
                org.jackhuang.hmcl.web.pi.PiPanelExtension.install(home);
            }
            DshAccount account = find(instance.accountId());
            if (brand == Brand.CODEX) {
                if (account == null) {
                    org.jackhuang.hmcl.web.codex.CodexAccountConfig.clear(home);
                    extra = Map.of();
                } else {
                    extra = org.jackhuang.hmcl.web.codex.CodexAccountConfig.prepare(
                            home, account, AccountModels.list(account.key()));
                }
            } else {
                extra = account == null ? Map.of()
                        : brand == Brand.KIMI
                                ? KimiAccountConfig.prepare(instance.id(), home, account,
                                        AccountModels.list(account.key()))
                                : brand == Brand.GROK
                                        ? GrokAccountConfig.prepare(instance.id(), home, account,
                                                AccountModels.list(account.key()))
                                        : PiAccountConfig.prepare(instance.id(), home, account,
                                                AccountModels.list(account.key()));
            }
            if (extra.isEmpty() && brand != Brand.CODEX) {
                extra = environment(brand, instance);
            }
        } else {
            extra = environment(brand, instance);
        }
        if (extra.isEmpty()) {
            return target;
        }
        Map<String, String> merged = new HashMap<>(target.environment());
        merged.putAll(extra);
        markApplied(instance.id(), instance.accountId());
        return new TerminalTarget(target.brand(), target.instanceId(), target.command(),
                target.cwd(), Map.copyOf(merged));
    }

    /// Grok Build's fallback when the config file cannot be written: the key
    /// as `XAI_API_KEY`. The endpoint belongs in the `[model.*]` entry, not in
    /// `GROK_XAI_API_BASE_URL` — that variable redirects grok's own xAI client
    /// (including the built-in `grok-4.6` / `grok-4.5`), which is a different
    /// promise from "this account's model talks here".
    private static Map<String, String> grokEnvironment(DshAccount account) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("XAI_API_KEY", account.apiKey());
        return env;
    }

    /// The variables this brand is handed, for the UI's "what gets written" line.
    ///
    /// @param brand the brand
    /// @return the variable family, or `null` when unsupported
    private static @Nullable String targetOf(Brand brand) {
        return switch (brand) {
            case KIMI -> "config.toml（providers / models）";
            case QWEN -> "OPENAI_* / ANTHROPIC_*";
            case CLAUDE_WEB -> "ANTHROPIC_*";
            case OPENCODE -> "OPENCODE_CONFIG_CONTENT";
            case PI_WEB -> "~/.pi/agent/models.json（providers / models）";
            case GROK -> "~/.grok/config.toml（[model.hdsl]）+ GROK_CONFIG 默认模型";
            case CODEX -> "~/.codex/config.toml（model_providers.hdsl）+ 环境变量密钥";
            default -> null;
        };
    }

    /// The default address a vendor's catalog records, when the account names one.
    /// Maps a known vendor's OpenAI-style base URL to its Anthropic-compatible
    /// endpoint for Claude Web (`ANTHROPIC_BASE_URL`).
    ///
    /// Accounts store one endpoint (e.g. `https://api.deepseek.com`), which
    /// speaks OpenAI at `/v1` but Anthropic at `/anthropic`. Handing the bare
    /// OpenAI address to Claude Web makes the engine report the model as
    /// unavailable. Custom gateways and paths already ending in `/anthropic`
    /// are left untouched.
    static String anthropicBaseUrl(String endpoint) {
        String trimmed = endpoint.trim().replaceAll("/+$", "");
        for (String origin : java.util.List.of("https://api.deepseek.com", "https://api.moonshot.cn",
                "https://api.moonshot.ai")) {
            if (trimmed.equals(origin) || trimmed.equals(origin + "/v1")) {
                return origin + "/anthropic";
            }
        }
        return trimmed;
    }

    private static @Nullable String vendorBase(DshAccount account) {
        DshVendor vendor = DshVendor.byId(account.vendorId());
        String base = vendor == null ? null : vendor.baseUrl();
        return base == null || base.isBlank() ? null : base.trim();
    }

    /// The AI SDK package a protocol needs.
    private static String openCodePackage(DshAccount account) {
        DshVendor vendor = DshVendor.byId(account.vendorId());
        String api = vendor == null ? "" : vendor.api().toLowerCase(Locale.ROOT);
        if (api.contains("anthropic")) {
            return "@ai-sdk/anthropic";
        }
        if (api.contains("responses")) {
            return "@ai-sdk/openai";
        }
        return "@ai-sdk/openai-compatible";
    }

    /// The `OPENCODE_CONFIG_CONTENT` a launch adds.
    ///
    /// 1.x reads `provider.<id>.{npm,options}`; 2.x reads
    /// `providers.<id>.{package,settings}`. Both take `model` as
    /// `provider/model`, and both accept `{env:...}` substitutions — the key is
    /// written directly because the whole document already lives in one launch's
    /// environment and never reaches disk.
    private static String openCodeConfig(DshAccount account, String model,
                                         @Nullable String endpoint, java.util.List<String> catalog,
                                         boolean source) {
        com.google.gson.JsonObject settings = new com.google.gson.JsonObject();
        if (endpoint != null) {
            settings.addProperty("baseURL", endpoint);
        }
        settings.addProperty("apiKey", account.apiKey());
        com.google.gson.JsonObject models = new com.google.gson.JsonObject();
        java.util.List<String> ids = new java.util.ArrayList<>();
        if (!catalog.isEmpty()) {
            ids.addAll(catalog);
        }
        if (!ids.contains(model)) {
            ids.add(0, model);
        }
        for (String id : ids) {
            com.google.gson.JsonObject entry = new com.google.gson.JsonObject();
            entry.addProperty("name", id);
            com.google.gson.JsonObject limit = new com.google.gson.JsonObject();
            limit.addProperty("context", ModelContexts.contextOf(id));
            limit.addProperty("output", ModelContexts.outputOf(id));
            entry.add("limit", limit);
            models.add(id, entry);
        }

        com.google.gson.JsonObject provider = new com.google.gson.JsonObject();
        provider.addProperty("name", "HDSL" + (account.label() == null ? "" : " · " + account.label()));
        if (source) {
            provider.addProperty("package", openCodePackage(account));
            provider.add("settings", settings);
        } else {
            provider.addProperty("npm", openCodePackage(account));
            provider.add("options", settings);
        }
        provider.add("models", models);

        com.google.gson.JsonObject root = new com.google.gson.JsonObject();
        com.google.gson.JsonObject map = new com.google.gson.JsonObject();
        map.add("hdsl", provider);
        root.add(source ? "providers" : "provider", map);
        root.addProperty("model", "hdsl/" + model);
        return root.toString();
    }

    /// The provider type Kimi's `KIMI_MODEL_PROVIDER_TYPE` accepts.
    private static String kimiProviderType(DshAccount account) {
        DshVendor vendor = DshVendor.byId(account.vendorId());
        String api = vendor == null ? "" : vendor.api().toLowerCase(Locale.ROOT);
        if (api.contains("anthropic")) {
            return "anthropic";
        }
        if (api.contains("openai")) {
            return "openai";
        }
        return "kimi";
    }

    private static boolean anthropic(DshAccount account) {
        DshVendor vendor = DshVendor.byId(account.vendorId());
        return vendor != null && vendor.api().toLowerCase(Locale.ROOT).contains("anthropic");
    }

    /// Instance id → the account its current process was started with.
    ///
    /// In memory on purpose: a stopped panel has no running instances, so the
    /// only question this answers is "was the change made before or after the
    /// running process started".
    private static final Map<String, String> APPLIED = new ConcurrentHashMap<>();
}
