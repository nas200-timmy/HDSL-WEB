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

import org.jetbrains.annotations.NotNullByDefault;

import java.util.List;

/// One selectable item in the ComfyUI component tree
/// (`src/main/resources/comfy/components.json`).
///
/// The tree has four tiers — runtime → framework → nodes → models — but the
/// manifest itself is a flat list: [#group()] names the tier and [#requires()]
/// is the only thing that links items. That keeps dependency resolution a
/// graph walk instead of a second hierarchy to keep in sync.
///
/// @param id          stable identifier, also the value the API accepts
/// @param label       human label shown in the picker
/// @param group       tier id (`runtime`, `framework`, `nodes`, `models`)
/// @param hardware    machine tags this component can run on
/// @param requires    component ids that are pulled in automatically
/// @param conflicts   component ids that cannot be selected together
/// @param sizeMb      approximate installed size in MiB; `0` means "no bytes of
///                    its own" (a runtime switch is just a wheel source)
/// @param optional    whether a recommended install may leave it out
/// @param description what it is, in the user's language
/// @param install     the command or upstream reference the real installer
///                    would run; never executed by the plan/install endpoints
@NotNullByDefault
public record ComfyComponent(
        String id,
        String label,
        String group,
        List<String> hardware,
        List<String> requires,
        List<String> conflicts,
        long sizeMb,
        boolean optional,
        String description,
        String install) {

    public ComfyComponent {
        hardware = hardware == null ? List.of() : List.copyOf(hardware);
        requires = requires == null ? List.of() : List.copyOf(requires);
        conflicts = conflicts == null ? List.of() : List.copyOf(conflicts);
        description = description == null ? "" : description;
        install = install == null ? "" : install;
    }
}
