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
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/// The panel's static catalogue of media providers, in service groups.
///
/// <p>The real generation code lives in Studio; this file only supplies the
/// display side (what the manager lists, what a service can do, and the fallback
/// model rows). Keys and configured state come from settings, never from here.
/// Keeping the catalogue in one resource means the panel API works even when the
/// Studio instance is stopped.
@NotNullByDefault
public final class MediaCatalog {

    public record Model(String id, String kind, String version, long unitCents, String unit) {
    }

    public record Provider(String id, String label, List<String> capabilities, List<Model> models) {
    }

    public record Group(String id, String label, List<String> vendors, List<Provider> providers) {
    }

    private static volatile @Nullable List<Group> cached;

    private MediaCatalog() {
    }

    public static List<Group> groups() {
        List<Group> current = cached;
        if (current == null) {
            current = load();
            cached = current;
        }
        return current;
    }

    private static List<Group> load() {
        try (InputStream in = MediaCatalog.class.getResourceAsStream("/media/media-catalog.json")) {
            if (in == null) {
                return List.of();
            }
            JsonObject root = JsonParser.parseString(
                    new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            JsonArray groups = root.has("groups") ? root.getAsJsonArray("groups") : new JsonArray();
            List<Group> out = new ArrayList<>();
            for (var element : groups) {
                JsonObject item = element.getAsJsonObject();
                List<String> vendors = new ArrayList<>();
                if (item.has("vendors")) {
                    for (var vendor : item.getAsJsonArray("vendors")) vendors.add(vendor.getAsString());
                }
                List<Provider> providers = new ArrayList<>();
                if (item.has("providers")) {
                    for (var providerElement : item.getAsJsonArray("providers")) {
                        JsonObject provider = providerElement.getAsJsonObject();
                        List<String> caps = new ArrayList<>();
                        if (provider.has("capabilities")) {
                            for (var cap : provider.getAsJsonArray("capabilities")) {
                                caps.add(cap.getAsString());
                            }
                        }
                        List<Model> models = new ArrayList<>();
                        if (provider.has("models")) {
                            for (var modelElement : provider.getAsJsonArray("models")) {
                                JsonObject model = modelElement.getAsJsonObject();
                                models.add(new Model(
                                        model.get("id").getAsString(),
                                        model.has("kind") ? model.get("kind").getAsString() : "unknown",
                                        model.has("version") ? model.get("version").getAsString() : "1",
                                        model.has("unitCents") ? model.get("unitCents").getAsLong() : 0,
                                        model.has("unit") ? model.get("unit").getAsString() : "image"));
                            }
                        }
                        providers.add(new Provider(provider.get("id").getAsString(),
                                provider.get("label").getAsString(), List.copyOf(caps),
                                List.copyOf(models)));
                    }
                }
                out.add(new Group(item.get("id").getAsString(), item.get("label").getAsString(),
                        List.copyOf(vendors), List.copyOf(providers)));
            }
            return List.copyOf(out);
        } catch (Exception e) {
            return List.of();
        }
    }

    /// The group an account's vendor belongs to, by id prefix (`minimax-cn` →
    /// `minimax`). Custom vendors are matched the same way, so an account added
    /// by hand still lands next to its media providers when the prefix fits.
    public static @Nullable Group groupForVendor(@Nullable String vendorId) {
        if (vendorId == null || vendorId.isBlank()) {
            return null;
        }
        String vendor = vendorId.toLowerCase(java.util.Locale.ROOT);
        for (Group group : groups()) {
            for (String token : group.vendors()) {
                if (vendor.startsWith(token.toLowerCase(java.util.Locale.ROOT))) {
                    return group;
                }
            }
        }
        return null;
    }
}
