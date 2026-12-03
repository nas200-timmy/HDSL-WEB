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
        assertEquals(Brand.Category.TUI, Brand.MINIMAX.category());
        for (Brand brand : new Brand[]{
                Brand.KIMI, Brand.OPENCODE, Brand.CLAUDE_WEB, Brand.OCTOP,
                Brand.HERMES, Brand.PI_WEB}) {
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

}
