/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.jackhuang.hmcl.web.rescue;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/// Regression: a session whose stored model connection can no longer resolve (deleted/offline
/// account, no default connection configured) must still load and support undo — never report
/// "会话不存在" for a session file that exists on disk.
class RescueUndoUnavailableModelTest {

    @TempDir
    Path dataDir;

    @Test
    void undoWorksEvenWhenSessionModelConnectionNoLongerResolves() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            byte[] bytes = "data: {\"choices\":[{\"delta\":{\"content\":\"答\"}}]}\n\ndata: [DONE]\n\n"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
        try {
            var config = new org.jackhuang.hmcl.web.config.ServerConfig();
            config.dataDir = dataDir;
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";

            RescueService rescue = new RescueService(config, null);
            rescue.setEnabled(true);
            rescue.startService(true);
            String id = rescue.createSession("撤回测试", "local:" + baseUrl, "m-test", "ask")
                    .get("id").getAsString();
            assertTrue(rescue.sendMessage(id, "第一次写错的提示词"));
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline && rescue.isSessionRunning(id)) {
                Thread.sleep(50);
            }
            rescue.stopService();

            // Simulate an unresolvable account / model id stored in the session file (account deleted later).
            Path sessionFile = dataDir.resolve("rescue").resolve("sessions").resolve(id + ".jsonl");
            String content = Files.readString(sessionFile, StandardCharsets.UTF_8)
                    .replace("\"connectionId\":\"local:" + baseUrl.replace("/", "\\/") + "\"",
                            "\"connectionId\":\"account:deleted-account-key\"");
            // Simpler robust rewrite: replace the first meta line's connectionId via Gson.
            String[] lines = Files.readString(sessionFile, StandardCharsets.UTF_8).split("\\n");
            JsonObject meta = com.google.gson.JsonParser.parseString(lines[0]).getAsJsonObject();
            meta.addProperty("connectionId", "account:deleted-account-key");
            meta.addProperty("model", "deleted-model");
            lines[0] = new com.google.gson.Gson().toJson(meta);
            Files.writeString(sessionFile, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);

            RescueService reopened = new RescueService(config, null);
            reopened.setEnabled(true);
            reopened.startService(true);
            JsonObject snap = reopened.openSession(id);
            assertNotNull(snap, "会话文件在磁盘上就不应返回 null（不存在）");
            assertTrue(snap.has("modelPlaceholder"), "应带 modelPlaceholder 标记");
            JsonObject undone = reopened.undoLastPrompt(id);
            assertEquals("第一次写错的提示词", undone.get("undoPrompt").getAsString(),
                    "即使模型不可用也必须能撤回并把原文放回输入框");
            reopened.stopService();
        } finally {
            server.stop(0);
        }
    }
}
