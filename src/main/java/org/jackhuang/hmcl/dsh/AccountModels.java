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
package org.jackhuang.hmcl.dsh;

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
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// The model ids an account's endpoint listed, kept beside the account records.
///
/// An account itself holds one **default** model; the list is the whole
/// catalogue the endpoint answered with, and it is what a brand injection uses
/// to make every one of those models visible inside the instance. Pulling is an
/// explicit action, so this file only ever holds what somebody asked for.
///
/// Kept in its own file rather than in `launcher-settings.json`: it is a cache
/// of a remote answer, not a setting, and it can be cleared or rewritten without
/// touching the hand-edited settings document.
@NotNullByDefault
public final class AccountModels {

    /// Upper bound on one account's list. A hostile or broken endpoint could
    /// otherwise make every launch's environment unbounded.
    private static final int MAX = 1000;

    private static volatile Path file = DshPaths.ROOT.resolve("accounts-models.json");

    private AccountModels() {
    }

    /// Points the store at another file. Tests use it; production binds once.
    ///
    /// @param path the JSON file
    public static void bind(Path path) {
        file = path;
    }

    /// The stored model ids for an account, in the order the endpoint listed them.
    ///
    /// @param accountKey the account key (`vendorId` or `vendorId|label`)
    /// @return the ids, or an empty list
    public static List<String> list(@Nullable String accountKey) {
        if (accountKey == null || accountKey.isBlank()) {
            return List.of();
        }
        synchronized (AccountModels.class) {
            JsonObject root = read();
            JsonElement entry = root.get(accountKey);
            if (entry == null || !entry.isJsonArray()) {
                return List.of();
            }
            List<String> models = new ArrayList<>();
            for (JsonElement model : entry.getAsJsonArray()) {
                if (model.isJsonPrimitive() && !model.getAsString().isBlank()) {
                    models.add(model.getAsString());
                }
            }
            return List.copyOf(models);
        }
    }

    /// Replaces an account's list. An empty list is a real answer and clears it.
    ///
    /// @param accountKey the account key
    /// @param models     the ids the endpoint answered with
    public static void remember(String accountKey, List<String> models) {
        if (accountKey == null || accountKey.isBlank()) {
            return;
        }
        synchronized (AccountModels.class) {
            JsonObject root = read();
            JsonArray array = new JsonArray();
            models.stream().filter(id -> id != null && !id.isBlank()).distinct().limit(MAX)
                    .forEach(array::add);
            root.add(accountKey, array);
            write(root);
        }
    }

    /// Drops an account's list when the account is deleted.
    ///
    /// @param accountKey the account key
    public static void forget(String accountKey) {
        if (accountKey == null || accountKey.isBlank()) {
            return;
        }
        synchronized (AccountModels.class) {
            JsonObject root = read();
            if (root.remove(accountKey) != null) {
                write(root);
            }
        }
    }

    private static JsonObject read() {
        Path path = file;
        if (!Files.isRegularFile(path)) {
            return new JsonObject();
        }
        try {
            String text = Files.readString(path, StandardCharsets.UTF_8);
            JsonElement parsed = JsonParser.parseString(text);
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : new JsonObject();
        } catch (IOException | RuntimeException e) {
            LOG.warning("Could not read " + path + "; model lists are empty until it is rewritten", e);
            return new JsonObject();
        }
    }

    private static void write(JsonObject root) {
        Path path = file;
        try {
            Files.createDirectories(path.getParent());
            Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            Files.writeString(tmp, root.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            LOG.warning("Could not write " + path, e);
        }
    }
}
