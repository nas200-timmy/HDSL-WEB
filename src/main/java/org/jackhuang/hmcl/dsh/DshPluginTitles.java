/*
 * HDSL
 * Copyright (C) 2026  HDSL contributors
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

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// The display title a plugin publishes in its own `locale/<language>.json`.
///
/// Harness packages carry a `meta` object in each locale file — `meta.title` either a string
/// or a map of language code to string. Missing locales fall back to `en.json`, and anything
/// unreadable answers `null` so the caller can fall back to the package name.
@NotNullByDefault
public final class DshPluginTitles {

    private static final String FALLBACK = "en";
    private static final long MAX_LOCALE_BYTES = 256 * 1024;
    private static final int MAX_TITLE_CHARS = 200;

    private DshPluginTitles() {
    }

    /// Returns the title for the default locale, or `null` when none is declared.
    public static @Nullable String titleOf(Path packageDirectory) {
        return titleOf(packageDirectory, Locale.getDefault());
    }

    /// Returns the title for `locale`: tries its full tag (`zh-cn`), its language (`zh`),
    /// and finally `en`.
    ///
    /// @param packageDirectory the package's root directory
    /// @param locale           the preferred locale, or `null` to use the default
    /// @return the localized title, or `null`
    public static @Nullable String titleOf(Path packageDirectory, @Nullable Locale locale) {
        Locale wanted = locale != null ? locale : Locale.getDefault();
        Path localeDir = packageDirectory.resolve("locale");

        String language = wanted.getLanguage().toLowerCase(Locale.ROOT);
        java.util.Set<String> candidates = new java.util.LinkedHashSet<>();
        String full = wanted.toLanguageTag().toLowerCase(Locale.ROOT);
        if (!full.isEmpty() && !"und".equals(full)) {
            candidates.add(full);
        }
        if (!language.isEmpty()) {
            candidates.add(language);
        }
        candidates.add(FALLBACK);

        String lookupLang = language.isEmpty() ? FALLBACK : language;
        for (String candidate : candidates) {
            String title = titleIn(localeDir.resolve(candidate + ".json"), lookupLang);
            if (title != null) {
                return title;
            }
        }
        return null;
    }

    private static @Nullable String titleIn(Path file, String language) {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            if (Files.size(file) > MAX_LOCALE_BYTES) {
                LOG.warning("Plugin locale file is larger than 256 KiB, skipping: " + file);
                return null;
            }
            JsonElement parsed = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
            if (!parsed.isJsonObject()) {
                return null;
            }
            JsonElement meta = parsed.getAsJsonObject().get("meta");
            if (meta == null || !meta.isJsonObject()) {
                return null;
            }
            String title = textOf(meta.getAsJsonObject().get("title"), language);
            if (title != null && title.length() > MAX_TITLE_CHARS) {
                title = title.substring(0, MAX_TITLE_CHARS).trim();
            }
            return title == null || title.isEmpty() ? null : title;
        } catch (IOException | RuntimeException e) {
            LOG.warning("Could not read the title of " + file + ": " + e.getMessage());
            return null;
        }
    }

    private static @Nullable String textOf(@Nullable JsonElement value, String language) {
        if (value == null || value.isJsonNull()) {
            return null;
        }
        if (value.isJsonObject()) {
            JsonObject translations = value.getAsJsonObject();
            JsonElement localized = translations.get(language);
            if (localized == null) {
                String shortLang = language.split("-", 2)[0];
                localized = translations.get(shortLang);
            }
            return textOf(localized == null ? translations.get(FALLBACK) : localized, language);
        }
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            return null;
        }
        String text = value.getAsString().trim();
        return text.isEmpty() ? null : text;
    }
}
