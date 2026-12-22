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
package org.jackhuang.hmcl.web.rescue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The model's thinking text is persisted with the assistant message and comes
/// back on the session snapshot after a reload — otherwise a finished turn can
/// only be reviewed by its tools and answer, never by why the model did it.
class RescueThinkingPersistenceTest {

    @TempDir
    Path dataDir;

    private RescueService service() {
        var config = new org.jackhuang.hmcl.web.config.ServerConfig();
        config.dataDir = dataDir;
        return new RescueService(config, null);
    }

    private static JsonObject parse(String json) {
        return com.google.gson.JsonParser.parseString(json).getAsJsonObject();
    }

    @Test
    void reasoningDeltasArePersistedAndReturnedInTheSessionHistory() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"先确认日志目录。\"}}]}\n\n"
                    + "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"然后读最新错误。\"}}]}\n\n"
                    + "data: {\"choices\":[{\"delta\":{\"content\":\"看完了，没问题。\"}}]}\n\n"
                    + "data: [DONE]\n\n";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            RescueService rescue = service();
            rescue.setEnabled(true);
            rescue.startService(true);
            String id = rescue.createSession("思考测试", "local:" + baseUrl, "m", "ask")
                    .get("id").getAsString();
            assertTrue(rescue.sendMessage(id, "帮我看下"));
            // Wait for the turn to finish (bootstrap.running flips false).
            JsonObject snapshot = null;
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline) {
                snapshot = rescue.openSession(id);
                if (snapshot != null && !snapshot.get("running").getAsBoolean()) {
                    // Give the persistence tail a moment to land.
                    Thread.sleep(80);
                    break;
                }
                Thread.sleep(30);
            }
            assertNotNull(snapshot);
            // Reopen from disk with a fresh service: the thinking must survive
            // the JSONL round trip, not just the in-memory session.
            rescue.stopService();
            rescue.shutdown();
            RescueService reopened = service();
            JsonObject disk = reopened.openSession(id);
            assertNotNull(disk, "session should load from disk");
            JsonObject assistant = findAssistantWithThinking(disk.getAsJsonArray("history"));
            assertNotNull(assistant, "assistant message with thinking expected: " + disk);
            assertEquals("先确认日志目录。然后读最新错误。",
                    assistant.get("thinking").getAsString());
            assertTrue(assistant.get("content").getAsString().contains("看完了"));
            reopened.shutdown();
        } finally {
            server.stop(0);
        }
    }

    private static JsonObject findAssistantWithThinking(JsonArray history) {
        for (var el : history) {
            if (!el.isJsonObject()) continue;
            JsonObject m = el.getAsJsonObject();
            if ("assistant".equals(m.has("role") ? m.get("role").getAsString() : "")
                    && m.has("thinking")) {
                return m;
            }
        }
        return null;
    }
}
