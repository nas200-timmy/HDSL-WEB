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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// `POST /api/comfy/plan`: dependency closure, conflicts, incompatible
/// hardware, required runtime and install order.
class ComfyPlanTest {

    private final ComfyManifest manifest = ComfyManifest.load();

    private static ComfyHardware.Profile nvidia() {
        return ComfyHardware.fromSamples("linux", "amd64",
                List.of(new ComfyHardware.Gpu("NVIDIA GeForce RTX 4090", "NVIDIA", "560.35.03", 24576)));
    }

    private static ComfyHardware.Profile amd() {
        return ComfyHardware.fromSamples("linux", "amd64",
                List.of(new ComfyHardware.Gpu("AMD Radeon RX 7900 XTX", "AMD", "6.10.5", 24576)));
    }

    private static ComfyHardware.Profile cpuOnly() {
        return ComfyHardware.fromSamples("linux", "amd64", List.of());
    }

    @Test
    void closurePullsTheWholeChainAndOrdersIt() {
        ComfyPlan.Result plan = ComfyPlan.resolve(manifest,
                List.of("runtime.cuda126", "model.lora-sdxl-detail"), nvidia());

        assertTrue(plan.ok(), plan.error());
        assertTrue(plan.closure().containsAll(List.of(
                "runtime.cuda126", "framework.torch", "node.manager",
                "model.sdxl-base", "model.lora-sdxl-detail")), plan.closure().toString());
        // runtime → framework → nodes → models, with models in manifest order.
        assertEquals(List.of("runtime.cuda126", "framework.torch", "node.manager",
                "model.sdxl-base", "model.lora-sdxl-detail"), plan.order());
        assertEquals("model.lora-sdxl-detail", plan.order().get(plan.order().size() - 1));
        assertTrue(plan.totalMb() > 7_000, "sizes add up: " + plan.totalMb());
        assertEquals(plan.order().size(), plan.items().size());
    }

    @Test
    void dependencyClosureIsNotSilentlyDropped() {
        // Everything the model needs, including the framework, is in the plan
        // even though the caller only checked the model.
        ComfyPlan.Result plan = ComfyPlan.resolve(manifest,
                List.of("runtime.cpu", "model.sdxl-base"), cpuOnly());
        assertTrue(plan.ok(), plan.error());
        assertTrue(plan.closure().contains("framework.torch"));
        assertTrue(plan.closure().contains("node.manager"));
    }

    @Test
    void twoRuntimesAreAConflictAndNotAChoice() {
        ComfyPlan.Result plan = ComfyPlan.resolve(manifest,
                List.of("runtime.cuda126", "runtime.cuda124"), nvidia());

        assertFalse(plan.ok());
        assertNotNull(plan.error());
        assertTrue(plan.error().contains("冲突"), plan.error());
        assertFalse(plan.conflicts().isEmpty());
        assertTrue(plan.conflicts().stream()
                .anyMatch(c -> c.reason().contains("运行时只能启用一个")), plan.conflicts().toString());
    }

    @Test
    void incompatibleHardwareIsReported() {
        ComfyPlan.Result plan = ComfyPlan.resolve(manifest,
                List.of("runtime.cuda126"), amd());

        assertFalse(plan.ok());
        assertEquals(List.of("runtime.cuda126"),
                plan.incompatible().stream().map(ComfyPlan.Incompatible::id).toList());
        assertTrue(plan.error().contains("不兼容"), plan.error());
    }

    @Test
    void fluxIsNotOfferedOnACpuOnlyMachine() {
        ComfyPlan.Result plan = ComfyPlan.resolve(manifest,
                List.of("runtime.cpu", "model.flux-dev"), cpuOnly());

        assertFalse(plan.ok());
        assertTrue(plan.incompatible().stream()
                .anyMatch(item -> item.id().equals("model.flux-dev")), plan.incompatible().toString());
    }

    @Test
    void aFrameworkWithoutARuntimeIsIncomplete() {
        ComfyPlan.Result plan = ComfyPlan.resolve(manifest,
                List.of("framework.torch"), nvidia());

        assertFalse(plan.ok());
        assertTrue(plan.problems().contains("必须选择一个运行时"), plan.problems().toString());
    }

    @Test
    void unknownComponentsAreA400NotAFilteredSelection() {
        ComfyPlan.Result plan = ComfyPlan.resolve(manifest,
                List.of("runtime.cpu", "node.does-not-exist"), cpuOnly());

        assertFalse(plan.ok());
        assertEquals(List.of("node.does-not-exist"), plan.unknown());
        assertFalse(plan.closure().contains("node.does-not-exist"));
    }

    @Test
    void aCpuRuntimeCannotCarryCudaAcceleration() {
        // The machine has an NVIDIA card, so xformers is "compatible" with the
        // hardware; it is still wrong when the selected runtime is CPU torch.
        ComfyPlan.Result plan = ComfyPlan.resolve(manifest,
                List.of("runtime.cpu", "framework.xformers"), nvidia());
        assertFalse(plan.ok());
        assertTrue(plan.problems().stream().anyMatch(problem -> problem.contains("xFormers")),
                plan.problems().toString());
    }

    @Test
    void optionalComponentsStayOptionalUntilSelected() {
        ComfyPlan.Result plan = ComfyPlan.resolve(manifest,
                List.of("runtime.cpu", "framework.torch"), cpuOnly());
        assertTrue(plan.ok(), plan.error());
        assertFalse(plan.closure().contains("framework.xformers"));
        assertFalse(plan.closure().contains("node.ipadapter"));
    }
}
