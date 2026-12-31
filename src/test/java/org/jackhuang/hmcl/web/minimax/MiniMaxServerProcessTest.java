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
package org.jackhuang.hmcl.web.minimax;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MiniMaxServerProcessTest {

    @Test
    void regionNormalizationIsStrict() {
        assertEquals("global", MiniMaxAppServerManager.normalizeRegion("global"));
        assertEquals("global", MiniMaxAppServerManager.normalizeRegion("GLOBAL"));
        assertEquals("cn", MiniMaxAppServerManager.normalizeRegion("cn"));
        assertEquals("cn", MiniMaxAppServerManager.normalizeRegion("other"));
        assertEquals("cn", MiniMaxAppServerManager.normalizeRegion(null));
    }

    @Test
    void decodesStringAndBase64Payloads() {
        assertEquals("你好", new String(MiniMaxServerProcess.decodePayload(
                JsonParser.parseString("\"你好\"")), StandardCharsets.UTF_8));
        String b64 = Base64.getEncoder().encodeToString("hello".getBytes(StandardCharsets.UTF_8));
        assertEquals("hello", new String(MiniMaxServerProcess.decodePayload(
                JsonParser.parseString("{\"encoding\":\"base64\",\"data\":\"" + b64 + "\"}")),
                StandardCharsets.UTF_8));
        assertEquals(0, MiniMaxServerProcess.decodePayload(null).length);
        assertEquals(0, MiniMaxServerProcess.decodePayload(
                JsonParser.parseString("{\"encoding\":\"base64\"}")).length);
    }

    @Test
    void liveStdioSmokeAgainstInstalledPackage(@TempDir Path tempDir) throws Exception {
        if (!"1".equals(System.getenv("MINIMAX_LIVE_SMOKE"))) {
            return;
        }
        String pkgOverride = System.getenv("MINIMAX_LIVE_PACKAGE_DIR");
        Path packageDir = Path.of(pkgOverride != null && !pkgOverride.isBlank()
                ? pkgOverride : "/data/brands/minimax/releases/0.8.9");
        if (!Files.isRegularFile(packageDir.resolve("node_modules/@minimax-ai/code/cli.js"))) {
            return;
        }
        Path home = tempDir.resolve("home");
        Path workspace = tempDir.resolve("workspace");
        Files.createDirectories(home);
        Files.createDirectories(workspace);
        Privileges.prepareAgentDirectory(home, Privileges.AGENT_SHARED_DIRECTORY);
        Privileges.prepareAgentDirectory(workspace, Privileges.AGENT_SHARED_DIRECTORY);

        MiniMaxServerProcess server = MiniMaxServerProcess.launch("smoke-test", packageDir, home, workspace, "cn");
        try {
            assertTrue(server.isRunning());
            JsonObject accountReply = server.callRpc("account/read", null, 15_000);
            assertNotNull(accountReply.getAsJsonObject("result"));

            MiniMaxServerProcess.HttpExchange modelsExchange = server.openRequest(
                    "GET", "/minimax-desktop/api/v1/models/list", Map.of("Accept", "application/json"), null);
            MiniMaxServerProcess.HttpHead modelsHead;
            ByteArrayOutputStream modelsBody = new ByteArrayOutputStream();
            try (modelsExchange) {
                modelsHead = modelsExchange.awaitHead(15_000);
                assertEquals(200, modelsHead.status());
                byte[] chunk;
                while ((chunk = modelsExchange.nextChunk(15_000)) != null) {
                    modelsBody.write(chunk, 0, chunk.length);
                }
            }
            JsonObject modelsJson = JsonParser.parseString(
                    modelsBody.toString(StandardCharsets.UTF_8)).getAsJsonObject();
            assertTrue(modelsJson.getAsJsonArray("models").size() > 0);

            byte[] createBody = ("{\"workspace_dir\":\"" + workspace.toString().replace("\\", "\\\\")
                    + "\",\"title\":\"Java 冒烟会话\"}").getBytes(StandardCharsets.UTF_8);
            MiniMaxServerProcess.HttpExchange createExchange = server.openRequest(
                    "POST", "/minimax-desktop/api/v1/agent/mavis/session",
                    Map.of("Content-Type", "application/json"), createBody);
            try (createExchange) {
                MiniMaxServerProcess.HttpHead createHead = createExchange.awaitHead(15_000);
                assertEquals(200, createHead.status());
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                byte[] chunk;
                while ((chunk = createExchange.nextChunk(15_000)) != null) {
                    body.write(chunk, 0, chunk.length);
                }
                String sid = JsonParser.parseString(body.toString(StandardCharsets.UTF_8))
                        .getAsJsonObject().get("session_id").getAsString();
                assertNotNull(sid);
                assertTrue(sid.startsWith("mvs_"));
            }
        } finally {
            server.close();
        }
        assertFalse(server.isRunning());
    }
}
