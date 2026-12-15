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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PiNativeSettingsTest {

    private static BrandInstance instance(Path data) throws Exception {
        Path sdk = data.resolve("brands/pi-web/releases/2.202611.8/node_modules")
                .resolve(Brand.PI_SDK_PACKAGE);
        Files.createDirectories(sdk.resolve("dist/bundle"));
        Files.writeString(sdk.resolve("package.json"), "{\"version\":\"1.10.0\"}");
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

    @Test
    void reportsPiOwnedCredentialsAndCustomProviders(@TempDir Path data) throws Exception {
        BrandInstance instance = instance(data);
        Path agent = data.resolve("brands/pi-web/instances").resolve(instance.id())
                .resolve("home/.pi/agent");
        Files.createDirectories(agent);
        Files.writeString(agent.resolve("auth.json"),
                "{\"deepseek\":{\"type\":\"api_key\",\"key\":\"sk-test-123456\"}}",
                StandardCharsets.UTF_8);
        Files.writeString(agent.resolve("models.json"), """
                {"providers":{"my-gw":{"baseUrl":"https://gw.example.com/v1","api":"openai-completions","models":[{"id":"m1"}]}}}
                """, StandardCharsets.UTF_8);

        try (PiNativeManager manager = new PiNativeManager(data)) {
            JsonObject providers = manager.providers(instance.id());
            String text = providers.toString();
            assertTrue(text.contains("\"deepseek\""), text);
            assertTrue(text.contains("auth.json"), text);
            assertTrue(text.contains("my-gw"), text);
            assertTrue(text.contains("models.json"), text);
            assertTrue(text.contains("workspaceRoot"), text);
        }
    }

    @Test
    void deletesASessionFile(@TempDir Path data) throws Exception {
        BrandInstance instance = instance(data);
        Path session = data.resolve("brands/pi-web/instances").resolve(instance.id())
                .resolve("home/.pi/agent/sessions/--work--/a.jsonl");
        Files.createDirectories(session.getParent());
        Files.writeString(session, """
                {"type":"session","version":3,"id":"a","timestamp":"2026-01-01T00:00:00Z","cwd":"/work"}
                """, StandardCharsets.UTF_8);
        try (PiNativeManager manager = new PiNativeManager(data)) {
            JsonObject result = manager.deleteSession(instance.id(), session.toString());
            assertTrue(result.get("deleted").getAsBoolean());
            assertFalse(Files.exists(session));
        }
    }

    @Test
    void refusesWorkspacesOutsideTheInstance(@TempDir Path data) throws Exception {
        BrandInstance instance = instance(data);
        try (PiNativeManager manager = new PiNativeManager(data)) {
            PiNativeManagerTestSupport.assertRefused(() -> manager.setWorkspace(instance.id(), "../escape"));
            PiNativeManagerTestSupport.assertRefused(() -> manager.setWorkspace(instance.id(), "/etc"));
        }
    }

    @Test
    void refusesCustomProvidersWithAnUnsafeBaseUrl(@TempDir Path data) throws Exception {
        BrandInstance instance = instance(data);
        try (PiNativeManager manager = new PiNativeManager(data)) {
            JsonObject body = new JsonObject();
            body.addProperty("id", "my-gw");
            body.addProperty("baseUrl", "file:///etc/passwd");
            body.addProperty("model", "m1");
            PiNativeManagerTestSupport.assertRefused(() -> manager.addCustomProvider(instance.id(), body));
        }
    }
}
