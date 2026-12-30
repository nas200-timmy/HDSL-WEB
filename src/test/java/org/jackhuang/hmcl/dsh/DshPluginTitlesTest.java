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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class DshPluginTitlesTest {

    private static Path localeFile(Path pkg, String name, String body) throws Exception {
        Path dir = pkg.resolve("locale");
        Files.createDirectories(dir);
        Path file = dir.resolve(name);
        Files.writeString(file, body);
        return file;
    }

    @Test
    void readsPlainAndTranslatedTitlesWithLanguageFallback(@TempDir Path pkg) throws Exception {
        localeFile(pkg, "zh.json", "{\"meta\":{\"title\":\"界面主题\"}}");
        localeFile(pkg, "en.json", "{\"meta\":{\"title\":\"UI Theme\"}}");

        assertEquals("界面主题", DshPluginTitles.titleOf(pkg, Locale.forLanguageTag("zh-CN")));
        assertEquals("界面主题", DshPluginTitles.titleOf(pkg, Locale.CHINESE));
        assertEquals("UI Theme", DshPluginTitles.titleOf(pkg, Locale.forLanguageTag("en-US")));
        assertEquals("UI Theme", DshPluginTitles.titleOf(pkg, Locale.forLanguageTag("fr-FR")),
                "an unshipped language falls back to en.json");
        assertEquals("界面主题", DshPluginTitles.titleOf(pkg, Locale.CHINESE),
                "zh-cn.json absent still falls back to zh.json");
    }

    @Test
    void prefersFullLanguageTagAndSupportsTranslatedTitleMap(@TempDir Path pkg) throws Exception {
        localeFile(pkg, "zh-cn.json", "{\"meta\":{\"title\":\"简体中文名\"}}");
        localeFile(pkg, "zh.json", "{\"meta\":{\"title\":\"通用中文名\"}}");
        localeFile(pkg, "en.json", "{\"meta\":{\"title\":{\"fr\":\"Nom FR\",\"en\":\"Name EN\"}}}");

        assertEquals("简体中文名", DshPluginTitles.titleOf(pkg, Locale.forLanguageTag("zh-CN")));
        assertEquals("Nom FR", DshPluginTitles.titleOf(pkg, Locale.FRANCE),
                "a per-language title map inside en.json is still indexed by key");
        assertEquals("Name EN", DshPluginTitles.titleOf(pkg, Locale.forLanguageTag("de-DE")));
    }

    @Test
    void fallsBackAcrossFilesForMapTranslations(@TempDir Path pkg) throws Exception {
        localeFile(pkg, "zh.json", "{\"meta\":{\"title\":{\"en\":\"Mapped EN\"}}}");
        assertEquals("Mapped EN", DshPluginTitles.titleOf(pkg, Locale.CHINESE),
                "when the file's own language key is absent the map's en key is used");
    }

    @Test
    void missingOrMalformedLocaleAnswersNull(@TempDir Path pkg) throws Exception {
        assertNull(DshPluginTitles.titleOf(pkg, Locale.CHINESE));
        localeFile(pkg, "zh.json", "not json");
        assertNull(DshPluginTitles.titleOf(pkg, Locale.CHINESE));
        localeFile(pkg, "zh.json", "{\"meta\":{\"title\":\"\"}}");
        assertNull(DshPluginTitles.titleOf(pkg, Locale.CHINESE));
        localeFile(pkg, "zh.json", "{\"title\":\"缺少 meta 包装\"}");
        assertNull(DshPluginTitles.titleOf(pkg, Locale.CHINESE));
    }
}
