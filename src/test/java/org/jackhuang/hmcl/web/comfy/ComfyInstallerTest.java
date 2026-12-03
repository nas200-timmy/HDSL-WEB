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
package org.jackhuang.hmcl.web.comfy;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jackhuang.hmcl.web.brand.BrandInstance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// `POST /api/comfy/install`'s persistence contract: the chosen/resolved
/// components, hardware profile, version and `pending` status land in
/// `<instance home>/components.json`.
class ComfyInstallerTest {

    @TempDir
    Path dir;

    @Test
    void writesTheResolvedListIntoTheInstanceHome() throws IOException {
        ComfyManifest manifest = ComfyManifest.load();
        ComfyHardware.Profile hardware = ComfyHardware.fromSamples("linux", "amd64",
                List.of(new ComfyHardware.Gpu("NVIDIA GeForce RTX 4090", "NVIDIA", "560.35.03", 24576)));
        ComfyPlan.Result plan = ComfyPlan.resolve(manifest,
                List.of("runtime.cuda126", "model.lora-sdxl-detail"), hardware);
        assertTrue(plan.ok(), plan.error());
        BrandInstance instance = new BrandInstance("comfy1", "comfy", "画图", "0.3.40", null, 0, 1, null);

        Path home = dir.resolve("home");
        Path file = ComfyInstaller.write(home, instance, manifest, plan, hardware);

        assertEquals(home.resolve("components.json"), file);
        assertTrue(Files.isRegularFile(file));
        JsonObject json = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8))
                .getAsJsonObject();

        assertEquals("pending", json.get("status").getAsString());
        assertEquals("comfy1", json.get("instanceId").getAsString());
        assertEquals("comfy", json.get("brand").getAsString());
        assertEquals("0.3.40", json.get("comfyVersion").getAsString());
        assertEquals(manifest.schema(), json.get("schema").getAsInt());
        assertTrue(json.has("installedAt"));
        assertTrue(json.has("installedAtIso"));

        List<String> selected = json.getAsJsonArray("selected").asList()
                .stream().map(element -> element.getAsString()).toList();
        assertEquals(List.of("runtime.cuda126", "model.lora-sdxl-detail"), selected);

        List<String> resolved = json.getAsJsonArray("resolved").asList()
                .stream().map(element -> element.getAsString()).toList();
        assertTrue(resolved.contains("framework.torch"));
        assertTrue(resolved.contains("node.manager"));

        JsonObject hardwareJson = json.getAsJsonObject("hardware");
        assertEquals("linux", hardwareJson.get("os").getAsString());
        assertTrue(hardwareJson.getAsJsonArray("backends").asList().stream()
                .anyMatch(element -> element.getAsString().equals("nvidia")));
        assertEquals("runtime.cuda126", hardwareJson.get("recommendedRuntime").getAsString());

        assertEquals(plan.totalMb(), json.get("totalMb").getAsLong());
        assertEquals(plan.order().size(), json.getAsJsonArray("components").size());
        assertEquals("runtime.cuda126", json.getAsJsonArray("order").get(0).getAsString());
        // A failed plan must never reach this method; the install endpoint calls
        // resolve() first and answers 400, so no partial file is written.
        assertFalse(plan.conflicts().iterator().hasNext());
    }
}
