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

import java.io.StringReader;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The shipped component tree (`src/main/resources/comfy/components.json`):
/// tiers, hardware tags, dependency edges and the recommended preselection.
class ComfyManifestTest {

    private final ComfyManifest manifest = ComfyManifest.load();

    @Test
    void treeHasTheFourTiersInInstallOrder() {
        assertEquals(List.of("runtime", "framework", "nodes", "models"),
                manifest.groups().stream().map(ComfyGroup::id).toList());
        // runtime → framework → nodes → models: every tier has at least one
        // selectable item, or the picker would show an empty section.
        for (ComfyGroup group : manifest.groups()) {
            assertFalse(manifest.components().stream()
                    .filter(c -> c.group().equals(group.id())).findAny().isEmpty(), group.id());
        }
    }

    @Test
    void everyEdgeAndHardwareTagIsKnown() {
        Set<String> ids = new HashSet<>();
        for (ComfyComponent component : manifest.components()) {
            assertTrue(ids.add(component.id()), "duplicate id " + component.id());
            assertFalse(component.label().isBlank(), component.id());
            assertFalse(component.hardware().isEmpty(), component.id());
            for (String tag : component.hardware()) {
                assertTrue(ComfyHardware.TAGS.contains(tag), component.id() + " -> " + tag);
            }
            for (String target : component.requires()) {
                assertNotNull(manifest.component(target), component.id() + " requires " + target);
            }
            for (String target : component.conflicts()) {
                assertNotNull(manifest.component(target), component.id() + " conflicts " + target);
            }
        }
        // The task's inventory, not just any tree.
        assertNotNull(manifest.component("runtime.cuda124"));
        assertNotNull(manifest.component("runtime.cuda126"));
        assertNotNull(manifest.component("runtime.rocm6"));
        assertNotNull(manifest.component("runtime.apple-mps"));
        assertNotNull(manifest.component("runtime.cpu"));
        assertNotNull(manifest.component("runtime.xpu"));
        assertNotNull(manifest.component("framework.torch"));
        assertNotNull(manifest.component("framework.xformers"));
        assertNotNull(manifest.component("framework.sageattention"));
        assertNotNull(manifest.component("framework.triton"));
        assertNotNull(manifest.component("node.manager"));
        assertNotNull(manifest.component("node.ipadapter"));
        assertNotNull(manifest.component("node.controlnet"));
        assertNotNull(manifest.component("node.impact"));
        assertNotNull(manifest.component("node.was"));
        assertNotNull(manifest.component("model.sdxl-base"));
        assertNotNull(manifest.component("model.flux-dev"));
        assertNotNull(manifest.component("model.illustrious-xl"));
        assertNotNull(manifest.component("model.vae-sdxl"));
        assertNotNull(manifest.component("model.upscale-4x"));
    }

    @Test
    void recommendedPreselectsRuntimeTorchAndManager() {
        assertEquals(List.of("runtime.cuda126", "framework.torch", "node.manager"),
                manifest.recommended("runtime.cuda126"));
        assertEquals(List.of("runtime.rocm6", "framework.torch", "node.manager"),
                manifest.recommended("runtime.rocm6"));
        assertTrue(manifest.recommended("runtime.nope").isEmpty());
    }

    @Test
    void anUnknownDependencyFailsAtLoadTime() {
        String json = """
                {
                  "schema": 1,
                  "groups": [{"id": "runtime", "label": "运行时"}],
                  "components": [
                    {"id": "runtime.cpu", "label": "CPU", "group": "runtime",
                     "hardware": ["cpu"], "requires": ["framework.torch"],
                     "conflicts": [], "sizeMb": 0, "optional": false,
                     "description": "", "install": ""}
                  ]
                }
                """;
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> ComfyManifest.parse(new StringReader(json)));
        assertTrue(failure.getMessage().contains("framework.torch"), failure.getMessage());
    }

    @Test
    void aDuplicateIdFailsAtLoadTime() {
        String json = """
                {
                  "schema": 1,
                  "groups": [{"id": "runtime", "label": "运行时"}],
                  "components": [
                    {"id": "runtime.cpu", "label": "CPU", "group": "runtime",
                     "hardware": ["cpu"], "requires": [], "conflicts": [],
                     "sizeMb": 0, "optional": false, "description": "", "install": ""},
                    {"id": "runtime.cpu", "label": "CPU again", "group": "runtime",
                     "hardware": ["cpu"], "requires": [], "conflicts": [],
                     "sizeMb": 0, "optional": false, "description": "", "install": ""}
                  ]
                }
                """;
        assertThrows(IllegalStateException.class,
                () -> ComfyManifest.parse(new StringReader(json)));
    }
}
