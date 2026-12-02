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
import org.jackhuang.hmcl.web.TestSupport;
import org.junit.jupiter.api.AfterEach;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Studio's formal install/upgrade/migration contract over the real brand API:
/// the installed release is bound to the embedded jar by version **and** hash,
/// a legacy `-dev` instance is moved to the formal release without touching its
/// data, and single-instance mode refuses a second workspace.
///
/// The embedded jar is injected as a few bytes ([StudioSource#bindEmbeddedForTests]);
/// building the real 24 MB jar is not what these tests are about.
class StudioBrandTest {

    private static final byte[] V1 = "studio-jar-v1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] V2 = "studio-jar-v2-with-different-length".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path dataDir;

    @AfterEach
    void clearEmbedded() {
        StudioSource.clearEmbeddedForTests();
    }

    private Path brandRoot() {
        return dataDir.resolve("brands").resolve(Brand.STUDIO.id());
    }

    private void install(String version, byte[] jar) throws Exception {
        StudioSource.bindEmbeddedForTests(version, jar);
        BrandInstaller.install(Brand.STUDIO, version, brandRoot(), (message, fraction) -> {
        });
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

    private static HttpResponse<String> post(TestSupport.RunningServer running, String path, String json)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(running.baseUrl() + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        return TestSupport.client().send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> delete(TestSupport.RunningServer running, String path)
            throws Exception {
        return TestSupport.client().send(HttpRequest.newBuilder(
                        URI.create(running.baseUrl() + path))
                .DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static JsonObject json(HttpResponse<String> response) {
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private static String createdId(HttpResponse<String> response) {
        return json(response).getAsJsonObject("instance").get("id").getAsString();
    }

    @Test
    void installingTheEmbeddedJarRecordsTheVersionAndHash() throws Exception {
        install("0.2.1", V1);

        Path release = brandRoot().resolve("releases").resolve("0.2.1");
        assertEquals("studio-jar-v1", Files.readString(release.resolve("studio.jar")));
        JsonObject manifest = JsonParser.parseString(
                Files.readString(release.resolve(BrandInstaller.STUDIO_RELEASE_FILE))).getAsJsonObject();
        assertEquals("studio", manifest.get("product").getAsString());
        assertEquals("0.2.1", manifest.get("version").getAsString());
        assertEquals(StudioSource.embeddedSha256(), manifest.get("sha256").getAsString());

        try (TestSupport.RunningServer running = start()) {
            JsonObject versions = json(get(running, "/api/brands/studio/versions"));
            assertEquals("0.2.1", versions.get("latest").getAsString(), versions.toString());
            JsonObject studio = versions.getAsJsonObject("studio");
            assertEquals("0.2.1", studio.get("embeddedVersion").getAsString());
            assertEquals(StudioSource.embeddedSha256(), studio.get("embeddedSha256").getAsString());
            assertTrue(studio.get("embeddedInstalled").getAsBoolean(), studio.toString());
            assertFalse(studio.get("updateAvailable").getAsBoolean(), studio.toString());

            JsonArray releases = versions.getAsJsonArray("releases");
            assertEquals(1, releases.size(), versions.toString());
            JsonObject item = releases.get(0).getAsJsonObject();
            assertTrue(item.get("embedded").getAsBoolean(), item.toString());
            assertEquals(StudioSource.embeddedSha256(), item.get("sha256").getAsString());
        }
    }

    @Test
    void aSecondStudioInstanceIsRefusedAndTheFirstBecomesTheSurvivor() throws Exception {
        install("0.2.1", V1);
        try (TestSupport.RunningServer running = start()) {
            HttpResponse<String> first = post(running, "/api/brands/studio/instances",
                    "{\"name\":\"My Studio\",\"version\":\"0.2.1\"}");
            assertEquals(201, first.statusCode(), first.body());
            String id = createdId(first);

            JsonObject versions = json(get(running, "/api/brands/studio/versions"));
            assertTrue(versions.get("singleInstance").getAsBoolean(), versions.toString());
            assertEquals(id, versions.get("survivor").getAsString(), versions.toString());
            assertFalse(versions.get("needsSurvivorChoice").getAsBoolean(), versions.toString());

            HttpResponse<String> second = post(running, "/api/brands/studio/instances",
                    "{\"name\":\"Second Studio\",\"version\":\"0.2.1\"}");
            assertEquals(409, second.statusCode(), second.body());
            assertTrue(second.body().contains("single_instance"), second.body());

            JsonArray list = json(get(running, "/api/brands/studio/instances"))
                    .getAsJsonArray("instances");
            assertEquals(1, list.size(), list.toString());
        }
    }

    @Test
    void deletingTheOnlyInstanceLetsTheNextOneBecomeTheSurvivor() throws Exception {
        install("0.2.1", V1);
        try (TestSupport.RunningServer running = start()) {
            HttpResponse<String> first = post(running, "/api/brands/studio/instances",
                    "{\"name\":\"First\",\"version\":\"0.2.1\"}");
            assertEquals(201, first.statusCode(), first.body());
            String firstId = createdId(first);

            assertEquals(204, delete(running,
                    "/api/brands/studio/instances/" + firstId).statusCode());

            HttpResponse<String> second = post(running, "/api/brands/studio/instances",
                    "{\"name\":\"Second\",\"version\":\"0.2.1\"}");
            assertEquals(201, second.statusCode(), second.body());
            String secondId = createdId(second);

            // A stale survivor must not come back and mark the new instance disabled.
            JsonObject versions = json(get(running, "/api/brands/studio/versions"));
            assertEquals(secondId, versions.get("survivor").getAsString(), versions.toString());
            JsonArray list = json(get(running, "/api/brands/studio/instances"))
                    .getAsJsonArray("instances");
            assertEquals(1, list.size(), list.toString());
            assertFalse(list.get(0).getAsJsonObject().get("disabled").getAsBoolean(),
                    list.toString());
        }
    }

    @Test
    void upgradingKeepsTheInstanceDataAndTheOldReleaseForRollback() throws Exception {
        install("0.2.1", V1);
        try (TestSupport.RunningServer running = start()) {
            HttpResponse<String> created = post(running, "/api/brands/studio/instances",
                    "{\"name\":\"My Studio\",\"version\":\"0.2.1\"}");
            assertEquals(201, created.statusCode(), created.body());
            String id = createdId(created);

            Path instanceData = brandRoot().resolve("instances").resolve(id).resolve("home/data");
            Files.createDirectories(instanceData.resolve("assets"));
            Files.writeString(instanceData.resolve("studio.db"), "precious-db");
            Files.writeString(instanceData.resolve("assets/one.png"), "png");

            // The panel jar is rebuilt: same product, a new embedded version/hash.
            StudioSource.bindEmbeddedForTests("0.2.2", V2);
            JsonObject versions = json(get(running, "/api/brands/studio/versions"));
            assertEquals("0.2.2", versions.getAsJsonObject("studio").get("embeddedVersion").getAsString());
            assertTrue(versions.getAsJsonObject("studio").get("updateAvailable").getAsBoolean(),
                    versions.toString());

            HttpResponse<String> upgraded = post(running,
                    "/api/brands/studio/instances/" + id + "/upgrade", "{}");
            assertEquals(200, upgraded.statusCode(), upgraded.body());
            JsonObject body = json(upgraded);
            assertTrue(body.get("upgraded").getAsBoolean(), body.toString());
            assertEquals("0.2.1", body.get("fromVersion").getAsString());
            assertEquals("0.2.2", body.get("toVersion").getAsString());
            assertTrue(body.get("dataPreserved").getAsBoolean());
            assertEquals("0.2.2", body.getAsJsonObject("instance").get("version").getAsString());

            // Data is byte-for-byte where it was; both releases stay on disk.
            assertEquals("precious-db", Files.readString(instanceData.resolve("studio.db")));
            assertEquals("png", Files.readString(instanceData.resolve("assets/one.png")));
            assertTrue(Files.isRegularFile(brandRoot()
                    .resolve("releases/0.2.1/studio.jar")), "old release kept for rollback");
            assertTrue(Files.isRegularFile(brandRoot()
                    .resolve("releases/0.2.2/studio.jar")));

            // Asking again is a no-op, not an error.
            JsonObject again = json(post(running,
                    "/api/brands/studio/instances/" + id + "/upgrade", "{}"));
            assertFalse(again.get("upgraded").getAsBoolean(), again.toString());
            assertEquals("0.2.2", again.get("toVersion").getAsString());
        }
    }

    @Test
    void aLegacyDevInstanceMovesToTheEmbeddedReleaseWithoutLosingItsData() throws Exception {
        // The pre-release panel wrote `0.1.0-dev` into the instance manifest, with
        // its data beside it. The new panel carries 0.2.1.
        StudioSource.bindEmbeddedForTests("0.2.1", V1);
        Path instances = brandRoot().resolve("instances");
        BrandInstanceManager manager = new BrandInstanceManager(Brand.STUDIO, instances);
        BrandInstance legacy = manager.create("Legacy Studio", "0.1.0-dev");
        Path legacyRelease = brandRoot().resolve("releases/0.1.0-dev");
        Files.createDirectories(legacyRelease);
        Files.writeString(legacyRelease.resolve("studio.jar"), "old-jar");
        Path data = instances.resolve(legacy.id()).resolve("home/data");
        Files.createDirectories(data.resolve("assets"));
        Files.writeString(data.resolve("studio.db"), "legacy-db");
        Files.writeString(data.resolve("assets/legacy.png"), "legacy-png");

        try (TestSupport.RunningServer running = start()) {
            JsonArray list = json(get(running, "/api/brands/studio/instances"))
                    .getAsJsonArray("instances");
            assertEquals(1, list.size(), list.toString());
            JsonObject instance = list.get(0).getAsJsonObject();
            assertEquals("0.2.1", instance.get("version").getAsString(), instance.toString());

            // The legacy release is still there; the new one is installed with an audit.
            assertTrue(Files.isDirectory(legacyRelease), "legacy release kept for rollback");
            assertTrue(Files.isRegularFile(brandRoot().resolve(
                    "releases/0.2.1/" + BrandInstaller.STUDIO_RELEASE_FILE)));

            // Data untouched — that is the whole migration promise.
            assertEquals("legacy-db", Files.readString(data.resolve("studio.db")));
            assertEquals("legacy-png", Files.readString(data.resolve("assets/legacy.png")));
            assertNotNull(manager.find(legacy.id()));
        }
    }
}
