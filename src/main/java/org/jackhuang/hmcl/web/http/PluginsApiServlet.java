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
    /// One fetch (foreground-forced or background) at a time: concurrent callers share
    /// the in-flight future instead of starting a second 20-40s download.
    private java.util.concurrent.@Nullable CompletableFuture<DshPluginCatalog.Catalog> inFlight;
    /// 递增的拉取发起票据号：只有更晚发起的拉取结果才允许覆盖缓存（防止慢的旧请求后完成覆盖新结果）。
    private long fetchTicketSeq;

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
            // turning this into a registry crawler. 冷缓存时每个 packument 都是一次
            // 网络请求：并发 6 路查询，整批设置 12s 时间预算（未返回的按 unknown 回填，
            // 不让个别慢包把整页卡死）。
            java.util.List<String> batch = new java.util.ArrayList<>();
            int remaining = 40;
            for (String raw : specs.split(",")) {
                String spec = raw.trim();
                if (spec.isEmpty() || remaining-- <= 0) continue;
                batch.add(spec);
            }
            if (!batch.isEmpty()) {
                java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(
                        Math.min(6, batch.size()), r -> {
                            Thread t = new Thread(r, "plugin-fits-check");
                            t.setDaemon(true);
                            return t;
                        });
                try {
                    java.util.concurrent.CompletionService<java.util.Map.Entry<String, JsonObject>> cs =
                            new java.util.concurrent.ExecutorCompletionService<>(pool);
                    int expected = 0;
                    for (String spec : batch) {
                        cs.submit(() -> {
                            try {
                                return java.util.Map.entry(spec, fitOf(spec, instance, core));
                            } catch (RuntimeException e) {
                                JsonObject unknown = new JsonObject();
                                unknown.addProperty("fit", "unknown");
                                return java.util.Map.entry(spec, unknown);
                            }
                        });
                        expected++;
                    }
                    long deadline = System.currentTimeMillis() + 12_000L;
                    java.util.Map<String, JsonObject> collected = new java.util.HashMap<>();
                    for (int i = 0; i < expected; i++) {
                        long left = deadline - System.currentTimeMillis();
                        java.util.concurrent.Future<java.util.Map.Entry<String, JsonObject>> f =
                                left > 0 ? cs.poll(left, java.util.concurrent.TimeUnit.MILLISECONDS) : null;
                        if (f == null) break;
                        try {
                            var entry = f.get();
                            collected.put(entry.getKey(), entry.getValue());
                        } catch (java.util.concurrent.ExecutionException ignored) {
                        }
                    }
                    pool.shutdownNow();
                    for (String spec : batch) {
                        JsonObject entry = collected.get(spec);
                        if (entry == null) {
                            entry = new JsonObject();
                            entry.addProperty("fit", "unknown");
                            entry.addProperty("reason", "registry 查询超时，稍后重试");
                        }
                        result.add(spec, entry);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    pool.shutdownNow();
                }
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
            // 所有网络 fetch 都在 cacheLock 外面执行：读取缓存的标签页不会被 20-40s 的
            // 强制刷新卡住（缓存 JSON/gzip 只在 publish 的极短临界区内原子替换）。
            boolean hasCache;
            synchronized (cacheLock) {
                hasCache = cachedJson != null;
            }
            if (refresh) {
                awaitFetch(startSharedFetch());
            } else if (!hasCache) {
                // 冷启动（无内存缓存）：先看磁盘保留副本，有就立刻返回并后台刷新；
                // 磁盘也没有才在锁外同步拉一次。
                DshPluginCatalog.Catalog kept = DshPluginCatalog.readCachedCopy();
                if (kept != null) {
                    CatalogDoc keptDoc = buildDoc(kept, System.currentTimeMillis());
                    synchronized (cacheLock) {
                        if (cachedJson == null) applyDoc(keptDoc);
                    }
                    startSharedFetch(); // 后台静默刷新，不阻塞请求
                } else {
                    awaitFetch(startSharedFetch());
                }
            } else {
                boolean fresh;
                synchronized (cacheLock) {
                    fresh = cachedAtMillis > 0
                            && System.currentTimeMillis() - cachedAtMillis < CACHE_TTL_MILLIS;
                }
                if (!fresh) startSharedFetch(); // 过期但有旧缓存：后台刷新，先秒回旧数据
            }
        } catch (DshException e) {
            Json.error(response, HttpServletResponse.SC_BAD_GATEWAY, e.getMessage());
            return;
        }
        writeCatalog(request, response);
    }

    private static void awaitFetch(java.util.concurrent.CompletableFuture<DshPluginCatalog.Catalog> future)
            throws DshException {
        try {
            future.get(120, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new DshException("catalog refresh timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DshException("catalog refresh interrupted");
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof DshException de) throw de;
            throw new DshException(cause == null ? "catalog fetch failed" : String.valueOf(cause.getMessage()));
        }
    }

    /// 单飞发起或复用一次在途 fetch。拉取、JSON/gzip 构建都在锁外进行；
    /// 缓存写入放在任务体内部最后一步，保证 future.get() 返回时新缓存已生效，
    /// 不存在回调尚未执行导致读到空缓存的时序窗口。
    private java.util.concurrent.CompletableFuture<DshPluginCatalog.Catalog> startSharedFetch() {
        synchronized (cacheLock) {
            if (inFlight != null && !inFlight.isDone()) {
                return inFlight;
            }
            final long ticket = ++fetchTicketSeq;
            java.util.concurrent.CompletableFuture<DshPluginCatalog.Catalog> future =
                    new java.util.concurrent.CompletableFuture<>();
            inFlight = future;
            Thread worker = new Thread(() -> {
                try {
                    DshPluginCatalog.Catalog fresh = DshPluginCatalog.fetch();
                    CatalogDoc doc = buildDoc(fresh, System.currentTimeMillis());
                    synchronized (cacheLock) {
                        if (lastAppliedTicket < ticket) {
                            applyDoc(doc);
                            lastAppliedTicket = ticket;
                        }
                        inFlight = null;
                    }
                    future.complete(fresh);
                } catch (Throwable err) {
                    synchronized (cacheLock) {
                        inFlight = null;
                    }
                    future.completeExceptionally(err);
                }
            }, "plugin-catalog-refresh");
            worker.setDaemon(true);
            worker.start();
            return future;
        }
    }

    private long lastAppliedTicket;

    private record CatalogDoc(String json, byte[] gzip, long at) {}

    /// 在 cacheLock 外构建序列化 JSON 和 gzip（纯 CPU，不持锁）。
    private static CatalogDoc buildDoc(DshPluginCatalog.Catalog catalog, long now) {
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
        String json = Json.toJsonPreservingNulls(body);
        return new CatalogDoc(json, gzip(json), now);
    }

    /// 临界区内只做三个引用赋值，纳秒级完成（调用方持有 cacheLock）。
    private void applyDoc(CatalogDoc doc) {
        cachedJson = doc.json();
        cachedGzip = doc.gzip();
        cachedAtMillis = doc.at();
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
