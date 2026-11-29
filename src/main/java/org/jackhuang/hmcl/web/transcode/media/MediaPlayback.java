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
package org.jackhuang.hmcl.web.transcode.media;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jackhuang.hmcl.web.transcode.runtime.FfmpegProbe;
import org.jackhuang.hmcl.web.transcode.runtime.TranscodeRuntime;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Prepares a file the browser can actually play.
///
/// The original is streamed when its container and codecs are widely supported.
/// Otherwise the panel either remuxes (copy streams into MP4, seconds) or
/// transcodes to H.264/AAC, writes the result into a cache, and the browser
/// plays that file with normal Range requests. There is no HLS: a prepared
/// file seeks like any other file, at the cost of waiting for preparation.
@NotNullByDefault
public final class MediaPlayback {

    private static final Set<String> DIRECT_VIDEO = Set.of("mp4", "m4v", "webm", "ogv", "ogg", "3gp");
    private static final Set<String> DIRECT_AUDIO = Set.of("mp3", "aac", "m4a", "flac", "wav", "ogg", "opus");
    private static final Set<String> VIDEO_CODECS = Set.of("h264", "vp8", "vp9", "av1");
    private static final Set<String> AUDIO_CODECS = Set.of("aac", "mp3", "opus", "vorbis", "flac");
    private static final Set<String> MP4_AUDIO = Set.of("aac", "mp3");

    private static final class Job {
        final String id;
        final Path output;
        final Path temp;
        volatile String state = "preparing";
        volatile double progress;
        volatile String error = "";
        volatile Process process;

        Job(String id, Path output) {
            this.id = id;
            this.output = output;
            this.temp = output.resolveSibling(output.getFileName() + ".part");
        }
    }

    private final TranscodeRuntime runtime;
    private final MediaBrowser browser;
    private final Path cache;
    private final ExecutorService executor;
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final Map<String, String> byKey = new ConcurrentHashMap<>();
    private final AtomicLong nextId = new AtomicLong(1);

    public MediaPlayback(TranscodeRuntime runtime, Path cache) {
        this.runtime = runtime;
        this.browser = new MediaBrowser(runtime);
        this.cache = cache;
        this.executor = Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "media-playback");
            thread.setDaemon(true);
            return thread;
        });
        try {
            Files.createDirectories(cache);
            cleanOldCache();
        } catch (IOException e) {
            LOG.warning("Could not prepare the media playback cache " + cache, e);
        }
    }

    /// Decides how to play a path, starting a preparation job when needed.
    public JsonObject play(Path root, String relative) throws IOException, InterruptedException {
        Path file = browser.resolve(root, relative);
        JsonObject probe = runtime.probeMedia(file);
        String kind = MediaLibrary.kind(file.getFileName().toString());
        String video = codec(probe, "video");
        String audio = codec(probe, "audio");
        String ext = extension(file.getFileName().toString());

        JsonObject body = new JsonObject();
        if ("video".equals(kind)) {
            if (DIRECT_VIDEO.contains(ext) && VIDEO_CODECS.contains(video)
                    && (audio.isBlank() || AUDIO_CODECS.contains(audio))) {
                body.addProperty("mode", "direct");
                body.addProperty("mime", MediaStreamer.mimeOf(file.getFileName().toString()));
                body.addProperty("url", streamUrl(relative));
                return body;
            }
            boolean remux = "h264".equals(video) && (audio.isBlank() || MP4_AUDIO.contains(audio));
            return prepared(root, file, relative, probe, remux ? "remux" : "video");
        }
        if ("audio".equals(kind)) {
            if (DIRECT_AUDIO.contains(ext)
                    && (audio.isBlank() || audio.startsWith("pcm_") || AUDIO_CODECS.contains(audio))) {
                body.addProperty("mode", "direct");
                body.addProperty("mime", MediaStreamer.mimeOf(file.getFileName().toString()));
                body.addProperty("url", streamUrl(relative));
                return body;
            }
            return prepared(root, file, relative, probe, "audio");
        }
        throw new IOException("not a playable media file: " + relative);
    }

    /// The state of a preparation job.
    public @Nullable JsonObject status(String id) {
        Job job = jobs.get(id);
        if (job == null) {
            return null;
        }
        JsonObject body = new JsonObject();
        body.addProperty("id", id);
        body.addProperty("mode", switch (job.state) {
            case "ready" -> "ready";
            case "preparing" -> "preparing";
            default -> "error";
        });
        body.addProperty("state", job.state);
        body.addProperty("progress", job.progress);
        if (!job.error.isBlank()) {
            body.addProperty("error", job.error);
        }
        if ("ready".equals(job.state)) {
            body.addProperty("url", playbackUrl(id));
            body.addProperty("mime", job.output.getFileName().toString().endsWith(".m4a")
                    ? "audio/mp4" : "video/mp4");
        }
        return body;
    }

    /// Cancels a job and removes its partial output.
    public void cancel(String id) {
        Job job = jobs.get(id);
        if (job == null) return;
        Process process = job.process;
        if (process != null) {
            process.destroyForcibly();
        }
        job.state = "cancelled";
        try {
            Files.deleteIfExists(job.temp);
        } catch (IOException ignored) {
        }
    }

    /// The prepared file behind a ready job, or `null`.
    public @Nullable Path prepared(String id) {
        Job job = jobs.get(id);
        if (job == null || !"ready".equals(job.state) || !Files.isRegularFile(job.output)) {
            return null;
        }
        return job.output;
    }

    /// The original file for a direct-stream request, after path checks.
    public Path original(Path root, String relative) throws IOException {
        return browser.resolve(root, relative);
    }

    private JsonObject prepared(Path root, Path file, String relative, JsonObject probe, String mode)
            throws IOException, InterruptedException {
        double duration = duration(probe);
        String key = key(file, mode);
        String existing = byKey.get(key);
        if (existing != null) {
            Job job = jobs.get(existing);
            if (job != null) {
                return jobJson(job);
            }
        }
        Path output = cache.resolve(key + ("audio".equals(mode) ? ".m4a" : ".mp4"));
        if (Files.isRegularFile(output)) {
            Job ready = new Job(key, output);
            ready.state = "ready";
            ready.progress = 1;
            jobs.put(key, ready);
            byKey.put(key, key);
            return jobJson(ready);
        }
        Job job = jobs.get(key);
        if (job == null || "error".equals(job.state) || "cancelled".equals(job.state)) {
            job = new Job(key, output);
            jobs.put(key, job);
            byKey.put(key, key);
            start(job, file, mode, duration);
        }
        return jobJson(job);
    }

    private JsonObject jobJson(Job job) {
        JsonObject body = new JsonObject();
        body.addProperty("id", job.id);
        body.addProperty("mode", "ready".equals(job.state) ? "ready" : "preparing");
        body.addProperty("state", job.state);
        body.addProperty("progress", job.progress);
        if (!job.error.isBlank()) body.addProperty("error", job.error);
        if ("ready".equals(job.state)) {
            body.addProperty("url", playbackUrl(job.id));
            body.addProperty("mime", job.output.getFileName().toString().endsWith(".m4a")
                    ? "audio/mp4" : "video/mp4");
        }
        return body;
    }

    private void start(Job job, Path file, String mode, double duration) throws IOException {
        FfmpegProbe.FfmpegInfo info = runtime.info();
        if (info.ffmpeg() == null) {
            job.state = "error";
            job.error = info.error() == null ? "ffmpeg is unavailable" : info.error();
            return;
        }
        List<String> command = new java.util.ArrayList<>();
        command.add(info.ffmpeg().toString());
        command.addAll(List.of("-y", "-nostdin", "-hide_banner", "-loglevel", "error",
                "-progress", "pipe:1", "-nostats", "-i", file.toString()));
        if ("audio".equals(mode)) {
            command.addAll(List.of("-map", "0:a:0", "-c:a", "aac", "-b:a", "192k",
                    "-movflags", "+faststart"));
        } else if ("remux".equals(mode)) {
            command.addAll(List.of("-map", "0:v:0", "-map", "0:a:0?", "-c", "copy",
                    "-movflags", "+faststart"));
        } else {
            command.addAll(List.of("-map", "0:v:0", "-map", "0:a:0?",
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", "23",
                    "-c:a", "aac", "-b:a", "160k", "-movflags", "+faststart"));
        }
        // The temp name ends in `.part`, so tell ffmpeg the container
        // explicitly; otherwise it cannot infer one from the extension.
        command.addAll(List.of("-f", "mp4"));
        command.add(job.temp.toString());
        executor.submit(() -> run(job, command, duration));
    }

    private void run(Job job, List<String> command, double duration) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            job.process = process;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("out_time_us=")) {
                        if (duration > 0) {
                            try {
                                long micros = Long.parseLong(line.substring("out_time_us=".length()).trim());
                                job.progress = Math.max(0, Math.min(1, micros / 1_000_000.0 / duration));
                            } catch (NumberFormatException ignored) {
                            }
                        }
                    }
                }
            }
            int code = process.waitFor();
            if ("cancelled".equals(job.state)) {
                Files.deleteIfExists(job.temp);
                return;
            }
            if (code == 0 && Files.isRegularFile(job.temp)) {
                Files.move(job.temp, job.output, StandardCopyOption.REPLACE_EXISTING);
                job.progress = 1;
                job.state = "ready";
            } else {
                job.state = "error";
                job.error = "ffmpeg exited with code " + code;
                Files.deleteIfExists(job.temp);
            }
        } catch (IOException e) {
            job.state = "error";
            job.error = e.getMessage();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            job.state = "cancelled";
        } catch (RuntimeException e) {
            job.state = "error";
            job.error = e.getMessage();
        }
    }

    private void cleanOldCache() throws IOException {
        Instant cutoff = Instant.now().minus(7, ChronoUnit.DAYS);
        try (var stream = Files.list(cache)) {
            for (Path path : (Iterable<Path>) stream::iterator) {
                try {
                    if (Files.isRegularFile(path)
                            && Files.getLastModifiedTime(path).toInstant().isBefore(cutoff)) {
                        Files.deleteIfExists(path);
                    }
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static String streamUrl(String relative) {
        return "/api/transcode/media/stream?path="
                + URLEncoder.encode(relative, StandardCharsets.UTF_8);
    }

    private static String playbackUrl(String id) {
        return "/api/transcode/media/playback/stream?id="
                + URLEncoder.encode(id, StandardCharsets.UTF_8);
    }

    private static String key(Path file, String mode) {
        try {
            String value = file.toString() + "|" + Files.size(file) + "|"
                    + Files.getLastModifiedTime(file).toMillis() + "|" + mode;
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 32);
        } catch (Exception e) {
            return Integer.toHexString((file + mode).hashCode());
        }
    }

    private static String codec(JsonObject probe, String type) {
        JsonArray streams = probe.has("streams") && probe.get("streams").isJsonArray()
                ? probe.getAsJsonArray("streams") : new JsonArray();
        for (JsonElement element : streams) {
            if (!element.isJsonObject()) continue;
            JsonObject stream = element.getAsJsonObject();
            if (type.equals(string(stream, "codec_type"))) {
                JsonObject disposition = stream.has("disposition") && stream.get("disposition").isJsonObject()
                        ? stream.getAsJsonObject("disposition") : new JsonObject();
                if (number(disposition, "attached_pic", 0) > 0) continue;
                return string(stream, "codec_name").toLowerCase(Locale.ROOT);
            }
        }
        return "";
    }

    private static double duration(JsonObject probe) {
        if (!probe.has("format") || !probe.get("format").isJsonObject()) return 0;
        JsonObject format = probe.getAsJsonObject("format");
        try {
            return format.has("duration") ? format.get("duration").getAsDouble() : 0;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static String extension(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        return dot < 0 ? "" : lower.substring(dot + 1);
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }

    private static double number(JsonObject object, String key, double fallback) {
        JsonElement value = object.get(key);
        try {
            return value != null && value.isJsonPrimitive() ? value.getAsDouble() : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }
}
