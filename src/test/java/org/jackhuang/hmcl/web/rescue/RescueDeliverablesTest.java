package org.jackhuang.hmcl.web.rescue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.hdsl.rescue.core.PermissionGate;
import org.hdsl.rescue.core.SessionStore;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RescueDeliverablesTest {

    @Test
    void presentToolDeliversValidFilesPersistsEventsAndBlocksUnsafePaths(@TempDir Path dir) throws Exception {
        Path ws = dir.resolve("ws");
        Files.createDirectories(ws);
        Path html = ws.resolve("index.html");
        Files.writeString(html, "<!doctype html><title>hi</title><h1>Hello</h1>");
        Path outside = dir.resolve("secret-outside.txt");
        Files.writeString(outside, "secret");

        SessionStore store = new SessionStore(dir.resolve("sessions"));
        List<JsonObject> broadcasted = new ArrayList<>();
        Tool tool = RescueDeliverables.presentTool("sess-1", ws, store, broadcasted::add);

        JsonObject item = new JsonObject();
        item.addProperty("path", "index.html");
        item.addProperty("description", "预览首页");
        JsonArray files = new JsonArray();
        files.add(item);
        JsonObject args = new JsonObject();
        args.add("files", files);

        // Bare ToolContext stub: only workspace() matters for present.
        var ctx = new org.hdsl.rescue.core.ToolContext() {
            @Override public Path workspace() { return ws; }
            @Override public boolean isCancelled() { return false; }
            @Override public Path resolve(String path) throws ToolException { return ws.resolve(path).normalize(); }
        };

        String resultJson = tool.execute(args, ctx);
        JsonObject result = com.google.gson.JsonParser.parseString(resultJson).getAsJsonObject();
        assertTrue(result.get("presented").getAsBoolean());
        assertEquals(1, result.getAsJsonArray("files").size());
        assertEquals(1, broadcasted.size());
        assertTrue(result.getAsJsonArray("files").get(0).getAsJsonObject().get("downloadUrl").getAsString()
                .contains("/api/rescue/artifact-file"));

        JsonArray persisted = store.presentedFiles("sess-1", ws);
        assertEquals(1, persisted.size());
        assertEquals("预览首页", persisted.get(0).getAsJsonObject().get("description").getAsString());

        // Traversal and directory deliveries must fail cleanly.
        for (String bad : List.of("../secret-outside.txt", ".")) {
            JsonObject badArgs = new JsonObject();
            badArgs.addProperty("path", bad);
            try {
                tool.execute(badArgs, ctx);
                fail("expected rejection for " + bad);
            } catch (ToolException expected) {
                assertNotNull(expected.getMessage());
            }
        }
    }
}
