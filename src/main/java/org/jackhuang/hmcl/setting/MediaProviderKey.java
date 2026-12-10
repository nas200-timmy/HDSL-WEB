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
package org.jackhuang.hmcl.setting;

import org.jetbrains.annotations.Nullable;

/// One media-provider key saved in the panel.
///
/// <p>The panel is the only owner of image/video provider keys: Studio reads them
/// at launch and never writes its own copy in managed mode. `provider` is the
/// Studio provider id (`minimax-image`, `fal`, …) so the two sides agree without
/// a second mapping table.
///
/// @param provider  Studio provider id
/// @param apiKey    the key itself
/// @param baseUrl   an endpoint override, or null for the provider default
/// @param label     what the person calls this key, or null
/// @param createdAt when it was saved, epoch millis
public record MediaProviderKey(String provider, String apiKey, @Nullable String baseUrl,
                               @Nullable String label, long createdAt) {
}
