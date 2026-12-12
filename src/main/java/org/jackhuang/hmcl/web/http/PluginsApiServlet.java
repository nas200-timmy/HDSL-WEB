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
package org.jackhuang.hmcl.web.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jackhuang.hmcl.dsh.DshException;
import org.jackhuang.hmcl.dsh.DshPluginCatalog;
import org.jackhuang.hmcl.dsh.DshPluginVersions;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;

/// The catalogue half of the plugin REST surface, mapped at `/api/plugins/*`:
///
/// - `GET /api/plugins/catalog` — the community catalogue, kept in memory for
///   ten minutes; `?refresh=1` forces a fetch. A failed fetch is a 502: the
///   catalogue lives upstream, and this server is its gateway.
///
/// Instance-level plugin management hangs off `/api/instances/{id}/plugins`,
/// in [InstancesApiServlet].
@NotNullByDefault
public final class PluginsApiServlet extends HttpServlet {

    /// How long a fetched catalogue is served without asking upstream again.
    private static final long CACHE_TTL_MILLIS = java.time.Duration.ofMinutes(10).toMillis();

    private final Object cacheLock = new Object();
    private @Nullable DshPluginCatalog.Catalog cached;
    private long cachedAtMillis;

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String path = request.getPathInfo();
        if (path == null || path.isEmpty() || "/".equals(path)) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "not found");
            return;
        }
        if ("/catalog".equals(path)) {
            catalog(request, response);
            return;
        }
        if ("/first-party".equals(path)) {
            firstParty(response);
            return;
        }
        if ("/fits".equals(path)) {
            fits(request, response);
            return;
        }
        Json.error(response, HttpServletResponse.SC_NOT_FOUND, "not found");
    }

    /// The plugins this panel ships inside its own jar.
    ///
    /// The plugin tab lists them next to the community catalogue because they are
    /// the only entries whose install needs no registry: the tarball is in the jar.
    private void firstParty(HttpServletResponse response) throws IOException {
        JsonArray plugins = new JsonArray();
        for (org.jackhuang.hmcl.dsh.FirstPartyPlugins.Bundled bundled
                : org.jackhuang.hmcl.dsh.FirstPartyPlugins.all()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("packageName", bundled.name());
            entry.addProperty("version", bundled.version());
            entry.addProperty("bundled", true);
            plugins.add(entry);
        }
        JsonObject body = new JsonObject();
        body.add("plugins", plugins);
        Json.write(response, body);
    }

    /// Whether a batch of catalogue entries can be installed on one instance.
    ///
    /// The catalogue document carries no `engines` — only the package's registry
    /// document does — so this asks the registry per spec. The page sends what it is
    /// about to draw, in batches, and `DshPackageRegistry` keeps both a memory and a
    /// disk copy, so scrolling a page does not turn into a request per card per visit.
    ///
    /// `specs` is comma-separated `name@version`. An entry that declares nothing about
    /// the harness answers `unknown` rather than "no": the page shows it, marked as
    /// undeclared, the same way the marketplace does.
    private void fits(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String instanceId = request.getParameter("instance");
        org.jackhuang.hmcl.dsh.DshInstance instance =
                instanceId == null ? null : org.jackhuang.hmcl.dsh.DshInstanceManager.find(instanceId);
        if (instance == null) {
            Json.error(response, HttpServletResponse.SC_NOT_FOUND, "instance not found");
            return;
        }
        JsonObject result = new JsonObject();
        String specs = request.getParameter("specs");
        if (specs != null && !specs.isBlank()) {
            java.util.Map<String, String> core =
                    org.jackhuang.hmcl.dsh.DshPluginRequirements.coreVersions(instance);
            // A page draws tens of cards, not thousands; the cap keeps a caller from
            // turning this into a registry crawler.
            int remaining = 40;
            for (String raw : specs.split(",")) {
                String spec = raw.trim();
                if (spec.isEmpty() || remaining-- <= 0) {
                    continue;
                }
                result.add(spec, fitOf(spec, instance, core));
            }
        }
        JsonObject body = new JsonObject();
        body.add("fits", result);
        Json.write(response, body);
    }

    /// One spec's answer: `fits` / `not` / `unknown`, plus the declaration that said so.
    private static JsonObject fitOf(String spec, org.jackhuang.hmcl.dsh.DshInstance instance,
                                    java.util.Map<String, String> core) {
        JsonObject result = new JsonObject();
        int at = spec.lastIndexOf('@');
        String name = at > 0 ? spec.substring(0, at) : spec;
        String version = at > 0 ? spec.substring(at + 1) : null;

        JsonObject document = org.jackhuang.hmcl.dsh.DshPackageRegistry.packument(name, false);
        if (document == null) {
            result.addProperty("fit", "unknown");
            result.addProperty("reason", "registry 上没有这个包");
            return result;
        }
        java.util.List<org.jackhuang.hmcl.dsh.DshPluginVersions.Published> versions =
                org.jackhuang.hmcl.dsh.DshPluginVersions.read(document);
        org.jackhuang.hmcl.dsh.DshPluginVersions.Published target = null;
        for (org.jackhuang.hmcl.dsh.DshPluginVersions.Published published : versions) {
            if (published.version().equals(version)) {
                target = published;
                break;
            }
        }
        if (target == null && !versions.isEmpty()) {
            target = versions.get(0);
        }
        if (target == null) {
            result.addProperty("fit", "unknown");
            result.addProperty("reason", "registry 上没有已发布的版本");
            return result;
        }
        DshPluginVersions.Fit fit = DshPluginVersions.fitOf(target, instance.version(), core);
        result.addProperty("fit", switch (fit) {
            case FITS -> "fits";
            case NOT_FITS -> "not";
            case UNCLAIMED -> "unknown";
        });
        result.addProperty("version", target.version());
        if (target.enginesRange() != null) {
            result.addProperty("requiresDsh", target.enginesRange());
        }
        return result;
    }

    private void catalog(HttpServletRequest request, HttpServletResponse response) throws IOException {
        boolean refresh = "1".equals(request.getParameter("refresh"))
                || "true".equals(request.getParameter("refresh"));
        DshPluginCatalog.Catalog catalog;
        synchronized (cacheLock) {
            long now = System.currentTimeMillis();
            if (!refresh && cached != null && now - cachedAtMillis < CACHE_TTL_MILLIS) {
                catalog = cached;
            } else {
                try {
                    catalog = DshPluginCatalog.fetch();
                } catch (DshException e) {
                    Json.error(response, HttpServletResponse.SC_BAD_GATEWAY, e.getMessage());
                    return;
                }
                cached = catalog;
                cachedAtMillis = now;
            }
        }

        JsonArray plugins = new JsonArray();
        for (DshPluginCatalog.Plugin plugin : catalog.plugins()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("name", plugin.name());
            entry.addProperty("owner", plugin.owner());
            entry.addProperty("url", plugin.url());
            entry.addProperty("category", plugin.category());
            entry.add("description", plugin.description() == null
                    ? JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(plugin.description()));
            entry.add("descriptionZh", plugin.descriptionZh() == null
                    ? JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(plugin.descriptionZh()));
            entry.add("npm", plugin.npm() == null
                    ? JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(plugin.npm()));
            entry.add("version", plugin.version() == null
                    ? JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(plugin.version()));
            entry.addProperty("stars", plugin.stars());
            entry.addProperty("downloads", plugin.downloads());
            entry.add("tarball", plugin.tarball() == null
                    ? JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(plugin.tarball()));
            entry.add("added", plugin.added() == null
                    ? JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(plugin.added()));
            plugins.add(entry);
        }
        JsonObject body = new JsonObject();
        body.add("plugins", plugins);
        Json.writePreservingNulls(response, body);
    }
}
