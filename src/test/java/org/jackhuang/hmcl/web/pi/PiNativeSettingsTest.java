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
package org.jackhuang.hmcl.web.pi;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jackhuang.hmcl.web.brand.Brand;
import org.jackhuang.hmcl.web.brand.BrandInstance;
import org.jackhuang.hmcl.web.brand.BrandInstanceManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PiNativeSettingsTest {

    private static BrandInstance instance(Path data) throws Exception {
        Path sdk = data.resolve("brands/pi-web/releases/2.202611.8/node_modules")
                .resolve(Brand.PI_SDK_PACKAGE);
        Files.createDirectories(sdk.resolve("dist/bundle"));
        Files.writeString(sdk.resolve("package.json"), "{\"version\":\"1.4.0\"}");
        Files.writeString(sdk.resolve("dist/bundle/cli.js"), "");
        return new BrandInstanceManager(Brand.PI_WEB,
                data.resolve("brands/pi-web/instances")).create("settings test", "2.202611.8");
    }

    @Test
    void writesTheDefaultModelWithoutLosingOtherSettings(@TempDir Path data) throws Exception {
        BrandInstance instance = instance(data);
        Path settings = data.resolve("brands/pi-web/instances").resolve(instance.id())
                .resolve("home/.pi/agent/settings.json");
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, "{\"theme\":\"dark\"}", StandardCharsets.UTF_8);

        try (PiNativeManager manager = new PiNativeManager(data)) {
            manager.setDefaultModel(instance.id(), "hdsl", "qwen3.8-max");
        }

        JsonObject written = JsonParser.parseString(Files.readString(settings))
                .getAsJsonObject();
        assertEquals("hdsl", written.get("defaultProvider").getAsString());
        assertEquals("qwen3.8-max", written.get("defaultModel").getAsString());
        assertEquals("dark", written.get("theme").getAsString());
    }

    @Test
    void listsNoSessionsBeforeTheFirstPrompt(@TempDir Path data) throws Exception {
        BrandInstance instance = instance(data);
        try (PiNativeManager manager = new PiNativeManager(data)) {
            assertEquals(0, manager.sessions(instance.id()).size());
        }
    }
}
