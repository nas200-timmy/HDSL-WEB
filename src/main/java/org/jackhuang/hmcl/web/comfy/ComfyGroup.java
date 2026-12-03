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

/// One collapsible tier of the ComfyUI component tree.
///
/// The order of `groups` in the manifest is the install order (runtime →
/// framework → nodes → models), so the SPA can render the tree and the
/// backend can order the plan from the same list.
///
/// @param id          stable tier id
/// @param label       human label for the group header
/// @param description what belongs in this tier
@NotNullByDefault
public record ComfyGroup(String id, String label, String description) {

    public ComfyGroup {
        description = description == null ? "" : description;
    }
}
