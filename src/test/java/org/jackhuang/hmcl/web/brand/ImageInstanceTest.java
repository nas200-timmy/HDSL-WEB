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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The image-instance brands (docs/image-instance.md / docs/studio.md §12):
/// identity, runtime dimension and the launch contracts of ComfyUI / Studio.
class ImageInstanceTest {

    @TempDir
    Path dir;

    private static BrandInstance instance(Brand brand) {
        return new BrandInstance("abc", brand.id(), "demo", "1.0.0", null, 0, 1, null);
    }

    @Test
    void fromIdResolvesTheImageBrands() {
        assertEquals(Brand.COMFY, Brand.fromId("comfy"));
        assertEquals(Brand.STUDIO, Brand.fromId("studio"));
    }

    /// Studio and ComfyUI are the media/art category; the classification is
    /// what the instance list, new-instance page and brand tabs group by.
    @Test
    void imageBrandsAreTheMediaArtCategory() {
        assertEquals(Brand.Category.MEDIA_ART, Brand.STUDIO.category());
        assertEquals(Brand.Category.MEDIA_ART, Brand.COMFY.category());
        assertEquals("media-art", Brand.STUDIO.category().id());
        assertEquals("Media / Art", Brand.Category.MEDIA_ART.label());

        // The other groups keep their old classification: TUI brands stay TUI,
        // every ordinary web brand stays BRAND.
        assertEquals(Brand.Category.TUI, Brand.QWEN.category());
        assertEquals(Brand.Category.TUI, Brand.MIMO.category());
        assertEquals(Brand.Category.TUI, Brand.GROK.category());

        assertEquals(Brand.Category.WORKBENCH, Brand.MINIMAX.category());
        assertEquals("workbench", Brand.MINIMAX.category().id());
        assertEquals("Workbench", Brand.Category.WORKBENCH.label());
        for (Brand brand : new Brand[]{
                Brand.CODEX, Brand.MINIMAX, Brand.PI_WEB}) {
            assertEquals(Brand.Category.WORKBENCH, brand.category(), brand.id());
        }

        for (Brand brand : new Brand[]{
                Brand.KIMI, Brand.OPENCODE, Brand.CLAUDE_WEB, Brand.OCTOP, Brand.HERMES}) {
            assertEquals(Brand.Category.BRAND, brand.category(), brand.id());
        }
    }

    @Test
    void runtimeDimensionIsPythonOnlyForTheVenvBrands() {
        assertEquals(Brand.Runtime.PYTHON, Brand.COMFY.runtime());
        // Studio runs on the JVM: no Node/pnpm of its own.
        assertEquals(Brand.Runtime.NODE, Brand.STUDIO.runtime());
        // Every pre-existing brand keeps the default.
        assertEquals(Brand.Runtime.NODE, Brand.KIMI.runtime());
        assertEquals(Brand.Runtime.NODE, Brand.OCTOP.runtime());
    }

    @Test
    void installMarkersAreWrittenLastByEachInstaller() {
        assertEquals("install.json", Brand.COMFY.installMarker());
        // Studio's marker is the extracted jar itself.
        assertEquals("studio.jar", Brand.STUDIO.installMarker());
        // Studio is a web-only instance: no interactive terminal.
        assertTrue(Brand.STUDIO.hasWeb());
        assertFalse(Brand.STUDIO.hasTerminal());
    }

    @Test
    void comfyPlanCarriesTheCpuLoopbackContract() throws IOException {
        Path pkg = dir.resolve("comfy");
        Files.createDirectories(pkg.resolve("app"));
        Files.writeString(pkg.resolve("app/main.py"), "# main\n");
        Files.createDirectories(pkg.resolve("venv/bin"));
        Files.writeString(pkg.resolve("venv/bin/python"), "");
        Path data = dir.resolve("data");
        Files.createDirectories(data);

        BrandRuntime.LaunchPlan plan =
                BrandRuntime.plan(Brand.COMFY, pkg, instance(Brand.COMFY), "panel.example.com", data);
        List<String> command = plan.command();

        assertEquals(pkg.resolve("venv/bin/python").toString(), command.get(0));
        assertEquals(pkg.resolve("app/main.py").toString(), command.get(1));
        assertTrue(command.contains("--cpu"), command.toString());
        assertEquals("127.0.0.1", command.get(command.indexOf("--listen") + 1), command.toString());
        assertEquals(String.valueOf(plan.port()), command.get(command.indexOf("--port") + 1), command.toString());
        assertTrue(plan.port() > 0, "a pre-allocated port, not 0");
        assertEquals(data.toString(), command.get(command.indexOf("--base-directory") + 1), command.toString());
        assertTrue(command.contains("--disable-auto-launch"), command.toString());
        // No --allowed-host: ComfyUI's origin fence only engages on a loopback Host,
        // and the panel passes the public Host through untouched.
        assertFalse(command.contains("--allowed-host"), command.toString());
    }

    @Test
    void studioPlanRunsTheJarOnAManagedLoopbackPort() throws IOException {
        Path pkg = dir.resolve("studio");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("studio.jar"), "jar\n");
        Path data = dir.resolve("data");
        Files.createDirectories(data);

        BrandRuntime.LaunchPlan plan =
                BrandRuntime.plan(Brand.STUDIO, pkg, instance(Brand.STUDIO), null, data);
        List<String> command = plan.command();

        // docs/studio.md §1.1：--port --data --mode managed --launch-token
        assertEquals(pkg.resolve("studio.jar").toString(), command.get(2));
        assertEquals(String.valueOf(plan.port()), command.get(command.indexOf("--port") + 1));
        assertEquals(data.toString(), command.get(command.indexOf("--data") + 1));
        assertEquals("managed", command.get(command.indexOf("--mode") + 1));
        assertEquals(StudioSource.token("abc"), command.get(command.indexOf("--launch-token") + 1));
        assertTrue(plan.port() > 0);
    }


    @Test
    void comfyIsPosixOnlyForNow() {
        assertFalse(Brand.COMFY.installableOn(org.jackhuang.hmcl.util.platform.OperatingSystem.WINDOWS));
        assertTrue(Brand.COMFY.installableOn(org.jackhuang.hmcl.util.platform.OperatingSystem.LINUX));
        assertNotNull(Brand.COMFY.notInstallableReason(org.jackhuang.hmcl.util.platform.OperatingSystem.WINDOWS));
        // Studio is a jar: nothing platform-specific to refuse.
        assertTrue(Brand.STUDIO.installableOn(org.jackhuang.hmcl.util.platform.OperatingSystem.WINDOWS));
        assertTrue(Brand.STUDIO.installableOn(org.jackhuang.hmcl.util.platform.OperatingSystem.LINUX));
    }

    // ------------------------------------------------------------------
    // Infinite Canvas / MoeKoe Music — the media/art group's npm and
    // patched-source members
    // ------------------------------------------------------------------

    @Test
    void canvasAndMoeKoeJoinTheMediaArtCategory() {
        assertEquals(Brand.INFINITE_CANVAS, Brand.fromId("infinite-canvas"));
        assertEquals(Brand.MOEKOE, Brand.fromId("moekoe"));
        assertEquals(Brand.Category.MEDIA_ART, Brand.INFINITE_CANVAS.category());
        assertEquals(Brand.Category.MEDIA_ART, Brand.MOEKOE.category());
        // Both are pure web instances: no interactive terminal.
        assertTrue(Brand.INFINITE_CANVAS.hasWeb());
        assertFalse(Brand.INFINITE_CANVAS.hasTerminal());
        assertTrue(Brand.MOEKOE.hasWeb());
        assertFalse(Brand.MOEKOE.hasTerminal());
        // Pure Node products: no platform refusal.
        assertTrue(Brand.INFINITE_CANVAS.installableOn(org.jackhuang.hmcl.util.platform.OperatingSystem.WINDOWS));
        assertTrue(Brand.MOEKOE.installableOn(org.jackhuang.hmcl.util.platform.OperatingSystem.WINDOWS));
    }

    @Test
    void canvasNeedsTheRouterShimAndMoeKoeIsARelativeClient() {
        // createBrowserRouter routes by pathname under a `base: "/"` build —
        // the Kimi treatment.
        assertTrue(Brand.INFINITE_CANVAS.needsRouterShim());
        assertFalse(Brand.INFINITE_CANVAS.relativeClient());
        // Hash router + `base: ''` assets + a relative API base baked in at
        // install time: the proxy must not rewrite a byte.
        assertTrue(Brand.MOEKOE.relativeClient());
        assertFalse(Brand.MOEKOE.needsRouterShim());
    }

    @Test
    void canvasIsTheLoopbackGuardedBrand() {
        // packages/server/src/server/http.ts: a non-loopback Host is a bare
        // 403, and the WebSocket upgrade destroys the socket unless Origin
        // equals http://<host> — so the proxy must present loopback
        // credentials on both legs. Measured 2026-12-06: the first real
        // launch through /i/<id>/ answered nothing but "Forbidden".
        assertTrue(Brand.INFINITE_CANVAS.loopbackGuarded());
        for (Brand other : Brand.values()) {
            if (other != Brand.INFINITE_CANVAS) {
                assertFalse(other.loopbackGuarded(), other.id());
            }
        }
    }

    @Test
    void canvasPlanRunsServeOnAPreallocatedPort() throws IOException {
        Path pkg = dir.resolve("infinite-canvas");
        Files.createDirectories(pkg.resolve("node_modules/.bin"));
        Path bin = pkg.resolve("node_modules/.bin/infinite-canvas");
        Files.writeString(bin, "");
        // entryPoint goes through Executables.resolve, which wants a real
        // executable (or a .cmd on Windows).
        assertTrue(bin.toFile().setExecutable(true), "mark the shim executable");
        Path data = dir.resolve("data");
        Files.createDirectories(data);

        BrandRuntime.LaunchPlan plan =
                BrandRuntime.plan(Brand.INFINITE_CANVAS, pkg, instance(Brand.INFINITE_CANVAS), null, data);
        List<String> command = plan.command();

        assertEquals(pkg.resolve("node_modules/.bin/infinite-canvas").toString(), command.get(0));
        assertEquals("serve", command.get(1));
        // `serve` refuses port 0 (1-65535 only), so the panel pre-allocates.
        assertTrue(plan.port() > 0, "a pre-allocated port, not 0");
        assertEquals(String.valueOf(plan.port()), command.get(command.indexOf("--port") + 1), command.toString());
        assertEquals(data.toString(), command.get(command.indexOf("--data-dir") + 1), command.toString());
        // Headless: the panel is the browser's way in.
        assertFalse(command.contains("--open"), command.toString());
        // The readiness line is the CLI's own announcement.
        assertEquals("node_modules/.bin/infinite-canvas", Brand.INFINITE_CANVAS.installMarker());
    }

    @Test
    void moeKoePlanCarriesBothPortsAndTheMediaRoot() throws IOException {
        Path pkg = dir.resolve("moekoe");
        Files.createDirectories(pkg.resolve("docker"));
        Files.writeString(pkg.resolve("docker/app.js"), "// app\n");

        BrandRuntime.LaunchPlan plan =
                BrandRuntime.plan(Brand.MOEKOE, pkg, instance(Brand.MOEKOE), null, dir.resolve("data"));
        List<String> command = plan.command();

        assertEquals("node", command.get(0));
        assertEquals(pkg.resolve("docker/app.js").toString(), command.get(1));
        Map<String, String> environment = plan.environment();
        assertEquals(String.valueOf(plan.port()), environment.get("MOEKOE_PORT"));
        String apiPort = environment.get("MOEKOE_API_PORT");
        assertNotNull(apiPort);
        // Two loopback ports, one process — and they must differ.
        assertFalse(String.valueOf(plan.port()).equals(apiPort), environment.toString());
        // MEDIA_ROOT is always handed over (the library disables itself when
        // the directory does not exist).
        assertNotNull(environment.get("MEDIA_ROOT"));
        // The install marker is written last by installMoeKoe.
        assertEquals("moekoe-install.json", Brand.MOEKOE.installMarker());
    }

}
