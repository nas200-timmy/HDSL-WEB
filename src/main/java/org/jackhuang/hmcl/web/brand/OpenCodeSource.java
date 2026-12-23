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

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import kala.compress.archivers.tar.TarArchiveEntry;
import kala.compress.archivers.tar.TarArchiveInputStream;
import org.jackhuang.hmcl.dsh.BunRuntimeManager;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.SafePaths;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.util.platform.OutboundTls;
import org.jackhuang.hmcl.util.platform.Privileges;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// The OpenCode 2.x web UI, built from the tag's source instead of shipped in
/// the binary.
///
/// The 2.x CLI serves an SPA built for the root (`_assets/`, `icons/`, a
/// `<base>`-less history router). Mounting that under `/i/<id>/` is what the
/// panel used to do by rewriting every reference — the "fake root" that broke
/// on every upstream asset change. The app's Vite build accepts a base, so the
/// panel builds it once per version with a placeholder base and replaces that
/// placeholder with the actual mount at request time.
///
/// Only `packages/app` is built. The API server is the published
/// `@opencode/cli` binary; the source tree is deleted after `dist` is copied,
/// so a version costs one 250 MB directory (33 MB gzipped), not a monorepo
/// `node_modules`.
@NotNullByDefault
public final class OpenCodeSource {

    /// The placeholder every generated URL carries until the proxy substitutes
    /// the instance's mount. It must be a single path-ish token with no slashes:
    /// the build emits `/__hdsl_oc_base__/_assets/...` and the JS base
    /// `__hdsl_oc_base__`, and one string replacement covers both.
    public static final String BASE_TOKEN = "__hdsl_oc_base__";

    /// Where a version's built SPA lives under the brand root.
    ///
    /// **Outside** the release directory on purpose: `handReleaseToAgent` gives
    /// the release tree to uid 1000 so the tool can run from it, and the proxy
    /// serves this SPA on the panel's own origin. A file an agent can rewrite
    /// there would be script on the panel's origin, so the UI store stays
    /// root-owned and sealed.
    public static final String UI_DIR = "ui";

    /// The marker the panel uses to tell a built source UI from an unbuilt one.
    public static final String MARKER = "opencode-source.json";

    private OpenCodeSource() {
    }

    /// Whether a version belongs to the 2.x line.
    ///
    /// @param version the instance version
    /// @return whether the major is 2 or newer
    public static boolean isV2(String version) {
        int dot = version.indexOf('.');
        String major = dot < 0 ? version : version.substring(0, dot);
        try {
            return Integer.parseInt(major.trim()) >= 2;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /// Whether this version needs the panel's source-built Vite SPA from
    /// `packages/app`.
    ///
    /// The app learned to build under a base path in **2.4.0**, and **2.6.0**
    /// replaced the Vite SPA (`packages/app`) with Rune Web, which upstream ships
    /// **embedded inside the `@opencode/cli` binary itself** and serves from
    /// `opencode serve` directly. So only 2.4.x–2.5.x builds from source.
    ///
    /// @param version the instance version
    /// @return whether this version's web UI must be built from source
    public static boolean isSource(String version) {
        return hasBasePathSupport(version) && !bundledWeb(version);
    }

    /// Whether a version is at least 2.4.0, the first OpenCode line usable behind
    /// the panel's `/i/<id>/` mount.
    public static boolean hasBasePathSupport(String version) {
        if (!isV2(version)) {
            return false;
        }
        String[] parts = version.trim().split("\\.");
        try {
            int major = Integer.parseInt(parts[0]);
            int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
            return major > 2 || (major == 2 && minor >= 4);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /// Whether this version's Web UI is bundled in `@opencode/cli` itself (Rune
    /// Web, 2.6.0+), so the proxy talks to `serve` for both assets and API.
    public static boolean bundledWeb(String version) {
        if (!isV2(version)) {
            return false;
        }
        String[] parts = version.trim().split("\\.");
        try {
            int major = Integer.parseInt(parts[0]);
            int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
            return major > 2 || (major == 2 && minor >= 6);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /// The npm package that carries the API server for a version.
    ///
    /// @param version the instance version
    /// @return `@opencode/cli` for 2.x, `opencode-ai` otherwise
    public static String packageName(String version) {
        return isV2(version) ? "@opencode/cli" : "opencode-ai";
    }

    /// The built SPA for a version, or `null` when it has not been built.
    ///
    /// @param brandRoot the brand's directory
    /// @param version   the upstream version
    /// @return the directory holding `index.html` and `_assets/`
    public static @Nullable Path dist(Path brandRoot, String version) {
        Path dist = brandRoot.resolve(UI_DIR).resolve(version);
        return Files.isRegularFile(dist.resolve("index.html")) ? dist : null;
    }

    /// The server password for one instance, derived rather than stored.
    ///
    /// The v2 server requires a password (it prints a random one otherwise) and
    /// the panel injects it as Basic auth when it proxies. Deriving it from the
    /// instance id keeps `instance.json` free of a secret that would have to be
    /// rotated; the value never reaches the browser, and the server listens on
    /// loopback only.
    ///
    /// @param instanceId the instance
    /// @return a stable 32-character password
    public static String password(String instanceId) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(("hdsl-opencode:" + instanceId).getBytes(StandardCharsets.UTF_8));
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(hash).substring(0, 32);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required", e);
        }
    }

    /// Builds the SPA for one version into `packageRoot/app-dist`.
    ///
    /// @param version     the upstream version
    /// @param packageRoot the instance's package directory
    /// @param stage       receives a short progress line
    /// @throws BrandException when Bun is missing, the download fails, or the build fails
    public static void build(String version, Path brandRoot, Consumer<String> stage) throws BrandException {
        Path bun = BunRuntimeManager.executable(BunRuntimeManager.PINNED);
        if (bun == null) {
            throw new BrandException("Bun " + BunRuntimeManager.PINNED + " is not installed;"
                    + " download it under 设置 → Node.js (Bun) first");
        }

        Path builds = brandRoot.resolve("ui-build");
        Path work = builds.resolve(version);
        Path archive = builds.resolve(version + ".tar.gz");
        try {
            FileUtils.deleteQuietly(work);
            Files.createDirectories(work);
            stage.accept("下载 OpenCode " + version + " 源码");
            String archiveBase = BrandSources.archive().url().replaceAll("/$", "");
            download(archiveBase + "/anomalyco/opencode/tar.gz/refs/tags/v" + version, archive);

            stage.accept("解包源码");
            Privileges.prepareAgentDirectory(work, Privileges.AGENT_SHARED_DIRECTORY);
            LOG.info("Downloaded OpenCode source archive: " + Files.size(archive) + " bytes");
            Path root = extract(archive, work);
            Path app = root.resolve("packages").resolve("app");
            if (!Files.isRegularFile(app.resolve("package.json"))) {
                throw new BrandException("the OpenCode " + version + " archive has no packages/app");
            }

            stage.accept("bun install（只装 app）");
            run(root, bun, stage, installArgs(OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS));

            stage.accept("vite build（token base）");
            run(app, bun, stage, "run", "build", "--",
                    "--base=/" + BASE_TOKEN + "/", "--sourcemap=false");

            Path built = app.resolve("dist");
            if (!Files.isRegularFile(built.resolve("index.html"))) {
                throw new BrandException("the build finished without " + built.resolve("index.html"));
            }

            stage.accept("保存 dist");
            Path target = brandRoot.resolve(UI_DIR).resolve(version);
            FileUtils.deleteQuietly(target);
            copyTree(built, target);
            // The proxy serves this tree on the panel's origin: keep it out of
            // the agent's reach even though the build ran as the agent.
            Privileges.keepRootOwnedDirectory(brandRoot.resolve(UI_DIR));
            Privileges.keepRootExecutable(target);

            JsonObject marker = new JsonObject();
            marker.addProperty("version", version);
            marker.addProperty("token", BASE_TOKEN);
            marker.addProperty("builtAt", java.time.Instant.now().toString());
            Files.writeString(target.resolve(MARKER), marker.toString(), StandardCharsets.UTF_8);
            LOG.info("Built OpenCode " + version + " source UI into " + target);
        } catch (IOException e) {
            throw failure(version, e);
        } finally {
            FileUtils.deleteQuietly(archive);
            FileUtils.deleteQuietly(work);
        }
    }

    /// The `bun install` arguments for the SPA build.
    ///
    /// Windows runs the hoisted linker. Bun 1.4's default isolated layout first
    /// copies a package into
    /// `node_modules/.bun/<pkg>/node_modules/<scope>/.bun-tmp-<16 hex>`, and
    /// that extra directory pushes the deepest vendored file of
    /// `@sentry/server-utils@10.73.0` to exactly 260 characters. The copy then
    /// fails with a bare `ENOENT ... (copyfile)` and the install exits 1;
    /// hoisting writes to `node_modules/<scope>/<name>` instead, which stays
    /// under the Windows path limit.
    ///
    /// @param windows whether the build runs on Windows
    /// @return the arguments, without the executable
    static String[] installArgs(boolean windows) {
        List<String> args = new ArrayList<>(List.of(
                "install", "--frozen-lockfile", "--filter", "./packages/app"));
        if (windows) {
            args.add("--linker=hoisted");
        }
        return args.toArray(String[]::new);
    }

    /// Turns a build failure into the message the install panel should show.
    ///
    /// A TLS-inspecting proxy makes the source download fail with
    /// `PKIX path building failed`; the bare exception is not something a person
    /// can act on. Record it so the outbound-certificate card can offer the
    /// acknowledgement, and repeat the explanation in the install error.
    static BrandException failure(String version, IOException error) {
        OutboundTls.Trouble trouble = OutboundTls.recordTrouble("codeload.github.com", error);
        if (trouble != null) {
            return new BrandException("Failed to build the OpenCode " + version + " UI: "
                    + OutboundTls.explain(trouble), error);
        }
        return new BrandException("Failed to build the OpenCode " + version + " UI: " + error.getMessage(), error);
    }

    /// Downloads one archive with a client built for this call.
    ///
    /// `HttpsURLConnection` caches the JVM's default `SSLSocketFactory` on first
    /// use, so an acknowledgement given after a failed attempt
    /// ([OutboundTls#accept]) would not reach a retry until the panel restarted.
    /// `HttpClient` captures the current default `SSLContext` when it is built,
    /// which is why every GitHub download in the panel builds one per call.
    static void download(String url, Path target) throws IOException {
        Files.deleteIfExists(target);
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(30))
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(10))
                .GET()
                .build();
        try {
            HttpResponse<Path> response = client.send(request,
                    HttpResponse.BodyHandlers.ofFile(target));
            if (response.statusCode() / 100 != 2) {
                throw new IOException("HTTP " + response.statusCode() + " for " + url);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while downloading " + url, e);
        }
    }

    /// Extracts a GitHub tarball, stripping its single top-level directory.
    private static Path extract(Path archive, Path root) throws IOException {
        int entries = 0;
        try (InputStream in = Files.newInputStream(archive);
             TarArchiveInputStream tar = new TarArchiveInputStream(new GZIPInputStream(in))) {
            for (TarArchiveEntry entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                String name = entry.getName();
                int slash = name.indexOf('/');
                String inner = slash < 0 ? "" : name.substring(slash + 1);
                if (inner.isEmpty()) {
                    continue;
                }
                Path target = SafePaths.resolveArchiveEntry(root, inner);
                if (target == null) {
                    continue;
                }
                entries++;
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else if (!entry.isSymbolicLink() && !entry.isLink()) {
                    // GitHub's tarballs carry PAX headers and long names; asking
                    // `isFile()` here missed every member on 2.4.2. Everything
                    // that is neither a directory nor a link is a file.
                    Files.createDirectories(target.getParent());
                    Files.copy(tar, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        LOG.info("Extracted " + entries + " archive entries into " + root);
        if (entries == 0 || !Files.isDirectory(root.resolve("packages"))) {
            throw new IOException("the archive did not contain a package tree (" + entries + " entries)");
        }
        // The top-level directory was stripped while extracting, so `root` is
        // the repository root.
        return root;
    }

    private static void run(Path workingDirectory, Path bun, Consumer<String> stage,
                            String... args) throws IOException, BrandException {
        List<String> raw = new ArrayList<>();
        raw.add(bun.toString());
        raw.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(Privileges.asAgent(raw));
        builder.directory(workingDirectory.toFile());
        builder.redirectErrorStream(true);
        Path log = workingDirectory.resolve(".build.log");
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        builder.environment().put("CI", "1");
        builder.environment().put("NO_COLOR", "1");
        org.jackhuang.hmcl.dsh.BootstrapEnvironment.apply(builder, false);
        Process process = builder.start();
        try {
            int code = process.waitFor();
            if (code != 0) {
                String tail = tail(log, 20);
                throw new BrandException("`bun " + String.join(" ", args) + "` exited with " + code
                        + (tail.isEmpty() ? "" : ":\n" + tail));
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new BrandException("Interrupted while building the OpenCode UI", e);
        }
    }

    private static String tail(Path log, int lines) {
        try {
            List<String> all = Files.readAllLines(log, StandardCharsets.UTF_8);
            return String.join("\n", all.subList(Math.max(0, all.size() - lines), all.size()));
        } catch (IOException e) {
            return "";
        }
    }

    private static void copyTree(Path source, Path target) throws IOException {
        try (var stream = Files.walk(source)) {
            for (Path path : stream.toList()) {
                Path destination = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else {
                    Files.createDirectories(destination.getParent());
                    Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }
}
