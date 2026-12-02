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
package org.jackhuang.hmcl.web.brand;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/// The panel → Studio handoff carries accounts and running **ComfyUI** instances
/// only. CLI 代打 (Kimi Code / OpenCode / Claude Web peers) is gone: even with
/// those instances running, handoff must not hand them to Studio.
class StudioHandoffTest {

    @TempDir
    Path dataDir;

    private final List<String> instanceIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (String id : instanceIds) {
            BrandRuntime.clearForTests(id);
        }
        instanceIds.clear();
    }

    private BrandInstance running(Brand brand, String name, int port) throws Exception {
        Path root = BrandPaths.root(brand);
        BrandInstanceManager manager = new BrandInstanceManager(brand, root.resolve("instances"));
        BrandInstance instance = manager.create(name, "1.0.0");
        manager.update(instance.withLastPort(port));
        BrandRuntime.bindRunningForTests(instance.id(), port);
        instanceIds.add(instance.id());
        return instance;
    }

    @Test
    void onlyRunningComfyUiInstancesAreHandedToStudio() throws Exception {
        BrandPaths.bind(dataDir);

        BrandInstance comfy = running(Brand.COMFY, "ComfyUI", 8188);
        // Agent instances still exist on disk, and may be running, but the
        // handoff must not advertise them as delegated executors any more.
        running(Brand.KIMI, "Kimi", 9101);
        running(Brand.OPENCODE, "OpenCode", 9102);
        running(Brand.CLAUDE_WEB, "Claude Web", 9103);

        JsonObject handoff = JsonParser.parseString(StudioSource.handoffJson("studio-1"))
                .getAsJsonObject();
        JsonArray peers = handoff.getAsJsonArray("peers");

        assertEquals(1, peers.size(), peers.toString());
        JsonObject peer = peers.get(0).getAsJsonObject();
        assertEquals("comfyui", peer.get("kind").getAsString(), peers.toString());
        assertEquals("comfy", peer.get("brand").getAsString(), peers.toString());
        assertEquals(comfy.id(), peer.get("instanceId").getAsString(), peers.toString());
        assertEquals(8188, peer.get("port").getAsInt(), peers.toString());
        assertFalse(peers.toString().contains("\"agent\""), peers.toString());
    }

    @Test
    void noRunningInstancesMeansAnEmptyPeerList() throws Exception {
        BrandPaths.bind(dataDir);
        running(Brand.KIMI, "Kimi", 9101);

        JsonObject handoff = JsonParser.parseString(StudioSource.handoffJson("studio-1"))
                .getAsJsonObject();

        assertEquals(0, handoff.getAsJsonArray("peers").size(),
                handoff.getAsJsonArray("peers").toString());
    }
}
