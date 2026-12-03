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

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The GPU → hardware tag → recommended runtime mapping behind
/// `GET /api/comfy/manifest`.
class ComfyHardwareTest {

    @Test
    void aNewNvidiaDriverGetsCuda126() {
        ComfyHardware.Profile profile = ComfyHardware.fromSamples("linux", "amd64",
                List.of(new ComfyHardware.Gpu("NVIDIA GeForce RTX 4090", "NVIDIA", "560.35.03", 24576)));

        assertEquals(List.of("nvidia", "cpu"), profile.backends());
        assertEquals("runtime.cuda126", profile.recommendedRuntime());
        assertEquals(24576, profile.gpus().get(0).memoryMb());
        assertEquals("560.35.03", profile.gpus().get(0).driver());
    }

    @Test
    void anOlderNvidiaDriverFallsBackToCuda124() {
        ComfyHardware.Profile profile = ComfyHardware.fromSamples("linux", "amd64",
                List.of(new ComfyHardware.Gpu("NVIDIA GeForce RTX 3090", "NVIDIA", "550.54.15", 24576)));
        assertEquals("runtime.cuda124", profile.recommendedRuntime());
    }

    @Test
    void amdGetsRocmAndAppleGetsMps() {
        ComfyHardware.Profile amd = ComfyHardware.fromSamples("linux", "amd64",
                List.of(new ComfyHardware.Gpu("AMD Radeon RX 7900 XTX", "AMD", "6.10.5", 24576)));
        assertEquals("runtime.rocm6", amd.recommendedRuntime());
        assertTrue(amd.backends().contains("amd"));

        // macOS without a parsed GPU still yields apple + cpu: MPS is a
        // platform capability, not something sysfs has to confirm.
        ComfyHardware.Profile mac = ComfyHardware.fromSamples("macos", "aarch64", List.of());
        assertEquals("runtime.apple-mps", mac.recommendedRuntime());
        assertEquals(List.of("apple", "cpu"), mac.backends());
    }

    @Test
    void intelGetsXpuAndNoGpuFallsBackToCpu() {
        ComfyHardware.Profile intel = ComfyHardware.fromSamples("linux", "amd64",
                List.of(new ComfyHardware.Gpu("Intel Arc A770", "Intel", "", 16384)));
        assertEquals("runtime.xpu", intel.recommendedRuntime());

        ComfyHardware.Profile none = ComfyHardware.fromSamples("windows", "amd64", List.of());
        assertEquals("runtime.cpu", none.recommendedRuntime());
        assertEquals(List.of("cpu"), none.backends());
        assertFalse(none.note().isBlank());
    }

    @Test
    void supportAndReasonAreDerivedFromTheSameTags() {
        ComfyHardware.Profile nvidia = ComfyHardware.fromSamples("linux", "amd64",
                List.of(new ComfyHardware.Gpu("RTX 4090", "NVIDIA", "560.35", 24576)));
        assertTrue(nvidia.supports(List.of("nvidia")));
        assertTrue(nvidia.supports(List.of("cpu")));
        assertFalse(nvidia.supports(List.of("apple")));
        assertTrue(nvidia.incompatibleReason(List.of("apple")).contains("Apple GPU"));
        assertTrue(nvidia.incompatibleReason(List.of("apple")).contains("未检测到"));
    }
}
