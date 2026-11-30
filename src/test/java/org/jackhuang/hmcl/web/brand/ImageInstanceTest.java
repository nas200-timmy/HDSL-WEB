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

/// The image-instance brands (docs/image-instance.md): identity, runtime
/// dimension and the launch contracts of ComfyUI / laohu / open-design.
class ImageInstanceTest {

    @TempDir
    Path dir;

    private static BrandInstance instance(Brand brand) {
        return new BrandInstance("abc", brand.id(), "demo", "1.0.0", null, 0, 1, null);
    }

    @Test
    void fromIdResolvesTheThreeImageBrands() {
        assertEquals(Brand.COMFY, Brand.fromId("comfy"));
        assertEquals(Brand.LAOHU, Brand.fromId("laohu"));
        assertEquals(Brand.OPEN_DESIGN, Brand.fromId("open-design"));
    }

    @Test
    void runtimeDimensionIsPythonOnlyForTheVenvBrands() {
        assertEquals(Brand.Runtime.PYTHON, Brand.COMFY.runtime());
        assertEquals(Brand.Runtime.PYTHON, Brand.LAOHU.runtime());
        assertEquals(Brand.Runtime.NODE, Brand.OPEN_DESIGN.runtime());
        // Every pre-existing brand keeps the default.
        assertEquals(Brand.Runtime.NODE, Brand.KIMI.runtime());
        assertEquals(Brand.Runtime.NODE, Brand.OCTOP.runtime());
    }

    @Test
    void installMarkersAreWrittenLastByEachInstaller() {
        assertEquals("install.json", Brand.COMFY.installMarker());
        assertEquals("install.json", Brand.LAOHU.installMarker());
        assertEquals("install.json", Brand.OPEN_DESIGN.installMarker());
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
    void laohuPlanRunsTheGeneratedBootstrapOnALoopbackPort() throws IOException {
        Path pkg = dir.resolve("laohu");
        Files.createDirectories(pkg.resolve("app"));
        Files.writeString(pkg.resolve("app/serve.py"), "# serve\n");
        Files.createDirectories(pkg.resolve("venv/bin"));
        Files.writeString(pkg.resolve("venv/bin/python"), "");
        Path data = dir.resolve("data");
        Files.createDirectories(data);

        BrandRuntime.LaunchPlan plan =
                BrandRuntime.plan(Brand.LAOHU, pkg, instance(Brand.LAOHU), null, data);
        List<String> command = plan.command();
        Map<String, String> environment = plan.environment();

        assertEquals(pkg.resolve("venv/bin/python").toString(), command.get(0));
        assertEquals(pkg.resolve("app/serve.py").toString(), command.get(1));
        assertEquals(String.valueOf(plan.port()), environment.get("HDSL_BRAND_PORT"));
        assertEquals("0", environment.get("INFINITE_CANVAS_AUTO_RELOAD"));
        assertEquals(data.toString(), environment.get("HDSL_DATA_DIR"));
        assertTrue(plan.port() > 0);
    }

    @Test
    void openDesignPlanCarriesTheOriginAndDataContract() throws IOException {
        Path pkg = dir.resolve("open-design");
        Path entry = pkg.resolve("app/apps/daemon/dist/index.js");
        Files.createDirectories(entry.getParent());
        Files.writeString(entry, "// entry\n");
        Files.writeString(pkg.resolve("install.json"),
                "{\"brand\":\"open-design\",\"version\":\"1.0.0\",\"entry\":\"apps/daemon/dist/index.js\"}\n");
        Path data = dir.resolve("data");
        Files.createDirectories(data);

        BrandRuntime.LaunchPlan plan =
                BrandRuntime.plan(Brand.OPEN_DESIGN, pkg, instance(Brand.OPEN_DESIGN), "panel.example.com", data);
        List<String> command = plan.command();
        Map<String, String> environment = plan.environment();

        assertEquals("node", command.get(0));
        assertEquals(entry.toString(), command.get(1));
        assertEquals(String.valueOf(plan.port()), environment.get("OD_PORT"));
        assertEquals("127.0.0.1", environment.get("OD_BIND_HOST"));
        assertEquals(data.toString(), environment.get("OD_DATA_DIR"));
        assertEquals("https://panel.example.com", environment.get("OD_ALLOWED_ORIGINS"));
    }

    @Test
    void openDesignPlanOmitsTheOriginWithoutAPublicHost() throws IOException {
        Path pkg = dir.resolve("open-design");
        Path entry = pkg.resolve("app/dist/server.js");
        Files.createDirectories(entry.getParent());
        Files.writeString(entry, "// entry\n");

        BrandRuntime.LaunchPlan plan =
                BrandRuntime.plan(Brand.OPEN_DESIGN, pkg, instance(Brand.OPEN_DESIGN), null, null);

        assertNull(plan.environment().get("OD_ALLOWED_ORIGINS"));
        assertEquals(pkg.resolve("data").toString(), plan.environment().get("OD_DATA_DIR"));
    }

    @Test
    void openDesignUsesTheTagPrefixUpstreamPublishes() {
        // The repository tags are `open-design-v0.27.2`, not `v0.27.2`.
        assertEquals("open-design-v", Brand.OPEN_DESIGN.tagPrefix());
        assertEquals("open-design-v0.27.2", Brand.OPEN_DESIGN.releaseTag("0.27.2"));
    }

    @Test
    void patchArtifactPresenceIsThePickerFilter() {
        // No artifact is bundled for a made-up version, so the picker would hide it.
        assertFalse(BrandInstaller.hasPatchArtifact(Brand.LAOHU, "0.0.0-test"));
        assertFalse(BrandInstaller.hasPatchArtifact(Brand.OPEN_DESIGN, "0.0.0-test"));
        // 0.27.2 is the one open-design release this jar carries.
        assertTrue(BrandInstaller.hasPatchArtifact(Brand.OPEN_DESIGN, "0.27.2"));
    }

    @Test
    void imageBrandsArePosixOnlyForNow() {
        assertFalse(Brand.COMFY.installableOn(org.jackhuang.hmcl.util.platform.OperatingSystem.WINDOWS));
        assertFalse(Brand.LAOHU.installableOn(org.jackhuang.hmcl.util.platform.OperatingSystem.WINDOWS));
        assertFalse(Brand.OPEN_DESIGN.installableOn(org.jackhuang.hmcl.util.platform.OperatingSystem.WINDOWS));
        assertTrue(Brand.COMFY.installableOn(org.jackhuang.hmcl.util.platform.OperatingSystem.LINUX));
        assertTrue(Brand.LAOHU.installableOn(org.jackhuang.hmcl.util.platform.OperatingSystem.LINUX));
        assertTrue(Brand.OPEN_DESIGN.installableOn(org.jackhuang.hmcl.util.platform.OperatingSystem.LINUX));
        assertNotNull(Brand.COMFY.notInstallableReason(org.jackhuang.hmcl.util.platform.OperatingSystem.WINDOWS));
    }

    @Test
    void openDesignEntryFindsTheDaemonCliBuild() throws IOException {
        Path pkg = dir.resolve("open-design-cli");
        Path entry = pkg.resolve("app/apps/daemon/dist/cli.js");
        Files.createDirectories(entry.getParent());
        Files.writeString(entry, "// cli\n");

        Path found = BrandInstaller.openDesignEntry(pkg);

        assertNotNull(found);
        assertEquals(entry.toRealPath(), found.toRealPath());
    }

    @Test
    void openDesignEntryFallsBackToTheBuiltTree() throws IOException {
        Path pkg = dir.resolve("open-design");
        Path entry = pkg.resolve("app/apps/server/dist/index.js");
        Files.createDirectories(entry.getParent());
        Files.writeString(entry, "// entry\n");

        Path found = BrandInstaller.openDesignEntry(pkg);

        assertNotNull(found);
        assertEquals(entry.toRealPath(), found.toRealPath());
    }
}
