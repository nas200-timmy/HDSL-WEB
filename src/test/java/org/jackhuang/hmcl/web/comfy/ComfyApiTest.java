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
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.web.TestSupport;
import org.jackhuang.hmcl.web.brand.Brand;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The `/api/comfy/*` contract over a real loopback server: manifest, plan and
/// install. The install half boots the panel, creates a ComfyUI instance whose
/// release marker exists, and checks `<home>/components.json` on disk.
class ComfyApiTest {

    @TempDir
    Path dataDir;

    @Test
    void manifestPlanAndInstallOverHttp() throws Exception {
        // ComfyUI is POSIX-only in this build; the endpoint contract is not
        // worth a platform-specific failure on a Windows developer machine.
        Assumptions.assumeTrue(Brand.COMFY.notInstallableReason(OperatingSystem.CURRENT_OS) == null,
                "ComfyUI is not installable on " + OperatingSystem.CURRENT_OS);

        try (TestSupport.RunningServer running = start()) {
            HttpClient client = TestSupport.client();

            HttpResponse<String> manifest = get(running, "/api/comfy/manifest");
            assertEquals(200, manifest.statusCode(), manifest.body());
            JsonObject manifestBody = JsonParser.parseString(manifest.body()).getAsJsonObject();
            assertEquals(1, manifestBody.get("schema").getAsInt());
            assertEquals(4, manifestBody.getAsJsonArray("groups").size());
            assertTrue(manifestBody.getAsJsonArray("components").size() >= 20);
            assertTrue(manifestBody.getAsJsonObject("hardware").getAsJsonArray("backends").size() >= 1);
            assertFalse(manifestBody.getAsJsonArray("recommended").isEmpty());
            assertTrue(manifestBody.getAsJsonArray("recommended").asList().stream()
                    .anyMatch(element -> element.getAsString().equals("runtime.cpu")
                            || element.getAsString().startsWith("runtime.")));

            HttpResponse<String> plan = post(client, running, "/api/comfy/plan",
                    "{\"selected\":[\"runtime.cpu\",\"model.sdxl-base\"]}");
            assertEquals(200, plan.statusCode(), plan.body());
            JsonObject planBody = JsonParser.parseString(plan.body()).getAsJsonObject();
            assertTrue(planBody.get("ok").getAsBoolean(), plan.body());
            assertEquals("runtime.cpu", planBody.getAsJsonArray("order").get(0).getAsString());
            assertTrue(planBody.getAsJsonArray("closure").asList().stream()
                    .anyMatch(element -> element.getAsString().equals("framework.torch")));
            assertTrue(planBody.get("totalMb").getAsLong() > 7000);

            HttpResponse<String> conflict = post(client, running, "/api/comfy/plan",
                    "{\"selected\":[\"runtime.cuda126\",\"runtime.cuda124\"]}");
            assertEquals(400, conflict.statusCode(), conflict.body());
            JsonObject conflictBody = JsonParser.parseString(conflict.body()).getAsJsonObject();
            assertFalse(conflictBody.get("ok").getAsBoolean());
            assertTrue(conflictBody.get("error").getAsString().contains("冲突"), conflict.body());
            assertFalse(conflictBody.getAsJsonArray("conflicts").isEmpty());

            Path release = dataDir.resolve("brands/comfy/releases/0.3.40");
            Files.createDirectories(release);
            Files.writeString(release.resolve("install.json"), "{}\n", StandardCharsets.UTF_8);
            HttpResponse<String> created = post(client, running, "/api/brands/comfy/instances",
                    "{\"name\":\"画图\",\"version\":\"0.3.40\"}");
            assertEquals(201, created.statusCode(), created.body());
            String instanceId = JsonParser.parseString(created.body()).getAsJsonObject()
                    .getAsJsonObject("instance").get("id").getAsString();

            HttpResponse<String> installed = post(client, running, "/api/comfy/install",
                    "{\"instanceId\":\"" + instanceId
                            + "\",\"selected\":[\"runtime.cpu\",\"model.sdxl-base\"]}");
            assertEquals(200, installed.statusCode(), installed.body());
            JsonObject installedBody = JsonParser.parseString(installed.body()).getAsJsonObject();
            assertEquals("pending", installedBody.get("status").getAsString());

            Path components = dataDir.resolve("brands/comfy/instances").resolve(instanceId)
                    .resolve("home/components.json");
            assertTrue(Files.isRegularFile(components), components.toString());
            JsonObject written = JsonParser.parseString(Files.readString(components, StandardCharsets.UTF_8))
                    .getAsJsonObject();
            assertEquals("pending", written.get("status").getAsString());
            assertEquals(instanceId, written.get("instanceId").getAsString());
            assertEquals("0.3.40", written.get("comfyVersion").getAsString());
            assertTrue(written.getAsJsonArray("resolved").asList().stream()
                    .anyMatch(element -> element.getAsString().equals("framework.torch")));
            assertTrue(written.has("hardware"));

            // A refused plan must not touch the file that is already there.
            String before = Files.readString(components, StandardCharsets.UTF_8);
            HttpResponse<String> refused = post(client, running, "/api/comfy/install",
                    "{\"instanceId\":\"" + instanceId
                            + "\",\"selected\":[\"runtime.cuda126\",\"runtime.cuda124\"]}");
            assertEquals(400, refused.statusCode(), refused.body());
            assertEquals(before, Files.readString(components, StandardCharsets.UTF_8));
        }
    }

    private TestSupport.RunningServer start() throws Exception {
        return TestSupport.start(dataDir, Map.of(), config -> {
            config.bindHost = "127.0.0.1";
            config.auth.disabled = true;
        });
    }

    private static HttpResponse<String> get(TestSupport.RunningServer running, String path)
            throws Exception {
        return TestSupport.client().send(HttpRequest.newBuilder(
                        URI.create(running.baseUrl() + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(HttpClient client, TestSupport.RunningServer running,
                                             String path, String json) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(running.baseUrl() + path))
                .method("POST", HttpRequest.BodyPublishers.ofString(json))
                .header("Content-Type", "application/json")
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
