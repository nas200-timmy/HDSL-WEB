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

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Every SSE subscription starts with a full snapshot built atomically with
/// the listener registration — the fix for a client whose connection died
/// silently (mobile network switch, sleeping laptop) and therefore never saw
/// any live event until a page refresh.
class RescueStreamSnapshotTest {

    @TempDir
    Path dataDir;

    private RescueService service() {
        var config = new org.jackhuang.hmcl.web.config.ServerConfig();
        config.dataDir = dataDir;
        return new RescueService(config, null);
    }

    @Test
    void subscribingStartsWithASnapshotAndLoadsTheSessionFromDisk() throws Exception {
        RescueService first = service();
        first.setEnabled(true);
        first.startService(true);
        JsonObject created = first.createSession("t", "local:http://127.0.0.1:9/v1", "m", "ask");
        String id = created.get("id").getAsString();
        first.stopService();

        // A fresh service over the same data directory (panel restart): the
        // session only exists on disk at this point.
        RescueService restarted = service();
        List<JsonObject> events = new ArrayList<>();
        assertTrue(restarted.subscribeWithSnapshot(id, events::add),
                "a session on disk must be loaded instead of silently failing to subscribe");
        assertEquals(1, events.size());
        JsonObject snapshot = events.get(0);
        assertEquals("snapshot", snapshot.get("type").getAsString());
        assertEquals(id, snapshot.get("id").getAsString());
        assertTrue(snapshot.has("history"));
        assertTrue(snapshot.has("running"));
        assertTrue(snapshot.has("liveText"));
        assertTrue(snapshot.has("liveThinking"));
        assertEquals("", snapshot.get("liveText").getAsString());
        assertEquals("", snapshot.get("liveThinking").getAsString());
        assertFalse(snapshot.has("pendingApproval"));

        // Later events follow the snapshot in order on the same listener.
        restarted.setPlanMode(id, true);
        assertTrue(events.size() >= 2, "state update after subscription: " + events);
        assertEquals("state", events.get(1).get("type").getAsString());
        assertTrue(events.get(1).get("planMode").getAsBoolean());

        restarted.shutdown();
    }

    @Test
    void unknownSessionIsReportedInsteadOfHangingTheStream() throws Exception {
        RescueService rescue = service();
        assertFalse(rescue.subscribeWithSnapshot("does-not-exist", event -> {
            throw new AssertionError("no snapshot expected for a missing session");
        }));
        assertFalse(rescue.subscribeWithReplay("does-not-exist", event -> { }, false));
        rescue.shutdown();
    }

    @Test
    void unsubscribeStopsDeliveringEvents() throws Exception {
        RescueService rescue = service();
        rescue.setEnabled(true);
        rescue.startService(true);
        JsonObject created = rescue.createSession("t", "local:http://127.0.0.1:9/v1", "m", "ask");
        String id = created.get("id").getAsString();

        List<JsonObject> events = new ArrayList<>();
        java.util.function.Consumer<JsonObject> listener = events::add;
        assertTrue(rescue.subscribeWithSnapshot(id, listener));
        rescue.setPlanMode(id, true);
        int beforeUnsubscribe = events.size();
        assertTrue(beforeUnsubscribe >= 2);

        rescue.unsubscribe(id, listener);
        rescue.setPlanMode(id, false);
        assertEquals(beforeUnsubscribe, events.size(), "no events after unsubscribe");
        rescue.shutdown();
    }
}
