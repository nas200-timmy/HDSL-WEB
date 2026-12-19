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
    /// The catalogue as the page reads it, built once per refresh.
    private @Nullable String cachedJson;
    /// The same document gzipped: thirteen megabytes of JSON compress to about one.
    private @Nullable byte[] cachedGzip;
    private long cachedAtMillis;
    /// One background refresh at a time.
    private boolean refreshing;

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
        try {
            synchronized (cacheLock) {
                long now = System.currentTimeMillis();
                boolean fresh = cachedJson != null && now - cachedAtMillis < CACHE_TTL_MILLIS;
                if (refresh) {
                    remember(DshPluginCatalog.fetch(), now);
                } else if (!fresh) {
                    if (cachedJson == null) {
                        // After a restart the kept copy is already on disk and answers in a
                        // second or two. Draw it at once and refresh behind the page: the
                        // document is tens of megabytes and takes tens of seconds to arrive,
                        // which is what makes the market look broken on every expiry.
                        DshPluginCatalog.Catalog kept = DshPluginCatalog.readCachedCopy();
                        if (kept != null) {
                            remember(kept, now);
                        }
                    }
                    if (cachedJson != null) {
                        refreshInBackground();
                    } else {
                        remember(DshPluginCatalog.fetch(), now);
                    }
                }
            }
        } catch (DshException e) {
            Json.error(response, HttpServletResponse.SC_BAD_GATEWAY, e.getMessage());
            return;
        }
        writeCatalog(request, response);
    }

    /// Builds the response document once and keeps it, plain and gzipped.
    private void remember(DshPluginCatalog.Catalog catalog, long now) {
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
        body.addProperty("updated", catalog.updated());
        body.add("plugins", plugins);
        cachedJson = Json.toJsonPreservingNulls(body);
        cachedGzip = gzip(cachedJson);
        cachedAtMillis = now;
    }

    /// One fetch at a time, off the request thread.
    private void refreshInBackground() {
        if (refreshing) {
            return;
        }
        refreshing = true;
        Thread worker = new Thread(() -> {
            try {
                DshPluginCatalog.Catalog fresh = DshPluginCatalog.fetch();
                synchronized (cacheLock) {
                    remember(fresh, System.currentTimeMillis());
                }
            } catch (DshException | RuntimeException e) {
                org.jackhuang.hmcl.util.logging.Logger.LOG.info(
                        "Could not refresh the plugin catalogue: " + e.getMessage());
            } finally {
                synchronized (cacheLock) {
                    refreshing = false;
                }
            }
        }, "plugin-catalog-refresh");
        worker.setDaemon(true);
        worker.start();
    }

    private void writeCatalog(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String json;
        byte[] gzip;
        synchronized (cacheLock) {
            json = cachedJson;
            gzip = cachedGzip;
        }
        if (json == null) {
            Json.error(response, HttpServletResponse.SC_BAD_GATEWAY, "the plugin catalogue is empty");
            return;
        }
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType(Json.CONTENT_TYPE);
        String accept = request.getHeader("Accept-Encoding");
        if (gzip != null && accept != null && accept.contains("gzip")) {
            response.setHeader("Content-Encoding", "gzip");
            response.setHeader("Vary", "Accept-Encoding");
            response.setContentLength(gzip.length);
            response.getOutputStream().write(gzip);
        } else {
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write(json);
        }
    }

    private static byte[] gzip(String text) {
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            try (java.util.zip.GZIPOutputStream zip = new java.util.zip.GZIPOutputStream(out)) {
                zip.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            return out.toByteArray();
        } catch (IOException e) {
            // Compression is an optimisation; the uncompressed path still works.
            return null;
        }
    }
}
