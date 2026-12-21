/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.rescue;

import com.google.gson.JsonObject;
import org.hdsl.rescue.core.ModelConnection;
import org.jackhuang.hmcl.dsh.AccountModels;
import org.jackhuang.hmcl.dsh.DshAccount;
import org.jackhuang.hmcl.dsh.DshVendor;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/// Resolves the model connections the rescue agent may use.
///
/// The panel's own account store is the primary source — opening `/rescue`
/// should never ask for a key the panel already holds. When the store is empty
/// or damaged, the chain falls back to explicit rescue environment variables,
/// then to the standard vendor variables, then to keyless local endpoints, so
/// the agent still answers in the most degraded deployment.
@NotNullByDefault
public final class RescueConnections {

    private RescueConnections() {
    }

    /// One selectable connection, as the UI lists it. The API key is masked and
    /// never leaves the backend.
    public record Option(String id, String displayName, String protocol, String maskedKey,
                         @Nullable String defaultModel, List<String> models, String source,
                         String billingKind, String vendor,
                         java.util.Map<String, JsonObject> modelCapabilities) {
    }

    /// Every usable connection, panel accounts first, then environment fallbacks.
    public static List<Option> list() {
        return list(null);
    }

    /// The same list with the chat capability store: per-account manual/probe
    /// overrides (context window etc.) are then reflected in the model picker
    /// badges, the same values the chat page and the rescue session use.
    public static List<Option> list(@Nullable org.jackhuang.hmcl.web.chat.ChatStore chatStore) {
        List<Option> out = new ArrayList<>();
        // 1. Panel accounts.
        for (DshAccount account : accounts()) {
            if (account.kind() == DshAccount.AccountKind.OFFLINE) {
                continue;
            }
            String endpoint = account.endpoint();
            if (endpoint == null || endpoint.isBlank()) {
                continue;
            }
            String protocol = protocolOf(account.vendor());
            List<String> models = AccountModels.list(account.key());
            String defaultModel = !account.modelOrDefault().isBlank()
                    ? account.modelOrDefault()
                    : models.isEmpty() ? null : models.get(0);
            DshVendor vendor = account.vendor();
            out.add(new Option("account:" + account.key(), account.displayName(), protocol,
                    account.maskedKey(), defaultModel, models, "panel",
                    vendor == null ? "" : vendor.kind(),
                    vendor == null ? account.vendorId() : vendor.displayName(),
                    capabilitiesOf(chatStore, account.key(), models, protocol, endpoint)));
        }
        // 2. Explicit rescue environment override (highest operator intent).
        addEnvOption(out, "env:HDSL_RESCUE", "Rescue 环境变量", "HDSL_RESCUE_API_KEY",
                "HDSL_RESCUE_BASE_URL", "HDSL_RESCUE_MODEL", "HDSL_RESCUE_PROTOCOL");
        // 3. Standard vendor variables.
        addEnvOption(out, "env:OPENAI", "OPENAI_*", "OPENAI_API_KEY", "OPENAI_BASE_URL",
                "OPENAI_MODEL", "OPENAI_PROTOCOL");
        addEnvOption(out, "env:ANTHROPIC", "ANTHROPIC_*", "ANTHROPIC_API_KEY", "ANTHROPIC_BASE_URL",
                "ANTHROPIC_MODEL", "ANTHROPIC_PROTOCOL");
        addEnvOption(out, "env:DEEPSEEK", "DEEPSEEK_API_KEY", "DEEPSEEK_API_KEY",
                "DEEPSEEK_BASE_URL", "DEEPSEEK_MODEL", null);
        addEnvOption(out, "env:KIMI", "KIMI/MOONSHOT_API_KEY", "KIMI_API_KEY", "KIMI_BASE_URL",
                "KIMI_MODEL", null);
        return out;
    }

    /// Resolves a connection id (from [list] or `local:`) to a live connection.
    public static @Nullable ModelConnection resolve(String connectionId, @Nullable String modelOverride) {
        return resolve(null, connectionId, modelOverride);
    }

    /// Store-aware form: a probed/manual reasoning declaration saved for the
    /// account is carried into the connection, so the rescue agent sends the
    /// same dialect the model actually answered to (chat and rescue share one
    /// declaration).
    public static @Nullable ModelConnection resolve(
            @Nullable org.jackhuang.hmcl.web.chat.ChatStore chatStore,
            String connectionId, @Nullable String modelOverride) {
        if (connectionId == null || connectionId.isBlank()) {
            return null;
        }
        if (connectionId.startsWith("account:")) {
            String key = connectionId.substring("account:".length());
            for (DshAccount account : accounts()) {
                if (account.key().equals(key) && account.kind() != DshAccount.AccountKind.OFFLINE) {
                    String endpoint = account.endpoint();
                    if (endpoint == null || endpoint.isBlank()) {
                        return null;
                    }
                    String model = modelOverride != null && !modelOverride.isBlank()
                            ? modelOverride
                            : !account.modelOrDefault().isBlank()
                                    ? account.modelOrDefault()
                                    : first(AccountModels.list(account.key()));
                    if (model == null || model.isBlank()) {
                        return null;
                    }
                    return connect(chatStore, key, protocolOf(account.vendor()),
                            endpoint, account.apiKey(), model);
                }
            }
            return null;
        }
        if (connectionId.startsWith("env:")) {
            return fromEnv(connectionId, modelOverride);
        }
        if (connectionId.startsWith("local:")) {
            String baseUrl = connectionId.substring("local:".length());
            String model = modelOverride == null || modelOverride.isBlank() ? "default" : modelOverride;
            return connect(chatStore, null, "openai", baseUrl, null, model);
        }
        return null;
    }

    /// The default connection the UI pre-selects: the first account that
    /// actually resolves to a model (a bare account with neither a default
    /// model nor a cached catalogue would fail at session creation), otherwise
    /// the first option so the UI can still show it.
    public static @Nullable String defaultConnectionId() {
        List<Option> options = list();
        for (Option option : options) {
            if (option.defaultModel() != null && !option.defaultModel().isBlank()) {
                return option.id();
            }
        }
        return options.isEmpty() ? null : options.get(0).id();
    }

    private static void addEnvOption(List<Option> out, String id, String label, String keyVar,
                                     String baseVar, String modelVar, @Nullable String protocolVar) {
        String key = System.getenv(keyVar);
        String base = System.getenv(baseVar);
        if ((key == null || key.isBlank()) && (base == null || base.isBlank())) {
            return;
        }
        if (base == null || base.isBlank()) {
            return; // a key without an endpoint is not usable
        }
        String model = System.getenv(modelVar);
        String protocol = protocolVar != null && System.getenv(protocolVar) != null
                && "anthropic".equalsIgnoreCase(System.getenv(protocolVar)) ? "anthropic" : "openai";
        List<String> models = model == null || model.isBlank() ? List.of() : List.of(model);
        out.add(new Option(id, label, protocol, mask(key), model == null || model.isBlank() ? null : model,
                models, "env", "", "环境变量", capabilitiesOf(null, null, models, protocol, base)));
    }

    /// Model capabilities for the picker badges and context-window hints. Uses
    /// the same resolver as chat (manual overrides need a store; null falls
    /// back to vendor presets, catalog and built-in rules). `reasoningMode` is
    /// the same declaration the chat's ThinkingPicker reads, so the rescue
    /// picker offers the same thinking steps as chat for the same model.
    private static java.util.Map<String, JsonObject> capabilitiesOf(
            @Nullable org.jackhuang.hmcl.web.chat.ChatStore store, @Nullable String accountKey,
            List<String> models, String protocol, @Nullable String base) {
        java.util.Map<String, JsonObject> out = new java.util.LinkedHashMap<>();
        String wireProtocol = ModelConnection.PROTOCOL_ANTHROPIC.equalsIgnoreCase(protocol)
                ? "anthropic-messages" : "openai-completions";
        for (String model : models) {
            try {
                var caps = org.jackhuang.hmcl.web.chat.ChatCapabilities.resolve(
                        store, accountKey, model, wireProtocol);
                JsonObject o = new JsonObject();
                o.addProperty("vision", caps.vision());
                o.addProperty("files", caps.files());
                o.addProperty("reasoning", caps.reasoning());
                o.addProperty("tools", caps.tools());
                o.addProperty("maxContext", caps.maxContext());
                o.addProperty("maxOutput", caps.maxOutput());
                o.addProperty("source", caps.source());
                o.add("reasoningMode", toJson(org.jackhuang.hmcl.web.chat.ChatCapabilities.reasoningMode(
                        caps, wireProtocol, base, model)));
                out.put(model, o);
            } catch (Exception ignored) {
                // A single unknown model must not break the model picker.
            }
        }
        return out;
    }

    /// Builds a connection with its thinking-control declaration resolved, so
    /// the model clients know which level names (or budget) the model accepts.
    private static ModelConnection connect(String protocol, String base,
                                           @Nullable String key, String model) {
        return connect(null, null, protocol, base, key, model);
    }

    private static ModelConnection connect(
            @Nullable org.jackhuang.hmcl.web.chat.ChatStore chatStore,
            @Nullable String accountKey, String protocol, String base,
            @Nullable String key, String model) {
        return new ModelConnection(protocol, base, key, model, null,
                rescueMode(chatStore, accountKey, protocol, base, model));
    }

    /// The rescue-side reasoning declaration for one model, or null when it
    /// cannot be resolved (the clients then stay conservative).
    static @Nullable org.hdsl.rescue.core.ReasoningMode rescueMode(String protocol,
                                                                   @Nullable String base,
                                                                   @Nullable String model) {
        return rescueMode(null, null, protocol, base, model);
    }

    static @Nullable org.hdsl.rescue.core.ReasoningMode rescueMode(
            @Nullable org.jackhuang.hmcl.web.chat.ChatStore chatStore,
            @Nullable String accountKey, String protocol,
            @Nullable String base, @Nullable String model) {
        try {
            String wireProtocol = ModelConnection.PROTOCOL_ANTHROPIC.equalsIgnoreCase(protocol)
                    ? "anthropic-messages" : "openai-completions";
            String id = model == null ? "" : model;
            var caps = org.jackhuang.hmcl.web.chat.ChatCapabilities.resolve(
                    chatStore, accountKey, id, wireProtocol);
            return toRescue(org.jackhuang.hmcl.web.chat.ChatCapabilities.reasoningMode(
                    caps, wireProtocol, base, id));
        } catch (Exception e) {
            return null;
        }
    }

    private static org.hdsl.rescue.core.ReasoningMode toRescue(
            org.jackhuang.hmcl.web.chat.ChatCapabilities.ReasoningMode mode) {
        return new org.hdsl.rescue.core.ReasoningMode(mode.kind(), mode.canDisable(), mode.efforts(),
                mode.minBudget(), mode.maxBudget(), mode.source(), mode.dialect());
    }

    private static JsonObject toJson(org.jackhuang.hmcl.web.chat.ChatCapabilities.ReasoningMode mode) {
        return toRescue(mode).toJson();
    }

    private static @Nullable ModelConnection fromEnv(String connectionId, @Nullable String modelOverride) {
        String prefix = connectionId.substring("env:".length());
        String key = System.getenv(prefix + "_API_KEY");
        String base = System.getenv(prefix + "_BASE_URL");
        String model = System.getenv(prefix + "_MODEL");
        String protocol = "anthropic".equalsIgnoreCase(System.getenv(prefix + "_PROTOCOL"))
                ? "anthropic" : "openai";
        if (base == null || base.isBlank()) {
            return null;
        }
        String resolved = modelOverride != null && !modelOverride.isBlank()
                ? modelOverride
                : model == null || model.isBlank() ? "default" : model;
        return connect(protocol, base, key, resolved);
    }

    private static List<DshAccount> accounts() {
        try {
            return SettingsManager.settings().getAccounts();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static String protocolOf(@Nullable DshVendor vendor) {
        if (vendor != null && vendor.api() != null
                && vendor.api().toLowerCase(java.util.Locale.ROOT).contains("anthropic")) {
            return ModelConnection.PROTOCOL_ANTHROPIC;
        }
        return ModelConnection.PROTOCOL_OPENAI;
    }

    private static @Nullable String first(List<String> list) {
        return list.isEmpty() ? null : list.get(0);
    }

    private static String mask(@Nullable String key) {
        if (key == null || key.isBlank()) {
            return "(无)";
        }
        String k = key.trim();
        return k.length() <= 8 ? "••••" : k.substring(0, 4) + "••••" + k.substring(k.length() - 4);
    }
}
