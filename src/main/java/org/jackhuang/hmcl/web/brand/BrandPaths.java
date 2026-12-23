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

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;

/// Where a brand's instances and releases live, reachable from the proxy.
///
/// The proxy runs outside `BrandApiServlet`'s constructor, but it needs the
/// same two answers for the OpenCode 2.x source UI: which instance is this, and
/// where is its built `app-dist`. Binding the data directory once at startup
/// keeps the lookup in one place instead of threading a config through the
/// servlet graph.
@NotNullByDefault
public final class BrandPaths {

    private static volatile @Nullable Path dataDir;

    private BrandPaths() {
    }

    /// Binds the panel's data directory. Called once by `BrandApiServlet`.
    ///
    /// @param directory the data directory
    public static void bind(Path directory) {
        dataDir = directory;
    }

    /// The brand's directory under `<data>/brands`.
    ///
    /// @param brand the brand
    /// @return the directory, or `null` before binding
    public static @Nullable Path root(Brand brand) {
        Path base = dataDir;
        return base == null ? null : base.resolve("brands").resolve(brand.id());
    }

    /// The panel's data directory, once [BrandApiServlet] has bound it.
    ///
    /// Launch plans use it to reach panel-level settings (the transcode media
    /// root, for one) without threading a `ServerConfig` through the graph.
    public static @Nullable Path dataDir() {
        return dataDir;
    }

    /// Finds one OpenCode instance by its id.
    ///
    /// @param instanceId the instance id
    /// @return the instance, or `null` when it is not an OpenCode instance
    public static @Nullable BrandInstance openCode(String instanceId) {
        Path root = root(Brand.OPENCODE);
        if (root == null) {
            return null;
        }
        return new BrandInstanceManager(Brand.OPENCODE, root.resolve("instances")).find(instanceId);
    }

    /// The built source UI of one instance, for OpenCode 2.4–2.5 whose Vite SPA
    /// is built from source. OpenCode 2.6+ serves its bundled Rune Web from `serve`.
    ///
    /// @param instanceId the instance id
    /// @return the `app-dist` directory, or `null`
    public static @Nullable Path sourceDist(String instanceId) {
        BrandInstance instance = openCode(instanceId);
        Path root = root(Brand.OPENCODE);
        if (instance == null || root == null || !OpenCodeSource.isSource(instance.version())) {
            return null;
        }
        return OpenCodeSource.dist(root, instance.version());
    }

    /// Whether the instance serves the source-built OpenCode UI from panel disk.
    public static boolean isOpenCodeSource(String instanceId) {
        BrandInstance instance = openCode(instanceId);
        return instance != null && OpenCodeSource.isSource(instance.version());
    }

    /// Whether the instance is OpenCode 2.x (`serve` with Basic auth), covering
    /// both source-built (2.4–2.5) and bundled Rune Web (2.6+).
    public static boolean isOpenCodeV2(String instanceId) {
        BrandInstance instance = openCode(instanceId);
        return instance != null && OpenCodeSource.isV2(instance.version());
    }

    /// Whether the instance serves OpenCode 2.6+'s bundled Rune Web from `serve`.
    public static boolean isOpenCodeBundledWeb(String instanceId) {
        BrandInstance instance = openCode(instanceId);
        return instance != null && OpenCodeSource.bundledWeb(instance.version());
    }
}
