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

import org.jackhuang.hmcl.dsh.BootstrapCatalog;
import org.jackhuang.hmcl.dsh.BootstrapRuntimeManager;
import org.jackhuang.hmcl.dsh.BuildToolchainManager;
import org.jackhuang.hmcl.dsh.DshNodeRuntime;
import org.jackhuang.hmcl.dsh.NodeRuntime;
import org.jackhuang.hmcl.dsh.NodeRuntimeManager;
import org.jackhuang.hmcl.dsh.NodeSemver;
import org.jackhuang.hmcl.dsh.NpmRegistry;
import org.jackhuang.hmcl.dsh.PythonResolver;
import org.jackhuang.hmcl.dsh.PythonRuntimeManager;
import org.jackhuang.hmcl.dsh.UvRuntime;
import org.jackhuang.hmcl.util.io.FileUtils;
import org.jackhuang.hmcl.util.io.Links;
import org.jackhuang.hmcl.util.io.SafePaths;
import org.jackhuang.hmcl.util.platform.Architecture;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.jackhuang.hmcl.web.system.CgroupLimits;
import org.jackhuang.hmcl.web.system.ProcMeminfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Installs and enumerates the tool releases of one [Brand].
///
/// Three source flavours:
///
/// - **npm brands** install a published package with the same command the dsh
///   installer uses, minus the lockstep machinery:
///   ```
///   pnpm add --dir <releases>/<version> <pkg>@<version> \
///       --reporter=append-only --registry=<effective> \
///       --config.dangerously-allow-all-builds=true
///   ```
/// - **GitHub brands** download the release tag's source zip over HTTPS
///   (`codeload.github.com/<slug>/zip/refs/tags/<tag>`, retried; no `git`
///   involved — the git transport to github.com is cut mid-handshake on this
///   deployment's network), unpack it, then `npm ci -w server -w web` (only
///   the workspaces the web mode needs — the desktop workspace's Electron
///   binary is never downloaded), then `npm run build -w web`.
/// - **Octop** downloads the prebuilt portable archive from GitHub Releases
///   (CPython 3.12 + every Python dependency included) and replaces only its
///   dashboard with the patched SPA bundled in this jar. When that download
///   route is unusable, an operator can upload the same asset through
///   `POST /api/brands/octop/portable`; the upload is accepted only when its
///   SHA-256 matches the digest in the release's own metadata.
///
/// Two npm details are load-bearing:
///
/// - `--config.dangerously-allow-all-builds=true` — pnpm 10 and newer refuse to
///   run dependency lifecycle scripts by default, and Kimi Code's `postinstall`
///   is what downloads its native binary. Without the flag the install
///   "succeeds" into a prefix with no working executable.
/// - `--registry` is the panel's effective download source, so a mirror-first
///   deployment installs from the mirror like everything else. (Kimi Code's
///   postinstall still reaches its vendor CDN for the binary; fully offline
///   installs of that brand are impossible, which the docs say.)
///
/// Each version lands in `releases/<version>/`; a `current` symlink points at
/// the newest successful install and is what new instances default to.
@NotNullByDefault
public final class BrandInstaller {

    /// One installed release, as listed by the panel.
    public record Release(String version, String path, boolean current) {
    }

    /// What an install is allowed to include.
    ///
    /// PI WEB is the only brand with two shapes: the full pair (web + Pi SDK)
    /// and the **terminal-only** release (the Pi SDK alone). The second exists
    /// for two callers — an operator who wants the TUI and nothing else, and
    /// the degradation path when the web package cannot be installed — and it
    /// is a property of the release on disk, not a runtime toggle.
    public enum Mode {
        /// The web app and the Pi SDK it runs on.
        FULL,
        /// Only the Pi SDK: the TUI works, there is no web process to start.
        TERMINAL_ONLY
    }

    /// What a PI WEB release contains, written next to it as `release.json`.
    ///
    /// `webAvailable` is the difference between "this directory is a pair" and
    /// "this directory is a Pi terminal"; `ptyAvailable` is the install-time
    /// answer to "can the web app provide its browser terminal" (node-pty's
    /// native module, which Linux builds from source).
    public record ReleaseInfo(String version, String pairedSdk, boolean webAvailable,
                              boolean ptyAvailable, long installedAt) {
    }

    /// A Studio release's audit, written next to it as `release.json`.
    ///
    /// Unlike the other brands, Studio is not downloaded: the jar is a resource
    /// inside the panel jar. The manifest records the panel build it came from
    /// (version plus SHA-256), so "installed" means *this exact jar is on disk*
    /// rather than "a directory with the right name exists". That is what makes
    /// upgrades visible and re-extraction detectable when a dev panel rebuilds
    /// without changing the version string.
    public record StudioReleaseInfo(String version, String sha256, long installedAt) {
    }

    /// The manifest file that binds an extracted Studio release to the panel jar.
    public static final String STUDIO_RELEASE_FILE = "release.json";

    /// Where an install reports progress: one human line and a 0–1 fraction.
    ///
    /// The fraction is what drives the panel's bar and its ETA, so the installer reports it at
    /// stage boundaries and ticks it while a stage runs — an install that only ever said "running"
    /// for an hour is the thing this exists to prevent.
    @FunctionalInterface
    public interface Progress {
        void update(String message, double fraction);

        /// Reports the bar of the sub-step in flight, when that step knows a real fraction
        /// (download bytes, installed packages). Steps without a real fraction leave it to the
        /// time-based tick.
        default void stage(String stage, double fraction) {
        }

        /// The same, plus a machine-readable key for the phase (`download`, `write`, `build`,
        /// `install`, `done`) so the page can say "downloads are over" without matching text.
        default void stage(String stage, String key, double fraction) {
            stage(stage, fraction);
        }

        /// Whether the user asked to stop. The installers check this in the loops that are not a
        /// child process (downloads, unzip); a child process is killed by the task service itself.
        default boolean isCancelled() {
            return false;
        }
    }

    /// A [Progress] that also carries the current fraction for the many `message.accept` calls the
    /// installers already make: those lines are ordinary log output, and the bar must not jump back
    /// to "unknown" because one of them arrived.
    private static final class Sink implements java.util.function.Consumer<String> {
        private final Progress progress;
        private volatile double fraction = -1;

        Sink(Progress progress) {
            this.progress = progress;
        }

        @Override
        public void accept(String line) {
            lastLineAt = System.currentTimeMillis();
            progress.update(line, fraction);
        }

        void fraction(double value) {
            this.fraction = value;
        }

        /// The overall fraction as last reported, for reporters that only own the sub-step bar.
        double fraction() {
            return fraction;
        }

        void report(String line, double value) {
            fraction = value;
            lastLineAt = System.currentTimeMillis();
            progress.update(line, value);
        }

        /// Reports the sub-step's own bar, and remembers when — the time-based tick must not
        /// overwrite a real number with an estimate half a second later.
        void stage(String name, double value) {
            lastRealProgressAt = System.currentTimeMillis();
            progress.stage(name, value);
        }

        /// The same, with the phase key the page reads (`download` / `write` / `build` / `install`).
        void stage(String name, String key, double value) {
            lastRealProgressAt = System.currentTimeMillis();
            progress.stage(name, key, value);
        }

        /// Reports the sub-step's bar without claiming it is real progress: used by the ticker,
        /// which is an estimate and must not stop the ticker from updating again.
        void stageOnly(String name, double value) {
            progress.stage(name, value);
        }

        /// Whether nothing has been printed for `millis`.
        boolean quietFor(long millis) {
            return System.currentTimeMillis() - lastLineAt >= millis;
        }

        /// How many seconds nothing has been printed.
        long quietSeconds() {
            return Math.max(0, (System.currentTimeMillis() - lastLineAt) / 1000);
        }

        /// Whether no real (not estimated) sub-step fraction arrived for `millis`.
        boolean noRealProgressFor(long millis) {
            return System.currentTimeMillis() - lastRealProgressAt >= millis;
        }

        /// Whether the user asked to stop.
        boolean cancelled() {
            return progress.isCancelled();
        }

        private volatile long lastRealProgressAt;
        private volatile long lastLineAt;
    }

    @FunctionalInterface

    /// A step body that may touch the filesystem: [StepBody] reports only
    /// [BrandException], and an `IOException` here is the same kind of failure —
    /// the message the user sees, with the path in it.
    private interface IOBody {
        void run() throws IOException, BrandException;
    }

    private static void ioStep(IOBody body) throws BrandException {
        try {
            body.run();
        } catch (IOException e) {
            throw new BrandException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
        }
    }

    private interface StepBody {
        void run() throws BrandException;
    }

    /// Runs one weighted stage of an install: names it, ticks the bar while it runs (against a
    /// rough expected duration, capped below 100%), and completes it afterwards.
    ///
    /// @param message        the sink shared by the whole install
    /// @param index          zero-based stage index
    /// @param total          how many stages the install has
    /// @param name           the stage, as the panel shows it
    /// @param key            the machine-readable phase: `download` / `write` / `build` / `install`
    ///                       / `done`. The page uses it to say "downloads are finished" without
    ///                       matching the Chinese text.
    /// @param before         how much of the bar was already done (0–1)
    /// @param weight         how much of the bar this stage owns (0–1)
    /// @param expectedSeconds how long this stage usually takes; only makes the tick move
    /// @param body           the work
    private static void stage(Sink message, int index, int total, String name, String key,
                              double before, double weight, int expectedSeconds, StepBody body)
            throws BrandException {
        long started = System.currentTimeMillis();
        message.report(label(index, total, name, before), before);
        message.stage(name, key, 0);
        java.util.Timer ticker = new java.util.Timer("brand-install-progress", true);
        ticker.scheduleAtFixedRate(new java.util.TimerTask() {
            @Override
            public void run() {
                // The bar keeps moving on the estimate while nothing better arrives...
                if (message.noRealProgressFor(1500)) {
                    double in = Math.min(0.95,
                            (System.currentTimeMillis() - started) / (1000.0 * Math.max(1, expectedSeconds)));
                    message.stageOnly(name, in);
                    // ...but the line itself is only replaced when the tool is quiet: a stage that
                    // prints (vite, npm, uv) must show its own output, not "55%" forever. A stage
                    // that has been silent for a while says so, because silence is exactly what
                    // looked like a dead process on this deployment's slow volume.
                    if (message.quietFor(2000)) {
                        long quiet = message.quietSeconds();
                        String suffix = quiet >= 15 ? " · 已 " + quiet + " 秒无新输出" : "";
                        message.report(label(index, total, name, before + weight * in) + suffix,
                                before + weight * in);
                    }
                }
            }
        }, 700, 700);
        try {
            body.run();
        } finally {
            ticker.cancel();
        }
        message.stage(name, key, 1);
        message.report(label(index, total, name, before + weight), before + weight);
    }

    /// The same, with the phase key derived from the stage name.
    ///
    /// The names are constants in this file, so this is a mapping, not a guess; stages that know
    /// their phase for real (uv's watcher) call the keyed version directly.
    private static void stage(Sink message, int index, int total, String name,
                              double before, double weight, int expectedSeconds, StepBody body)
            throws BrandException {
        stage(message, index, total, name, keyOf(name), before, weight, expectedSeconds, body);
    }

    /// The phase key for a stage name: `download` / `write` / `build` / `install` / `done`.
    private static String keyOf(String name) {
        if (name.contains("下载") || name.contains("准备 uv")) {
            return "download";
        }
        if (name.contains("构建") || name.contains("编译")) {
            return "build";
        }
        if (name.contains("安装")) {
            return "install";
        }
        if (name.contains("收尾")) {
            return "done";
        }
        return "write";
    }

    /// `[3/7] 构建 dashboard · 55%` — the line the panel shows next to the bar.
    private static String label(int index, int total, String name, double fraction) {
        int percent = (int) Math.floor(Math.max(0, Math.min(1, fraction)) * 100);
        return "[" + (index + 1) + "/" + total + "] " + name + " · " + percent + "%";
    }

    /// Downloads with a byte-accurate sub-step bar: the server's `Content-Length` is the total, and
    /// `12.3 MB / 260.0 MB` is a number a person can wait on. Without a length the bar stays on the
    /// time-based tick.
    private static java.io.InputStream download(String url, Sink message, String label) throws BrandException {
        return download(url, message, label, -1, 0);
    }

    /// The same, also advancing the **overall** bar: `before + weight × bytes-read`.
    ///
    /// Without it a download reports its own sub-step only, and the stage's time-based
    /// tick never takes over (a download prints a line twice a second, which reads as
    /// "still busy" to the quiet check) — so a four-minute download showed 0%.
    static java.io.InputStream download(String url, Sink message, String label, double before, double weight)
            throws BrandException {
        return download(url, message, label, before, weight, 0, 1);
    }

    /// 同上，并指定这一份下载在**步骤条**里的位置。
    ///
    /// 一次安装要下几十个 wheel，若每次都让步骤条从 0 走到 1，看起来就是"进度条不停重置"。
    /// 传 `stageBase`/`stageScale`，整个下载阶段共用一个步骤条。
    static java.io.InputStream download(String url, Sink message, String label, double before,
                                        double weight, double stageBase, double stageScale)
            throws BrandException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(5))
                .header("Accept", "*/*")
                .GET()
                .build();
        try {
            HttpResponse<java.io.InputStream> response =
                    CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() / 100 != 2) {
                throw new BrandException("Download answered " + response.statusCode() + ": " + url);
            }
            long total = response.headers().firstValueAsLong("Content-Length").orElse(-1L);
            ProgressStream stream = new ProgressStream(
                    response.body(), message, label, total, before, weight, stageBase, stageScale);
            stream.watchCancellation();
            return stream;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrandException("Download was interrupted: " + url, e);
        } catch (java.io.IOException e) {
            throw new BrandException("Download failed: " + url + " — " + e.getMessage(), e);
        }
    }

    /// An input stream that reports how many bytes went by, at most twice a second — often enough
    /// to look alive, rare enough not to flood the task feed.
    private static final class ProgressStream extends java.io.FilterInputStream {
        private final Sink message;
        private final String label;
        private final long total;
        private long read;
        private long lastReport;

        private final double before;
        private final double weight;
        /// 步骤条的这一段在整段下载里的位置：70 个 wheel 共用一个进度条，而不是每个都从 0 开始。
        private final double stageBase;
        private final double stageScale;

        ProgressStream(java.io.InputStream in, Sink message, String label, long total,
                       double before, double weight) {
            this(in, message, label, total, before, weight, 0, 1);
        }

        ProgressStream(java.io.InputStream in, Sink message, String label, long total,
                       double before, double weight, double stageBase, double stageScale) {
            super(in);
            this.message = message;
            this.label = label;
            this.total = total;
            this.before = before;
            this.weight = weight;
            this.stageBase = stageBase;
            this.stageScale = stageScale;
        }

        @Override
        public int read() throws java.io.IOException {
            int b = super.read();
            if (b >= 0) {
                tick(1);
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws java.io.IOException {
            int n = super.read(buffer, offset, length);
            if (n > 0) {
                tick(n);
            }
            return n;
        }

        private void tick(int n) throws java.io.IOException {
            // The task's cancel flag is the only thing a blocking read can notice here: the socket
            // belongs to an HttpClient, not to a child process the task service could kill.
            if (message.cancelled()) {
                throw new java.io.IOException("cancelled");
            }
            read += n;
            long now = System.currentTimeMillis();
            long sinceSpeed = now - lastSpeedAt;
            if (sinceSpeed >= 800) {
                double instant = (read - lastSpeedBytes) / (sinceSpeed / 1000.0);
                speed = speed <= 0 ? instant : speed * 0.5 + instant * 0.5;
                lastSpeedBytes = read;
                lastSpeedAt = now;
            }
            if (now - lastReport < 500) {
                return;
            }
            lastReport = now;
            String rate = speed > 1024 ? " · " + speedText(speed) : "";
            if (total > 0) {
                double done = Math.min(0.99, read / (double) total);
                message.stage(label, Math.min(0.99, stageBase + stageScale * done));
                long remaining = speed > 1024 ? (long) ((total - read) / speed) : -1;
                String line = label + "：" + megabytes(read) + " / " + megabytes(total) + rate
                        + (remaining >= 0 ? " · 剩约 " + durationText(remaining) : "");
                if (weight > 0) {
                    message.report(line, before + weight * done);
                } else {
                    message.accept(line);
                }
            } else {
                message.stage(label, Math.min(0.9, read / (260.0 * 1024 * 1024)));
                message.accept(label + "：" + megabytes(read) + rate);
            }
        }

        private long lastSpeedAt = System.currentTimeMillis() - 1000;
        private long lastSpeedBytes;
        private double speed;

        /// Closes the stream as soon as the task is cancelled.
        ///
        /// A read that is waiting on a server which never sends another byte cannot notice the
        /// flag, so a cancel needs somebody to shut the socket; otherwise "stop" only takes effect
        /// when the HTTP timeout does, minutes later.
        void watchCancellation() {
            Thread watcher = new Thread(() -> {
                try {
                    while (!closed && !message.cancelled()) {
                        Thread.sleep(500);
                    }
                    if (!closed) {
                        close();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (java.io.IOException ignored) {
                    // Closing an already-broken stream is the outcome we wanted anyway.
                }
            }, "brand-install-cancel");
            watcher.setDaemon(true);
            watcher.start();
        }

        @Override
        public void close() throws java.io.IOException {
            closed = true;
            super.close();
        }

        private volatile boolean closed;
    }

    private static String megabytes(long bytes) {
        return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    /// Reads `uv sync`'s output and turns it into a phase, a rate and a bar.
    ///
    /// uv prints one line per package it fetches (`Downloading numpy (15.9MiB)`), one per sdist it
    /// compiles (`Building evdev==1.9.3`), and `Prepared` / `Installed N packages` at the end of
    /// each phase. On a slow link that is minutes of silence, which used to look exactly like a
    /// hang; this turns it into `uv：下载 12 个包 · 68.4 MB · 6.1 MB/s` and an explicit
    /// "下载完成，开始编译" — the two things the page could not tell before.
    private static final class UvWatcher implements java.util.function.Consumer<String>, AutoCloseable {
        private final Sink message;
        private final Path brandRoot;
        private final Path venvDir;
        private final Path archiveDir;
        private final java.util.Timer timer;
        private final java.util.LinkedHashSet<String> fetched = new java.util.LinkedHashSet<>();
        private final java.util.LinkedHashSet<String> building = new java.util.LinkedHashSet<>();
        private final java.util.LinkedHashSet<String> built = new java.util.LinkedHashSet<>();
        private long bytes;
        private long sampledBytes;
        private long sampledAt = System.currentTimeMillis();
        private double speed;
        private int prepared = -1;
        private int installed = -1;
        private int unpacked = -1;
        private long lastLineAt = System.currentTimeMillis();
        /// Packages already announced in the log, so each one is reported exactly once — the
        /// portage-style stream the page tails.
        private final java.util.LinkedHashSet<String> announced = new java.util.LinkedHashSet<>();
        private boolean headerAnnounced;

        UvWatcher(Sink message, Path brandRoot, Path venvDir, Path archiveDir) {
            this.message = message;
            this.brandRoot = brandRoot;
            this.venvDir = venvDir;
            this.archiveDir = archiveDir;
            this.timer = new java.util.Timer("brand-uv-progress", true);
            timer.scheduleAtFixedRate(new java.util.TimerTask() {
                @Override
                public void run() {
                    publish();
                }
            }, 1000, 1500);
        }

        @Override
        public void accept(String line) {
            lastLineAt = System.currentTimeMillis();
            String text = line.trim();
            if (text.startsWith("Downloading ")) {
                int open = text.lastIndexOf('(');
                int close = text.lastIndexOf(')');
                String name = text.substring("Downloading ".length(), open > 0 ? open : text.length()).trim();
                if (fetched.add(name)) {
                    if (open > 0 && close > open) {
                        bytes += parseSize(text.substring(open + 1, close));
                    }
                    publish();
                }
            } else if (text.startsWith("Building ")) {
                building.add(text.substring("Building ".length()).trim());
                publish();
            } else if (text.startsWith("Built ")) {
                String spec = text.substring("Built ".length()).trim();
                building.remove(spec);
                built.add(spec);
                publish();
            } else if (text.startsWith("Prepared ")) {
                prepared = leadingNumber(text);
                publish();
            } else if (text.startsWith("Installed ")) {
                installed = leadingNumber(text);
                publish();
            } else if (text.startsWith("Using CPython") || text.startsWith("Creating virtual environment")
                    || text.startsWith("Resolved ") || text.startsWith("Audited ")) {
                publish();
            }
        }

        private void publish() {
            long now = System.currentTimeMillis();
            long elapsed = now - sampledAt;
            if (elapsed >= 800) {
                double instant = (bytes - sampledBytes) / (elapsed / 1000.0);
                speed = speed <= 0 ? instant : speed * 0.6 + instant * 0.4;
                sampledBytes = bytes;
                sampledAt = now;
            }

            boolean downloadsDone = prepared >= 0 || installed >= 0 || !building.isEmpty() || !built.isEmpty();
            String summary = "下载完成（" + fetched.size() + " 个包"
                    + (bytes > 0 ? " · " + megabytes(bytes) : "") + "）";
            long quietSeconds = Math.max(0, (System.currentTimeMillis() - lastLineAt) / 1000);
            // uv's progress bars are TTY-only: in a pipe it prints one line per download and then
            // goes silent for the unpack/install phase, which on a slow volume is tens of minutes.
            // Saying how long it has been quiet is the difference between "working" and "dead".
            String quiet = quietSeconds >= 5 ? " · 已 " + quietSeconds + " 秒无新输出" : "";
            unpacked = countInstalled(venvDir);
            if (unpacked < 0) {
                unpacked = countArchives(archiveDir);
            }
            announceNewPackages();

            String phase;
            String line;
            double fraction;
            if (installed >= 0) {
                phase = "安装完成";
                fraction = 0.96;
                line = "uv：" + summary + " · 安装完成 " + installed + " 个包";
            } else if (!building.isEmpty()) {
                phase = "编译本地依赖";
                int done = built.size();
                int running = building.size();
                fraction = 0.55 + 0.1 * (done + 0.5) / (done + running + 1.5);
                line = "uv：" + summary + " · 编译 " + done + " 个完成"
                        + "，进行中 " + running + "（" + preview(building) + "）" + quiet;
            } else if (downloadsDone) {
                // Silent phase: uv is unpacking wheel archives onto this disk and will not say a
                // word until the end. Count what is on disk instead of waiting for it to speak.
                phase = "解包写入磁盘";
                String total = prepared > 0 ? "/" + prepared : "";
                double in = prepared > 0 && unpacked >= 0
                        ? Math.min(0.99, unpacked / (double) prepared)
                        : (unpacked > 0 ? 1 - 1 / (1 + unpacked / 40.0) : 0);
                fraction = 0.65 + 0.3 * in;
                line = "uv：" + summary
                        + (built.isEmpty() ? "" : " · 已编译 " + built.size() + " 个")
                        + " · 解包写入 " + (unpacked >= 0 ? unpacked : "?") + total + " 个包"
                        + quiet;
            } else {
                phase = "下载依赖";
                fraction = 0.55 * (1 - 1 / (1 + fetched.size() / 6.0));
                line = "uv：下载 " + fetched.size() + " 个包"
                        + (bytes > 0 ? " · " + megabytes(bytes) : "")
                        + (speed > 1024 ? " · " + speedText(speed) : "")
                        + quiet;
            }
            message.stage(phase, keyOf(phase), Math.min(0.97, fraction));
            message.report(line, message.fraction());
        }

        /// Packages already unpacked into the venv: one `.dist-info` directory each. A single
        /// directory read — the only kind of I/O that is cheap on a volume this slow.
        private static int countInstalled(Path venvDir) {
            Path lib = venvDir.resolve("lib");
            if (!Files.isDirectory(lib)) {
                return -1;
            }
            try (java.util.stream.Stream<Path> interpreters = Files.list(lib)) {
                for (Path dir : (Iterable<Path>) interpreters::iterator) {
                    if (!dir.getFileName().toString().startsWith("python3")) {
                        continue;
                    }
                    Path site = dir.resolve("site-packages");
                    if (!Files.isDirectory(site)) {
                        continue;
                    }
                    try (java.util.stream.Stream<Path> entries = Files.list(site)) {
                        return (int) entries
                                .filter(path -> path.getFileName().toString().endsWith(".dist-info"))
                                .count();
                    }
                }
            } catch (java.io.IOException e) {
                LOG.info("Could not count the packages in " + venvDir + ": " + e.getMessage());
            }
            return -1;
        }

        /// Portage's trick: a wrapper that reports each package the moment it lands.
        ///
        /// uv in a pipe says nothing while it unpacks, which on this volume is tens of minutes of
        /// silence. One `readdir` per tick is cheap and gives the stream the page tails:
        /// `>>> 已安装 (199 of 345) cryptography-46.0`.
        private void announceNewPackages() {
            Path lib = venvDir.resolve("lib");
            if (!Files.isDirectory(lib)) {
                return;
            }
            java.util.List<String> names = new java.util.ArrayList<>();
            try (java.util.stream.Stream<Path> interpreters = Files.list(lib)) {
                for (Path dir : (Iterable<Path>) interpreters::iterator) {
                    if (!dir.getFileName().toString().startsWith("python3")) {
                        continue;
                    }
                    Path site = dir.resolve("site-packages");
                    if (!Files.isDirectory(site)) {
                        continue;
                    }
                    try (java.util.stream.Stream<Path> entries = Files.list(site)) {
                        entries.forEach(path -> {
                            String name = path.getFileName().toString();
                            if (name.endsWith(".dist-info")) {
                                names.add(name);
                            }
                        });
                    }
                    break;
                }
            } catch (java.io.IOException e) {
                return;
            }
            if (names.isEmpty()) {
                return;
            }
            if (!headerAnnounced) {
                headerAnnounced = true;
                appendLogLine(brandRoot, ">>> 开始安装依赖"
                        + (prepared > 0 ? "（共 " + prepared + " 个包）" : "")
                        + "：uv 在管道里不出声，这里每装好一个就报一行");
            }
            java.util.Collections.sort(names);
            StringBuilder batch = new StringBuilder();
            for (String name : names) {
                if (!announced.add(name)) {
                    continue;
                }
                String clean = name.substring(0, name.length() - ".dist-info".length());
                batch.append(">>> 已安装 (").append(announced.size())
                        .append(prepared > 0 ? " of " + prepared : "")
                        .append(") ").append(clean).append('\n');
            }
            if (batch.length() > 0) {
                // One write per tick, not one per package: the volume this runs on charges for
                // every open and every flush.
                appendLogLine(brandRoot, batch.toString().stripTrailing());
            }
        }

        /// Unpacked archives in uv's cache — the fallback before a venv exists.
        private static int countArchives(Path archiveDir) {
            if (!Files.isDirectory(archiveDir)) {
                return -1;
            }
            try (java.util.stream.Stream<Path> entries = Files.list(archiveDir)) {
                return (int) entries.count();
            } catch (java.io.IOException e) {
                return -1;
            }
        }

        @Override
        public void close() {
            timer.cancel();
            publish();
        }

        /// Keeps the first two names, so the line stays one line.
        private static String preview(java.util.Set<String> names) {
            int shown = 0;
            StringBuilder text = new StringBuilder();
            for (String name : names) {
                if (shown == 2) {
                    text.append(" 等");
                    break;
                }
                if (shown > 0) {
                    text.append("、");
                }
                String simple = name.contains("==") ? name.substring(0, name.indexOf("==")) : name;
                text.append(simple);
                shown++;
            }
            return text.toString();
        }

        private static int leadingNumber(String text) {
            int start = text.indexOf(' ');
            if (start < 0) {
                return -1;
            }
            int end = start + 1;
            while (end < text.length() && Character.isDigit(text.charAt(end))) {
                end++;
            }
            return end > start + 1 ? Integer.parseInt(text.substring(start + 1, end)) : -1;
        }

        private static long parseSize(String text) {
            String value = text.trim().toUpperCase(java.util.Locale.ROOT);
            double factor = 1;
            if (value.endsWith("KIB")) {
                factor = 1024;
                value = value.substring(0, value.length() - 3);
            } else if (value.endsWith("MIB")) {
                factor = 1024 * 1024;
                value = value.substring(0, value.length() - 3);
            } else if (value.endsWith("GIB")) {
                factor = 1024.0 * 1024 * 1024;
                value = value.substring(0, value.length() - 3);
            } else if (value.endsWith("B")) {
                value = value.substring(0, value.length() - 1);
            }
            try {
                return (long) (Double.parseDouble(value) * factor);
            } catch (NumberFormatException e) {
                return 0;
            }
        }
    }

    /// `<n> MB/s`, with the unit a person reads.
    private static String speedText(double bytesPerSecond) {
        if (bytesPerSecond >= 1024 * 1024) {
            return String.format(java.util.Locale.ROOT, "%.1f MB/s", bytesPerSecond / (1024.0 * 1024.0));
        }
        return String.format(java.util.Locale.ROOT, "%.0f KB/s", bytesPerSecond / 1024.0);
    }

    /// `1 分 20 秒` / `40 秒`.
    private static String durationText(long seconds) {
        long total = Math.max(0, seconds);
        long minutes = total / 60;
        long rest = total % 60;
        return minutes > 0 ? minutes + " 分 " + rest + " 秒" : rest + " 秒";
    }

    /// Runs `body` while counting how many packages `node_modules` holds, against the count the
    /// lockfile declares: `已安装 762/1245 个包` is the only honest progress npm can offer, because
    /// `npm ci` prints almost nothing while it works.
    private static void runWithPackageCount(Path nodeModules, Path lockFile, Sink message, String label,
                                            StepBody body) throws BrandException {
        long expected = countLockPackages(lockFile);
        long[] lastShown = {-1};
        long startedAt = System.currentTimeMillis();
        java.util.Timer watcher = new java.util.Timer("brand-install-packages", true);
        watcher.scheduleAtFixedRate(new java.util.TimerTask() {
            @Override
            public void run() {
                int installed = countInstalled(nodeModules);
                if (installed == lastShown[0]) {
                    return;
                }
                lastShown[0] = installed;
                if (expected > 0) {
                    message.stage(label, Math.min(0.95, installed / (double) expected));
                    // Rate over the whole run, and the remaining time it implies — the one number
                    // `npm ci` itself never offers.
                    double seconds = (System.currentTimeMillis() - startedAt) / 1000.0;
                    String eta = "";
                    if (installed > 0 && seconds > 10) {
                        double perSecond = installed / seconds;
                        long remaining = (long) ((expected - installed) / perSecond);
                        eta = " · 剩约 " + durationText(remaining);
                    }
                    message.accept(label + "：已安装 " + installed + "/" + expected + " 个包" + eta);
                } else {
                    message.accept(label + "：已安装 " + installed + " 个包");
                }
            }
        }, 500, 900);
        try {
            body.run();
        } finally {
            watcher.cancel();
        }
        if (expected > 0) {
            message.stage(label, 1);
            message.accept(label + "：已安装 " + expected + "/" + expected + " 个包");
        }
    }

    /// How many packages a lockfile declares, or `-1` when it cannot be read.
    private static long countLockPackages(Path lockFile) {
        if (!Files.isRegularFile(lockFile)) {
            return -1;
        }
        try (java.io.Reader reader = Files.newBufferedReader(lockFile, java.nio.charset.StandardCharsets.UTF_8)) {
            JsonObject root = JsonParser.parseReader(reader).getAsJsonObject();
            if (root.get("packages") instanceof JsonObject packages) {
                long count = 0;
                for (String key : packages.keySet()) {
                    if (!key.isEmpty()) {
                        count++;
                    }
                }
                return count;
            }
            if (root.get("dependencies") instanceof JsonObject dependencies) {
                return dependencies.size();
            }
        } catch (RuntimeException | java.io.IOException e) {
            LOG.info("Could not read " + lockFile + " for the package count: " + e.getMessage());
        }
        return -1;
    }

    /// How many packages are on disk right now (scoped packages count once each).
    private static int countInstalled(Path nodeModules) {
        if (!Files.isDirectory(nodeModules)) {
            return 0;
        }
        int count = 0;
        try (java.util.stream.Stream<Path> entries = Files.list(nodeModules)) {
            for (Path entry : (Iterable<Path>) entries::iterator) {
                String name = entry.getFileName().toString();
                if (name.startsWith(".") || !Files.isDirectory(entry)) {
                    continue;
                }
                if (name.startsWith("@")) {
                    try (java.util.stream.Stream<Path> scoped = Files.list(entry)) {
                        count += (int) scoped.filter(Files::isDirectory).count();
                    }
                } else {
                    count++;
                }
            }
        } catch (java.io.IOException e) {
            LOG.info("Could not count " + nodeModules + ": " + e.getMessage());
        }
        return count;
    }

    static final String RELEASES_DIR = "releases";
    /// Where an operator-uploaded Octop portable waits for the next install.
    static final String PORTABLE_DIR = "portable";
    /// The largest Octop portable an upload may carry. The current Windows
    /// archive is about 250 MB; the download path does not hit this cap.
    static final long MAX_PORTABLE_BYTES = 400L * 1024 * 1024;
    private static final String PORTABLE_DIGEST_SUFFIX = ".sha256";

    /// The staging name the source build moves a previous release to. It is
    /// **not** a release: a killed build leaves it behind (see
    /// [#reconcileOctopReleases]).
    static final String PREVIOUS_SUFFIX = ".previous";
    private static final String CURRENT_LINK = "current";
    private static final String INSTALL_LOG = "install.log";
    /// The pinned uv release, from the bootstrap catalogue. The digest of the
    /// executable it produces lives beside it; a release without a digest is
    /// refused rather than installed unverified.
    private static String uvVersion() {
        return UvRuntime.version();
    }

    /// The HTTP client for GitHub source downloads — its own instance, with a
    /// longer connect timeout than the catalog's (an 11 MB body in the default
    /// 15 s budget would be tight on a slow route).
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private BrandInstaller() {
    }

    /// Installs one version of the brand's package into `releases/<version>`.
    ///
    /// Idempotent: an already-installed version reports done without running
    /// the installer again. The merged output is appended to
    /// `<brandRoot>/install.log`.
    ///
    /// @param brand the brand
    /// @param version the exact version to install
    /// @param brandRoot the brand's directory under the data directory
    /// @param message progress sink for the task record
    /// @throws BrandException when a required tool is missing, the install
    ///                          fails, or the installed release is incomplete
    public static void install(Brand brand, String version, Path brandRoot, Progress progress)
            throws BrandException {
        install(brand, version, brandRoot, progress, Mode.FULL);
    }

    /// The same, choosing what the release contains.
    ///
    /// @param mode [Mode#FULL] for the pair, [Mode#TERMINAL_ONLY] for the Pi SDK alone
    public static void install(Brand brand, String version, Path brandRoot, Progress progress, Mode mode)
            throws BrandException {
        installForOs(brand, version, brandRoot, progress, mode, OperatingSystem.CURRENT_OS);
    }

    /// Entry-point platform gate of [#install(Brand, String, Path, Progress, Mode)] with the
    /// host OS supplied, so tests can exercise FreeBSD / OpenBSD / Windows refusals without
    /// touching the process-wide `OperatingSystem.CURRENT_OS`. Only the entry checks read
    /// `os`; brand-specific steps keep their own platform handling.
    static void installForOs(Brand brand, String version, Path brandRoot, Progress progress,
                             Mode mode, OperatingSystem os) throws BrandException {
        if (mode != Mode.FULL && brand != Brand.PI_WEB && brand != Brand.CODEX) {
            throw new BrandException(brand.id() + " has no terminal-only release; only pi-web and codex do");
        }
        // Do not put an Octop-only OS check here: installOctopSource() and
        // installOctopSourceInto() already guard Octop source builds, and a blanket
        // Linux/macOS check at the shared entry point blocks Studio and pure-JS brands
        // on FreeBSD and Windows (misreporting the failure as an Octop error).
        String unsupported = brand.notInstallableReason(os);
        if (unsupported != null) {
            throw new BrandException(unsupported);
        }
        if (brand == Brand.OPENCODE && !OpenCodeSource.supported(version)) {
            throw new BrandException("OpenCode 2.0–2.5 源码构建方式已不再支持；"
                    + "请安装 OpenCode 2.6.0 或更新版本（内置 Web UI，直接反代）。");
        }
        Sink message = new Sink(progress);
        Path releases = brandRoot.resolve(RELEASES_DIR);
        Path target = releases.resolve(version);
        boolean installed = brand == Brand.PI_WEB
                ? releaseUsable(brand, target, mode)
                : Files.exists(target.resolve(brand.installMarker()));
        if (brand == Brand.STUDIO) {
            // "Installed" for Studio means this exact embedded jar, not a
            // directory named after a version. A legacy release without a
            // manifest, or a panel jar rebuilt with the same version string,
            // is re-extracted by the install that follows.
            installed = studioReleaseCurrent(target);
        }
        if (installed && brand == Brand.OCTOP) {
            // A source-built release has the same marker; asking for the
            // package layout must replace it, not report "already installed".
            installed = "package".equals(markerMode(target));
        }
        if (installed) {
            message.accept(brand.sourceLabel() + " " + version + " is already installed");
            ensureMuslInfiniteCanvasAddon(brand, brandRoot, target, message);
            handReleaseToAgent(target);
            pointCurrentAt(brandRoot, target);
            return;
        }
        if (brand == Brand.PI_WEB) {
            installPiWeb(brand, version, brandRoot, target, message, mode);
            handReleaseToAgent(target);
            pointCurrentAt(brandRoot, target);
            message.accept("Installed " + brand.sourceLabel() + " " + version
                    + (mode == Mode.TERMINAL_ONLY ? " (terminal only)" : ""));
            LOG.info("Installed " + brand.sourceLabel() + " " + version + " into " + target
                    + " (" + mode + ")");
            return;
        }
        if (brand == Brand.HERMES) {
            installHermes(brand, version, brandRoot, target, message);
            handReleaseToAgent(target);
            pointCurrentAt(brandRoot, target);
            message.accept("Installed " + brand.sourceLabel() + " " + version);
            LOG.info("Installed " + brand.sourceLabel() + " " + version + " into " + target);
            return;
        }
        if (brand == Brand.OCTOP) {
            installOctop(brand, version, brandRoot, target, message);
            handReleaseToAgent(target);
            pointCurrentAt(brandRoot, target);
            message.accept("Installed " + brand.sourceLabel() + " " + version);
            LOG.info("Installed " + brand.sourceLabel() + " " + version + " into " + target);
            return;
        }
        if (brand == Brand.COMFY) {
            installComfy(brand, version, brandRoot, target, message);
            handReleaseToAgent(target);
            pointCurrentAt(brandRoot, target);
            message.accept("Installed " + brand.sourceLabel() + " " + version);
            LOG.info("Installed " + brand.sourceLabel() + " " + version + " into " + target);
            return;
        }
        if (brand == Brand.STUDIO) {
            installStudio(brand, version, brandRoot, target, message);
            handReleaseToAgent(target);
            pointCurrentAt(brandRoot, target);
            message.accept("Installed " + brand.sourceLabel() + " " + version + " (embedded)");
            LOG.info("Installed " + brand.sourceLabel() + " " + version + " into " + target);
            return;
        }
        if (brand == Brand.MOEKOE) {
            installMoeKoe(brand, version, brandRoot, target, message);
            handReleaseToAgent(target);
            pointCurrentAt(brandRoot, target);
            message.accept("Installed " + brand.sourceLabel() + " " + version);
            LOG.info("Installed " + brand.sourceLabel() + " " + version + " into " + target);
            return;
        }
        if (brand.source() == Brand.Source.GITHUB) {
            installGitHub(brand, version, brandRoot, target, message);
            handReleaseToAgent(target);
            pointCurrentAt(brandRoot, target);
            message.accept("Installed " + brand.sourceLabel() + " " + version);
            LOG.info("Installed " + brand.sourceLabel() + " " + version + " into " + target);
            return;
        }

        Path bin = target.resolve(brand.installMarker());
        // "A Node.js with pnpm" rather than "a Node.js": the install runs `pnpm add`, and a
        // PATH-probed runtime without one is how the managed runtime — installed *with*
        // pnpm — came to be ignored while every brand install failed on a bare `pnpm`.
        // TUI brands prefer that managed runtime so their narrow engines range cannot
        // silently pick up an older host Node.
        DshNodeRuntime runtime = (brand.prefersManagedNode()
                ? DshNodeRuntime.detectManaged()
                        .filter(DshNodeRuntime::canManagePlugins)
                        .or(DshNodeRuntime::detectWithPnpm)
                : DshNodeRuntime.detectWithPnpm())
                .orElseThrow(() -> new BrandException("Node.js was not found on PATH and no panel-managed runtime "
                        + "is installed; installing " + brand.npmPackage(version) + " needs one. "
                        + "Open Settings -> Node.js for a one-click managed runtime, or install Node.js yourself."));
        try {
            runtime = org.jackhuang.hmcl.dsh.PnpmProvisioner.ensure(runtime, message::accept);
        } catch (org.jackhuang.hmcl.dsh.DshException e) {
            throw new BrandException("Could not prepare pnpm for " + brand.sourceLabel() + ": "
                    + e.getMessage(), e);
        }
        if (!runtime.canManagePlugins()) {
            throw new BrandException(runtime.pnpmMissing("installing " + brand.sourceLabel()).getMessage());
        }
        String pnpm = runtime.pnpm().toString();
        String registry = npmRegistry(message);

        try {
            Files.createDirectories(target);
            // `pnpm add` runs as the agent and writes the tree here; the panel is the one that
            // made the directory. Same rule as an instance home — and the reason a brand
            // install fails with EACCES on a data directory that is not setgid.
            Privileges.prepareAgentDirectory(target, Privileges.AGENT_SHARED_DIRECTORY);
            Privileges.prepareAgentDirectory(releases, Privileges.AGENT_SHARED_DIRECTORY);
            // pnpm add wants a package.json to extend; give it a minimal private one.
            Path manifest = target.resolve("package.json");
            if (!Files.exists(manifest)) {
                Files.writeString(manifest,
                        "{\"name\":\"hdsl-brand-" + brand.id() + "\",\"private\":true}\n",
                        StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            throw new BrandException("Failed to prepare " + target, e);
        }

        List<String> command = new ArrayList<>(List.of(
                pnpm, "add", "--dir", target.toString(),
                brand.npmPackage(version) + "@" + version,
                "--reporter=append-only",
                "--registry=" + registry,
                "--config.dangerously-allow-all-builds=true"));
        // pnpm's default (isolated) layout leaves a package's own dependencies as links
        // beside it inside `.pnpm`, and on Windows those links are not created for a
        // package that ships a `node_modules` directory of its own — Kimi Code does.
        // The install then reports success while the tool cannot resolve `ws` at all
        // (measured on Windows 10, pnpm 11.28.6: `ERR_MODULE_NOT_FOUND: ws`). A hoisted
        // layout puts the dependencies in the project's `node_modules`, which is what
        // these tools were written against; POSIX keeps the isolated layout it had.
        if (org.jackhuang.hmcl.util.platform.OperatingSystem.CURRENT_OS
                == org.jackhuang.hmcl.util.platform.OperatingSystem.WINDOWS
                || brand.prefersHoistedNodeModules()) {
            command.add("--config.node-linker=hoisted");
        }
        message.accept("Installing " + brand.npmPackage(version) + " " + version);
        LOG.info("Installing " + brand.npmPackage(version) + " " + version + ": " + String.join(" ", command));

        Path log = brandRoot.resolve(INSTALL_LOG);
        java.util.Map<String, String> installEnvironment = runtime.pathEnvironment();
        if (brand == Brand.GROK) {
            // Grok's `postinstall` decompresses a ~200 MB platform binary into
            // `$GROK_HOME` (default `~/.grok`). Point it at the release so the
            // binary lands beside the package every instance of this version
            // reuses, instead of in the panel's own home: that home is not
            // meant to carry 200 MB per install, and in a container it may not
            // even be writable (the postinstall then fails quietly and every
            // instance pays the decompression itself).
            installEnvironment = new java.util.HashMap<>(installEnvironment);
            installEnvironment.put("GROK_HOME", target.resolve(".grok").toString());
        }
        try (OutputStreamAppend output = new OutputStreamAppend(log);
                BufferedReader reader = run(command, target, installEnvironment, output)) {
            StringBuilder tail = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                output.writeLine(line);
                if (tail.length() > 0) {
                    tail.append(" | ");
                }
                tail.append(line);
                if (tail.length() > 2000) {
                    tail.delete(0, tail.length() - 1000);
                }
                message.accept(line);
            }
            int code = output.exitCode();
            if (code != 0) {
                throw new BrandException(brand.npmPackage(version) + " " + version + " failed to install (exit " + code
                        + "): " + tail);
            }
        } catch (IOException e) {
            throw new BrandException("Failed to run pnpm for " + brand.npmPackage(version), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrandException("Installing " + brand.npmPackage(version) + " was interrupted", e);
        }

        // The extensionless `.bin/<tool>` is a POSIX shim; on Windows the
        // startable form is `<tool>.cmd` beside it. `Executables.resolve` knows
        // both layouts, so a successful install is not reported as missing just
        // because only the `.cmd` exists there.
        if (!Files.exists(bin)
                && org.jackhuang.hmcl.util.platform.Executables.resolve(bin.toString()).isEmpty()) {
            throw new BrandException(brand.npmPackage(version) + " " + version
                    + " installed without its executable (" + bin + "); the package's install scripts may have "
                    + "been skipped or failed — see " + log);
        }
        ensureMuslInfiniteCanvasAddon(brand, brandRoot, target, message);
        handReleaseToAgent(target);
        pointCurrentAt(brandRoot, target);
        message.accept("Installed " + brand.npmPackage(version) + " " + version);
        LOG.info("Installed " + brand.npmPackage(version) + " " + version + " into " + target);
    }

    /// Gives a musl host the one native addon infinite-canvas imports.
    ///
    /// `fs-native-extensions` publishes prebuilds for linux-x64/linux-arm64,
    /// darwin and win32, but none for musl, and `index.js` imports `tryLock`
    /// from it while the bundle is loading — so without this the server dies
    /// with `No native build was found for platform=linux arch=x64 libc=musl`.
    /// The only export infinite-canvas uses is an `fcntl(2)` record lock (the
    /// workspace's single-writer guard), so the panel compiles a minimal N-API
    /// addon for that one function and writes it where `require-addon`
    /// resolves `prebuilds/<os>-<arch>-musl`.
    ///
    /// Compilation needs Node's N-API headers. A managed runtime carries them
    /// (`include/node`); a system Node needs its `-dev` package. Nothing here
    /// runs on glibc, where the published prebuild is used.
    ///
    /// @param brand   the brand being installed
    /// @param brandRoot the brand's root, for the install log
    /// @param target  the release directory holding `node_modules`
    /// @param message progress sink
    /// @throws BrandException when the addon cannot be built or loaded
    private static void ensureMuslInfiniteCanvasAddon(Brand brand, Path brandRoot, Path target,
                                                      Sink message) throws BrandException {
        if (brand != Brand.INFINITE_CANVAS || !PythonRuntimeManager.isMusl()) {
            return;
        }
        String platform = UvRuntime.platformTag();
        List<Path> packages = fsNativeExtensionPackages(target);
        if (packages.isEmpty()) {
            throw new BrandException("fs-native-extensions is missing under " + target
                    + "; the release cannot start (its install log should name the failed pnpm step)");
        }
        List<Path> missing = new ArrayList<>();
        for (Path pkg : packages) {
            if (!Files.isRegularFile(pkg.resolve("prebuilds").resolve(platform)
                    .resolve("fs-native-extensions.node"))) {
                missing.add(pkg);
            }
        }
        if (missing.isEmpty()) {
            return;
        }

        DshNodeRuntime runtime = DshNodeRuntime.detectWithPnpm()
                .orElseThrow(() -> new BrandException("musl 上要为 fs-native-extensions 编译锁实现，"
                        + "但 PATH 上没有可用的 Node.js，也没有面板托管运行时；请先到"
                        + "「设置 → Node.js」安装一个后重试"));
        Path include = nodeApiHeaders(runtime);
        Path log = brandRoot.resolve(INSTALL_LOG);
        Map<String, String> environment = new HashMap<>(runtime.pathEnvironment());

        String cc = org.jackhuang.hmcl.util.platform.Executables.resolve("cc")
                .map(Path::toString).orElse(null);
        if (cc == null) {
            BuildToolchainManager.Toolchain toolchain =
                    ensureSourceBuildToolchain("Infinite Canvas", message);
            String path = toolchain.pathOf("cc");
            if (path == null) {
                throw new BrandException("musl 上要为 fs-native-extensions 编译锁实现，"
                        + "但没有找到 C 编译器；请安装 build-base（Alpine: apk add build-base）"
                        + "后在「自举」页安装静态 musl GCC 工具链，或直接重试");
            }
            cc = path;
            toolchain.applyTo(environment);
        }

        Path source = null;
        try {
            source = Files.createTempDirectory("hdsl-fs-ext-").resolve("trylock.c");
            try (InputStream in = BrandInstaller.class.getResourceAsStream(
                    "/musl/fs-native-extensions-trylock.c")) {
                if (in == null) {
                    throw new BrandException("This panel build is missing"
                            + " /musl/fs-native-extensions-trylock.c");
                }
                Files.write(source, in.readAllBytes());
            }
            Privileges.handTreeToAgent(source.getParent());
            source.toFile().setReadable(true, false);

            for (Path pkg : missing) {
                Path prebuilds = pkg.resolve("prebuilds").resolve(platform);
                Files.createDirectories(prebuilds);
                Privileges.handTreeToAgent(prebuilds);
                Path addon = prebuilds.resolve("fs-native-extensions.node");
                message.accept("编译 musl 的 fs-native-extensions 锁实现（" + platform + "）");
                runChecked(List.of(cc, "-shared", "-fPIC", "-O2", "-I", include.toString(),
                                "-o", addon.toString(), source.toString()),
                        pkg, environment, log, message, "building the musl fs-native-extensions addon");
                String version = packageVersion(pkg);
                if (version != null) {
                    Files.copy(addon, prebuilds.resolve(
                                    "fs-native-extensions@" + version + ".node"),
                            StandardCopyOption.REPLACE_EXISTING);
                }
                runChecked(List.of(runtime.node().toString(), "-e",
                                "require(process.argv[1])", addon.toString()),
                        pkg, environment, log, message, "loading the musl fs-native-extensions addon");
            }
        } catch (IOException e) {
            throw new BrandException("musl 上编译 fs-native-extensions 锁实现失败: "
                    + e.getMessage(), e);
        } finally {
            if (source != null) {
                FileUtils.deleteDirectoryQuietly(source.getParent());
            }
        }
    }

    /// The installed copies of `fs-native-extensions`.
    ///
    /// pnpm's isolated layout keeps them under `.pnpm/fs-native-extensions@…`;
    /// a hoisted layout (Windows, or a brand that asks for it) keeps one at the
    /// top. Both are returned so a future layout change does not silently skip
    /// the addon.
    ///
    /// @param target the release directory
    /// @return the package directories, possibly empty
    static List<Path> fsNativeExtensionPackages(Path target) {
        List<Path> packages = new ArrayList<>();
        Path direct = target.resolve("node_modules").resolve("fs-native-extensions");
        if (Files.isDirectory(direct)) {
            packages.add(direct);
        }
        Path store = target.resolve("node_modules").resolve(".pnpm");
        if (Files.isDirectory(store)) {
            try (Stream<Path> entries = Files.list(store)) {
                for (Path entry : entries.toList()) {
                    if (!entry.getFileName().toString().startsWith("fs-native-extensions@")) {
                        continue;
                    }
                    Path pkg = entry.resolve("node_modules").resolve("fs-native-extensions");
                    if (Files.isDirectory(pkg)) {
                        packages.add(pkg);
                    }
                }
            } catch (IOException e) {
                LOG.warning("Could not list the pnpm store under " + store, e);
            }
        }
        packages.sort(Comparator.comparing(Path::toString));
        return packages;
    }

    /// The directory holding `node_api.h` for a runtime.
    ///
    /// @param runtime the Node.js runtime the brand was installed with
    /// @return the include directory
    /// @throws BrandException when neither the runtime nor the host ships the headers
    private static Path nodeApiHeaders(DshNodeRuntime runtime) throws BrandException {
        List<Path> candidates = new ArrayList<>();
        Path bin = runtime.node().getParent();
        if (bin != null && bin.getParent() != null) {
            candidates.add(bin.getParent().resolve("include").resolve("node"));
        }
        candidates.add(Path.of("/usr/include/node"));
        candidates.add(Path.of("/usr/local/include/node"));
        String home = System.getProperty("user.home");
        if (home != null && !home.isBlank()) {
            candidates.add(Path.of(home).resolve(".cache").resolve("node-gyp")
                    .resolve(runtime.nodeVersion()).resolve("include").resolve("node"));
        }
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate.resolve("node_api.h"))) {
                return candidate;
            }
        }
        throw new BrandException("musl 上要为 fs-native-extensions 编译锁实现，但找不到 Node "
                + runtime.nodeVersion() + " 的 N-API 头文件（node_api.h）。面板托管的 Node"
                + " 自带 include/node；使用系统 Node 时请安装开发包"
                + "（Alpine: apk add nodejs-dev），或在「设置 → Node.js」安装托管运行时后重试。");
    }

    /// A package's `version` field, or `null` when it cannot be read.
    ///
    /// @param packageDirectory the package root
    /// @return the version string, or `null`
    private static @Nullable String packageVersion(Path packageDirectory) {
        try {
            JsonElement parsed = JsonParser.parseString(
                    Files.readString(packageDirectory.resolve("package.json"), StandardCharsets.UTF_8));
            return parsed.isJsonObject() && parsed.getAsJsonObject().has("version")
                    ? parsed.getAsJsonObject().get("version").getAsString() : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /// The PI WEB install: one pnpm command adds the web app and the Pi SDK it
    /// is verified against, then an audit records what the release can do.
    ///
    /// `node-pty` has no Linux prebuild (measured on 1.1.0: the tarball carries
    /// darwin and win32 only), so the browser terminal depends on a C++
    /// toolchain there. Upstream ships it as an *optional* dependency, which
    /// means a failed build never fails the install — the web app runs and its
    /// terminal does not. The audit therefore asks the package's own runtime
    /// check (`pi-web-sessiond --check-runtime`, which loads the bundled
    /// terminal provider) instead of guessing from file names.
    /// The embedded Studio jar travels inside the panel jar; installing it is
    /// extracting, not downloading (docs/studio.md §12.1 面板自带). The
    /// version picker shows exactly this one version, so "install" can never
    /// mismatch what was bundled.
    ///
    /// The extraction is recorded in `release.json` with the jar's SHA-256.
    /// That manifest is the install state: a release whose manifest does not
    /// name the embedded build is stale even if the directory exists.
    private static void installStudio(Brand brand, String version, Path brandRoot, Path target,
                                      Sink message) throws BrandException {
        String embeddedVersion = StudioSource.embeddedVersion();
        if (embeddedVersion == null) {
            throw new BrandException("This panel jar was built without the Studio bundle"
                    + " (-PskipStudio or /data/hdsl-studio not beside it);"
                    + " build the panel with the studio repo next to it, or install"
                    + " Studio standalone (java -jar studio.jar).");
        }
        if (!embeddedVersion.equals(version)) {
            throw new BrandException("This panel bundle carries Studio " + embeddedVersion
                    + ", not " + version + "; upgrade the panel to get a newer Studio.");
        }
        String expectedHash = StudioSource.embeddedSha256();
        if (expectedHash == null) {
            throw new BrandException("Embedded " + StudioSource.JAR_RESOURCE
                    + " is missing from this panel jar");
        }
        Path jar = target.resolve(brand.installMarker());
        Path temp = target.resolve(brand.installMarker() + ".tmp");
        try {
            Files.createDirectories(target);
            String actualHash;
            try (InputStream source = StudioSource.openEmbeddedJar()) {
                if (source == null) {
                    throw new BrandException("Embedded " + StudioSource.JAR_RESOURCE
                            + " is missing from this panel jar");
                }
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                try (DigestInputStream hashing = new DigestInputStream(source, digest);
                     OutputStream out = Files.newOutputStream(temp,
                             StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                             StandardOpenOption.WRITE)) {
                    hashing.transferTo(out);
                }
                actualHash = HexFormat.of().formatHex(digest.digest());
            }
            if (!expectedHash.equals(actualHash)) {
                throw new BrandException("The embedded Studio jar changed while it was being"
                        + " extracted (expected " + expectedHash + ", read " + actualHash + ")");
            }
            try {
                Files.move(temp, jar, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temp, jar, StandardCopyOption.REPLACE_EXISTING);
            }
            writeStudioRelease(target, new StudioReleaseInfo(version, actualHash,
                    System.currentTimeMillis()));
            Privileges.prepareAgentDirectory(target, Privileges.AGENT_SHARED_DIRECTORY);
            message.accept("Extracted embedded studio.jar " + version);
        } catch (BrandException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
            }
            throw e;
        } catch (IOException | NoSuchAlgorithmException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
            }
            throw new BrandException("Failed to extract the embedded studio.jar", e);
        }
    }

    /// Re-extracts the embedded jar even when the installed release already
    /// matches. Only the hidden developer switch (`HDSL_STUDIO_DEV_RELOAD`)
    /// uses it: a dev panel rebuilds the jar without bumping the version, so
    /// the manifest hash is the only thing that changes.
    ///
    /// @param version   the embedded version to extract
    /// @param brandRoot the brand's directory under the data directory
    /// @return the refreshed release directory
    /// @throws BrandException when the bundle is missing or cannot be extracted
    public static Path refreshEmbeddedStudio(String version, Path brandRoot) throws BrandException {
        Path target = brandRoot.resolve(RELEASES_DIR).resolve(version);
        installStudio(Brand.STUDIO, version, brandRoot, target, new Sink((message, fraction) -> {
        }));
        handReleaseToAgent(target);
        pointCurrentAt(brandRoot, target);
        LOG.info("Refreshed the embedded Studio release " + version + " (developer reload)");
        return target;
    }

    /// Reads a Studio release's manifest, or `null` when the directory has none
    /// (an install from before the formal release flow).
    public static @Nullable StudioReleaseInfo studioReleaseInfo(Path target) {
        Path file = target.resolve(STUDIO_RELEASE_FILE);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            JsonObject json = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8))
                    .getAsJsonObject();
            return new StudioReleaseInfo(
                    json.has("version") ? json.get("version").getAsString() : "",
                    json.has("sha256") ? json.get("sha256").getAsString() : "",
                    json.has("installedAt") ? json.get("installedAt").getAsLong() : 0L);
        } catch (RuntimeException | IOException e) {
            LOG.warning("Could not read " + file, e);
            return null;
        }
    }

    /// Whether a release directory contains exactly the embedded jar this panel
    /// build carries. A missing manifest means "not current" so a legacy
    /// extraction is repaired by the next install.
    static boolean studioReleaseCurrent(Path target) {
        StudioReleaseInfo info = studioReleaseInfo(target);
        String version = StudioSource.embeddedVersion();
        String hash = StudioSource.embeddedSha256();
        return info != null && version != null && hash != null
                && version.equals(info.version()) && hash.equals(info.sha256())
                && Files.isRegularFile(target.resolve(Brand.STUDIO.installMarker()));
    }

    private static void writeStudioRelease(Path target, StudioReleaseInfo info) throws BrandException {
        JsonObject json = new JsonObject();
        json.addProperty("product", "studio");
        json.addProperty("version", info.version());
        json.addProperty("sha256", info.sha256());
        json.addProperty("source", "embedded");
        json.addProperty("installedAt", info.installedAt());
        Path file = target.resolve(STUDIO_RELEASE_FILE);
        Path temp = target.resolve(STUDIO_RELEASE_FILE + ".tmp");
        try {
            Files.writeString(temp, json + "\n", StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new BrandException("Failed to record the Studio release in " + file, e);
        }
    }

    private static void installPiWeb(Brand brand, String version, Path brandRoot, Path target,
                                     Sink message, Mode mode) throws BrandException {
        String sdk = brand.pairedSdkVersion(version);
        if (sdk == null) {
            throw new BrandException("no verified Pi pairing for " + brand.sourceLabel() + " " + version
                    + "; the panel installs only the pairs its adapter was written for");
        }
        DshNodeRuntime runtime = DshNodeRuntime.detectWithPnpm()
                .orElseThrow(() -> new BrandException("Node.js was not found on PATH and no panel-managed runtime "
                        + "is installed; installing " + brand.npmPackage(version) + " needs one. "
                        + "Open Settings -> Node.js for a one-click managed runtime, or install Node.js yourself."));
        if (!runtime.canManagePlugins()) {
            throw new BrandException(runtime.pnpmMissing("installing " + brand.sourceLabel()).getMessage());
        }
        String pnpm = runtime.pnpm().toString();
        String registry = npmRegistry(message);

        try {
            Files.createDirectories(target);
            Privileges.prepareAgentDirectory(target, Privileges.AGENT_SHARED_DIRECTORY);
            Privileges.prepareAgentDirectory(target.getParent(), Privileges.AGENT_SHARED_DIRECTORY);
            Path manifest = target.resolve("package.json");
            if (!Files.exists(manifest)) {
                Files.writeString(manifest,
                        "{\"name\":\"hdsl-brand-" + brand.id() + "\",\"private\":true}\n",
                        StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            throw new BrandException("Failed to prepare " + target, e);
        }

        String webVersion = Brand.isLegacyPiWebTag(version)
                ? version : Brand.PI_LEGACY_WEB_LATEST;
        List<String> command = new ArrayList<>(List.of(pnpm, "add", "--dir", target.toString()));
        if (mode == Mode.FULL) {
            command.add(Brand.PI_LEGACY_WEB_PACKAGE + "@" + webVersion);
        }
        command.add(Brand.PI_SDK_PACKAGE + "@" + sdk);
        command.add("--reporter=append-only");
        command.add("--registry=" + registry);
        command.add("--config.dangerously-allow-all-builds=true");
        // pi-web-cn's peer range stops at 1.4.0 even though the SDK works fine.
        command.add("--config.strict-peer-dependencies=false");
        if (OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS) {
            command.add("--config.node-linker=hoisted");
        }

        message.accept(mode == Mode.FULL
                ? "Installing Pi " + sdk + " with legacy pi-web " + webVersion
                : "Installing only the Pi terminal (" + Brand.PI_SDK_PACKAGE + "@" + sdk + "), without the web app");
        LOG.info("Installing " + brand.sourceLabel() + " " + version + " (" + mode + "): "
                + String.join(" ", command));

        Path log = brandRoot.resolve(INSTALL_LOG);
        try (OutputStreamAppend output = new OutputStreamAppend(log);
                BufferedReader reader = run(command, target, runtime.pathEnvironment(), output)) {
            StringBuilder tail = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                output.writeLine(line);
                if (tail.length() > 0) {
                    tail.append(" | ");
                }
                tail.append(line);
                if (tail.length() > 2000) {
                    tail.delete(0, tail.length() - 1000);
                }
                message.accept(line);
            }
            int code = output.exitCode();
            if (code != 0) {
                throw new BrandException(brand.sourceLabel() + " " + version
                        + " failed to install (exit " + code + "): " + tail
                        + (mode == Mode.FULL
                                ? " — if only the web app failed, install the terminal-only release instead"
                                : ""));
            }
        } catch (IOException e) {
            throw new BrandException("Failed to run pnpm for " + brand.sourceLabel(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrandException("Installing " + brand.sourceLabel() + " was interrupted", e);
        }

        Path sdkManifest = target.resolve("node_modules").resolve(Brand.PI_SDK_PACKAGE)
                .resolve("package.json");
        if (!Files.isRegularFile(sdkManifest)) {
            throw new BrandException("The Pi SDK (" + Brand.PI_SDK_PACKAGE + "@" + sdk
                    + ") is missing after the install; see " + log);
        }
        if (mode == Mode.FULL && !Files.exists(target.resolve("node_modules/.bin/pi-web"))) {
            throw new BrandException(Brand.PI_LEGACY_WEB_PACKAGE + "@" + webVersion
                    + " installed without its executable; see " + log);
        }

        boolean pty = mode == Mode.FULL && checkTerminalPrerequisite(target, brandRoot, runtime, message);
        writeReleaseInfo(target, new ReleaseInfo(version, sdk, mode == Mode.FULL, pty,
                System.currentTimeMillis()));
    }

    /// Asks pi-web's own runtime check whether the browser terminal can load.
    ///
    /// The launcher's `--check-runtime` runs `runtimePreflight --terminal`, which
    /// loads the bundled terminal provider and reports the native module. A
    /// non-zero exit is the one authoritative "no PTY here" answer; the install
    /// continues either way, and the release records what it found.
    ///
    /// @return whether the browser terminal is available
    private static boolean checkTerminalPrerequisite(Path target, Path brandRoot, DshNodeRuntime runtime,
                                                     Sink message) {
        Path launcher = target.resolve("node_modules/.bin/pi-web-sessiond");
        if (!Files.exists(launcher)) {
            message.accept("Terminal check skipped: pi-web-sessiond is missing from the release");
            return false;
        }
        List<String> command = List.of(
                org.jackhuang.hmcl.util.platform.Executables.resolve(launcher.toString()).toString(),
                "--check-runtime");
        try (OutputStreamAppend output = new OutputStreamAppend(brandRoot.resolve(INSTALL_LOG));
                BufferedReader reader = run(command, target, runtime.pathEnvironment(), output)) {
            StringBuilder detail = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                output.writeLine(line);
                detail.append(line).append('\n');
            }
            int code = output.exitCode();
            if (code == 0) {
                message.accept("Browser terminal ready (node-pty loaded)");
                return true;
            }
            message.accept("Browser terminal unavailable (node-pty did not load): " + bounded(detail.toString()));
            message.accept("The web app still runs; its in-browser terminal does not. "
                    + "Install a C++ toolchain (python3, make, g++) and repair the release to enable it.");
            return false;
        } catch (Exception e) {
            message.accept("Could not run the terminal prerequisite check: " + e.getMessage());
            return false;
        }
    }

    private static String bounded(String text) {
        String trimmed = text.strip();
        return trimmed.length() > 500 ? trimmed.substring(trimmed.length() - 500) : trimmed;
    }

    /// Whether a release directory is usable by this brand.
    ///
    /// PI WEB answers on the Pi SDK alone: a terminal-only release has no
    /// `pi-web` executable and is still a release. Every other brand keeps its
    /// single marker.
    static boolean releaseUsable(Brand brand, Path target) {
        if (brand != Brand.PI_WEB) {
            return Files.exists(target.resolve(brand.installMarker()));
        }
        return Files.isRegularFile(target.resolve("node_modules")
                .resolve(Brand.PI_SDK_PACKAGE).resolve("package.json"));
    }

    /// The same, for a caller that needs a specific shape: [Mode#FULL] also
    /// needs the web executable, [Mode#TERMINAL_ONLY] is satisfied by the SDK.
    private static boolean releaseUsable(Brand brand, Path target, Mode mode) {
        if (!releaseUsable(brand, target)) {
            return false;
        }
        return brand != Brand.PI_WEB || mode != Mode.FULL
                || Files.exists(target.resolve("node_modules/.bin/pi-web"));
    }

    /// Reads a PI WEB release's `release.json`, or `null` when it has none.
    ///
    /// Old releases (installed before the audit existed) answer `null`; the
    /// caller treats that as "assume the pair is there", which is what the
    /// files on disk say.
    public static @Nullable ReleaseInfo releaseInfo(Path target) {
        Path file = target.resolve("release.json");
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            JsonObject json = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8))
                    .getAsJsonObject();
            return new ReleaseInfo(
                    json.has("piWeb") ? json.get("piWeb").getAsString() : "",
                    json.has("piSdk") ? json.get("piSdk").getAsString() : "",
                    !json.has("webAvailable") || json.get("webAvailable").getAsBoolean(),
                    json.has("ptyAvailable") && json.get("ptyAvailable").getAsBoolean(),
                    json.has("installedAt") ? json.get("installedAt").getAsLong() : 0L);
        } catch (RuntimeException | IOException e) {
            LOG.warning("Could not read " + file, e);
            return null;
        }
    }

    private static void writeReleaseInfo(Path target, ReleaseInfo info) throws BrandException {
        JsonObject json = new JsonObject();
        json.addProperty("piWeb", info.version());
        json.addProperty("piSdk", info.pairedSdk());
        json.addProperty("webAvailable", info.webAvailable());
        json.addProperty("ptyAvailable", info.ptyAvailable());
        json.addProperty("installedAt", info.installedAt());
        Path file = target.resolve("release.json");
        try {
            Files.writeString(file, json + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new BrandException("Failed to record the release audit in " + file, e);
        }
    }

    /// The GitHub-brand install: download the tag's source zip, unpack it,
    /// install the server and web workspaces, build the web app.
    ///
    /// Deliberately not `git clone`: on this deployment's network github.com's
    /// git transport is cut mid-handshake routinely, while codeload serves the
    /// whole source in about a second and a half — a plain, retryable HTTPS
    /// download that also removes the `git` dependency entirely.
    ///
    /// The desktop workspace is deliberately **not** installed: nothing in it
    /// serves the web UI, and its Electron dependency would download a binary
    /// the panel never runs. (`ELECTRON_SKIP_BINARY_DOWNLOAD` is set anyway as
    /// insurance against a future lockfile that pulls it in through another
    /// workspace.)
    private static void installGitHub(Brand brand, String version, Path brandRoot, Path target,
                                      Sink message) throws BrandException {
        DshNodeRuntime runtime = DshNodeRuntime.detect()
                .or(DshNodeRuntime::detectManaged)
                .orElseThrow(() -> new BrandException("Node.js was not found on PATH and no panel-managed runtime "
                        + "is installed; installing " + brand.sourceLabel() + " needs one. "
                        + "Open Settings -> Node.js for a one-click managed runtime, or install Node.js yourself."));
        String registry = npmRegistry(message);
        Path log = brandRoot.resolve(INSTALL_LOG);

        // A leftover half-unpacked attempt would mix with the new sources.
        if (Files.exists(target)) {
            FileUtils.deleteDirectoryQuietly(target);
        }

        String archive = BrandSources.archive().url();
        String url = archive.replaceAll("/$", "") + "/" + brand.githubSlug()
                + "/zip/refs/tags/" + brand.releaseTag(version);
        BrandException downloadFailure = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (attempt > 1) {
                message.accept("Download did not finish; retrying (attempt " + attempt + " of 3)");
            }
            try {
                message.accept("Downloading " + url);
                LOG.info("Downloading " + url + " (attempt " + attempt + " of 3)");
                extractZip(download(url), target, message::cancelled);
                downloadFailure = null;
                break;
            } catch (BrandException e) {
                downloadFailure = e;
            }
        }
        if (downloadFailure != null) {
            throw downloadFailure;
        }

        java.util.Map<String, String> environment = new java.util.HashMap<>(runtime.pathEnvironment());
        environment.put("ELECTRON_SKIP_BINARY_DOWNLOAD", "1");
        // `--include-workspace-root` is load-bearing: the engine package
        // (`claude-web-engine`, the community Claude Code build that speaks
        // OpenAI/Gemini provider protocols) is a dependency of the ROOT
        // project, not of the server workspace — installing only the two
        // workspaces leaves it out, the app silently falls back to the
        // official Claude Code, and every OpenAI-type provider stops working
        // (measured 2026-10-12 on 0.2.1: the startup banner reported `runtime:
        // claude 2.1.283`, the SDK's own binary).
        // The engine tarball is an absolute GitHub URL, and this network drops
        // github.com mid-transfer routinely: npm's own retries plus a whole-run
        // retry loop. `npm ci` rebuilds node_modules from scratch, so a failed
        // run leaves nothing half-installed to reason about.
        List<String> npmCi = List.of("npm", "ci", "-w", "server", "-w", "web", "--include-workspace-root",
                "--registry=" + registry,
                "--fetch-retries=3", "--fetch-retry-maxtimeout=30000", "--fetch-timeout=180000");
        // Absolute GitHub-release tarball dependencies (`claude-web-engine`) bypass
        // the npm registry mirror. Fetch them up front with mirror candidates and
        // verify the lockfile's sha512, then point npm ci at the local files.
        Path tarballCache = brandRoot.resolve("cache").resolve("github-tarballs");
        try {
            Files.createDirectories(tarballCache);
        } catch (IOException ignored) {
            // Non-fatal: fetchVerified falls back to npm ci on failure.
        }
        java.util.List<GitHubTarballPrefetch.TarballRef> refs = GitHubTarballPrefetch.findTarballRefs(target);
        java.util.List<GitHubTarballPrefetch.TarballRef> verified = refs.isEmpty()
                ? java.util.List.of()
                : GitHubTarballPrefetch.fetchVerified(refs, tarballCache,
                        BrandSources.release(brand).url(), message::accept);
        Runnable rewriteAction = () -> { };
        if (!verified.isEmpty()) {
            try {
                rewriteAction = GitHubTarballPrefetch.rewriteToLocalFiles(target, verified, tarballCache);
            } catch (IOException e) {
                message.accept("Local tarball rewrite unavailable; npm ci uses the original URL");
            }
        }
        final Runnable restoreManifests = rewriteAction;
        try {
            BrandException ciFailure = null;
            for (int attempt = 1; attempt <= 3; attempt++) {
                if (attempt > 1) {
                    message.accept("Dependency install did not finish; retrying (attempt " + attempt + " of 3)");
                }
                try {
                    runChecked(npmCi, target, environment, log, message, "installing dependencies");
                    ciFailure = null;
                    break;
                } catch (BrandException e) {
                    // A cancel kills npm with SIGKILL/SIGTERM (exit 137/143). The user
                    // asked to stop; never turn that into three more 3-minute runs.
                    if (message.cancelled() || (e.getMessage() != null
                            && e.getMessage().contains("Install step was cancelled"))) {
                        throw e;
                    }
                    ciFailure = e;
                }
            }
            if (ciFailure != null) {
                throw ciFailure;
            }
        } finally {
            restoreManifests.run();
        }
        runChecked(List.of("npm", "run", "build", "-w", "web"),
                target, environment, log, message, "building the web app");

        if (!Files.exists(target.resolve(brand.installMarker()))) {
            throw new BrandException(brand.sourceLabel() + " " + version + " built without its web app ("
                    + target.resolve(brand.installMarker()) + ") — see " + log);
        }
    }

    // ------------------------------------------------------------------
    // MoeKoe Music — the panel's music front-end with the NAS library patch
    // ------------------------------------------------------------------

    /// Installs one MoeKoe Music tag: source zip → first-party patch overlay
    /// → web build → server dependencies. The overlay is what makes the
    /// instance panel-shaped:
    ///
    /// - `docker/app.js` is **replaced** by the resource of the same name —
    ///   ports from the environment (two instances must coexist), a `/library/*`
    ///   + `/media/*` surface over `MEDIA_ROOT`, and a readiness line
    ///   [BrandRuntime] recognises;
    /// - `patch-frontend.mjs` (also a resource, run with the release as cwd)
    ///   adds the "NAS 媒体库" source to the local-music view through
    ///   exact-anchor edits, and fails the install when an anchor is gone;
    /// - the web build runs with `VITE_APP_API_URL=api` — **relative**, so
    ///   every request stays inside the `/i/<id>/` mount (upstream's docker
    ///   build uses `/api`, which would hit the panel's own API root);
    /// - `docker/package.json` gets its `github:` kugoumusicapi dependency
    ///   rewritten to a codeload tarball (this network kills git transports,
    ///   same reason as [installGitHub]) and gains `music-metadata` for the
    ///   server-side tag scan.
    ///
    /// The Electron halves of the root manifest are dropped exactly like
    /// upstream's own Dockerfile does — the web build does not need them and
    /// the binary downloads would only slow the install down.
    private static void installMoeKoe(Brand brand, String version, Path brandRoot, Path target,
                                      Sink message) throws BrandException {
        DshNodeRuntime runtime = DshNodeRuntime.detectWithPnpm()
                .orElseThrow(() -> new BrandException("Node.js with pnpm was not found on PATH and no "
                        + "panel-managed runtime is installed; installing " + brand.sourceLabel()
                        + " needs one. Open Settings -> Node.js for a one-click managed runtime."));
        if (!runtime.canManagePlugins()) {
            throw new BrandException(runtime.pnpmMissing("installing " + brand.sourceLabel()).getMessage());
        }
        String pnpm = runtime.pnpm().toString();
        String registry = npmRegistry(message);
        Path log = brandRoot.resolve(INSTALL_LOG);

        if (Files.exists(target)) {
            FileUtils.deleteDirectoryQuietly(target);
        }
        fetchTarball(brand, version, target, message);

        java.util.Map<String, String> environment = new java.util.HashMap<>(runtime.pathEnvironment());
        environment.put("ELECTRON_SKIP_BINARY_DOWNLOAD", "1");

        try {
            moeKoeManifestSurgery(target.resolve("package.json"));
            moeKoeDockerManifest(target.resolve("docker").resolve("package.json"));
            copyMoeKoeResource("/moekoe/app.js", target.resolve("docker").resolve("app.js"));
            Path patchScript = target.resolve(".hdsl-patch").resolve("patch-frontend.mjs");
            copyMoeKoeResource("/moekoe/patch-frontend.mjs", patchScript);
            runChecked(List.of(runtime.node().toString(), patchScript.toString()),
                    target, environment, log, message, "applying the NAS library patch");
        } catch (IOException e) {
            throw new BrandException("Could not apply the MoeKoe patch overlay: " + e.getMessage(), e);
        }

        // The manifest no longer matches the upstream lockfile (Electron deps
        // removed, docker deps rewritten), so the lockfile is a starting
        // point, not a contract.
        runChecked(List.of(pnpm, "install", "--no-frozen-lockfile",
                        "--reporter=append-only", "--registry=" + registry),
                target, environment, log, message, "installing web dependencies");

        java.util.Map<String, String> buildEnvironment = new java.util.HashMap<>(environment);
        // Relative on purpose — see the method comment.
        buildEnvironment.put("VITE_APP_API_URL", "api");
        runChecked(List.of(pnpm, "run", "build"),
                target, buildEnvironment, log, message, "building the web app");

        runChecked(List.of(pnpm, "install", "--no-frozen-lockfile",
                        "--reporter=append-only", "--registry=" + registry),
                target.resolve("docker"), environment, log, message, "installing server dependencies");

        if (!Files.isRegularFile(target.resolve("dist/index.html"))) {
            throw new BrandException("MoeKoe Music " + version + " built without its web app ("
                    + target.resolve("dist/index.html") + ") — see " + log);
        }
        if (!Files.isDirectory(target.resolve("docker").resolve("node_modules"))) {
            throw new BrandException("MoeKoe Music " + version + " has no server dependencies ("
                    + target.resolve("docker") + ") — see " + log);
        }
        try {
            JsonObject marker = new JsonObject();
            marker.addProperty("version", version);
            marker.addProperty("patch", "hdsl-moekoe-2");
            marker.addProperty("installedAt", java.time.Instant.now().toString());
            Files.writeString(target.resolve(brand.installMarker()), marker.toString(),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new BrandException("Could not write the install marker", e);
        }
    }

    /// Drops the Electron-only dependencies from the root manifest — the same
    /// set upstream's Dockerfile removes before its web build.
    private static void moeKoeManifestSurgery(Path manifest) throws IOException {
        JsonObject json = JsonParser.parseString(Files.readString(manifest, StandardCharsets.UTF_8))
                .getAsJsonObject();
        if (json.has("devDependencies")) {
            JsonObject dev = json.getAsJsonObject("devDependencies");
            dev.remove("electron");
            dev.remove("electron-builder");
        }
        if (json.has("dependencies")) {
            JsonObject deps = json.getAsJsonObject("dependencies");
            for (String name : List.of("electron-is-dev", "electron-log", "electron-store",
                    "electron-updater", "kugoumusicapi")) {
                deps.remove(name);
            }
        }
        Files.writeString(manifest, json.toString(), StandardCharsets.UTF_8);
    }

    /// Prepares the docker-side manifest: the `github:` shorthand becomes a
    /// codeload tarball URL (plain HTTPS, no git), and `music-metadata` joins
    /// for the library scan.
    private static void moeKoeDockerManifest(Path manifest) throws IOException {
        JsonObject json = JsonParser.parseString(Files.readString(manifest, StandardCharsets.UTF_8))
                .getAsJsonObject();
        JsonObject deps = json.has("dependencies")
                ? json.getAsJsonObject("dependencies")
                : new JsonObject();
        if (!json.has("dependencies")) {
            json.add("dependencies", deps);
        }
        if (deps.has("kugoumusicapi")) {
            String spec = deps.get("kugoumusicapi").getAsString();
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("^(?:github:)?([\\w.-]+)/([\\w.-]+)#([0-9a-f]{7,40})$")
                    .matcher(spec.trim());
            if (matcher.matches()) {
                deps.addProperty("kugoumusicapi", "https://codeload.github.com/"
                        + matcher.group(1) + "/" + matcher.group(2) + "/tar.gz/" + matcher.group(3));
            }
            // A registry spec (`^1.2.3`) is left alone — it already downloads
            // over HTTPS.
        }
        deps.addProperty("music-metadata", "^11.16.1");
        Files.writeString(manifest, json.toString(), StandardCharsets.UTF_8);
    }

    /// Copies one `/moekoe/` resource out of the panel jar into the release.
    private static void copyMoeKoeResource(String resource, Path destination) throws IOException {
        try (java.io.InputStream in = BrandInstaller.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("panel jar is missing the resource " + resource);
            }
            Files.createDirectories(destination.getParent());
            Files.copy(in, destination, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // ------------------------------------------------------------------
    // Image instances (ComfyUI) — docs/image-instance.md
    // ------------------------------------------------------------------

    /// The CPU torch wheel index ComfyUI installs from. The Aliyun mirror is
    /// the measured-fast default; override with `HDSL_PYTORCH_INDEX`.
    private static final String PYTORCH_CPU_INDEX = System.getenv()
            .getOrDefault("HDSL_PYTORCH_INDEX", "https://mirrors.aliyun.com/pytorch-wheels/cpu/");

    /// The torch/torchvision pair measured on 2026-11-29 (appendix A): the
    /// `+cpu` wheels come from [#PYTORCH_CPU_INDEX], and torchvision 0.24.1
    /// pairs with torch 2.9.1.
    private static final String COMFY_TORCH = "torch==2.9.1+cpu";
    private static final String COMFY_TORCHVISION = "torchvision==0.24.1+cpu";

    /// Requirements groups that are safe to drop for a headless instance: demo media for the
    /// sample workflows, the in-app documentation bundle, and the two packages `requirements.txt`
    /// itself files under "non essential dependencies".
    ///
    /// Measured cost of keeping them: ~550 MB more to download and ~2 GB more on disk (the docs
    /// alone unpack 24 MB into 1.1 GB). Dropping them keeps the install near 3 GB instead of 5 GB.
    private static final List<String> COMFY_OPTIONAL = List.of(
            "comfyui-workflow-templates",
            "comfyui-embedded-docs",
            "PyOpenGL",
            "kornia",
            "spandrel");

    /// `uv pip install --dry-run -v` prints one of these per wheel it would fetch. It is the only
    /// way to learn the URL list without re-implementing its platform-tag matching.
    private static final java.util.regex.Pattern WHEEL_URL =
            java.util.regex.Pattern.compile("No cache entry for: (https?://\\S+\\.whl)");

    /// Downloads and unpacks a GitHub tag's source zip into `destination`,
    /// three attempts, keeping the HTTP status in the failure.
    private static void fetchTarball(Brand brand, String version, Path destination, Sink message)
            throws BrandException {
        String archive = BrandSources.archive().url();
        // A twelve-hex version is a commit — an upstream that never tags. Anything else is a tag
        // and keeps the configured prefix.
        String ref = version.matches("[0-9a-f]{7,40}")
                ? "/zip/" + version
                : "/zip/refs/tags/" + brand.releaseTag(version);
        String url = archive.replaceAll("/$", "") + "/" + brand.githubSlug() + ref;
        BrandException failure = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (attempt > 1) {
                message.accept("Download did not finish; retrying (attempt " + attempt + " of 3)");
            }
            try {
                message.accept("Downloading " + url);
                LOG.info("Downloading " + url + " (attempt " + attempt + " of 3)");
                extractZip(download(url), destination, message::cancelled);
                return;
            } catch (BrandException e) {
                failure = e;
            }
        }
        throw failure != null ? failure : new BrandException("Download failed: " + url);
    }

    /// The environment every uv invocation shares: one cache per brand root,
    /// copy links (the data volume is not guaranteed to support hardlinks),
    /// the configured PyPI mirror and the pinned CPython mirror. uv may fetch
    /// the requested interpreter from that mirror — these brands pin versions
    /// the host cannot be expected to have (3.12, 3.14.5).
    private static Map<String, String> uvEnvironment(Path brandRoot) {
        Map<String, String> environment = new HashMap<>();
        environment.put("UV_CACHE_DIR", brandRoot.resolve("cache/uv").toString());
        environment.put("UV_LINK_MODE", "copy");
        environment.put("UV_NO_PROGRESS", "1");
        environment.put("UV_DEFAULT_INDEX", BrandSources.pypi().url());
        environment.put("PIP_INDEX_URL", BrandSources.pypi().url());
        BrandSources.Effective python = BrandSources.python();
        if (!BrandSources.PYTHON_DEFAULT.equals(python.url())) {
            environment.put("UV_PYTHON_INSTALL_MIRROR", python.url());
        }
        return environment;
    }

    /// Builds `venvDir` with the panel's uv for exactly `pythonVersion`.
    private static Path uvVenv(Path venvDir, String pythonVersion, Path brandRoot, Sink message, Path log)
            throws BrandException {
        return uvVenv(venvDir, pythonVersion, "Python " + pythonVersion, brandRoot, message, log);
    }

    /// Builds `venvDir` from an already resolved interpreter, so uv does not
    /// resolve or download a patch release of its own.
    private static Path uvVenv(Path venvDir, Path python, Path brandRoot, Sink message, Path log)
            throws BrandException {
        return uvVenv(venvDir, python.toString(), "managed CPython", brandRoot, message, log);
    }

    private static Path uvVenv(Path venvDir, String pythonSpec, String display,
                               Path brandRoot, Sink message, Path log)
            throws BrandException {
        Path uv = ensureSharedUv(message);
        try {
            Files.createDirectories(venvDir.getParent());
        } catch (IOException e) {
            throw new BrandException("Failed to prepare " + venvDir.getParent(), e);
        }
        runChecked(List.of(uv.toString(), "venv", "--python", pythonSpec, venvDir.toString()),
                venvDir.getParent(), uvEnvironment(brandRoot), log, message,
                "creating the " + display + " venv");
        // uv links the interpreter into the venv, and the panel's
        // Executables.startable canonicalises command[0] — the link would be
        // resolved to uv's own interpreter and pyvenv.cfg (hence the venv's
        // site-packages) lost. Replace the links with copies so the venv is
        // self-contained however it is started.
        try (java.util.stream.Stream<Path> entries = Files.list(venvDir.resolve("bin"))) {
            for (Path link : entries.filter(Files::isSymbolicLink).toList()) {
                Path target = link.toRealPath();
                Files.delete(link);
                Files.copy(target, link);
                if (!link.toFile().setExecutable(true)) {
                    throw new IOException("could not mark " + link + " executable");
                }
            }
        } catch (IOException e) {
            throw new BrandException("Failed to make the venv interpreter self-contained in "
                    + venvDir, e);
        }
        Path python = venvDir.resolve("bin/python");
        if (!Files.isRegularFile(python)) {
            throw new BrandException("uv created no interpreter at " + python);
        }
        return python;
    }

    /// `uv pip install` into an existing venv with the shared mirror/cache env.
    private static void runUv(Path brandRoot, Path venvDir, Sink message, Path log, String what, String... args)
            throws BrandException {
        Path uv = ensureSharedUv(message);
        List<String> command = new ArrayList<>(List.of(uv.toString(), "pip", "install",
                "--python", venvDir.resolve("bin/python").toString()));
        command.addAll(List.of(args));
        runChecked(command, venvDir.getParent(), uvEnvironment(brandRoot), log, message, what);
    }

    /// Installs with a **real** download bar: ask uv what it would fetch, fetch it here, then
    /// install from the local wheelhouse.
    ///
    /// uv reports no byte counts, so the bar it produced was a time-based guess — one that could
    /// not say "5 GB" before the wait began, and could not show progress for a twenty-minute
    /// download. Resolution stays uv's job (it knows the platform tags); the panel only needs the
    /// URL list, and `--dry-run -v` prints exactly that.
    private static void uvInstallWithProgress(Path brandRoot, Path venv, Path target, Sink message,
                                              Path log, String what, double base, double span,
                                              String... args)
            throws BrandException {
        List<String> urls = resolveWheels(brandRoot, venv, target, log, what, args);
        if (urls.isEmpty()) {
            // Either uv's verbose format changed or everything was already cached. Installing the
            // plain way is slower to watch than guessing at URLs would be to get wrong.
            runUv(brandRoot, venv, message, log, what, args);
            return;
        }
        Path wheels = target.resolve("wheels");
        long downloaded;
        try {
            Files.createDirectories(wheels);
            downloaded = downloadWheels(urls, wheels, message, base, span * 0.9);
        } catch (IOException e) {
            throw new BrandException("Failed to prepare " + wheels, e);
        }
        message.report("Downloaded " + megabytes(downloaded) + " in " + urls.size()
                + " wheels; installing from the local wheelhouse", base + span * 0.95);
        List<String> offline = new ArrayList<>(List.of("--no-index", "--find-links", wheels.toString()));
        offline.addAll(List.of(args));
        try {
            runUv(brandRoot, venv, message, log, what, offline.toArray(String[]::new));
        } catch (BrandException offlineFailure) {
            // An sdist in the set cannot be installed with `--no-index`. Keep the wheels that did
            // arrive and let uv finish online rather than failing an install that nearly worked.
            message.accept("Offline install did not fit (an sdist?); finishing online");
            runUv(brandRoot, venv, message, log, what, args);
        }
    }

    /// The wheels `uv pip install --dry-run -v` would fetch, deduplicated, in uv's own order.
    ///
    /// The probe runs with a throwaway cache: uv only prints "No cache entry for" for wheels it
    /// does not already hold, so a warm cache would yield a partial list and the offline install
    /// would then fail on the missing members.
    private static List<String> resolveWheels(Path brandRoot, Path venv, Path target, Path log,
                                              String what, String... args) throws BrandException {
        Path uv = ensureSharedUv(line -> {
        });
        List<String> command = new ArrayList<>(List.of(uv.toString(), "pip", "install",
                "--dry-run", "-v",
                "--python", venv.resolve("bin/python").toString()));
        command.addAll(List.of(args));
        Map<String, String> environment = new HashMap<>(uvEnvironment(brandRoot));
        environment.put("UV_CACHE_DIR", target.resolve("uv-probe-cache").toString());
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        runChecked(command, venv.getParent(), environment, log, line -> {
            java.util.regex.Matcher matcher = WHEEL_URL.matcher(line);
            if (matcher.find()) {
                seen.add(matcher.group(1));
            }
        }, what);
        return new ArrayList<>(seen);
    }

    /// Downloads every URL, advancing one cumulative bar across the whole set.
    ///
    /// The total is summed from `HEAD` responses *before* the first byte, so the bar has a real
    /// denominator and the number can be announced up front — the part that was missing when a
    /// five-gigabyte install looked like any other "installing…".
    private static long downloadWheels(List<String> urls, Path dir, Sink message,
                                       double base, double span) throws BrandException {
        long[] sizes = new long[urls.size()];
        long total = 0;
        for (int i = 0; i < urls.size(); i++) {
            sizes[i] = headLength(urls.get(i));
            if (sizes[i] > 0) {
                total += sizes[i];
            }
        }
        if (total > 0) {
            message.accept("ComfyUI needs about " + megabytes(total) + " of downloads in "
                    + urls.size() + " wheels (roughly 3 GB on disk once unpacked)");
        }
        long done = 0;
        for (int i = 0; i < urls.size(); i++) {
            String url = urls.get(i);
            String name = url.substring(url.lastIndexOf('/') + 1);
            double share = total > 0 ? done / (double) total : 0;
            double before = base + span * share;
            double weight = total > 0 && sizes[i] > 0 ? span * (sizes[i] / (double) total) : 0;
            // 整个下载阶段共用一个步骤条：第 70 个 wheel 应该接着第 69 个走，而不是从 0 重来。
            double stageScale = total > 0 && sizes[i] > 0 ? sizes[i] / (double) total : 0;
            String label = "下载 " + (i + 1) + "/" + urls.size() + " " + name;
            try (java.io.InputStream in = download(url, message, label, before, weight,
                    share, stageScale)) {
                Files.copy(in, dir.resolve(name),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                throw new BrandException("Failed to save " + name, e);
            }
            done += Math.max(0, sizes[i]);
        }
        return done;
    }

    /// A `HEAD` request's `Content-Length`, or -1 when the server does not say (the bar then
    /// falls back to counting bytes without a denominator).
    private static long headLength(String url) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .build();
            return CLIENT.send(request, HttpResponse.BodyHandlers.discarding())
                    .headers().firstValueAsLong("Content-Length").orElse(-1L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1L;
        } catch (java.io.IOException | RuntimeException e) {
            return -1L;
        }
    }

    /// Announces the npm registry an install will use, and names the fix when it is the slow one.
    ///
    /// A brand install that takes an hour is otherwise unexplainable: the panel's default preset is
    /// "follow the deployment", and a deployment that exports
    /// `NPM_CONFIG_REGISTRY=https://registry.npmjs.org/` gets the public registry — measured at
    /// ~28 KB/s on this machine, against npmmirror's ~25 MB/s (both numbers are the ones the
    /// preset list already carries). The panel honours an explicit environment value, because that
    /// is what "follow the deployment" means, so the line that matters is the one telling the
    /// operator that the setting overrides it.
    ///
    /// @param message the install's sink
    /// @return the registry URL to pass to pnpm/npm
    private static String npmRegistry(Sink message) {
        NpmRegistry.Effective effective = NpmRegistry.effective();
        message.accept("npm registry: " + effective.registry() + " (" + effective.source() + ")");
        boolean fromDeployment = "environment".equals(effective.source())
                || "default".equals(effective.source());
        if (fromDeployment && NpmRegistry.DEFAULT.equals(effective.registry())) {
            message.accept("  ^ this is the public registry, measured at ~28 KB/s here;"
                    + " settings -> download source -> npm source -> npmmirror measures ~25 MB/s."
                    + " The setting wins over NPM_CONFIG_REGISTRY, so it is safe to change.");
        }
        return effective.registry();
    }

    /// Writes the marker the install is judged by, last, with the versions the
    /// install actually resolved.
    private static void writeInstallJson(Path target, String... keyValues) throws BrandException {
        JsonObject json = new JsonObject();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            json.addProperty(keyValues[i], keyValues[i + 1]);
        }
        try {
            Files.writeString(target.resolve("install.json"), json + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new BrandException("Failed to write install.json in " + target, e);
        }
    }

    /// ComfyUI: source zip + uv venv (Python 3.12) + the pinned CPU torch stack.
    private static void installComfy(Brand brand, String version, Path brandRoot, Path target, Sink message)
            throws BrandException {
        Path log = brandRoot.resolve(INSTALL_LOG);
        if (Files.exists(target)) {
            FileUtils.deleteDirectoryQuietly(target);
        }
        Path app = target.resolve("app");
        Path venv = target.resolve("venv");
        try {
            Files.createDirectories(target);
        } catch (IOException e) {
            throw new BrandException("Failed to prepare " + target, e);
        }
        fetchTarball(brand, version, app, message);
        // Use the panel's pinned CPython 3.12 build instead of letting uv resolve
        // `--python 3.12` on its own. uv's default patch (3.12.11 at the time of
        // writing) is absent from the NJU mirror, so the download 404s before a
        // single dependency is installed (measured 2026-11-30).
        Path python = buildPython(PythonRuntimeManager.defaultVersion(), message);
        uvVenv(venv, python, brandRoot, message, log);
        // torch first, from the CPU wheel mirror: letting requirements.txt pull
        // torch from PyPI would fetch the multi-GB CUDA build. The Aliyun page is
        // a flat wheel listing, not a PEP 503 index, so it goes in as find-links
        // while torch's own dependencies still resolve through the PyPI mirror.
        // Optional groups are dropped *before* the first attempt. Downloading them first and then
        // retrying without them — which is what this did — pays for the bytes twice: the media
        // packages alone are ~550 MB, and the retry only happens after they land on disk.
        Path requirements = app.resolve("requirements.txt");
        Path filtered = target.resolve("requirements-brand.txt");
        try {
            List<String> kept = new ArrayList<>();
            for (String line : Files.readAllLines(requirements, StandardCharsets.UTF_8)) {
                String stripped = line.strip();
                boolean optional = false;
                for (String prefix : COMFY_OPTIONAL) {
                    if (stripped.startsWith(prefix)) {
                        optional = true;
                        break;
                    }
                }
                if (!optional) {
                    kept.add(line);
                }
            }
            Files.write(filtered, kept, StandardCharsets.UTF_8);
        } catch (IOException io) {
            throw new BrandException("Failed to filter " + requirements, io);
        }
        message.accept("Dropped the optional groups (workflow templates, embedded docs,"
                + " PyOpenGL, kornia/spandrel): " + COMFY_OPTIONAL);
        message.accept("Installing the CPU torch stack (" + COMFY_TORCH + ")");
        uvInstallWithProgress(brandRoot, venv, target, message, log, "installing the CPU torch stack",
                0.02, 0.28, "--find-links", PYTORCH_CPU_INDEX, COMFY_TORCH, COMFY_TORCHVISION);
        uvInstallWithProgress(brandRoot, venv, target, message, log, "installing ComfyUI requirements",
                0.30, 0.50, "-r", filtered.toString());
        writeInstallJson(target, "brand", brand.id(), "version", version,
                "python", PythonRuntimeManager.defaultVersion(),
                "torch", "2.9.1+cpu", "torchvision", "0.24.1+cpu");
    }




    /// The Octop install: a prebuilt portable archive from the GitHub release,
    /// then the patched dashboard on top.
    ///
    /// The archive already carries CPython 3.12 and every Python dependency, so
    /// the panel does not need a Python toolchain (or Docker) to install it.
    /// Only the SPA is replaced: upstream builds for `/`, while this instance
    /// is mounted at `/i/<token>/` and needs the runtime-base patch.
    private static void installOctop(Brand brand, String version, Path brandRoot, Path target,
                                     Sink message) throws BrandException {
        String asset = octopPortableAsset(version);
        BrandSources.Effective release = BrandSources.release(brand);
        String base = release.url();
        if (base.isBlank()) {
            throw new BrandException("no release base is configured for " + brand.id());
        }
        String url = base.replaceAll("/$", "") + "/" + brand.releaseTag(version) + "/" + asset;

        if (Files.exists(target)) {
            FileUtils.deleteDirectoryQuietly(target);
        }
        // An operator can upload the portable when GitHub's download is unreachable
        // (the 250 MB asset is the fragile part of this install). The upload endpoint
        // verifies the version's SHA-256 before it lands here; verify the file again
        // so a replaced upload cannot skip the check.
        Path uploaded = verifiedUploadedPortable(octopUploadedPortable(brandRoot, asset), message);
        int total = 2;
        stage(message, 0, total, "下载 portable 包（约 260 MB）", 0.0, 0.9, 120, () -> {
            if (uploaded != null) {
                try (InputStream in = Files.newInputStream(uploaded)) {
                    extractZip(in, target, message::cancelled);
                } catch (IOException e) {
                    throw new BrandException("Could not read the uploaded portable " + uploaded
                            + ": " + e.getMessage(), e);
                }
                return;
            }
            // The archive is ~260 MB from GitHub Releases, and this network drops that
            // connection often enough that a single attempt is a coin toss. Retry the
            // whole download-and-unpack: a reset can surface either from `send` or
            // while `extractZip` reads the body, and only a retry covers both.
            BrandException failure = null;
            for (int attempt = 1; attempt <= 3; attempt++) {
                if (attempt > 1) {
                    message.accept("Download did not finish; retrying (attempt " + attempt + " of 3)");
                }
                message.accept("Downloading " + url + " (source: " + release.source() + ")");
                LOG.info("Downloading Octop portable archive " + url + " (attempt " + attempt + " of 3)");
                try {
                    extractZip(download(url, message, "下载 portable 包"), target, message::cancelled);
                    failure = null;
                    break;
                } catch (BrandException e) {
                    failure = e;
                    FileUtils.deleteDirectoryQuietly(target);
                    if (message.cancelled()) {
                        break;
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        });
        stage(message, 1, total, "换成打过挂载点补丁的 dashboard", 0.9, 0.1, 20, () -> {
            markExecutable(target.resolve("runtime/bin"));
            Path dashboard = target.resolve("packages/octop/dashboard");
            if (!Files.isDirectory(dashboard)) {
                throw new BrandException("Octop archive has no packages/octop/dashboard: " + target);
            }
            FileUtils.deleteDirectoryQuietly(dashboard);
            String resource = "/octop/octop-dashboard-" + version + ".zip";
            try (InputStream patched = BrandInstaller.class.getResourceAsStream(resource)) {
                if (patched == null) {
                    throw new BrandException("This panel build has no patched Octop dashboard for " + version
                            + " (" + resource + "); use the version bundled with this panel");
                }
                extractZip(patched, dashboard, message::cancelled);
            } catch (IOException e) {
                throw new BrandException("Could not unpack the patched Octop dashboard: " + e.getMessage(), e);
            }
            if (!Files.exists(dashboard.resolve("index.html"))) {
                throw new BrandException("Octop " + version + " installed without its dashboard ("
                        + dashboard.resolve("index.html") + ")");
            }
            writeMarker(target, "package", version);
        });
        if (uploaded != null) {
            // The upload did its job; keeping a 250 MB copy would just sit in the data
            // directory. A failed install returns before this and keeps it for a retry.
            FileUtils.deleteQuietly(uploaded);
            FileUtils.deleteQuietly(octopPortableDigestFile(uploaded));
        }
        message.report("Installed Octop " + version + " with the patched dashboard · 100%", 1.0);
    }

    /// The portable archive's asset name for this platform and version.
    static String octopPortableAsset(String version) throws BrandException {
        return "Octop-portable-" + octopPlatform() + "-" + version + ".zip";
    }

    /// Where an uploaded portable waits for the next install.
    ///
    /// @param brandRoot the brand's directory
    /// @param asset     the asset name
    /// @return `<brandRoot>/portable/<asset>`
    static Path octopUploadedPortable(Path brandRoot, String asset) {
        return brandRoot.resolve(PORTABLE_DIR).resolve(asset);
    }

    /// The sidecar holding the SHA-256 an upload was checked against.
    static Path octopPortableDigestFile(Path portable) {
        return portable.resolveSibling(portable.getFileName() + PORTABLE_DIGEST_SUFFIX);
    }

    /// Returns the uploaded portable when it matches its recorded digest.
    ///
    /// A mismatch (or a missing sidecar) deletes both files: an unverified archive
    /// must not be unpacked, and leaving it behind would make the next install
    /// delete it again. Returning `null` sends the install back to the download.
    private static @Nullable Path verifiedUploadedPortable(Path portable, Sink message)
            throws BrandException {
        if (!Files.isRegularFile(portable)) {
            return null;
        }
        Path digestFile = octopPortableDigestFile(portable);
        String recorded = readStringQuietly(digestFile);
        String actual = sha256Hex(portable);
        if (recorded != null && recorded.strip().equalsIgnoreCase(actual)) {
            message.accept("Using the uploaded " + portable.getFileName()
                    + " (SHA-256 " + actual.substring(0, 12) + "… verified)");
            LOG.info("Using manually uploaded Octop portable " + portable + " (sha256 " + actual + ")");
            return portable;
        }
        FileUtils.deleteQuietly(portable);
        FileUtils.deleteQuietly(digestFile);
        message.accept("The uploaded portable does not match its recorded SHA-256; deleted it and downloading instead");
        LOG.warning("Removed uploaded Octop portable " + portable + ": expected " + recorded
                + ", got " + actual);
        return null;
    }

    /// The SHA-256 GitHub publishes for one release asset, or `null` when the
    /// release metadata carries none.
    ///
    /// `assets[].digest` is part of the release payload (there is no separate
    /// checksum file to fetch). A missing digest must read as "cannot verify":
    /// the caller rejects the upload rather than accepting it unchecked.
    ///
    /// @param version the upstream version, without the tag prefix
    /// @param asset   the asset name
    /// @return 64 lowercase hex characters, or `null`
    static @Nullable String octopPortableDigest(String version, String asset) throws BrandException {
        String tag = Brand.OCTOP.releaseTag(version);
        String url = "https://api.github.com/repos/" + Brand.OCTOP.githubSlug()
                + "/releases/tags/" + tag;
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "HDSL-web")
                .GET();
        String token = GitHubToken.get();
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        // A client per call: the panel's default SSLContext changes when an
        // operator acknowledges a TLS-inspecting proxy, and a cached client would
        // keep the old one.
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15))
                .build();
        try {
            HttpResponse<String> response = client.send(request.build(),
                    HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status == 404) {
                throw new BrandException("GitHub has no release " + tag + " for "
                        + Brand.OCTOP.githubSlug());
            }
            if (status / 100 != 2) {
                throw new BrandException("GitHub release metadata answered HTTP " + status
                        + (status == 403 || status == 429
                                ? " (rate limit; configure a GitHub token under Settings → Brand sources)"
                                : ""));
            }
            return parsePortableDigest(response.body(), asset);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrandException("Interrupted while reading GitHub release metadata", e);
        } catch (IOException e) {
            throw new BrandException("Could not read GitHub release metadata: " + e.getMessage(), e);
        }
    }

    /// Finds one asset's `sha256:` digest in a GitHub release payload.
    ///
    /// Package-private so the parsing is testable without a network call.
    static @Nullable String parsePortableDigest(String json, String asset) throws BrandException {
        try {
            JsonObject release = JsonParser.parseString(json).getAsJsonObject();
            JsonArray assets = release.getAsJsonArray("assets");
            if (assets == null) {
                return null;
            }
            for (JsonElement element : assets) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject candidate = element.getAsJsonObject();
                JsonElement name = candidate.get("name");
                if (name == null || !name.isJsonPrimitive() || !asset.equals(name.getAsString())) {
                    continue;
                }
                JsonElement digest = candidate.get("digest");
                if (digest == null || !digest.isJsonPrimitive()) {
                    return null;
                }
                String value = digest.getAsString();
                if (!value.startsWith("sha256:")) {
                    return null;
                }
                String hex = value.substring("sha256:".length()).trim()
                        .toLowerCase(java.util.Locale.ROOT);
                return hex.matches("[0-9a-f]{64}") ? hex : null;
            }
            return null;
        } catch (RuntimeException e) {
            throw new BrandException("Could not parse the GitHub release metadata: " + e.getMessage(), e);
        }
    }

    /// Hashes one file with SHA-256.
    private static String sha256Hex(Path file) throws BrandException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException e) {
            throw new BrandException("Could not read " + file + ": " + e.getMessage(), e);
        } catch (NoSuchAlgorithmException e) {
            throw new BrandException("SHA-256 is unavailable in this JVM", e);
        }
    }

    private static @Nullable String readStringQuietly(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /// The last-resort source build: tag archive → dashboard patch/build →
    /// `uv sync` (CPython 3.12 + dependencies) → `.venv/bin/octop`.
    ///
    /// Only Linux/macOS. Windows keeps the portable path: compiling the Python
    /// dependency tree there needs a toolchain the panel deliberately does not
    /// manage, and the portable archive already works.
    static void installOctopSource(Brand brand, String version, Path brandRoot, Path target,
                                   Progress progress) throws BrandException {
        if (OperatingSystem.CURRENT_OS != OperatingSystem.LINUX
                && OperatingSystem.CURRENT_OS != OperatingSystem.MACOS) {
            throw new BrandException("Octop 源码构建只在 Linux / macOS 提供（venv 使用 bin/python 布局）；"
                    + "Windows 请使用便携包安装，BSD 平台暂不支持自动安装。");
        }
        String unsupported = brand.notInstallableReason(OperatingSystem.CURRENT_OS);
        if (unsupported != null) {
            throw new BrandException(unsupported);
        }
        Sink message = new Sink(progress);
        // Keep the previous release until the new build is complete: a failed
        // source build must not take a working package install with it.
        Path backup = target.resolveSibling(target.getFileName() + PREVIOUS_SUFFIX);
        try {
            if (Files.exists(backup)) {
                FileUtils.deleteDirectoryQuietly(backup);
            }
            if (Files.exists(target)) {
                Files.move(target, backup, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new BrandException("Could not stage the Octop source build: " + e.getMessage(), e);
        }
        boolean complete = false;
        try {
            installOctopSourceInto(brand, version, brandRoot, target, message);
            complete = true;
        } finally {
            if (complete) {
                FileUtils.deleteDirectoryQuietly(backup);
                // The pointer is what the page shows as 「当前」 and what an older default used;
                // a source build used to leave it on the release it had just deleted, which made a
                // finished build look like it had never happened.
                pointCurrentAt(brandRoot, target);
            } else {
                FileUtils.deleteDirectoryQuietly(target);
                if (Files.exists(backup)) {
                    try {
                        Files.move(backup, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException e) {
                        LOG.warning("Could not restore the previous Octop release at " + target, e);
                    }
                }
            }
        }
    }

    private static void installOctopSourceInto(Brand brand, String version, Path brandRoot, Path target,
                                               Sink message) throws BrandException {
        if (OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS) {
            throw new BrandException("local source compilation is not supported on Windows; "
                    + "turn sourceBuild off and use the prebuilt portable archive");
        }
        if (OperatingSystem.CURRENT_OS != OperatingSystem.LINUX
                && OperatingSystem.CURRENT_OS != OperatingSystem.MACOS) {
            throw new BrandException("Octop 源码构建只在 Linux / macOS 提供（venv 使用 bin/python 布局）；"
                    + "Windows 请使用便携包安装，BSD 平台暂不支持自动安装。");
        }
        String unsupported = brand.notInstallableReason(OperatingSystem.CURRENT_OS);
        if (unsupported != null) {
            throw new BrandException(unsupported);
        }
        if (Files.exists(target)) {
            FileUtils.deleteDirectoryQuietly(target);
        }
        String archive = BrandSources.archive().url();
        String url = archive.replaceAll("/$", "") + "/" + brand.githubSlug()
                + "/zip/refs/tags/" + brand.releaseTag(version);
        Path log = brandRoot.resolve(INSTALL_LOG);
        int total = 7;

        stage(message, 0, total, "下载源码", 0.00, 0.05, 20, () -> {
            message.accept("Downloading source " + url);
            extractZip(download(url, message, "下载源码"), target, message::cancelled);
        });

        // A source build compiles the dashboard and, through uv, whatever wheels
        // this machine has no binary for. Resolve the toolchain before the
        // expensive npm/uv work, not after it fails in node-gyp or gcc.
        BuildToolchainManager.Toolchain toolchain = ensureSourceBuildToolchain("Octop", message);

        stage(message, 1, total, "应用 dashboard 补丁", 0.05, 0.02, 5, () -> {
            Path patch = target.resolve(".hdsl-octop.patch");
            String resource = octopPatchResource(version);
            try (InputStream in = BrandInstaller.class.getResourceAsStream(resource)) {
                if (in == null) {
                    throw new BrandException("This panel build has no Octop dashboard patch (" + resource + ")");
                }
                Files.copy(in, patch, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                throw new BrandException("Could not write the Octop dashboard patch: " + e.getMessage(), e);
            }
            message.accept("Applying " + resource.substring(resource.lastIndexOf('/') + 1));
            try {
                org.jackhuang.hmcl.dsh.GitService.applyPatch(target, patch);
            } catch (IOException e) {
                throw new BrandException("Install step failed (applying the dashboard patch): "
                        + e.getMessage(), e);
            }
        });

        // The dashboard build is the one step that runs npm. On a musl host
        // there is usually no system npm, and a managed runtime's bin directory
        // is not on the panel's PATH — so the runtime is named here instead of
        // letting `npm` fail with "Cannot run program" after the source download.
        DshNodeRuntime node = DshNodeRuntime.detectSupported()
                .orElseThrow(() -> new BrandException("Octop 源码构建需要 Node.js，但 PATH 上"
                        + "没有，也没有面板托管运行时；请先到「设置 → Node.js」安装一个再重试"));
        if (!node.isNodeSupported()) {
            throw new BrandException("Octop 源码构建需要受支持的 Node.js（"
                    + DshNodeRuntime.NODE_RANGE + "），但当前只有 " + node.nodeVersion()
                    + "；请到「设置 → Node.js」安装一个受支持的运行时后重试");
        }
        if (node.npm() == null) {
            throw new BrandException("Octop 源码构建需要 npm，但当前 Node.js（"
                    + node.nodeVersion() + "）没有 npm；请到「设置 → Node.js」安装托管运行时，"
                    + "或用系统包管理器补上 npm 后重试");
        }
        String npm = node.npm().toString();
        message.accept("构建用 Node " + node.nodeVersion() + "（" + npm + "）");
        String registry = npmRegistry(message);
        Path dashboard = target.resolve("dashboard");
        Map<String, String> npmEnv = new HashMap<>(node.pathEnvironment());
        npmEnv.put("NPM_CONFIG_REGISTRY", registry);
        toolchain.applyTo(npmEnv);
        stage(message, 2, total, "安装前端依赖（npm ci）", 0.07, 0.35, 240, () ->
                runWithPackageCount(dashboard.resolve("node_modules"), dashboard.resolve("package-lock.json"),
                        message, "npm ci", () ->
                                runChecked(List.of(npm, "ci", "--no-audit", "--no-fund", "--registry=" + registry),
                                        dashboard, npmEnv, log, message, "installing dashboard dependencies")));
        npmEnv.put("VITE_BASE_PATH", "./");
        int dashboardHeapMb = dashboardHeapMb();
        npmEnv.put("NODE_OPTIONS", "--max-old-space-size=" + dashboardHeapMb);
        message.accept("dashboard build heap: " + dashboardHeapMb + " MB");
        // `build`, not `build:docker`: the former is `tsc -b && vite build`, and Octop's tsconfig
        // is strict + noUnusedLocals/Parameters. Thirty seconds of type checking during a
        // fifty-minute install buys "a missing import fails the install" instead of "the user
        // opens the page and sees a blank screen" — the TeamDrawer `Link` import was exactly that.
        stage(message, 3, total, "构建 dashboard（含类型检查）", 0.42, 0.15, 150, () -> {
            try {
                runChecked(List.of(npm, "run", "build"),
                        dashboard, npmEnv, log, message, "building the dashboard");
            } catch (BrandException e) {
                // exit 134 是 V8 堆耗尽后的 SIGABRT，光给退出码没人看得懂：把这次用的
                // 上限写出来，用户才知道该加内存还是该换机器构建。
                String detail = e.getMessage();
                if (detail != null && detail.contains("heap out of memory")) {
                    throw new BrandException(detail + "（dashboard 构建的 V8 堆上限是 "
                            + dashboardHeapMb + " MB，由本机可用内存推算；调大面板所在机器的内存，"
                            + "或换一台内存更多的机器构建这个版本）", e);
                }
                throw e;
            }
        });
        // The built SPA is under src/octop/dashboard; the 4+ GiB dependency
        // tree is no longer needed by the runtime or a future launch.
        FileUtils.deleteDirectoryQuietly(dashboard.resolve("node_modules"));

        BrandSources.Effective pypi = BrandSources.pypi();
        BrandSources.Effective pythonMirror = BrandSources.python();
        Path[] uvHolder = new Path[1];
        stage(message, 4, total, "准备 uv", 0.57, 0.08, 30, () ->
                uvHolder[0] = ensureUv(brandRoot, message));
        Path uv = uvHolder[0];
        message.accept("下载源：PyPI=" + pypi.url() + " (" + pypi.source() + ") · CPython="
                + pythonMirror.url() + " (" + pythonMirror.source() + ")");
        Map<String, String> pythonEnv = new HashMap<>();
        pythonEnv.put("UV_CACHE_DIR", brandRoot.resolve("cache/uv").toString());
        pythonEnv.put("UV_LINK_MODE", "copy");
        pythonEnv.put("PYTHONDONTWRITEBYTECODE", "1");
        toolchain.applyTo(pythonEnv);
        pinUvPythonDownloads(pythonEnv);
        // uv reads both names; the deprecated one is kept for older toolchains and for the
        // build scripts some dependencies run themselves.
        pythonEnv.put("UV_DEFAULT_INDEX", pypi.url());
        pythonEnv.put("PIP_INDEX_URL", pypi.url());
        if (!BrandSources.PYTHON_DEFAULT.equals(pythonMirror.url())) {
            pythonEnv.put("UV_PYTHON_INSTALL_MIRROR", pythonMirror.url());
        }
        stage(message, 5, total, "安装 Python 依赖（uv sync + Python 3.12）", 0.65, 0.30, 300, () -> {
            Path pythonInterpreter = buildPython(PythonRuntimeManager.defaultVersion(), message);
            pythonEnv.put("PYTHON", pythonInterpreter.toString());
            UvWatcher uvProgress = new UvWatcher(message, brandRoot,
                    target.resolve(".venv"), brandRoot.resolve("cache/uv/archive-v0"));
            try (uvProgress) {
                runChecked(List.of(uv.toString(), "sync", "--frozen", "--no-dev",
                                "--python", pythonInterpreter.toString()),
                        target, pythonEnv, log, uvProgress, "installing the Python environment");
            }
        });

        stage(message, 6, total, "收尾", 0.95, 0.05, 5, () -> {
            Path octop = target.resolve(".venv/bin/octop");
            if (!Files.isRegularFile(octop)) {
                throw new BrandException("source build produced no .venv/bin/octop in " + target);
            }
            writeMarker(target, "source", version);
        });
        message.report("Installed Octop " + version + " from source · 100%", 1.0);
    }


    /// Resolves the C/C++ toolchain a source build needs, installing the
    /// panel's portable one when the host has none.
    ///
    /// Only source builds call this: a portable archive or a published npm
    /// package needs no compiler, and downloading a toolchain for it would be
    /// a surprise. The returned toolchain is merged into the npm/uv/node
    /// environments by the caller.
    ///
    /// @param label the brand's name, for the error message
    /// @param message the install log
    /// @return the resolved toolchain
    /// @throws BrandException `build_toolchain_missing` when nothing can be provided
    static BuildToolchainManager.Toolchain ensureSourceBuildToolchain(String label,
                                                                      Consumer<String> message)
            throws BrandException {
        return ensureSourceBuildToolchain(label, message, BuildToolchainManager.defaultManager());
    }

    /// The same, with the manager named so a test can drive it without a network.
    ///
    /// @param label the brand's name, for the error message
    /// @param message the install log
    /// @param manager the manager to resolve through
    /// @return the resolved toolchain
    /// @throws BrandException `build_toolchain_missing` when nothing can be provided
    static BuildToolchainManager.Toolchain ensureSourceBuildToolchain(String label,
                                                                      Consumer<String> message,
                                                                      BuildToolchainManager manager)
            throws BrandException {
        try {
            BuildToolchainManager.Toolchain toolchain = manager.ensureForBuild(
                    (line, fraction) -> message.accept("[toolchain] " + line), () -> false);
            message.accept("构建工具链：" + toolchain.describe());
            return toolchain;
        } catch (IOException e) {
            String detail = e.getMessage() == null ? "" : e.getMessage().trim();
            String prefix = "build_toolchain_missing:";
            if (detail.startsWith(prefix)) {
                detail = detail.substring(prefix.length()).trim();
            }
            throw new BrandException("build_toolchain_missing: " + label
                    + " 的源码构建需要 C/C++ 编译器与 make，但面板无法提供（" + detail
                    + "）。联网后重试即可：Windows 会安装 w64devkit，Linux x64 会安装"
                    + " Zig + GNU make 组合；也可以先自行安装 gcc/g++/make。", e);
        }
    }

    // ---------------------------------------------------------------- Hermes --
    //
    // Hermes is installed from the tag's source zip and built locally, because
    // upstream publishes no wheel for a plain install (its `setup.py` refuses
    // wheel/sdist builds outside a Nix sandbox; editable installs are the
    // sanctioned path, which is exactly what `uv sync` does).
    //
    // Three things come from the version's **own** `pm/lock.json` rather than
    // from constants in this file: the uv release, the CPython build, and their
    // download artifacts. A pinned uv here would be the next version's bug —
    // v0.22.5's `uv.lock` is revision 5 and the panel's 0.7.13 cannot parse it
    // (measured: "invalid lock revision"), the same for 0.9.9.
    //
    // The release directory is **not** renamed into place afterwards (unlike
    // Octop): the venv is an editable install whose `direct_url.json` and PEP
    // 660 finder carry absolute paths, so a rename breaks `hermes` itself.

    /// `<brandRoot>/toolchain`, created.
    ///
    /// Every artifact this installer stages — uv, CPython — lands in here, and both
    /// of them need a directory to download into before anything else can happen.
    /// The creation belongs here rather than at the call sites: the first version of
    /// this code wrote `Files.createTempFile(toolchain, …)` without it and every
    /// install died with `NoSuchFileException` in "准备 uv".
    static Path toolchainDirectory(Path brandRoot) throws IOException {
        Path toolchain = brandRoot.resolve("toolchain");
        Files.createDirectories(toolchain);
        return toolchain;
    }

    /// The key `pm/lock.json` files its artifacts under, or `null` on a
    /// platform upstream does not ship for.
    static @Nullable String hermesPlatform() {
        String arch = switch (Architecture.CURRENT_ARCH) {
            case X86_64 -> "x64";
            case ARM64 -> "arm64";
            default -> null;
        };
        if (arch == null) {
            return null;
        }
        return switch (OperatingSystem.CURRENT_OS) {
            case LINUX -> "linux-" + arch;
            case MACOS -> "darwin-" + arch;
            default -> null;
        };
    }

    /// One downloadable artifact: content address plus the fallback URL.
    record HermesArtifact(String sha256, String url) {
    }

    /// What `pm/lock.json` pins for one Hermes version.
    record HermesLock(String uvVersion, HermesArtifact uv, String pythonVersion,
                      HermesArtifact python, @Nullable String pnpmVersion) {
    }

    /// Where upstream publishes every artifact it pins, by content address
    /// (measured 1.9 MB/s against 41 KB/s from the origins themselves).
    static final String HERMES_CDN = "https://hermes-assets.nousresearch.com/upstream/sha256/";

    /// Reads the versions and artifacts one release pins.
    ///
    /// @param release the unpacked source tree
    /// @return the four values this installer needs
    /// @throws BrandException when the file is missing, unreadable, or does not
    ///                          name this platform
    static HermesLock readHermesLock(Path release) throws BrandException {
        Path file = release.resolve("pm").resolve("lock.json");
        String platform = hermesPlatform();
        if (platform == null) {
            throw new BrandException("Hermes has no build for " + OperatingSystem.CURRENT_OS
                    + "/" + Architecture.CURRENT_ARCH + " (pm/lock.json names no artifacts for it)");
        }
        try {
            JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8))
                    .getAsJsonObject();
            JsonObject packages = root.getAsJsonObject("packages");
            JsonObject uv = packages.getAsJsonObject("uv");
            JsonObject python = packages.getAsJsonObject("python");
            JsonObject pnpm = packages.getAsJsonObject("pnpm");
            String pnpmVersion = pnpm != null && pnpm.has("version")
                    && pnpm.get("version").isJsonPrimitive()
                    ? pnpm.get("version").getAsString() : null;
            return new HermesLock(
                    uv.get("version").getAsString(),
                    artifactOf(uv, platform),
                    python.get("version").getAsString(),
                    artifactOf(python, platform),
                    pnpmVersion);
        } catch (IOException | RuntimeException e) {
            throw new BrandException("Could not read " + file + ": " + e.getMessage(), e);
        }
    }

    private static HermesArtifact artifactOf(JsonObject entry, String platform) throws BrandException {
        JsonObject artifacts = entry.getAsJsonObject("artifacts");
        JsonObject artifact = artifacts == null ? null : artifacts.getAsJsonObject(platform);
        if (artifact == null) {
            throw new BrandException("pm/lock.json pins no artifact for " + platform);
        }
        return new HermesArtifact(artifact.get("sha256").getAsString(), artifact.get("url").getAsString());
    }

    /// Downloads an artifact by content address, falling back to the URL the
    /// lock names, and verifies the digest either way.
    static void downloadArtifact(HermesArtifact artifact, Path destination, Consumer<String> message)
            throws BrandException {
        String fromCdn = HERMES_CDN + artifact.sha256();
        try {
            message.accept("Downloading " + fromCdn);
            copyVerified(download(fromCdn), destination, artifact.sha256());
            return;
        } catch (BrandException e) {
            message.accept("Upstream CDN did not serve it (" + e.getMessage() + "); trying " + artifact.url());
        }
        copyVerified(download(artifact.url()), destination, artifact.sha256());
    }

    private static void copyVerified(InputStream in, Path destination, String expectedSha)
            throws BrandException {
        String actual = copyAndHash(in, destination, Long.MAX_VALUE);
        if (!actual.equalsIgnoreCase(expectedSha)) {
            try {
                Files.deleteIfExists(destination);
            } catch (IOException ignored) {
                // The mismatch is the failure to report; the stale file can be
                // overwritten by the next attempt.
            }
            throw new BrandException("Downloaded artifact does not match its sha256 (expected "
                    + expectedSha + ", got " + actual + ")");
        }
    }

    /// Copies a stream to `destination` while hashing it, refusing more than
    /// `maxBytes`.
    ///
    /// Used by the Octop portable upload, which must not let a mistaken pick
    /// fill the data volume. The caller deletes `destination` when anything
    /// else goes wrong.
    ///
    /// @return the lowercase hex SHA-256 of what was written
    static String copyAndHash(InputStream in, Path destination, long maxBytes) throws BrandException {
        try (in) {
            Files.createDirectories(destination.getParent());
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long total = 0;
            try (OutputStream out = Files.newOutputStream(destination,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    total += read;
                    if (total > maxBytes) {
                        throw new BrandException("The uploaded file is larger than "
                                + (maxBytes / (1024 * 1024)) + " MB");
                    }
                    digest.update(buffer, 0, read);
                    out.write(buffer, 0, read);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException e) {
            throw new BrandException("Could not store " + destination + ": " + e.getMessage(), e);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new BrandException("SHA-256 is unavailable in this JVM", e);
        }
    }

    /// Unpacks a `.tar.gz` (the shape both of Hermes' toolchain artifacts have),
    /// keeping symbolic links — CPython's `bin/python3` is a link to the
    /// interpreter, and a copy would break `hermes`'s shebang resolution.
    static void extractTarGz(Path archive, Path destination, java.util.function.BooleanSupplier cancelled)
            throws BrandException {
        try (InputStream raw = Files.newInputStream(archive);
             InputStream gzip = new GZIPInputStream(raw);
             kala.compress.archivers.tar.TarArchiveInputStream tar =
                     new kala.compress.archivers.tar.TarArchiveInputStream(gzip)) {
            kala.compress.archivers.tar.TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                if (cancelled.getAsBoolean()) {
                    throw new BrandException("Install cancelled");
                }
                Path target = SafePaths.resolveArchiveEntry(destination, entry.getName());
                if (target == null) {
                    throw new BrandException("Refusing to unpack `" + entry.getName()
                            + "`: it does not stay inside " + destination.getFileName());
                }
                if (entry.isDirectory()) {
                    SafePaths.createDirectories(destination, target);
                    continue;
                }
                SafePaths.createDirectories(destination, target.getParent());
                if (entry.isSymbolicLink()) {
                    // The link target is as untrusted as the name: an absolute or
                    // `../` target turns every later member that walks through this
                    // link into a write outside the destination, and this runs as
                    // root. `PythonRuntimeManager.extractTar` refuses the same two.
                    String link = entry.getLinkName() == null ? "" : entry.getLinkName().trim();
                    if (link.isEmpty()) {
                        throw new BrandException("The archive gives `" + entry.getName() + "` no link target");
                    }
                    if (Path.of(link).isAbsolute() || link.contains("..")) {
                        throw new BrandException("Refusing to link `" + entry.getName() + "` to `" + link
                                + "`: only a relative link inside the archive is unpacked");
                    }
                    Path resolved = target.getParent().resolve(link).normalize();
                    if (!resolved.startsWith(destination.toAbsolutePath().normalize())) {
                        throw new BrandException("Refusing to link `" + entry.getName() + "` to `" + link
                                + "`: it leaves " + destination.getFileName());
                    }
                    Files.deleteIfExists(target);
                    Files.createSymbolicLink(target, Path.of(link));
                    continue;
                }
                if (entry.isLink()) {
                    Path source = SafePaths.resolveArchiveEntry(destination, entry.getLinkName());
                    if (source == null || !Files.isRegularFile(source)) {
                        throw new BrandException("The archive hard-links `" + entry.getName()
                                + "` to a member that is not there");
                    }
                    try {
                        Files.createLink(target, source);
                    } catch (IOException | UnsupportedOperationException e) {
                        Files.copy(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                    continue;
                }
                try (OutputStream out = Files.newOutputStream(target,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE)) {
                    tar.transferTo(out);
                }
                if ((entry.getMode() & 0111) != 0) {
                    try {
                        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rwxr-xr-x"));
                    } catch (UnsupportedOperationException ignored) {
                        // Windows: no mode bits.
                    }
                }
            }
        } catch (IOException e) {
            throw new BrandException("Could not unpack " + archive.getFileName() + ": " + e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            BrandException explained = localeCannotRepresentNames(e);
            if (explained != null) {
                throw explained;
            }
            throw e;
        }
    }

    /// The install itself: eleven stages, each one a step the panel shows.
    ///
    /// @param brand     the brand (for messages)
    /// @param version   the exact version
    /// @param brandRoot `<data>/brands/hermes`
    /// @param target    `releases/<version>`, written **in place**
    static void installHermes(Brand brand, String version, Path brandRoot, Path target, Sink message)
            throws BrandException {
        if (OperatingSystem.CURRENT_OS != OperatingSystem.LINUX
                && OperatingSystem.CURRENT_OS != OperatingSystem.MACOS) {
            throw new BrandException("Hermes 只在 Linux / macOS 提供安装（依赖 glibc CPython 与对应平台依赖）；"
                    + "Windows 请使用 WSL，FreeBSD / OpenBSD 暂不支持自动安装。");
        }
        String unsupported = brand.notInstallableReason(OperatingSystem.CURRENT_OS);
        if (unsupported != null) {
            throw new BrandException(unsupported);
        }
        String platform = hermesPlatform();
        if (platform == null) {
            throw new BrandException("Hermes has no build for " + OperatingSystem.CURRENT_OS
                    + "/" + Architecture.CURRENT_ARCH);
        }
        String knownRequirement = brand.knownNodeRequirement(version);
        if (knownRequirement != null) {
            // Fail before the four-minute source download, not after npm ci:
            // upstream's .npmrc sets engine-strict, so a wrong Node is a hard
            // failure rather than a warning.
            requireHermesNode(brand, version, knownRequirement);
        }
        if (Files.exists(target)) {
            // In place, never renamed: an editable venv carries absolute paths.
            FileUtils.deleteDirectoryQuietly(target);
        }
        Path log = brandRoot.resolve(INSTALL_LOG);
        int total = 11;

        String archive = BrandSources.archive().url();
        String url = archive.replaceAll("/$", "") + "/" + brand.githubSlug() + "/zip/refs/tags/"
                + brand.releaseTag(version);
        stage(message, 0, total, "下载源码", 0.00, 0.10, 240, () -> {
            message.accept("Downloading " + url);
            // The four minutes this takes at 0.4 MB/s are the longest single step of
            // the install; without feeding the byte counter into the *overall* bar,
            // the page sits at 0% and looks dead while it is in fact downloading.
            extractZip(download(url, message, "下载源码", 0.00, 0.10), target, message::cancelled);
        });

        HermesLock lock = readHermesLock(target);
        message.accept("Lock: uv " + lock.uvVersion() + " · CPython " + lock.pythonVersion());
        BuildToolchainManager.Toolchain toolchain = ensureSourceBuildToolchain("Hermes", message);

        BrandSources.Effective pypi = BrandSources.pypi();
        message.accept("下载源：PyPI=" + pypi.url() + " (" + pypi.source() + ") · npm="
                + NpmRegistry.effective().registry());
        if (BrandSources.PYPI_DEFAULT.equals(pypi.url())) {
            // Measured on this deployment: pythonhosted.org answers at about 80 KB/s,
            // which turns a 285 MB environment into hours. Saying so at the start is
            // cheaper than letting somebody conclude the installer hung.
            message.accept("注意：PyPI 用的是官方源（实测约 80 KB/s，装完要数小时）。"
                    + "到「设置 → 下载源」选一个国内镜像会快一个数量级。");
        }

        Path[] uvHolder = new Path[1];
        stage(message, 1, total, "准备 uv " + lock.uvVersion(), 0.10, 0.03, 30, () -> ioStep(() -> {
            Path toolchainDir = toolchainDirectory(brandRoot);
            Path uv = toolchainDir.resolve("uv");
            if (!Files.isRegularFile(uv)) {
                Path archiveFile = Files.createTempFile(toolchainDir, "uv", ".tar.gz");
                try {
                    downloadArtifact(lock.uv(), archiveFile, message);
                    Path unpacked = Files.createTempDirectory(toolchainDir, "uv-");
                    extractTarGz(archiveFile, unpacked, message::cancelled);
                    Path binary;
                    try (Stream<Path> walk = Files.walk(unpacked, 3)) {
                        binary = walk.filter(path -> path.getFileName().toString().equals("uv"))
                                .filter(Files::isRegularFile)
                                .findFirst()
                                .orElseThrow(() -> new BrandException(
                                        "the uv archive holds no `uv` binary"));
                    }
                    Files.move(binary, uv, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    Files.setPosixFilePermissions(uv, PosixFilePermissions.fromString("rwxr-xr-x"));
                    FileUtils.deleteDirectoryQuietly(unpacked);
                } finally {
                    Files.deleteIfExists(archiveFile);
                }
            }
            uvHolder[0] = uv;
        }));

        Path[] pythonHolder = new Path[1];
        stage(message, 2, total, "准备 CPython " + lock.pythonVersion() + "（共享缓存）", 0.13, 0.12, 120,
                () -> ioStep(() -> {
                    PythonRuntimeManager.Artifact artifact;
                    try {
                        artifact = new PythonRuntimeManager.Artifact(
                                lock.python().url(), lock.python().sha256(), 0, null);
                    } catch (IllegalArgumentException e) {
                        throw new BrandException("python_runtime_missing: the release pins no usable CPython"
                                + " artifact (" + e.getMessage() + ")", e);
                    }
                    PythonResolver.Interpreter host = PythonResolver.forVersion(
                            PythonResolver.majorMinor(lock.pythonVersion()));
                    if (host != null) {
                        message.accept("使用系统 Python " + host.version()
                                + "（不下载锁定的 CPython）：" + host.executable());
                        pythonHolder[0] = host.executable();
                        return;
                    }
                    if (!PythonResolver.managedAllowed()) {
                        throw new BrandException("python_runtime_unavailable: no system Python "
                                + PythonResolver.majorMinor(lock.pythonVersion())
                                + " and HDSL_PYTHON_POLICY=" + PythonResolver.policy().name()
                                .toLowerCase(java.util.Locale.ROOT)
                                + " forbids downloading the locked CPython; install it or set"
                                + " HDSL_PYTHON");
                    }
                    try {
                        PythonRuntimeManager.Installed installed = PythonRuntimeManager.ensure(
                                lock.pythonVersion(), artifact,
                                hermesPythonSource(lock.python(), message),
                                (line, fraction) -> message.accept(line));
                        message.accept("CPython " + lock.pythonVersion() + " 复用共享缓存 "
                                + installed.directory());
                        pythonHolder[0] = installed.interpreter();
                    } catch (IOException e) {
                        throw new BrandException("python_runtime_missing: could not install CPython "
                                + lock.pythonVersion() + " into the shared cache: " + e.getMessage(), e);
                    }
                }));

        Path[] lockBackup = new Path[1];
        stage(message, 3, total, "改写 lock 的下载源", 0.25, 0.02, 20, () -> ioStep(() -> {
            Path lockFile = target.resolve("uv.lock");
            String mirror = BrandSources.pypi().url();
            String origin = originOf(mirror);
            if (origin.isEmpty() || mirror.startsWith("https://pypi.org")) {
                // Nothing to rewrite: the packages are already where uv looks.
                return;
            }
            String text = Files.readString(lockFile, StandardCharsets.UTF_8);
            String rewritten = text.replace("https://files.pythonhosted.org/packages/",
                    origin + "/packages/");
            if (!rewritten.equals(text)) {
                Path backup = lockFile.resolveSibling("uv.lock.orig");
                Files.copy(lockFile, backup, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                Files.writeString(lockFile, rewritten, StandardCharsets.UTF_8);
                lockBackup[0] = backup;
                message.accept("Rewrote the package hosts in uv.lock to " + origin);
            }
        }));

        Map<String, String> pythonEnv = new HashMap<>();
        pythonEnv.put("UV_CACHE_DIR", brandRoot.resolve("cache/uv").toString());
        pythonEnv.put("UV_LINK_MODE", "copy");
        pythonEnv.put("PYTHONDONTWRITEBYTECODE", "1");
        pythonEnv.put("UV_NO_PROGRESS", "1");
        pythonEnv.put("PIP_INDEX_URL", BrandSources.pypi().url());
        toolchain.applyTo(pythonEnv);
        pinUvPythonDownloads(pythonEnv);
        stage(message, 4, total, "安装 Python 依赖（uv sync --extra all）", 0.27, 0.49, 300, () ->
                runChecked(List.of(uvHolder[0].toString(), "sync", "--frozen", "--no-dev",
                                "--python", pythonHolder[0].toString(), "--extra", "all"),
                        target, pythonEnv, log, message, "installing the Python environment"));

        Path venv = target.resolve(".venv");
        Path venvPython = venv.resolve("bin/python");
        stage(message, 5, total, "写 install-stamp", 0.76, 0.02, 10, () -> {
            Path script = target.resolve("scripts/write_install_stamp.py");
            if (!Files.isRegularFile(script)) {
                throw new BrandException("the source has no scripts/write_install_stamp.py");
            }
            List<String> command = new ArrayList<>(List.of(venvPython.toString(), script.toString(),
                    "-o", target.resolve("install-stamp.json").toString(),
                    "--base-version", version,
                    "--update-mechanism", "external",
                    "--source", "zip"));
            String commit = tagCommit(brand, version);
            if (!commit.isEmpty()) {
                command.add("--commit");
                command.add(commit);
            }
            runChecked(command, target, Map.of(), log, message, "writing the install stamp");
        });

        // The source declares its own engines.node; prefer that over the static
        // threshold, and use the Node this brand resolves to — the same one a
        // launch will use. Silently building on another runtime would only move
        // the failure to "the server will not start".
        String declared = BrandNodeRequirement.ofDirectory(target);
        String requirement = declared != null ? declared : knownRequirement;
        DshNodeRuntime node;
        if (requirement != null) {
            node = requireHermesNode(brand, version, requirement);
            message.accept("构建用 Node " + node.nodeVersion() + "（要求 " + requirement + "）");
        } else {
            node = DshNodeRuntime.detect()
                    .or(DshNodeRuntime::detectManaged)
                    .orElseThrow(() -> new BrandException("Node.js was not found on PATH and no panel-managed "
                            + "runtime is installed; building Hermes needs one (Settings -> Node.js)"));
        }
        Map<String, String> nodeEnv = new HashMap<>(node.pathEnvironment());
        nodeEnv.put("npm_config_registry", NpmRegistry.effective().registry());
        toolchain.applyTo(nodeEnv);
        Path products = brandRoot.resolve("products").resolve(version);
        Path icons = products.resolve("icons");
        Path tuiOut = products.resolve("tui");
        Path webOut = target.resolve("hermes_cli/web_dist");

        stage(message, 6, total, "生成图标", 0.78, 0.03, 30, () -> ioStep(() -> {
            Files.createDirectories(icons);
            Map<String, String> env = new HashMap<>(nodeEnv);
            env.put("HERMES_PYTHON", venvPython.toString());
            runChecked(List.of("node", "scripts/generate-icons.mjs",
                            "--source", target.toString(), "--out", icons.toString()),
                    target, env, log, message, "generating the icons");
        }));

        stage(message, 7, total, "安装前端依赖（node-deps）", 0.81, 0.08, 120, () -> {
            if (lock.pnpmVersion() != null && !lock.pnpmVersion().isBlank()) {
                Path pnpmBin = ensureHermesPnpm(lock.pnpmVersion(), node, brandRoot,
                        nodeEnv, log, message);
                String path = nodeEnv.getOrDefault("PATH", "");
                nodeEnv.put("PATH", pnpmBin + java.io.File.pathSeparator + path);
            }
            runChecked(List.of("node", "scripts/build/node-deps.mjs",
                            "--source", target.toString(),
                            "--workspace", "ui-tui", "--workspace", "web"),
                    target, nodeEnv, log, message, "installing the front-end dependencies");
        });

        stage(message, 8, total, "构建 web 工作台", 0.89, 0.06, 120, () ->
                runChecked(List.of("node", "scripts/build/web.mjs",
                                "--source", target.toString(),
                                "--icons", icons.toString(),
                                "--out", webOut.toString()),
                        target, nodeEnv, log, message, "building the web dashboard"));

        stage(message, 9, total, "构建 TUI", 0.95, 0.03, 60, () -> ioStep(() -> {
            runChecked(List.of("node", "scripts/build/tui.mjs",
                            "--source", target.toString(), "--out", tuiOut.toString()),
                    target, nodeEnv, log, message, "building the TUI");
            Path tuiDist = target.resolve("hermes_cli/tui_dist");
            FileUtils.deleteDirectoryQuietly(tuiDist);
            Files.createDirectories(tuiDist);
            Path built = tuiOut.resolve("dist");
            if (!Files.isDirectory(built)) {
                throw new BrandException("the TUI build produced no dist under " + tuiOut);
            }
            copyTree(built, tuiDist);
            Path packageJson = tuiOut.resolve("package.json");
            if (Files.isRegularFile(packageJson)) {
                Files.copy(packageJson, tuiDist.resolve("package.json"),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }));

        stage(message, 10, total, "收尾（恢复 lock、清理、断言）", 0.98, 0.02, 30, () -> ioStep(() -> {
            if (lockBackup[0] != null) {
                Files.move(lockBackup[0], target.resolve("uv.lock"),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            pruneHermesBuild(target, brandRoot, products);
            for (String marker : List.of("hermes_cli/web_dist/index.html",
                    "hermes_cli/tui_dist/entry.js", ".venv/bin/hermes", "install-stamp.json")) {
                if (!Files.exists(target.resolve(marker))) {
                    throw new BrandException("Hermes " + version + " built without " + marker);
                }
            }
        }));
        message.report("Installed Hermes " + version + " from source · 100%", 1.0);
    }

    /// The Node this brand resolves to, checked against a release's declared
    /// range.
    ///
    /// The runtime must be the one a launch would use: Hermes' launcher and its
    /// build share PATH, and upstream's `engine-strict` turns the mismatch into
    /// an `npm ci` failure. Building on a different runtime would make the
    /// install succeed and the start fail — the failure the panel exists to
    /// prevent, just moved one step later.
    /// Installs the pnpm version a Hermes release pins in `pm/lock.json` into the
    /// brand's own toolchain directory and returns its `node_modules/.bin`.
    ///
    /// Hermes' front-end build checks the exact pnpm version in `pm/lock.json`;
    /// the managed Node's pnpm is whatever the panel installed (11.x), so the
    /// build fails with "pnpm 12.15.0 is required ... found 11.29.0" before it
    /// reads a source file. A per-brand pnpm keeps every other brand on the
    /// shared runtime.
    private static Path ensureHermesPnpm(String version, DshNodeRuntime node, Path brandRoot,
                                         Map<String, String> env, Path log, Sink message)
            throws BrandException {
        if (!version.matches("[0-9][0-9A-Za-z.+-]*")) {
            throw new BrandException("pm/lock.json pins an unusable pnpm version: " + version);
        }
        Path dir = brandRoot.resolve("toolchain").resolve("pnpm-" + version);
        // pnpm 11 shipped `node_modules/pnpm/bin/pnpm.cjs`; pnpm 12 uses a
        // native launcher, and npm exposes it as `node_modules/.bin/pnpm` —
        // the exact entry point the build's PATH will find. Checking the old
        // path made a successful install look like a broken one.
        Path cli = dir.resolve("node_modules").resolve(".bin").resolve("pnpm");
        Path bin = dir.resolve("node_modules").resolve(".bin");
        if (!Files.isRegularFile(cli)) {
            if (node.npm() == null) {
                throw new BrandException("Hermes needs pnpm " + version
                        + ", but the selected Node runtime has no npm to install it with");
            }
            FileUtils.deleteDirectoryQuietly(dir);
            try {
                Files.createDirectories(dir);
            } catch (IOException e) {
                throw new BrandException("Could not create " + dir + ": " + e.getMessage(), e);
            }
            message.accept("Installing pnpm " + version + " for Hermes");
            runChecked(List.of(node.npm().toString(), "install", "--prefix", dir.toString(),
                            "pnpm@" + version, "--no-audit", "--no-fund", "--loglevel=error",
                            "--registry=" + NpmRegistry.effective().registry()),
                    brandRoot, env, log, message, "installing pnpm " + version);
        }
        if (!Files.isRegularFile(cli)) {
            throw new BrandException("pnpm " + version + " installed without its entry point under "
                    + dir);
        }
        message.accept("pnpm " + version + " ready at " + bin);
        return bin;
    }

    private static DshNodeRuntime requireHermesNode(Brand brand, String version, String range)
            throws BrandException {
        org.jackhuang.hmcl.dsh.NodeSelection.Resolution current = BrandRuntime.currentNode(brand);
        if (current.runtime() != null
                && NodeSemver.satisfies(current.runtime().nodeVersion(), range)) {
            return current.runtime();
        }
        // The auto resolution prefers the system Node; when that one misses the
        // release's range but a compatible managed runtime is installed, building
        // on it is exactly what the guidance would tell the user to do by hand.
        // Do it, and let the launcher's own fallback keep the two in step.
        DshNodeRuntime compatible = BrandRuntime.managedSatisfying(range);
        if (compatible != null) {
            return compatible;
        }
        throw new BrandException(hermesNodeGuidance(version, range, current));
    }

    /// One actionable sentence: what the release needs, what the panel would
    /// actually run, which installed runtimes would do, and where to switch.
    private static String hermesNodeGuidance(String version, String range,
                                             org.jackhuang.hmcl.dsh.NodeSelection.Resolution current) {
        List<String> compatible = new ArrayList<>();
        for (NodeRuntime runtime : NodeRuntimeManager.listInstalled()) {
            if (NodeSemver.satisfies(runtime.version(), range)) {
                compatible.add(runtime.version() + "（面板托管）");
            }
        }
        if (DshNodeRuntime.detect()
                .filter(runtime -> NodeSemver.satisfies(runtime.nodeVersion(), range)).isPresent()) {
            compatible.add("PATH 上的 Node");
        }
        String now = current.version() == null ? "未找到可用的 Node" : current.version();
        String fix = compatible.isEmpty()
                ? "请到「设置 → Node.js」安装 Node 26，再把品牌/实例的 Node 运行时设成它"
                : "面板里已有满足要求的 " + String.join("、", compatible)
                        + "：到「设置 → 品牌实例」把 hermes 的 Node 运行时切到它"
                        + "（或在该实例上单独指定）";
        return "Hermes " + version + " 要求 Node " + range
                + "（上游 .npmrc 开了 engine-strict，Node 版本不对时 npm ci 会直接失败）。"
                + "当前使用的是 " + now + "。" + fix + "，然后重新安装。";
    }

    /// The shared 3.12 interpreter, downloaded once for every brand that needs one.
    ///
    /// The configured CPython mirror is applied to the pinned archive's address;
    /// its SHA-256 is unchanged, so a mirror that serves other bytes fails rather
    /// than becoming trusted.
    ///
    /// @param message progress sink
    /// @return the installed interpreter
    /// @throws BrandException when the platform has no pinned archive or the
    ///                          download fails
    /// The interpreter a source build should use: a host Python of the same
    /// `major.minor` first, the shared line only when the host has none.
    ///
    /// The policy decides what happens when neither exists: `system-only` fails
    /// with the command that would fix it, `auto` downloads the pinned line.
    ///
    /// @param requiredVersion the build's pinned version, e.g. `3.12.16`
    /// @param message progress sink
    /// @return the interpreter to put in `PYTHON` and pass to uv
    /// @throws BrandException `python_runtime_unavailable` when policy forbids
    ///                        the download and the host has no match
    static Path buildPython(String requiredVersion, Consumer<String> message) throws BrandException {
        String majorMinor = PythonResolver.majorMinor(requiredVersion);
        PythonResolver.Interpreter host = PythonResolver.forVersion(majorMinor);
        if (host != null) {
            message.accept("使用系统 Python " + host.version() + "（不下载共享 CPython）："
                    + host.executable());
            return host.executable();
        }
        if (!PythonResolver.managedAllowed()) {
            throw new BrandException("python_runtime_unavailable: no system Python " + majorMinor
                    + " and HDSL_PYTHON_POLICY="
                    + PythonResolver.policy().name().toLowerCase(java.util.Locale.ROOT)
                    + " forbids downloading the shared CPython; install python" + majorMinor
                    + " or set HDSL_PYTHON");
        }
        return ensureSharedPython(message).interpreter();
    }

    static PythonRuntimeManager.Installed ensureSharedPython(Consumer<String> message)
            throws BrandException {
        PythonRuntimeManager.Artifact artifact = PythonRuntimeManager.defaultArtifact();
        if (artifact == null) {
            // No python-build-standalone archive (e.g. FreeBSD): compile the
            // pinned official CPython source tarball with the host compiler.
            BootstrapCatalog.PythonSource source = PythonRuntimeManager.sourcePin();
            if (!PythonRuntimeManager.sourceFallbackAvailable() || source == null) {
                throw new BrandException("python_runtime_missing: this build pins no CPython "
                        + PythonRuntimeManager.defaultVersion() + " for "
                        + OperatingSystem.CURRENT_OS + "/" + Architecture.CURRENT_ARCH);
            }
            message.accept("当前平台无预编译 CPython 包，使用官方源码包 " + source.version()
                    + " 本地编译安装（PSF-2.0 许可，不内嵌 pip，交给 uv）");
            try {
                return PythonRuntimeManager.defaultManager().ensureDefault(
                        (line, fraction) -> message.accept(line + " (" + Math.round(fraction * 100) + "%)"));
            } catch (IOException e) {
                throw new BrandException("python_runtime_missing: could not build CPython "
                        + PythonRuntimeManager.defaultVersion() + " from source: " + e.getMessage(), e);
            }
        }
        BrandSources.Effective mirror = BrandSources.python();
        if (!BrandSources.PYTHON_DEFAULT.equals(mirror.url())) {
            try {
                artifact = PythonRuntimeManager.relocated(artifact, mirror.url());
            } catch (IllegalArgumentException e) {
                throw new BrandException("python_runtime_missing: the configured CPython mirror ("
                        + mirror.url() + ") is not usable: " + e.getMessage(), e);
            }
        }
        BootstrapRuntimeManager.ArtifactSource source = (url, target) -> {
            message.accept("Downloading " + url);
            try (InputStream in = download(url)) {
                Files.copy(in, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (BrandException e) {
                throw new IOException(e.getMessage(), e);
            }
        };
        try {
            return PythonRuntimeManager.ensure(PythonRuntimeManager.defaultVersion(), artifact,
                    source, (line, fraction) -> message.accept(line));
        } catch (IOException e) {
            throw new BrandException("python_runtime_missing: could not install CPython "
                    + PythonRuntimeManager.defaultVersion() + " into the shared cache: "
                    + e.getMessage(), e);
        }
    }

    /// Hermes' CPython download, keeping its content-addressed CDN first.
    ///
    /// The lock names a fallback URL; the CDN is keyed by the digest and is the
    /// address that measured 1.9 MB/s against the origins' 41 KB/s. Both paths
    /// verify the lock's SHA-256 before [PythonRuntimeManager] sees the file.
    static BootstrapRuntimeManager.ArtifactSource hermesPythonSource(HermesArtifact artifact,
                                                                     Consumer<String> message) {
        return (url, target) -> {
            String fromCdn = HERMES_CDN + artifact.sha256();
            try {
                message.accept("Downloading " + fromCdn);
                try (InputStream in = download(fromCdn)) {
                    copyVerified(in, target, artifact.sha256());
                }
                return;
            } catch (BrandException e) {
                message.accept("Upstream CDN did not serve it (" + e.getMessage()
                        + "); trying " + artifact.url());
            }
            try (InputStream in = download(artifact.url())) {
                copyVerified(in, target, artifact.sha256());
            } catch (BrandException e) {
                throw new IOException(e.getMessage(), e);
            }
        };
    }

    /// The interpreter inside an unpacked CPython artifact (`python/bin/python3.14`
    /// in the `install_only` archives).
    static @Nullable Path findInterpreter(Path root) {
        if (!Files.isDirectory(root)) {
            return null;
        }
        try (Stream<Path> walk = Files.walk(root, 4)) {
            return walk.filter(Files::isRegularFile)
                    .filter(path -> path.getParent() != null
                            && "bin".equals(path.getParent().getFileName().toString()))
                    .filter(path -> path.getFileName().toString().matches("python3\\.\\d+"))
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    /// `https://host[:port]` of a URL, or `""`.
    static String originOf(String url) {
        try {
            URI uri = URI.create(url);
            if (uri.getScheme() == null || uri.getHost() == null) {
                return "";
            }
            return uri.getScheme() + "://" + uri.getHost()
                    + (uri.getPort() > 0 ? ":" + uri.getPort() : "");
        } catch (RuntimeException e) {
            return "";
        }
    }

    /// The commit a release tag points at, for the install stamp.
    ///
    /// The REST API's `/commits/<tag>` answers the commit itself; `git
    /// rev-parse` on an annotated tag would give the tag object's sha, which
    /// upstream's stamp treats as a fallback and discards.
    static String tagCommit(Brand brand, String version) {
        String slug = brand.githubSlug();
        if (slug.isEmpty()) {
            return "";
        }
        String url = "https://api.github.com/repos/" + slug + "/commits/" + brand.releaseTag(version);
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .header("Accept", "application/vnd.github+json")
                    .GET()
                    .build();
            HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                LOG.info("GitHub answered " + response.statusCode() + " for " + url);
                return "";
            }
            return JsonParser.parseString(response.body()).getAsJsonObject()
                    .get("sha").getAsString();
        } catch (IOException | RuntimeException e) {
            LOG.info("Could not resolve the commit of " + brand.releaseTag(version) + ": " + e.getMessage());
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    /// Deletes what the build needed and the runtime does not: the dependency
    /// trees and the staging products (983 MB → 570 MB, measured).
    static void pruneHermesBuild(Path target, Path brandRoot, Path products) {
        for (String relative : List.of("node_modules", "web/node_modules", "ui-tui/node_modules",
                "tests-js/node_modules")) {
            FileUtils.deleteDirectoryQuietly(target.resolve(relative));
        }
        Path apps = target.resolve("apps");
        if (Files.isDirectory(apps)) {
            try (Stream<Path> entries = Files.list(apps)) {
                for (Path app : entries.toList()) {
                    FileUtils.deleteDirectoryQuietly(app.resolve("node_modules"));
                }
            } catch (IOException e) {
                LOG.info("Could not prune " + apps + ": " + e.getMessage());
            }
        }
        FileUtils.deleteDirectoryQuietly(products);
    }

    private static void copyTree(Path source, Path destination) throws IOException {
        try (Stream<Path> walk = Files.walk(source)) {
            for (Path path : walk.toList()) {
                Path relative = source.relativize(path);
                Path target = destination.resolve(relative.toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(path, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /// Installs the shared, pinned uv without a brand install.
    ///
    /// The runtime page provisions the same copy a source build would use; it
    /// verifies before publishing, so a second call is a cache hit.
    ///
    /// @param message progress sink
    /// @return the verified executable
    /// @throws BrandException when the platform is unpinned or the download fails
    public static Path ensureSharedUv(Consumer<String> message) throws BrandException {
        return ensureUv(null, message);
    }

    /// Stops uv from fetching an interpreter of its own.
    ///
    /// uv's default is `automatic`: asked for a version the host does not have,
    /// it downloads one into its own directory — outside the panel's pin, its
    /// logs and its disk accounting. A source build that needs a specific
    /// version already ensured one, so `automatic` adds only a second,
    /// unverified copy. An operator who set the variable keeps their value.
    static void pinUvPythonDownloads(Map<String, String> environment) {
        String existing = System.getenv("UV_PYTHON_DOWNLOADS");
        if (existing == null || existing.isBlank()) {
            environment.putIfAbsent("UV_PYTHON_DOWNLOADS", "manual");
        }
    }

    /// Finds a usable `uv`: a verified shared copy first, then one on `PATH`,
    /// then a download into `<toolchains>/uv/<version>`.
    ///
    /// One copy serves every brand. The per-brand copy older builds left under
    /// `<brandRoot>/toolchain/uv` is adopted after the same digest check rather
    /// than downloaded again, and a cache entry that fails its digest is
    /// deleted rather than quietly used.
    private static Path ensureUv(@Nullable Path brandRoot, Consumer<String> message)
            throws BrandException {
        Path binary = UvRuntime.sharedBinary();
        // The version directory is root-owned (see below), but replacing it
        // only needs write permission on its parent — so the parent is sealed
        // too, and a tree that no longer belongs to root is not trusted.
        org.jackhuang.hmcl.dsh.BootstrapRuntimeManager.ensureToolchainsRoot();
        Privileges.keepRootOwnedDirectory(UvRuntime.root());
        // A brand's own copy is only adopted when a brand asked: the runtime page
        // provisions the shared one and has no directory of its own to look in.
        Path legacy = brandRoot == null ? null
                : brandRoot.resolve("toolchain").resolve(UvRuntime.executableName());
        if (Files.isRegularFile(binary)) {
            if (UvRuntime.verified(binary)
                    && Privileges.useAsRoot(binary.getParent(), binary)) {
                org.jackhuang.hmcl.dsh.BootstrapTrace.reused("uv", UvRuntime.version(), binary);
                return binary;
            }
            message.accept("the shared uv does not match its pinned digest; fetching it again");
            try {
                Files.deleteIfExists(binary);
            } catch (IOException e) {
                throw new BrandException("could not replace the shared uv: " + e.getMessage(), e);
            }
        }
        if (legacy != null && Files.isRegularFile(legacy) && UvRuntime.verified(legacy)) {
            try {
                Files.createDirectories(binary.getParent());
                Files.move(legacy, binary, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                message.accept("adopted the verified uv from " + legacy + " into " + binary);
                org.jackhuang.hmcl.dsh.BootstrapTrace.reused("uv", UvRuntime.version(), binary);
                return binary;
            } catch (IOException e) {
                message.accept("could not adopt the old uv (" + e.getMessage()
                        + "); downloading it instead");
            }
        }
        try {
            // Root-owned on purpose, and *not* handed to the agent: `uv sync`
            // below runs as the panel, so an agent-writable `uv` would be an
            // agent-writable program that root executes. The agent needs to run
            // it, not to replace it, and 0755 gives it that. Its cache lives
            // under the brand root (`UV_CACHE_DIR`), which is agent territory.
            Files.createDirectories(binary.getParent());
            makeRootExecutableDirectory(binary.getParent());
        } catch (IOException e) {
            throw new BrandException("could not create " + binary.getParent() + ": "
                    + e.getMessage(), e);
        }
        // The configured index first: a mirror serves the same wheel, and on the deployment this was
        // written for the official CDN answers at about 40 KB/s while domestic mirrors do ~6.6 MB/s.
        BrandSources.Effective index = BrandSources.pypi();
        try {
            return installUvFromIndex(index.url(), binary.getParent(), binary, message);
        } catch (BrandException e) {
            message.accept("uv from " + index.url() + " unavailable (" + e.getMessage() + ")");
        }
        if (!BrandSources.PYPI_DEFAULT.equals(index.url())) {
            // PyPI's JSON API is not mirrored by most mirrors, so trying it after a failed
            // mirror is only worth it when the index was not pypi.org itself.
            try {
                return installUvFromPyPI(binary.getParent(), binary, message);
            } catch (BrandException e) {
                message.accept("PyPI uv unavailable (" + e.getMessage() + "); trying GitHub");
            }
        } else {
            message.accept("PyPI uv unavailable; trying GitHub");
        }
        // The GitHub fallback has to name the right triple: the old hardcoded
        // `unknown-linux-gnu` downloaded a Linux binary on macOS and then failed
        // with an exec error instead of saying what was wrong. Windows publishes
        // a `.zip` there rather than a tarball, and reaches uv through PyPI.
        String triple = UvRuntime.githubTriple();
        if (triple == null) {
            return lastResortUv(message, "uv's GitHub fallback is not used on "
                    + OperatingSystem.CURRENT_OS + " (the release there is a .zip);"
                    + " PyPI and the configured index are its transports");
        }
        String url = "https://github.com/astral-sh/uv/releases/download/" + uvVersion() + "/uv-"
                + triple + ".tar.gz";
        Path archive = binary.getParent().resolve("uv-" + java.util.UUID.randomUUID() + ".tar.gz");
        try {
            message.accept("Downloading uv " + url);
            try (InputStream in = download(url)) {
                Files.copy(in, archive, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            Path extracted = unpackUv(archive, binary.getParent(), triple);
            // The digest is checked before the binary is allowed to take the
            // name `uv`, so a mismatched download can never be executed later.
            UvRuntime.verify(extracted, url);
            Files.move(extracted, binary, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            // The tarball's `uv-<triple>/` wrapper is now empty; leaving it made
            // the toolchain directory list a folder that holds nothing.
            FileUtils.deleteDirectoryQuietly(binary.getParent().resolve("uv-" + triple));
            org.jackhuang.hmcl.dsh.BootstrapTrace.installed("uv", "brand-build", url,
                    "pinned-sha256:" + UvRuntime.binarySha256(), binary);
            try {
                Files.setPosixFilePermissions(binary, PosixFilePermissions.fromString("rwxr-xr-x"));
            } catch (UnsupportedOperationException ignored) {
                // Windows: no POSIX mode bits.
            }
            Files.deleteIfExists(archive);
            makeRootExecutableDirectory(binary.getParent());
            return binary;
        } catch (IOException e) {
            return lastResortUv(message, "Could not install uv: " + e.getMessage());
        }
    }

    /// The `uv` on `PATH`, when every pinned transport has failed.
    ///
    /// Last rather than first: a host `uv` is outside the panel's pin, so it is
    /// only better than no build at all. It is resolved to an absolute path
    /// before it is handed back — the callers build a command line with it, and
    /// a bare `uv` would be resolved again later against whatever `PATH` that
    /// child happens to have.
    ///
    /// @param message the install log
    /// @param why     why the pinned copy was not used, reported when there is no host copy either
    /// @return the absolute path of a `uv` that answers `--version`
    /// @throws BrandException when the host has no working `uv` either
    private static Path lastResortUv(Consumer<String> message, String why) throws BrandException {
        Path found = org.jackhuang.hmcl.util.platform.Executables.resolve(UvRuntime.executableName())
                .orElse(null);
        if (found != null) {
            try {
                ProcessBuilder probeBuilder = new ProcessBuilder(found.toString(), "--version");
                probeBuilder.redirectErrorStream(true);
                org.jackhuang.hmcl.dsh.BootstrapEnvironment.apply(probeBuilder);
                Process probe = probeBuilder.start();
                if (probe.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) && probe.exitValue() == 0) {
                    message.accept("using the host's uv at " + found + " (not the pinned copy): " + why);
                    return found;
                }
                probe.destroyForcibly();
            } catch (IOException e) {
                message.accept("the host's uv at " + found + " would not run: " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        throw new BrandException(why);
    }

    /// Unpacks a uv release tarball with the panel's own reader.
    ///
    /// Not the system `tar`: a minimal image has none, and Windows' bsdtar is
    /// whichever one is first on `PATH`. The archive holds exactly one
    /// `uv-<triple>/uv` member.
    ///
    /// @param archive  the downloaded `uv-<triple>.tar.gz`
    /// @param toolchain the directory to unpack into
    /// @param triple   the target triple naming the archive's top-level member
    /// @return the `uv` binary inside `toolchain`
    /// @throws BrandException when the archive is unreadable or has no `uv`
    static Path unpackUv(Path archive, Path toolchain, String triple) throws BrandException {
        extractTarGz(archive, toolchain, () -> false);
        Path extracted = toolchain.resolve("uv-" + triple).resolve("uv");
        if (!Files.isRegularFile(extracted)) {
            throw new BrandException("uv archive did not contain uv-" + triple + "/uv");
        }
        return extracted;
    }

    /// Downloads the uv wheel from PyPI and extracts `uv` from
    /// `uv-<version>.data/scripts/uv`. The wheel is the same static binary as
    /// the GitHub tarball, but PyPI's CDN is reachable where GitHub's
    /// release-asset redirect is not.
    private static Path installUvFromPyPI(Path toolchain, Path binary, Consumer<String> message)
            throws BrandException {
        String jsonUrl = "https://pypi.org/pypi/uv/" + uvVersion() + "/json";
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(jsonUrl))
                    .timeout(Duration.ofSeconds(30))
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new BrandException("PyPI answered " + response.statusCode() + " for " + jsonUrl);
            }
            JsonObject document = JsonParser.parseString(response.body()).getAsJsonObject();
            JsonArray urls = document.getAsJsonArray("urls");
            String chosen = null;
            String declared = null;
            for (com.google.gson.JsonElement element : urls) {
                JsonObject file = element.getAsJsonObject();
                String filename = file.get("filename").getAsString();
                if (UvRuntime.matchesWheel(filename)) {
                    chosen = file.get("url").getAsString();
                    if (file.has("digests") && file.getAsJsonObject("digests").has("sha256")) {
                        declared = file.getAsJsonObject("digests").get("sha256").getAsString();
                    }
                    break;
                }
            }
            if (chosen == null) {
                throw new BrandException("no uv " + uvVersion() + " wheel for "
                        + UvRuntime.platformTag() + " on PyPI");
            }
            message.accept("Downloading uv from PyPI " + chosen
                    + (declared == null ? "" : " (index sha256 " + declared.substring(0, 12) + "…)"));
            return extractUvWheel(chosen, declared, toolchain, binary, message);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrandException("uv download was interrupted", e);
        } catch (IOException e) {
            throw new BrandException("Could not fetch uv from PyPI: " + e.getMessage(), e);
        }
    }

    /// Downloads the uv wheel named by the configured PyPI index and extracts it.
    ///
    /// A mirror's simple page is one HTML file listing the wheel links, and reading it is what
    /// makes a mirror usable at all: most mirrors do not serve PyPI's JSON API, so the lookup
    /// itself has to come from the mirror's own index.
    private static Path installUvFromIndex(String index, Path toolchain, Path binary, Consumer<String> message)
            throws BrandException {
        String pageUrl = index.replaceAll("/$", "") + "/uv/";
        message.accept("Looking for uv " + uvVersion() + " on " + pageUrl);
        String html;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(pageUrl))
                    .timeout(Duration.ofSeconds(30))
                    .header("Accept", "text/html")
                    .GET()
                    .build();
            HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new BrandException("the index answered " + response.statusCode() + " for " + pageUrl);
            }
            html = response.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrandException("the uv index lookup was interrupted", e);
        } catch (IOException e) {
            throw new BrandException("could not read " + pageUrl + ": " + e.getMessage(), e);
        }

        java.util.regex.Matcher link = java.util.regex.Pattern.compile("href=\"([^\"]+)\"").matcher(html);
        while (link.find()) {
            UvWheelLink wheel = uvWheelLink(pageUrl, link.group(1));
            if (wheel == null) {
                continue;
            }
            message.accept("Downloading uv from " + wheel.url()
                    + (wheel.sha256() == null
                    ? " (no index digest: relying on the pinned binary digest)"
                    : " (index sha256 " + wheel.sha256().substring(0, 12) + "…)"));
            return extractUvWheel(wheel.url(), wheel.sha256(), toolchain, binary, message);
        }
        throw new BrandException("no uv " + uvVersion() + " wheel for " + UvRuntime.platformTag()
                + " on " + index);
    }

    /// One uv wheel link taken from a simple index page.
    ///
    /// A simple page carries each wheel's digest in the URL fragment
    /// (`…whl#sha256=…`); mirrors may hand out relative links
    /// (`../../packages/…`), resolved against the page they came from. Both
    /// facts are the point: the fragment is the only integrity information a
    /// PEP 503 page offers, and losing it is how a mirror download stops being
    /// verifiable.
    ///
    /// @param pageUrl the page the href was found on
    /// @param href    the raw href
    /// @return the resolved URL and the declared digest, or `null` when the link
    ///         is not this platform's uv wheel
    static @Nullable UvWheelLink uvWheelLink(String pageUrl, String href) {
        String declared = null;
        int marker = href.indexOf("#sha256=");
        if (marker >= 0) {
            declared = href.substring(marker + 8);
            href = href.substring(0, marker);
        } else if (href.contains("#")) {
            href = href.substring(0, href.indexOf('#'));
        }
        String name = href.substring(href.lastIndexOf('/') + 1);
        if (!UvRuntime.matchesWheel(name)) {
            return null;
        }
        return new UvWheelLink(URI.create(pageUrl).resolve(href).toString(), declared);
    }

    /// A wheel link resolved against its index page.
    ///
    /// @param url         the absolute wheel URL
    /// @param sha256      the digest the index declared, or `null`
    record UvWheelLink(String url, @Nullable String sha256) {
    }

    /// Downloads one uv wheel and extracts `uv` (or `uv.exe`) from it.
    ///
    /// Three things hold before the file is allowed to take the name `uv`: the
    /// archive matches the digest the index declared (when it declared one), the
    /// executable matches the panel's pin, and only then is it moved into place.
    /// A wheel served by a mirror is trusted exactly as far as its bytes.
    ///
    /// @param url         where the wheel comes from
    /// @param declaredSha the index's SHA-256 for the archive, or `null`
    /// @param toolchain   the directory to download into
    /// @param binary      the final executable path
    /// @param message     progress sink
    private static Path extractUvWheel(String url, @Nullable String declaredSha,
                                       Path toolchain, Path binary, Consumer<String> message)
            throws BrandException {
        Path wheel = toolchain.resolve("uv-" + java.util.UUID.randomUUID() + ".whl");
        Path staged = toolchain.resolve("uv.extract-" + java.util.UUID.randomUUID());
        try {
            Files.createDirectories(toolchain);
            if (declaredSha == null) {
                message.accept("uv: the index declared no digest; the pinned binary digest decides");
                try (InputStream in = download(url)) {
                    Files.copy(in, wheel, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            } else {
                copyVerified(download(url), wheel, declaredSha);
            }
            String executable = UvRuntime.executableName();
            try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(wheel))) {
                ZipEntry entry;
                boolean found = false;
                while ((entry = zip.getNextEntry()) != null) {
                    if (!entry.isDirectory() && entry.getName().endsWith("/" + executable)) {
                        Files.copy(zip, staged, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    throw new BrandException("uv wheel did not contain scripts/" + executable);
                }
            }
            UvRuntime.verify(staged, url);
            Files.move(staged, binary, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            org.jackhuang.hmcl.dsh.BootstrapTrace.installed("uv", "brand-build", url,
                    (declaredSha == null ? "pinned-sha256:" : "index+pinned-sha256:")
                            + UvRuntime.binarySha256(), binary);
            try {
                Files.setPosixFilePermissions(binary, PosixFilePermissions.fromString("rwxr-xr-x"));
            } catch (UnsupportedOperationException ignored) {
                // Windows: no POSIX mode bits; executability is implicit.
            }
            Files.deleteIfExists(wheel);
            message.accept("uv " + uvVersion() + " installed from " + url
                    + " (sha256 " + UvRuntime.binarySha256() + ")");
            makeRootExecutableDirectory(binary.getParent());
            return binary;
        } catch (IOException e) {
            throw new BrandException("Could not unpack uv from " + url + ": " + e.getMessage(), e);
        } finally {
            try {
                Files.deleteIfExists(staged);
            } catch (IOException ignored) {
                // A leftover staging file is not a uv; the next attempt replaces it.
            }
        }
    }

    /// The marker both Octop installers write: one existence check proves the
    /// release is complete, regardless of package-vs-source layout.
    /// Whether a release directory carries any brand's install marker.
    ///
    /// [#releases] is brand-agnostic (it only sees a brand root), so it cannot
    /// ask one brand for its marker. Octop's `octop-install.json` is checked
    /// first because that is the one this class writes; the per-brand markers of
    /// the other categories are the fallback.
    private static boolean hasInstallMarker(Brand brand, Path directory) {
        if (releaseUsable(brand, directory)) {
            return true;
        }
        // A directory shared with another brand (the Octop source build's staging
        // area) can still carry that brand's marker; the caller only asks whether
        // this directory is a complete install of *something* it can name.
        if (!markerMode(directory).isEmpty()) {
            return true;
        }
        for (Brand other : Brand.values()) {
            if (Files.exists(directory.resolve(other.installMarker()))) {
                return true;
            }
        }
        return false;
    }

    private static String markerMode(Path target) {
        try {
            String json = Files.readString(target.resolve("octop-install.json"), StandardCharsets.UTF_8);
            int index = json.indexOf("\"mode\"");
            if (index < 0) {
                return "";
            }
            int colon = json.indexOf(':', index);
            int first = json.indexOf('"', colon + 1);
            int last = json.indexOf('"', first + 1);
            return first >= 0 && last > first ? json.substring(first + 1, last) : "";
        } catch (IOException e) {
            return "";
        }
    }

    private static void writeMarker(Path target, String mode, String version) throws BrandException {
        String json = "{\"mode\":\"" + mode + "\",\"version\":\"" + version + "\"}\n";
        try {
            Files.writeString(target.resolve("octop-install.json"), json, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new BrandException("Could not write the Octop install marker: " + e.getMessage(), e);
        }
    }

    /// Portable archives are unpacked with `Files.copy`, which does not carry
    /// Unix mode bits. The bundled interpreter must be executable; mark every
    /// file in `runtime/bin` (python3.12, python3, helper shims).
    private static void markExecutable(Path directory) throws BrandException {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (Stream<Path> entries = Files.list(directory)) {
            for (Path entry : entries.toList()) {
                if (!Files.isRegularFile(entry)) {
                    continue;
                }
                try {
                    Files.setPosixFilePermissions(entry, PosixFilePermissions.fromString("rwxr-xr-x"));
                } catch (UnsupportedOperationException ignored) {
                    // Windows: no POSIX mode; the executable bit is implicit.
                    return;
                }
            }
        } catch (IOException e) {
            throw new BrandException("Could not make Octop's bundled Python executable: " + e.getMessage(), e);
        }
    }

    /// The platform suffix in Octop's portable asset names
    /// (`linux-amd64`, `windows-arm64`, `darwin-amd64`).
    static String octopPlatform() throws BrandException {
        return octopPlatform(OperatingSystem.CURRENT_OS, Architecture.SYSTEM_ARCH);
    }

    /// Portable Octop 自带独立 CPython 解释器（子进程运行），按物理 CPU 架构选择包，
    /// 避免 Rosetta x64 JVM 在 Apple Silicon 上拉取 amd64 Python 与原生 arm64 环境混用。
    static String octopPlatform(OperatingSystem os, Architecture arch) throws BrandException {
        String osTag = switch (os) {
            case LINUX -> "linux";
            case WINDOWS -> "windows";
            case MACOS -> "darwin";
            default -> throw new BrandException("Octop has no portable build for " + os);
        };
        String archTag = switch (arch) {
            case X86_64 -> "amd64";
            case ARM64 -> "arm64";
            default -> throw new BrandException("Octop has no portable build for " + arch);
        };
        return osTag + "-" + archTag;
    }

    /// Fetches the source zip over HTTPS. Kept separate from the unpacking so
    /// the retry loop can wrap the download alone.
    private static java.io.InputStream download(String url) throws BrandException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(5))
                .header("Accept", "*/*")
                .GET()
                .build();
        try {
            HttpResponse<java.io.InputStream> response =
                    CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() / 100 != 2) {
                throw new BrandException("Download answered " + response.statusCode() + ": " + url);
            }
            return response.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrandException("Download was interrupted: " + url, e);
        } catch (java.io.IOException e) {
            throw new BrandException("Download failed: " + url + " — " + e.getMessage(), e);
        }
    }

    /// Unpacks a GitHub source zip into `target`, dropping the archive's single
    /// root folder (`<repo>-<tag>/…`). Entry paths are resolved against the
    /// target and rejected when they escape it (zip-slip).
    ///
    /// Package-private so the unpacking is testable with an in-memory zip.
    static void extractZip(java.io.InputStream zip, Path target) throws BrandException {
        extractZip(zip, target, () -> false);
    }

    /// Unpacks an archive, asking `cancelled` between entries: an unzip loop is not a child process,
    /// so the task service's process kill does not reach it.
    ///
    /// @param zip       the archive
    /// @param target    where to unpack
    /// @param cancelled whether the user asked to stop
    static void extractZip(java.io.InputStream zip, Path target, java.util.function.BooleanSupplier cancelled)
            throws BrandException {
        try {
            Files.createDirectories(target);
            Path root = target.toAbsolutePath().normalize();
            try (java.util.zip.ZipInputStream in = new java.util.zip.ZipInputStream(
                    new java.io.BufferedInputStream(zip))) {
                java.util.zip.ZipEntry entry;
                while ((entry = in.getNextEntry()) != null) {
                    if (cancelled.getAsBoolean()) {
                        throw new BrandException("unpacking was cancelled");
                    }
                    String name = entry.getName();
                    int slash = name.indexOf('/');
                    if (slash < 0) {
                        // The archive's single root directory entry itself.
                        continue;
                    }
                    String relative = name.substring(slash + 1);
                    if (relative.isEmpty()) {
                        continue;
                    }
                    Path destination = root.resolve(relative).normalize();
                    if (!destination.startsWith(root)) {
                        throw new BrandException("Archive entry escapes the target: " + name);
                    }
                    if (entry.isDirectory()) {
                        Files.createDirectories(destination);
                        continue;
                    }
                    Files.createDirectories(destination.getParent());
                    Files.copy(in, destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (java.io.IOException e) {
            throw new BrandException("Could not unpack the source archive: " + e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            BrandException explained = localeCannotRepresentNames(e);
            if (explained != null) {
                throw explained;
            }
            throw e;
        }
    }

    /// Rephrases the JVM's path-encoding failure when an archive member carries a
    /// non-ASCII file name.
    ///
    /// `sun.jnu.encoding` decides what a path may contain. On an image without
    /// locale data it degrades to ASCII, and a member named `启动.cmd` — the
    /// claude-web source ships one — fails inside `UnixPath` with a bare
    /// "Malformed input or input contains unmappable characters". That reads like
    /// a corrupt archive; it is a missing system locale.
    ///
    /// @param e the path failure
    /// @return the actionable exception, or `null` when this is not that failure
    static @Nullable BrandException localeCannotRepresentNames(IllegalArgumentException e) {
        String message = String.valueOf(e.getMessage());
        if (!message.contains("unmappable characters")) {
            return null;
        }
        return new BrandException("The archive contains a file name this machine's locale cannot"
                + " represent (sun.jnu.encoding=" + System.getProperty("sun.jnu.encoding") + "): "
                + message + " — install a UTF-8 locale (Debian: apt-get install locales;"
                + " /usr/lib/locale/C.utf8 must exist) and run the panel with LANG=C.UTF-8.", e);
    }

    /// Runs one install command, streaming its merged output to the log and
    /// the progress sink, and fails the install on a nonzero exit.
    /// dashboard 构建给 V8 的堆上限（MB）：按这台机器能用的内存取一半，夹在
    /// [2048, 8192]。
    ///
    /// 写死 2048 的时候 1.0.3b9 的 dashboard（9600+ 模块）在 ~2GB 处 OOM
    /// （exit 134）；上限只该由机器大小决定，不该由一个常量决定。下限保持 2048，
    /// 小机器的行为不变；上限 8192 对 vite 构建绰绰有余，V8 也只会提交真正用到的页。
    static int dashboardHeapMb() {
        return dashboardHeapMb(usableMemoryBytes());
    }

    /// 纯计算部分，方便单测：内存未知（-1）时退回 2048。
    static int dashboardHeapMb(long totalBytes) {
        if (totalBytes <= 0) {
            return 2048;
        }
        long halfMb = totalBytes / 2 / (1024 * 1024);
        return (int) Math.max(2048, Math.min(8192, halfMb));
    }

    /// 这台机器能用的内存：容器有 cgroup 上限就用上限（容器里 `/proc/meminfo`
    /// 报的是宿主的数），否则用 `MemTotal`；读不到就返回 -1，让调用方用默认值。
    private static long usableMemoryBytes() {
        long limit = CgroupLimits.read().memoryLimitBytes();
        if (limit > 0) {
            return limit;
        }
        try {
            return ProcMeminfo.parse(Files.readString(Path.of("/proc/meminfo"),
                    StandardCharsets.UTF_8)).totalBytes();
        } catch (IOException | RuntimeException e) {
            return -1;
        }
    }

    private static void runChecked(List<String> command, Path directory, java.util.Map<String, String> environment,
                                   Path log, Consumer<String> message, String what) throws BrandException {
        message.accept("Running: " + String.join(" ", command));
        LOG.info("Brand install step (" + what + "): " + String.join(" ", command));
        try (OutputStreamAppend output = new OutputStreamAppend(log);
                BufferedReader reader = run(command, directory, environment, output)) {
            StringBuilder tail = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                output.writeLine(line);
                if (tail.length() > 0) {
                    tail.append(" | ");
                }
                tail.append(line);
                if (tail.length() > 2000) {
                    tail.delete(0, tail.length() - 1000);
                }
                message.accept(line);
            }
            int code = output.exitCode();
            if (code != 0) {
                // A cancel kills the tree, which the child reports as SIGKILL/SIGTERM; saying so
                // beats showing the panel "exit 137" for something the user asked for.
                if (code == 137 || code == 143) {
                    throw new BrandException("Install step was cancelled (" + what + ")");
                }
                throw new BrandException("Install step failed (" + what + ", exit " + code + "): " + tail);
            }
        } catch (IOException e) {
            throw new BrandException("Install step failed (" + what + "): " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrandException("Install step was interrupted (" + what + ")", e);
        }
    }

    /// 源码构建要打的补丁：优先版本专属的（上游改过同一批文件时，通用补丁会打不上），
    /// 没有就退回通用那份。
    ///
    /// <p>v1.0.3b5 起上游动了补丁涉及的文件，通用补丁在 b9 上有 13 处冲突；移植结果放在
    /// {@code octop-runtime-base-<version>.patch}（见 resources/octop/README.md）。
    ///
    /// @param version 要构建的上游版本
    /// @return classpath 资源路径
    static String octopPatchResource(String version) {
        String specific = "/octop/octop-runtime-base-" + version + ".patch";
        return BrandInstaller.class.getResource(specific) != null
                ? specific : "/octop/octop-runtime-base.patch";
    }

    /// Whether this panel build ships a patched Octop dashboard for a version.
    /// The version picker filters on it, so a user cannot select an upstream
    /// tag whose SPA would render at the wrong base (and fail under the mount).
    public static boolean hasBundledOctopDashboard(String version) {
        return BrandInstaller.class.getResource("/octop/octop-dashboard-" + version + ".zip") != null;
    }

    /// 这个版本能不能装：有内置的 patched dashboard（portable 路径），或者有版本专属的
    /// 补丁（源码构建路径能自己打出 dashboard）。
    ///
    /// <p>通用补丁算不算数没法事先知道——它只对 b1–b3 干净应用——所以不作为准入依据。
    public static boolean canInstallOctop(String version) {
        return hasBundledOctopDashboard(version)
                || !octopPatchResource(version).endsWith("/octop-runtime-base.patch");
    }

    /// The installed releases, newest version first.
    ///
    /// @param brandRoot the brand's directory
    /// @return the releases
    public static List<Release> releases(Brand brand, Path brandRoot) {
        Path releases = brandRoot.resolve(RELEASES_DIR);
        if (!Files.isDirectory(releases)) {
            return List.of();
        }
        Path current = currentLink(brandRoot);
        List<Release> found = new ArrayList<>();
        try (Stream<Path> entries = Files.list(releases)) {
            for (Path directory : entries.filter(Files::isDirectory).toList()) {
                String version = directory.getFileName().toString();
                // A `.previous` directory is the source build's staging area,
                // not a release: listing it made `defaultVersion()` point new
                // instances at an uninstallable name.
                if (version.endsWith(PREVIOUS_SUFFIX)) {
                    continue;
                }
                // A directory without an install marker is a half-finished
                // install (the JVM was killed, or the download failed). It is
                // not usable, so it must not be offered.
                if (!hasInstallMarker(brand, directory)) {
                    LOG.warning("Ignoring incomplete brand release at " + directory
                            + " (no install marker); run an install of that version to repair it");
                    continue;
                }
                found.add(new Release(version, directory.toString(),
                        current != null && current.equals(directory)));
            }
        } catch (IOException e) {
            LOG.warning("Failed to enumerate releases in " + releases, e);
        }
        found.sort(Comparator.comparing(Release::version, newestFirst()));
        return found;
    }

    /// Puts a killed source build's leftovers back in order.
    ///
    /// The source installer moves the working release aside to
    /// `<version>.previous` while it builds; the restore lives in a `finally`,
    /// so a panel that is killed mid-build leaves **both** a half-built
    /// `<version>` and a complete `<version>.previous`. Without this pass the
    /// usable release stays hidden under the staging name for ever, and new
    /// instances get told that version is installed when it is not.
    ///
    /// Rules, in order:
    /// - a `<version>` that carries the install marker wins; its `.previous`
    ///   sibling is stale and left alone (deleting a user's only other copy is
    ///   not this method's call);
    /// - otherwise the half-built `<version>` is renamed to
    ///   `<version>.broken-<millis>` (kept for diagnosis) and `.previous` is
    ///   moved back.
    ///
    /// Safe to call on every boot; it only touches directories this installer
    /// created.
    ///
    /// @param brandRoot the brand's directory
    public static void reconcileOctopReleases(Path brandRoot) {
        Path releases = brandRoot.resolve(RELEASES_DIR);
        if (!Files.isDirectory(releases)) {
            return;
        }
        List<Path> entries;
        try (Stream<Path> list = Files.list(releases)) {
            entries = list.filter(Files::isDirectory).toList();
        } catch (IOException e) {
            LOG.warning("Could not scan " + releases + " for interrupted installs", e);
            return;
        }
        for (Path previous : entries) {
            String name = previous.getFileName().toString();
            if (!name.endsWith(PREVIOUS_SUFFIX)) {
                continue;
            }
            String version = name.substring(0, name.length() - PREVIOUS_SUFFIX.length());
            Path target = releases.resolve(version);
            if (Files.isDirectory(target) && hasInstallMarker(Brand.OCTOP, target)) {
                // The build finished (or was never interrupted): nothing to do.
                continue;
            }
            // Only a *complete* staging copy is worth restoring: if the previous
            // build died too, `.previous` has no marker either, and moving it
            // back would just rename one broken tree.
            if (!hasInstallMarker(Brand.OCTOP, previous)) {
                LOG.warning("Ignoring an incomplete staged Octop release at " + previous
                        + "; reinstall that version to repair it");
                continue;
            }
            if (Files.exists(target)) {
                // Keep one broken tree for diagnosis, not a pile of them: each
                // is hundreds of megabytes and repeated interrupted builds would
                // grow without bound.
                pruneBrokenReleases(releases, version);
                Path broken = releases.resolve(version + ".broken-" + System.currentTimeMillis());
                try {
                    Files.move(target, broken);
                    LOG.warning("Moved an incomplete Octop release aside: " + target + " -> " + broken);
                } catch (IOException e) {
                    LOG.warning("Could not move the incomplete Octop release aside: " + target, e);
                    continue;
                }
            }
            try {
                Files.move(previous, target);
                LOG.info("Recovered the Octop release " + version + " from " + previous);
            } catch (IOException e) {
                LOG.warning("Could not restore the staged Octop release " + previous, e);
            }
        }
    }

    /// Deletes every `<version>.broken-*` directory, so the diagnostic copy we
    /// are about to keep is the only one.
    private static void pruneBrokenReleases(Path releases, String version) {
        String prefix = version + ".broken-";
        try (Stream<Path> list = Files.list(releases)) {
            for (Path candidate : list.filter(Files::isDirectory).toList()) {
                if (candidate.getFileName().toString().startsWith(prefix)) {
                    FileUtils.deleteDirectoryQuietly(candidate);
                }
            }
        } catch (IOException e) {
            LOG.warning("Could not prune old broken Octop releases in " + releases, e);
        }
    }

    /// The directory holding the given installed version, or `null` when that
    /// version is not installed.
    ///
    /// @param brand the brand
    /// @param brandRoot the brand's directory
    /// @param version the version
    /// @return the prefix, or `null`
    public static @Nullable Path packageDir(Brand brand, Path brandRoot, String version) {
        Path candidate = brandRoot.resolve(RELEASES_DIR).resolve(version);
        if (!releaseUsable(brand, candidate)) {
            return null;
        }
        return candidate;
    }

    /// The release a new instance should default to: the `current` link's
    /// target, else the newest installed release, else `null`.
    ///
    /// @param brand the brand
    /// @param brandRoot the brand's directory
    /// @return the default package directory, or `null` when nothing is installed
    public static @Nullable Path defaultPackage(Brand brand, Path brandRoot) {
        Path current = currentLink(brandRoot);
        if (current != null && releaseUsable(brand, current)) {
            return current;
        }
        List<Release> releases = releases(brand, brandRoot);
        return releases.isEmpty() ? null : Path.of(releases.get(0).path());
    }

    /// Appends one line to the brand's install log.
    ///
    /// Used by the uv wrapper: the portage-style `>>> 已安装 (199 of 345) cryptography-46.0` lines
    /// belong in the log the page tails, not only in the task's single status line.
    ///
    /// @param brandRoot the brand's directory
    /// @param line      the line, without its terminator
    static void appendLogLine(Path brandRoot, String line) {
        Path log = brandRoot.resolve(INSTALL_LOG);
        try {
            Files.createDirectories(log.getParent());
            Files.writeString(log, line + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (java.io.IOException e) {
            LOG.info("Could not append to the install log " + log + ": " + e.getMessage());
        }
    }

    /// The tail of the install log, for the panel's log view.
    ///
    /// @param brandRoot the brand's directory
    /// @param maxLines the most lines to return
    /// @return the trailing lines, oldest first
    public static List<String> tailLog(Path brandRoot, int maxLines) {
        Path log = brandRoot.resolve(INSTALL_LOG);
        if (!Files.isRegularFile(log)) {
            return List.of();
        }
        try (var lines = Files.lines(log, StandardCharsets.UTF_8)) {
            List<String> all = lines.toList();
            return List.copyOf(all.subList(Math.max(0, all.size() - maxLines), all.size()));
        } catch (IOException e) {
            LOG.warning("Failed to read " + log, e);
            return List.of();
        }
    }

    /// Hands a freshly installed release to the agent.
    ///
    /// The installer runs as the panel — root inside the container — so everything it unpacks is
    /// root-owned. A brand that writes inside its own release directory (a build cache, a
    /// self-updating shim, `__pycache__` under a venv) then fails with the same `EACCES` that made
    /// the harness's composed profile unreadable. Ownership only: modes stay what the installer
    /// made them, because a release holds executables.
    ///
    /// A no-op outside a container, where the panel and the agent are the same user.
    ///
    /// @param target the release directory
    /// Keeps a directory the panel itself executes programs from root-owned.
    ///
    /// `<toolchains>/uv` is the case: `uv sync` runs as the panel, so a
    /// directory an instance could write is a directory an instance could put a
    /// program in for root to run. 0755 leaves it readable and executable by
    /// the agent, which is all the agent needs — its own scratch space is
    /// `UV_CACHE_DIR` under the brand root.
    ///
    /// @param dir the directory to keep panel-owned
    private static void makeRootExecutableDirectory(Path dir) {
        try {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows has no mode bits, and a directory the panel just created
            // is already the panel's.
        }
    }

    private static void handReleaseToAgent(Path target) {
        int handed = Privileges.handTreeToAgent(target);
        Path releases = target.getParent();
        Path brandRoot = releases != null && RELEASES_DIR.equals(String.valueOf(releases.getFileName()))
                ? releases.getParent() : null;
        if (brandRoot != null && Files.isDirectory(brandRoot.resolve("cache"))) {
            handed += Privileges.handTreeToAgent(brandRoot.resolve("cache"));
        }
        if (handed > 0) {
            LOG.info("Handed " + handed + " entries of " + target + " to uid " + Privileges.AGENT_UID);
        }
    }

    /// Points the `current` pointer at the given release, replacing whatever was there.
    /// Best effort: a broken pointer only affects the default for new instances, never an
    /// instance's pinned version.
    ///
    /// A link where the system permits one, a pointer file where it does not — which is
    /// the ordinary Windows case, and the reason this used to log a warning on a machine
    /// that had done nothing wrong.
    private static void pointCurrentAt(Path brandRoot, Path target) {
        Path link = brandRoot.resolve(CURRENT_LINK);
        try {
            Links.pointAt(link, target);
        } catch (IOException e) {
            LOG.warning("Could not point " + link + " at " + target, e);
        }
    }

    /// The release the `current` pointer resolves to, or `null`.
    private static @Nullable Path currentLink(Path brandRoot) {
        return Links.pointedAt(brandRoot.resolve(CURRENT_LINK)).orElse(null);
    }

    /// Runs one command in a directory, teeing its merged output to the log.
    private static BufferedReader run(List<String> command, Path directory,
                                      java.util.Map<String, String> environment, OutputStreamAppend output)
            throws IOException, InterruptedException {
        // `npm` and `pnpm` are `npm.cmd` / `pnpm.cmd` on Windows, and the bare names do
        // not name a file there — the clone's dependency step and build step are both
        // program names that have to be completed before they can be started.
        ProcessBuilder builder = new ProcessBuilder(
                org.jackhuang.hmcl.util.platform.Executables.startable(command,
                        org.jackhuang.hmcl.dsh.BootstrapEnvironment.pathValue(environment)));
        builder.directory(directory.toFile());
        builder.environment().putAll(environment);
        org.jackhuang.hmcl.dsh.BootstrapEnvironment.apply(builder);
        Privileges.prepareRootInstallerEnvironment(builder.environment());
        builder.redirectErrorStream(true);
        Process process = builder.start();
        // Registered so a cancelled install can actually stop it. Interrupting the thread that
        // waits on the pipe leaves the program alive — and `uv pip install` spends most of its
        // life blocked on a socket read, where the interrupt never lands.
        org.jackhuang.hmcl.dsh.DshCommand.track(process);
        output.attach(process);
        return new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
    }

    /// Numeric component-wise ordering, newest first.
    private static Comparator<String> newestFirst() {
        return (left, right) -> {
            String[] a = left.split("\\.");
            String[] b = right.split("\\.");
            for (int i = 0; i < Math.max(a.length, b.length); i++) {
                int x = i < a.length ? parsePart(a[i]) : 0;
                int y = i < b.length ? parsePart(b[i]) : 0;
                if (x != y) {
                    return Integer.compare(y, x);
                }
            }
            return right.compareTo(left);
        };
    }

    private static int parsePart(String part) {
        try {
            return Integer.parseInt(part.replaceAll("[^0-9].*$", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /// An output stream appended to a log file, wired to a process's merged
    /// output so every install line lands in the panel-visible log.
    private static final class OutputStreamAppend implements AutoCloseable {
        private final java.io.OutputStream stream;
        private Process process;

        OutputStreamAppend(Path log) throws IOException {
            Files.createDirectories(log.getParent());
            this.stream = Files.newOutputStream(log,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }

        void attach(Process process) {
            this.process = process;
        }

        /// Appends one line to the install log, flushed so the log view follows the
        /// install as it happens rather than after the process exits.
        ///
        /// @param line the line, without its terminator
        /// @throws IOException when the log cannot be written
        void writeLine(String line) throws IOException {
            stream.write((line + System.lineSeparator()).getBytes(StandardCharsets.UTF_8));
            stream.flush();
        }

        int exitCode() throws InterruptedException {
            return process.waitFor();
        }

        @Override
        public void close() throws IOException {
            stream.close();
        }
    }
}
