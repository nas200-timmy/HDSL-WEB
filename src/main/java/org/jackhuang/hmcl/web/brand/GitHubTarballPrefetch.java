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

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.logging.Logger;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/// Pre-downloads direct dependencies that `package.json` pins to an absolute
/// `github.com/.../releases/download/...` `.tgz` URL before `npm ci` runs.
///
/// Why this exists: `--registry=npmmirror` cannot mirror an absolute URL
/// dependency (`claude-web` pins `claude-web-engine` that way). On hosts where
/// GitHub Releases trickle at ~40 KB/s or reset mid-transfer, `npm ci` sits on
/// `silly tarball no local data for ...` until it times out, and `npm ci` wipes
/// `node_modules` on every retry so nothing partial is ever reused.
///
/// Instead we download that small set of tarballs once through mirror candidates,
/// verify each against the `integrity` (sha512-…) recorded in `package-lock.json`,
/// cache them by digest under `<brandRoot>/cache/github-tarballs/`, and point
/// `package.json` / `package-lock.json` at the verified local `file:` URI for the
/// duration of `npm ci`. `installGitHub` restores both manifests afterwards so
/// the installed release never references a build-time absolute path.
@NotNullByDefault
final class GitHubTarballPrefetch {

    private static final String RELEASES_PREFIX = "https://github.com";
    private static final String DEFAULT_PROXY_PREFIX = "https://gh-proxy.com/";

    private GitHubTarballPrefetch() {
    }

    /// A tarball dependency pinned by URL in root `package.json` and its lock integrity.
    record TarballRef(String name, String originalUrl, String integrity) {
    }

    /// Outcome of pre-fetching: how many URLs were replaced with local files and
    /// which originals to restore once `npm ci` finishes.
    record Rewritten(List<String> restored) {
    }

    /// Reads root dependencies whose spec is a GitHub Release `.tgz` URL, paired
    /// with the `integrity` from `package-lock.json` (`packages["node_modules/<name>"]`).
    static List<TarballRef> findTarballRefs(Path projectDir) {
        Path pkgFile = projectDir.resolve("package.json");
        Path lockFile = projectDir.resolve("package-lock.json");
        if (!Files.isRegularFile(pkgFile) || !Files.isRegularFile(lockFile)) {
            return List.of();
        }
        try {
            JsonObject pkg = JsonParser.parseString(Files.readString(pkgFile, StandardCharsets.UTF_8))
                    .getAsJsonObject();
            JsonObject lock = JsonParser.parseString(Files.readString(lockFile, StandardCharsets.UTF_8))
                    .getAsJsonObject();
            JsonObject packages = lock.has("packages") && lock.get("packages").isJsonObject()
                    ? lock.getAsJsonObject("packages") : new JsonObject();
            List<TarballRef> refs = new ArrayList<>();
            for (String section : List.of("dependencies", "optionalDependencies")) {
                if (!pkg.has(section) || !pkg.get(section).isJsonObject()) {
                    continue;
                }
                for (Map.Entry<String, JsonElement> entry : pkg.getAsJsonObject(section).entrySet()) {
                    String spec = entry.getValue().isJsonPrimitive()
                            ? entry.getValue().getAsString() : "";
                    if (!isGithubReleaseTarballUrl(spec)) {
                        continue;
                    }
                    String integrity = integrityOf(packages, entry.getKey());
                    refs.add(new TarballRef(entry.getKey(), spec, integrity));
                }
            }
            return refs;
        } catch (RuntimeException | IOException e) {
            Logger.LOG.warning("Could not inspect package.json for GitHub tarball dependencies: " + e.getMessage());
            return List.of();
        }
    }

    private static String integrityOf(JsonObject packages, String name) {
        String key = "node_modules/" + name;
        if (packages.has(key) && packages.get(key).isJsonObject()) {
            JsonObject node = packages.getAsJsonObject(key);
            if (node.has("integrity") && node.get("integrity").isJsonPrimitive()) {
                return node.get("integrity").getAsString();
            }
        }
        return "";
    }

    static boolean isGithubReleaseTarballUrl(@Nullable String url) {
        return url != null
                && url.startsWith(RELEASES_PREFIX + "/")
                && url.contains("/releases/download/")
                && url.endsWith(".tgz");
    }

    /// Candidate URLs to try in order: an explicit operator mirror/proxy first,
    /// then the configured brand release base when it targets the same repo's
    /// mirror shape, then the public `gh-proxy.com` relay, and finally upstream.
    static List<String> candidateUrls(String originalUrl, @Nullable String configuredMirrorBase) {
        LinkedHashMap<String, Boolean> seen = new LinkedHashMap<>();
        String envProxy = firstNonBlank(System.getenv("HDSL_GITHUB_PROXY"), System.getenv("GH_PROXY_BASE"));
        if (envProxy != null) {
            addProxyCandidate(seen, envProxy, originalUrl);
        }
        if (configuredMirrorBase != null && !configuredMirrorBase.isBlank()
                && !configuredMirrorBase.startsWith(RELEASES_PREFIX)) {
            addProxyCandidate(seen, configuredMirrorBase, originalUrl);
        }
        addProxyCandidate(seen, DEFAULT_PROXY_PREFIX, originalUrl);
        addProxyCandidate(seen, RELEASES_PREFIX, originalUrl);
        return List.copyOf(seen.keySet());
    }

    private static void addProxyCandidate(Map<String, Boolean> out, String base, String originalUrl) {
        String trimmed = base.trim().replaceAll("/+$", "");
        if (trimmed.isEmpty()) {
            return;
        }
        // Release-base mirrors that mirror `<base>/<tag>/<asset>` (e.g. NJU) vs
        // full-URL relay prefixes (`https://gh-proxy.com/<full-url>`).
        if (trimmed.startsWith(RELEASES_PREFIX)) {
            out.put(originalUrl, Boolean.TRUE);
            return;
        }
        out.put(trimmed + "/" + originalUrl, Boolean.TRUE);
    }

    private static @Nullable String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    static boolean matchesIntegrity(Path file, @Nullable String integrity) {
        if (integrity == null || !integrity.startsWith("sha512-")) {
            // Without a lock hash we refuse to trust a third-party relay copy.
            return false;
        }
        try {
            byte[] expected = Base64.getDecoder().decode(integrity.substring("sha512-".length()));
            MessageDigest digest = MessageDigest.getInstance("SHA-512");
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buf = new byte[64 * 1024];
                int read;
                while ((read = in.read(buf)) >= 0) {
                    digest.update(buf, 0, read);
                }
            }
            byte[] actual = digest.digest();
            return MessageDigest.isEqual(expected, actual);
        } catch (IllegalArgumentException | IOException | NoSuchAlgorithmException e) {
            return false;
        }
    }

    private static String cacheKey(String integrity) {
        String hash = integrity.startsWith("sha512-") ? integrity.substring("sha512-".length()) : integrity;
        return hash.replaceAll("[^A-Za-z0-9_-]", "_") + ".tgz";
    }

    /// Downloads every ref with a verified sha512 into `cacheDir`. Returns the
    /// subset of refs that succeeded (and are verified); callers only rewrite
    /// those URLs, so an unfetchable ref falls back to plain `npm ci`.
    static List<TarballRef> fetchVerified(List<TarballRef> refs, Path cacheDir,
                                          @Nullable String configuredMirrorBase,
                                          Consumer<String> progress) {
        List<TarballRef> ok = new ArrayList<>();
        if (refs.isEmpty()) {
            return ok;
        }
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15))
                .build();
        for (TarballRef ref : refs) {
            if (ref.integrity() == null || !ref.integrity().startsWith("sha512-")) {
                progress.accept("Skipping local pre-fetch for " + ref.name()
                        + " (no sha512 integrity in package-lock.json)");
                continue;
            }
            Path cached = cacheDir.resolve(cacheKey(ref.integrity()));
            if (Files.isRegularFile(cached) && matchesIntegrity(cached, ref.integrity())) {
                progress.accept("Using cached " + ref.name() + " (integrity verified)");
                ok.add(ref);
                continue;
            }
            Path temp = cacheDir.resolve(cacheKey(ref.integrity()) + ".part");
            boolean got = false;
            for (String candidate : candidateUrls(ref.originalUrl(), configuredMirrorBase)) {
                progress.accept("Downloading " + ref.name() + " from " + hostOf(candidate));
                FileUtils.deleteQuietly(temp);
                try {
                    HttpRequest request = HttpRequest.newBuilder(URI.create(candidate))
                            .timeout(Duration.ofMinutes(3))
                            .GET()
                            .build();
                    HttpResponse<Path> response = client.send(request, HttpResponse.BodyHandlers.ofFile(temp));
                    if (response.statusCode() / 100 == 2 && matchesIntegrity(temp, ref.integrity())) {
                        Files.createDirectories(cacheDir);
                        Files.move(temp, cached, StandardCopyOption.REPLACE_EXISTING);
                        got = true;
                        break;
                    }
                    Logger.LOG.warning("GitHub tarball candidate failed integrity or status check: " + candidate);
                } catch (IOException | InterruptedException | RuntimeException e) {
                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    Logger.LOG.warning("GitHub tarball download failed (" + candidate + "): " + e.getMessage());
                } finally {
                    FileUtils.deleteQuietly(temp);
                }
            }
            if (got) {
                ok.add(ref);
            } else {
                progress.accept("Could not pre-fetch " + ref.name()
                        + " from mirrors; npm ci will try the original URL");
            }
        }
        return ok;
    }

    private static String hostOf(String url) {
        try {
            String host = URI.create(url).getHost();
            return host != null ? host : url;
        } catch (RuntimeException e) {
            return url;
        }
    }

    /// Replaces the verified tarballs' original URLs in `package.json` and
    /// `package-lock.json` with their local `file:` URI. Returns an action that
    /// restores the exact original bytes (safe to call from a `finally` block).
    static Runnable rewriteToLocalFiles(Path projectDir, List<TarballRef> verified, Path cacheDir)
            throws IOException {
        Path pkg = projectDir.resolve("package.json");
        Path lock = projectDir.resolve("package-lock.json");
        byte[] originalPkg = Files.readAllBytes(pkg);
        byte[] originalLock = Files.readAllBytes(lock);
        String pkgText = new String(originalPkg, StandardCharsets.UTF_8);
        String lockText = new String(originalLock, StandardCharsets.UTF_8);
        for (TarballRef ref : verified) {
            Path local = cacheDir.resolve(cacheKey(ref.integrity()));
            String fileUri = local.toUri().toString();
            pkgText = pkgText.replace("\"" + ref.originalUrl() + "\"", "\"" + escapeJson(fileUri) + "\"");
            lockText = lockText.replace("\"resolved\": \"" + ref.originalUrl() + "\"",
                    "\"resolved\": \"" + escapeJson(fileUri) + "\"");
            // Some npm lock writers emit compact JSON without spaces after colons.
            lockText = lockText.replace("\"resolved\":\"" + ref.originalUrl() + "\"",
                    "\"resolved\":\"" + escapeJson(fileUri) + "\"");
        }
        Files.writeString(pkg, pkgText, StandardCharsets.UTF_8);
        Files.writeString(lock, lockText, StandardCharsets.UTF_8);
        return () -> {
            try {
                Files.write(pkg, originalPkg);
                Files.write(lock, originalLock);
            } catch (IOException e) {
                Logger.LOG.warning("Could not restore package.json / package-lock.json after npm ci: "
                        + e.getMessage());
            }
        };
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
