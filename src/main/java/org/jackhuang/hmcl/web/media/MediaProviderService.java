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
package org.jackhuang.hmcl.web.media;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jackhuang.hmcl.dsh.DshAccount;
import org.jackhuang.hmcl.setting.LauncherSettings;
import org.jackhuang.hmcl.setting.MediaProviderKey;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jackhuang.hmcl.web.studio.StudioModelFeed;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/// Media services as the panel sees them: one row per service group, with the
/// language accounts and media providers that belong to it.
///
/// <p>Keys are resolved in this order:
/// <ol>
///   <li>a key saved explicitly for the media provider in panel settings;</li>
///   <li>the panel account that already carries the same vendor's key
///       (MiniMax / DashScope / Token Plan), so one key does not have to be
///       typed twice.</li>
/// </ol>
/// The second rule is what makes MiniMax appear once in the manager while both
/// its H3 image and Hailuo video providers stay callable.
@NotNullByDefault
public final class MediaProviderService {

    public record Resolved(String apiKey, @Nullable String baseUrl) {
    }

    private MediaProviderService() {
    }

    private static LauncherSettings settings() {
        return SettingsManager.settings();
    }

    // ------------------------------------------------------------------ list --

    /// The service groups for `GET /api/media/providers`.
    public static JsonArray services() {
        Map<String, List<DshAccount>> accountsByGroup = new LinkedHashMap<>();
        for (DshAccount account : settings().getAccounts()) {
            if (account.kind() == DshAccount.AccountKind.OFFLINE) continue;
            MediaCatalog.Group group = MediaCatalog.groupForVendor(account.vendorId());
            String groupId = group == null ? "vendor:" + account.vendorId() : group.id();
            accountsByGroup.computeIfAbsent(groupId, key -> new ArrayList<>()).add(account);
        }

        JsonArray out = new JsonArray();
        for (MediaCatalog.Group group : MediaCatalog.groups()) {
            JsonObject item = groupJson(group);
            List<DshAccount> accounts = accountsByGroup.remove(group.id());
            if (accounts != null) {
                item.add("llm", llmJson(accounts));
                JsonArray caps = item.getAsJsonArray("capabilities");
                boolean hasLlm = false;
                for (var cap : caps) {
                    if ("llm".equals(cap.getAsString())) hasLlm = true;
                }
                if (!hasLlm) caps.add("llm");
            }
            out.add(item);
        }
        for (var entry : accountsByGroup.entrySet()) {
            String vendor = entry.getKey().startsWith("vendor:")
                    ? entry.getKey().substring("vendor:".length()) : entry.getKey();
            JsonObject item = new JsonObject();
            item.addProperty("id", entry.getKey());
            item.addProperty("label", vendor);
            item.addProperty("demo", false);
            JsonArray caps = new JsonArray();
            caps.add("llm");
            item.add("capabilities", caps);
            item.add("llm", llmJson(entry.getValue()));
            item.add("media", new JsonArray());
            out.add(item);
        }

        if (!anyConfigured()) {
            out.add(demoGroup());
        }
        return out;
    }

    private static JsonObject groupJson(MediaCatalog.Group group) {
        JsonObject item = new JsonObject();
        item.addProperty("id", group.id());
        item.addProperty("label", group.label());
        item.addProperty("demo", false);
        JsonArray caps = new JsonArray();
        for (String cap : capabilities(group)) caps.add(cap);
        item.add("capabilities", caps);
        item.add("llm", new JsonArray());
        JsonArray media = new JsonArray();
        for (MediaCatalog.Provider provider : group.providers()) {
            media.add(providerJson(provider));
        }
        item.add("media", media);
        return item;
    }

    private static List<String> capabilities(MediaCatalog.Group group) {
        List<String> out = new ArrayList<>();
        for (MediaCatalog.Provider provider : group.providers()) {
            boolean image = false;
            boolean video = false;
            boolean audio = false;
            for (String cap : provider.capabilities()) {
                if (cap.endsWith("2I") || cap.equals("INPAINT") || cap.equals("UPSCALE")) image = true;
                if (cap.endsWith("2V")) video = true;
                if (cap.equals("TTS") || cap.equals("MUSIC") || cap.equals("SFX")) audio = true;
            }
            for (MediaCatalog.Model model : provider.models()) {
                switch (model.kind()) {
                    case "image" -> image = true;
                    case "video" -> video = true;
                    case "audio" -> audio = true;
                    default -> { }
                }
            }
            if (image && !out.contains("image")) out.add("image");
            if (video && !out.contains("video")) out.add("video");
            if (audio && !out.contains("audio")) out.add("audio");
        }
        return out;
    }

    private static JsonObject providerJson(MediaCatalog.Provider provider) {
        JsonObject item = new JsonObject();
        item.addProperty("id", provider.id());
        item.addProperty("label", provider.label());
        JsonArray caps = new JsonArray();
        for (String cap : provider.capabilities()) caps.add(cap);
        item.add("capabilities", caps);

        JsonArray keys = new JsonArray();
        Binding binding = bindingFor(provider.id());
        boolean explicitFound = false;
        for (MediaProviderKey key : settings().getMediaProviderKeys()) {
            if (!provider.id().equals(key.provider())) continue;
            explicitFound = true;
            keys.add(keyJson(provider.id(), key.apiKey(), key.baseUrl(),
                    key.label() == null ? "用户密钥" : key.label(), "panel", true));
        }
        if (!explicitFound && binding != null) {
            JsonObject key = keyJson(provider.id(), binding.resolved().apiKey(), binding.resolved().baseUrl(),
                    binding.account().label() == null ? binding.account().vendorId() : binding.account().label(),
                    "account", false);
            key.addProperty("accountId", binding.account().key());
            keys.add(key);
        }
        item.add("keys", keys);
        item.addProperty("configured", keys.size() > 0);

        JsonArray candidates = new JsonArray();
        for (DshAccount account : candidatesFor(provider.id())) {
            JsonObject row = new JsonObject();
            row.addProperty("id", account.key());
            row.addProperty("label", account.label() == null ? account.vendorId() : account.label());
            row.addProperty("vendor", account.vendorId());
            row.addProperty("maskedKey", mask(account.apiKey()));
            candidates.add(row);
        }
        item.add("bindableAccounts", candidates);
        if (binding != null && !explicitFound) {
            item.addProperty("boundAccountId", binding.account().key());
            item.addProperty("boundAccountLabel", binding.account().label() == null
                    ? binding.account().vendorId() : binding.account().label());
            item.addProperty("bindingSource", binding.explicit() ? "explicit" : "auto");
        } else {
            item.add("boundAccountId", null);
            item.add("boundAccountLabel", null);
            item.addProperty("bindingSource", explicitFound ? "panel" : "none");
        }

        JsonArray models = new JsonArray();
        for (MediaCatalog.Model model : provider.models()) {
            JsonObject row = new JsonObject();
            row.addProperty("id", model.id());
            row.addProperty("kind", model.kind());
            row.addProperty("version", model.version());
            row.addProperty("unitCents", model.unitCents());
            row.addProperty("unit", model.unit());
            row.addProperty("source", "static");
            models.add(row);
        }
        item.add("models", models);
        return item;
    }

    public record Binding(DshAccount account, Resolved resolved, boolean explicit) {
    }

    /// Binds a media provider to one panel account (`null` clears back to auto).
    public static void bindAccount(String provider, @Nullable String accountKey) {
        if (!knownProvider(provider)) {
            throw new IllegalArgumentException("unknown media provider: " + provider);
        }
        if (accountKey == null || accountKey.isBlank()) {
            settings().getMediaProviderBindings().remove(provider);
        } else {
            DshAccount found = findAccount(accountKey.trim());
            if (found == null || found.apiKey() == null || found.apiKey().isBlank()) {
                throw new IllegalArgumentException("no usable panel account: " + accountKey);
            }
            settings().getMediaProviderBindings().put(provider, found.key());
        }
        SettingsManager.save();
    }

    private static boolean knownProvider(String id) {
        for (MediaCatalog.Group group : MediaCatalog.groups()) {
            for (MediaCatalog.Provider provider : group.providers()) {
                if (provider.id().equals(id)) return true;
            }
        }
        return false;
    }

    private static @Nullable DshAccount findAccount(String key) {
        for (DshAccount account : settings().getAccounts()) {
            if (account.kind() != DshAccount.AccountKind.OFFLINE && key.equals(account.key())) {
                return account;
            }
        }
        return null;
    }

    /// Accounts eligible to back one media provider, in display order. `wan`
    /// accepts any account (its `wan-sk.` AccessKey is often added as a custom
    /// vendor), while vendor-specific providers list their own vendor's accounts.
    public static List<DshAccount> candidatesFor(String providerId) {
        List<DshAccount> out = new ArrayList<>();
        for (DshAccount account : settings().getAccounts()) {
            if (account.kind() == DshAccount.AccountKind.OFFLINE) continue;
            String key = account.apiKey();
            if (key == null || key.isBlank()) continue;
            String base = account.baseUrl() == null ? "" : account.baseUrl();
            boolean wanKey = key.startsWith("wan-sk.");
            boolean ok = switch (providerId) {
                case "wan" -> true;
                case "bailian", "qianwen-paid" -> !wanKey && isDashscope(account.vendorId(), base);
                case "qianwen" -> !wanKey && (isTokenPlan(account.vendorId(), base)
                        || isDashscope(account.vendorId(), base));
                case "minimax-image" -> isMinimax(account.vendorId(), base);
                case "minimax" -> isMinimax(account.vendorId(), base)
                        && !(account.vendorId() != null
                        && account.vendorId().toLowerCase(Locale.ROOT).contains("coding-plan"));
                default -> false;
            };
            if (ok) out.add(account);
        }
        return out;
    }

    /// The account backing one provider right now: explicit binding first,
    /// otherwise the first candidate (deterministic, never last-write-wins).
    public static @Nullable Binding bindingFor(String providerId) {
        String boundKey = settings().getMediaProviderBindings().get(providerId);
        if (boundKey != null) {
            DshAccount account = findAccount(boundKey);
            if (account != null && account.apiKey() != null && !account.apiKey().isBlank()) {
                return new Binding(account, resolvedFor(providerId, account), true);
            }
        }
        List<DshAccount> candidates = candidatesFor(providerId);
        if (candidates.isEmpty()) return null;
        DshAccount account = candidates.get(0);
        return new Binding(account, resolvedFor(providerId, account), false);
    }

    private static Resolved resolvedFor(String providerId, DshAccount account) {
        String base = account.baseUrl();
        return switch (providerId) {
            case "qianwen" -> new Resolved(account.apiKey(),
                    hostOf(base, "https://token-plan.cn-beijing.maas.aliyuncs.com"));
            case "bailian" -> new Resolved(account.apiKey(),
                    hostOf(base, "https://dashscope.aliyuncs.com"));
            case "qianwen-paid" -> new Resolved(account.apiKey(),
                    "https://cn-beijing.maas.qianwenaiapi.com");
            case "wan" -> new Resolved(account.apiKey(),
                    hostOf(base, "https://dashscope.aliyuncs.com"));
            case "minimax-image", "minimax" -> new Resolved(account.apiKey(),
                    hostOf(base, "https://api.minimax.cn"));
            default -> new Resolved(account.apiKey(), blankToNull(base));
        };
    }

    private static JsonObject keyJson(String provider, String apiKey, @Nullable String baseUrl,
                                      String label, String source, boolean removable) {
        JsonObject key = new JsonObject();
        key.addProperty("id", keyId(provider, apiKey));
        key.addProperty("label", label);
        key.addProperty("keyTail", tail(apiKey));
        if (baseUrl != null) key.addProperty("baseUrl", baseUrl);
        key.addProperty("source", source);
        key.addProperty("removable", removable);
        return key;
    }

    private static JsonArray llmJson(List<DshAccount> accounts) {
        JsonArray out = new JsonArray();
        for (DshAccount account : accounts) {
            JsonObject item = new JsonObject();
            item.addProperty("id", account.key());
            item.addProperty("vendor", account.vendorId());
            item.addProperty("label", account.label() == null ? account.vendorId() : account.label());
            item.addProperty("baseUrl", account.baseUrl());
            item.addProperty("model", account.model());
            item.addProperty("maskedKey", mask(account.apiKey()));
            item.add("models", StudioModelFeed.models(account));
            out.add(item);
        }
        return out;
    }

    private static boolean anyConfigured() {
        for (MediaProviderKey key : settings().getMediaProviderKeys()) {
            if (key.apiKey() != null && !key.apiKey().isBlank()) return true;
        }
        return !inherited().isEmpty();
    }

    /// The demo provider is a real Studio provider with no key. It is offered
    /// only while nothing else is configured, so it cannot sit above real keys.
    private static JsonObject demoGroup() {
        JsonObject group = new JsonObject();
        group.addProperty("id", "placeholder");
        group.addProperty("label", "内置演示");
        group.addProperty("demo", true);
        JsonArray caps = new JsonArray();
        caps.add("image");
        caps.add("video");
        caps.add("audio");
        group.add("capabilities", caps);
        group.add("llm", new JsonArray());

        JsonObject provider = new JsonObject();
        provider.addProperty("id", "placeholder");
        provider.addProperty("label", "内置演示");
        JsonArray providerCaps = new JsonArray();
        providerCaps.add("T2I");
        providerCaps.add("T2V");
        providerCaps.add("TTS");
        provider.add("capabilities", providerCaps);
        provider.add("keys", new JsonArray());
        provider.addProperty("configured", true);
        JsonArray models = new JsonArray();
        models.add(demoModel("placeholder-1", "image", 10, "image"));
        models.add(demoModel("placeholder-inpaint", "image", 10, "image"));
        models.add(demoModel("placeholder-video", "video", 10, "second"));
        models.add(demoModel("placeholder-flf", "video", 10, "second"));
        models.add(demoModel("placeholder-tts", "audio", 1, "second"));
        provider.add("models", models);
        JsonArray media = new JsonArray();
        media.add(provider);
        group.add("media", media);
        return group;
    }

    private static JsonObject demoModel(String id, String kind, long cents, String unit) {
        JsonObject model = new JsonObject();
        model.addProperty("id", id);
        model.addProperty("kind", kind);
        model.addProperty("version", "1");
        model.addProperty("unitCents", cents);
        model.addProperty("unit", unit);
        model.addProperty("source", "static");
        return model;
    }

    // ------------------------------------------------------------------ keys --

    /// Saves a key for a provider. Saving the same key again updates its label
    /// and base URL instead of adding a duplicate row.
    public static void addKey(String provider, String apiKey, @Nullable String baseUrl,
                              @Nullable String label) {
        String key = apiKey == null ? "" : apiKey.trim();
        if (key.isEmpty()) {
            throw new IllegalArgumentException("apiKey is required");
        }
        String providerId = provider.trim();
        for (MediaProviderKey existing : settings().getMediaProviderKeys()) {
            if (existing.provider().equals(providerId) && existing.apiKey().equals(key)) {
                settings().getMediaProviderKeys().remove(existing);
                break;
            }
        }
        settings().getMediaProviderKeys().add(new MediaProviderKey(providerId, key,
                baseUrl == null || baseUrl.isBlank() ? null : baseUrl.trim(),
                label == null || label.isBlank() ? null : label.trim(),
                System.currentTimeMillis()));
        SettingsManager.save();
    }

    /// Deletes one explicit key. Synthetic keys inherited from an account are
    /// not stored here and cannot be deleted from this surface.
    public static boolean removeKey(String provider, String id) {
        List<MediaProviderKey> keys = settings().getMediaProviderKeys();
        for (MediaProviderKey key : keys) {
            if (key.provider().equals(provider) && keyId(provider, key.apiKey()).equals(id)) {
                keys.remove(key);
                SettingsManager.save();
                return true;
            }
        }
        return false;
    }

    /// Merges keys pushed by a Studio instance (its pre-panel `provider_key`
    /// table) without overwriting anything already saved in the panel.
    public static int importKeys(List<MediaProviderKey> incoming) {
        int added = 0;
        for (MediaProviderKey candidate : incoming) {
            if (candidate.provider() == null || candidate.apiKey() == null
                    || candidate.apiKey().isBlank()) {
                continue;
            }
            boolean exists = settings().getMediaProviderKeys().stream().anyMatch(key ->
                    key.provider().equals(candidate.provider())
                            && key.apiKey().equals(candidate.apiKey()));
            if (exists) continue;
            settings().getMediaProviderKeys().add(candidate);
            added++;
        }
        if (added > 0) {
            SettingsManager.save();
        }
        return added;
    }

    // -------------------------------------------------------------- resolution --

    /// The first usable key per provider: explicit keys win over inherited
    /// account keys. Used by the Studio handoff and the internal feed.
    public static Map<String, Resolved> resolved() {
        Map<String, Resolved> inherited = inherited();
        Map<String, Resolved> out = new LinkedHashMap<>();
        Map<String, MediaProviderKey> explicit = new LinkedHashMap<>();
        for (MediaProviderKey key : settings().getMediaProviderKeys()) {
            if (key.apiKey() == null || key.apiKey().isBlank()) continue;
            explicit.putIfAbsent(key.provider(), key);
        }
        for (var entry : explicit.entrySet()) {
            out.put(entry.getKey(), new Resolved(entry.getValue().apiKey(),
                    blankToNull(entry.getValue().baseUrl())));
        }
        for (var entry : inherited.entrySet()) {
            out.putIfAbsent(entry.getKey(), entry.getValue());
        }
        return out;
    }

    /// Keys inferred from panel accounts (honouring explicit bindings). Mirrors
    /// the mapping Studio uses at startup, so one account key reaches both
    /// sides without a second copy.
    public static Map<String, Resolved> inherited() {
        Map<String, Resolved> out = new LinkedHashMap<>();
        for (MediaCatalog.Group group : MediaCatalog.groups()) {
            for (MediaCatalog.Provider provider : group.providers()) {
                Binding binding = bindingFor(provider.id());
                if (binding != null) {
                    out.put(provider.id(), binding.resolved());
                }
            }
        }
        return out;
    }

    /// The providers as Studio's launch handoff wants them.
    public static JsonArray handoffJson() {
        JsonArray out = new JsonArray();
        for (var entry : resolved().entrySet()) {
            JsonObject item = new JsonObject();
            item.addProperty("id", entry.getKey());
            item.addProperty("apiKey", entry.getValue().apiKey());
            if (entry.getValue().baseUrl() != null) {
                item.addProperty("baseUrl", entry.getValue().baseUrl());
            }
            out.add(item);
        }
        return out;
    }

    // ---------------------------------------------------------------- helpers --

    private static boolean isTokenPlan(@Nullable String vendor, String base) {
        String v = vendor == null ? "" : vendor.toLowerCase(Locale.ROOT);
        return v.contains("token-plan") || base.contains("token-plan.");
    }

    private static boolean isDashscope(@Nullable String vendor, String base) {
        String v = vendor == null ? "" : vendor.toLowerCase(Locale.ROOT);
        return v.startsWith("dashscope") || base.contains("dashscope.aliyuncs.com");
    }

    private static boolean isMinimax(@Nullable String vendor, String base) {
        String v = vendor == null ? "" : vendor.toLowerCase(Locale.ROOT);
        return v.startsWith("minimax") || base.contains("api.minimax.cn")
                || base.contains("api.minimax.chat");
    }

    private static String hostOf(@Nullable String baseUrl, String fallback) {
        if (baseUrl == null || baseUrl.isBlank()) return fallback;
        try {
            var uri = java.net.URI.create(baseUrl);
            return uri.getScheme() + "://" + uri.getAuthority();
        } catch (Exception e) {
            return fallback;
        }
    }

    private static @Nullable String blankToNull(@Nullable String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String keyId(String provider, String apiKey) {
        return provider + ":" + tail(apiKey);
    }

    private static String tail(String apiKey) {
        String key = apiKey == null ? "" : apiKey;
        return key.length() <= 4 ? key : key.substring(key.length() - 4);
    }

    private static @Nullable String mask(@Nullable String apiKey) {
        if (apiKey == null || apiKey.isBlank()) return null;
        String key = apiKey.trim();
        return key.substring(0, Math.min(6, key.length())) + "…" + tail(key);
    }
}
