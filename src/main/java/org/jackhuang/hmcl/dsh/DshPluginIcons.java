/*
 * HDSL
 * Copyright (C) 2026  HDSL contributors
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
package org.jackhuang.hmcl.dsh;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// The icon file a plugin package declares for itself in `package.json` (`"icon": "./icon.svg"`).
///
/// Only a small relative image file inside the package's real directory is accepted: absolute
/// paths and `scheme:` values are refused, symlinks resolving outside the package are refused,
/// and files over 256 KiB are refused. Returns the resolved real path so a caller serving it
/// cannot be redirected outside the package afterwards.
@NotNullByDefault
public final class DshPluginIcons {

    private static final long MAX_ICON_BYTES = 256 * 1024;
    private static final Set<String> FORMATS = Set.of("svg", "png", "jpg", "jpeg", "webp");
    private static final Pattern SCHEME = Pattern.compile("^[A-Za-z][A-Za-z\\d+.-]*:");

    private DshPluginIcons() {
    }

    /// Resolves the package's declared icon, or `null` when absent or unsafe.
    ///
    /// @param packageDirectory the package root directory
    /// @return the real path of a regular image file inside the package, or `null`
    public static @Nullable Path iconFile(Path packageDirectory) {
        Path manifestPath = packageDirectory.resolve("package.json");
        if (!Files.isRegularFile(manifestPath)) {
            return null;
        }
        JsonObject manifest;
        try {
            manifest = org.jackhuang.hmcl.util.gson.JsonUtils.fromJsonFile(manifestPath, JsonObject.class);
        } catch (IOException | RuntimeException e) {
            LOG.warning("Could not read plugin manifest " + manifestPath + ": " + e.getMessage());
            return null;
        }
        if (manifest == null) {
            return null;
        }

        JsonElement declared = manifest.get("icon");
        if (declared == null || !declared.isJsonPrimitive() || !declared.getAsJsonPrimitive().isString()) {
            return null;
        }
        String icon = declared.getAsString().trim();
        if (icon.isEmpty() || SCHEME.matcher(icon).find()) {
            return null;
        }
        if (!FORMATS.contains(extensionOf(icon))) {
            return null;
        }

        Path relative;
        try {
            relative = Path.of(icon);
        } catch (RuntimeException e) {
            return null;
        }
        if (relative.isAbsolute()) {
            return null;
        }

        try {
            Path root = packageDirectory.toRealPath();
            Path file = root.resolve(relative).normalize().toRealPath();
            if (!file.startsWith(root) || !Files.isRegularFile(file)) {
                return null;
            }
            if (Files.size(file) > MAX_ICON_BYTES) {
                LOG.warning("Plugin icon is larger than 256 KiB, skipping: " + icon);
                return null;
            }
            return file;
        } catch (IOException | RuntimeException e) {
            LOG.warning("Could not resolve plugin icon " + icon + " in " + packageDirectory
                    + ": " + e.getMessage());
            return null;
        }
    }

    /// The MIME type of a file `iconFile` returned, or `application/octet-stream` for none.
    public static String mimeType(Path iconFile) {
        String name = iconFile.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".svg")) {
            return "image/svg+xml";
        }
        if (name.endsWith(".png")) {
            return "image/png";
        }
        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (name.endsWith(".webp")) {
            return "image/webp";
        }
        return "application/octet-stream";
    }

    private static String extensionOf(String path) {
        int dot = path.lastIndexOf('.');
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        if (dot < 0 || dot <= slash + 1) {
            return "";
        }
        return path.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
