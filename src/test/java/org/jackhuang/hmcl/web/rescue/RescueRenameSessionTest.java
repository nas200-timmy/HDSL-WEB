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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Regression for session rename and menu actions: renaming must persist the new
/// title, notify live subscribers, survive service restart (even when renamed back
/// to the default "新会话" name), and work for sessions not currently in memory.
class RescueRenameSessionTest {

    @TempDir
    Path dataDir;

    private RescueService service() throws Exception {
        var config = new org.jackhuang.hmcl.web.config.ServerConfig();
        config.dataDir = dataDir;
        RescueService rescue = new RescueService(config, null);
        rescue.setEnabled(true);
        rescue.startService(true);
        return rescue;
    }

    @SuppressWarnings("unchecked")
    private static void evictFromMemory(RescueService rescue, String id) throws Exception {
        Field field = RescueService.class.getDeclaredField("sessions");
        field.setAccessible(true);
        Map<String, Object> map = (Map<String, Object>) field.get(rescue);
        map.remove(id);
    }

    @Test
    void renamePersistsBroadcastsAndSurvivesReloadEvenWhenNamedDefault() throws Exception {
        RescueService rescue = service();
        String id = rescue.createSession("新会话", "local:http://127.0.0.1:1/v1", "m-test", "ask")
                .get("id").getAsString();

        List<String> events = new ArrayList<>();
        rescue.subscribe(id, (JsonObject ev) -> {
            if ("title_changed".equals(ev.get("type").getAsString())) {
                events.add(ev.get("title").getAsString());
            }
        });

        JsonObject renamed = rescue.renameSession(id, "  模型测试工具  ");
        assertEquals("模型测试工具", renamed.get("title").getAsString());
        assertEquals(List.of("模型测试工具"), events);

        // Renaming back to "新会话" must NOT re-enable auto-title after a reload.
        rescue.renameSession(id, "新会话");
        evictFromMemory(rescue, id);
        JsonObject loaded = rescue.openSession(id);
        assertEquals("新会话", loaded.get("title").getAsString());

        rescue.renameSession(id, "模型测试工具");
        rescue.stopService();
        RescueService restarted = service();
        assertEquals("模型测试工具", restarted.openSession(id).get("title").getAsString());
    }

    @Test
    void renameWorksForUnopenedSessionAndRejectsMissingId() throws Exception {
        RescueService rescue = service();
        String id = rescue.createSession("新会话", "local:http://127.0.0.1:1/v1", "m-test", "ask")
                .get("id").getAsString();
        evictFromMemory(rescue, id);

        JsonObject result = rescue.renameSession(id, "侧栏未打开会话改名");
        assertEquals("侧栏未打开会话改名", result.get("title").getAsString());

        rescue.stopService();
        RescueService restarted = service();
        assertEquals("侧栏未打开会话改名", restarted.openSession(id).get("title").getAsString());
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> rescue.renameSession("missing-session-id", "x")).getMessage().contains("会话不存在"));
    }
}
