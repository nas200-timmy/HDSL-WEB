/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/// Resolves model connections for the standalone (no-panel-web) rescue client.
///
/// The standalone TUI cannot ask the panel process for its accounts, so it
/// reads the panel's own `launcher-settings.json` from the data directory when
/// present (the same records the panel serves), and otherwise falls back to the
/// environment variable chain. This keeps the standalone client able to use the
/// same accounts as the web page without a running panel web layer.
@NotNullByDefault
public final class ModelResolvers {

    private ModelResolvers() {
    }

    /// One selectable connection, for the TUI's chooser.
    public record Option(String id, String displayName, String protocol, String maskedKey,
                         @Nullable String defaultModel, String source) {
    }

    /// Lists every usable connection: panel accounts from the settings file,
    /// then the environment chain.
    public static List<Option> list(Path dataDir) {
        List<Option> out = new ArrayList<>();
        for (JsonObject account : readAccounts(dataDir)) {
            String vendorId = str(account, "vendorId");
            String baseUrl = str(account, "baseUrl");
            String apiKey = str(account, "apiKey");
            String label = str(account, "label");
            String model = str(account, "model");
            String kind = str(account, "kind");
            if ("offline".equals(kind)) {
                continue;
            }
            String endpoint = baseUrl != null && !baseUrl.isBlank() ? baseUrl
                    : defaultEndpoint(vendorId, dataDir);
            if (endpoint == null || endpoint.isBlank()) {
                continue;
            }
            String name = label != null && !label.isBlank() ? label
                    : vendorId != null ? vendorId : "account";
            out.add(new Option("account:" + vendorId + (label != null && !label.isBlank() ? "|" + label : ""),
                    name, protocolOf(vendorId), mask(apiKey),
                    model == null || model.isBlank() ? null : model, "panel"));
        }
        addEnvOption(out, "env:HDSL_RESCUE", "Rescue 环境变量", "HDSL_RESCUE");
        addEnvOption(out, "env:OPENAI", "OPENAI_*", "OPENAI");
        addEnvOption(out, "env:ANTHROPIC", "ANTHROPIC_*", "ANTHROPIC");
        addEnvOption(out, "env:DEEPSEEK", "DEEPSEEK_API_KEY", "DEEPSEEK");
        addEnvOption(out, "env:KIMI", "KIMI_API_KEY", "KIMI");
        return out;
    }

    /// Resolves a connection id to a live connection.
    public static @Nullable ModelConnection resolve(Path dataDir, String connectionId,
                                                    @Nullable String modelOverride) {
        if (connectionId.startsWith("account:")) {
            String key = connectionId.substring("account:".length());
            for (JsonObject account : readAccounts(dataDir)) {
                String vendorId = str(account, "vendorId");
                String label = str(account, "label");
                String accountKey = vendorId + (label != null && !label.isBlank() ? "|" + label : "");
                if (!accountKey.equals(key) || "offline".equals(str(account, "kind"))) {
                    continue;
                }
                String endpoint = str(account, "baseUrl");
                if (endpoint == null || endpoint.isBlank()) {
                    endpoint = defaultEndpoint(vendorId, dataDir);
                }
                String model = modelOverride != null && !modelOverride.isBlank()
                        ? modelOverride
                        : str(account, "model");
                if (endpoint == null || endpoint.isBlank() || model == null || model.isBlank()) {
                    return null;
                }
                return new ModelConnection(protocolOf(vendorId), endpoint,
                        str(account, "apiKey"), model);
            }
            return null;
        }
        if (connectionId.startsWith("env:")) {
            String prefix = connectionId.substring("env:".length());
            String base = System.getenv(prefix + "_BASE_URL");
            String key = System.getenv(prefix + "_API_KEY");
            String model = modelOverride != null && !modelOverride.isBlank()
                    ? modelOverride
                    : System.getenv(prefix + "_MODEL");
            String protocol = "anthropic".equalsIgnoreCase(System.getenv(prefix + "_PROTOCOL"))
                    ? "anthropic" : "openai";
            if (base == null || base.isBlank()) {
                return null;
            }
            return new ModelConnection(protocol, base, key,
                    model == null || model.isBlank() ? "default" : model);
        }
        return null;
    }

    /// The default connection id: the first usable one, or null.
    public static @Nullable String defaultConnectionId(Path dataDir) {
        List<Option> options = list(dataDir);
        return options.isEmpty() ? null : options.get(0).id();
    }

    // ------------------------------------------------------------- accounts file

    /// Reads the panel account records out of `<data>/hdsl/launcher-settings.json`.
    private static List<JsonObject> readAccounts(Path dataDir) {
        for (Path candidate : List.of(
                dataDir.resolve("hdsl").resolve("launcher-settings.json"),
                dataDir.resolve("launcher-settings.json"))) {
            if (!Files.isRegularFile(candidate)) {
                continue;
            }
            try {
                JsonElement root = JsonParser.parseString(
                        Files.readString(candidate, StandardCharsets.UTF_8));
                if (!root.isJsonObject()) {
                    continue;
                }
                JsonObject obj = root.getAsJsonObject();
                JsonArray accounts = obj.has("accounts") && obj.get("accounts").isJsonArray()
                        ? obj.getAsJsonArray("accounts") : null;
                if (accounts == null) {
                    continue;
                }
                List<JsonObject> out = new ArrayList<>();
                for (JsonElement el : accounts) {
                    if (el.isJsonObject()) {
                        out.add(el.getAsJsonObject());
                    }
                }
                return out;
            } catch (IOException | RuntimeException ignored) {
            }
        }
        return List.of();
    }

    /// A vendor's default endpoint, when the account record does not carry one.
    /// The standalone client ships a small known table for the common vendors;
    /// anything else needs an explicit baseUrl on the account record.
    private static @Nullable String defaultEndpoint(@Nullable String vendorId, Path dataDir) {
        if (vendorId == null) {
            return null;
        }
        return switch (vendorId.toLowerCase(java.util.Locale.ROOT)) {
            case "deepseek" -> "https://api.deepseek.com";
            case "openai" -> "https://api.openai.com/v1";
            case "anthropic" -> "https://api.anthropic.com";
            case "kimi", "moonshot", "moonshotai-cn" -> "https://api.moonshot.cn/v1";
            case "moonshotai" -> "https://api.moonshot.ai/v1";
            case "qwen", "alibaba" -> "https://dashscope.aliyuncs.com/compatible-mode/v1";
            case "zhipu", "z.ai" -> "https://api.z.ai/api/paas/v4";
            default -> null;
        };
    }

    private static String protocolOf(@Nullable String vendorId) {
        return vendorId != null && vendorId.toLowerCase(java.util.Locale.ROOT).contains("anthropic")
                ? ModelConnection.PROTOCOL_ANTHROPIC
                : ModelConnection.PROTOCOL_OPENAI;
    }

    private static void addEnvOption(List<Option> out, String id, String label, String prefix) {
        String key = System.getenv(prefix + "_API_KEY");
        String base = System.getenv(prefix + "_BASE_URL");
        if (base == null || base.isBlank()) {
            return;
        }
        String model = System.getenv(prefix + "_MODEL");
        String protocol = "anthropic".equalsIgnoreCase(System.getenv(prefix + "_PROTOCOL"))
                ? "anthropic" : "openai";
        out.add(new Option(id, label, protocol, mask(key),
                model == null || model.isBlank() ? null : model, "env"));
    }

    private static @Nullable String str(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : null;
    }

    private static String mask(@Nullable String key) {
        if (key == null || key.isBlank()) {
            return "(无)";
        }
        String k = key.trim();
        return k.length() <= 8 ? "••••" : k.substring(0, 4) + "••••" + k.substring(k.length() - 4);
    }
}
