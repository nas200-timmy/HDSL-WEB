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
import org.hdsl.shared.VideoFrames;
import org.jackhuang.hmcl.web.transcode.runtime.FfmpegProbe;
import org.jackhuang.hmcl.web.transcode.runtime.TranscodeRuntime;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/// Metadata, cover art and thumbnails for the media library.
///
/// ffprobe already returns everything; this class only normalises the parts a
/// player shows (duration, tags, codecs, a cover flag) and caches the images
/// ffmpeg has to extract. The cache key includes size and mtime so an edited
/// file never serves an old picture.
@NotNullByDefault
public final class MediaLibrary {

    private final TranscodeRuntime runtime;
    private final Path cache;

    public MediaLibrary(TranscodeRuntime runtime, Path cache) {
        this.runtime = runtime;
        this.cache = cache;
    }

    /// One normalised metadata object for the player.
    public JsonObject metadata(Path root, String relative) throws IOException, InterruptedException {
        Path base = root.toAbsolutePath().normalize();
        MediaBrowser browser = new MediaBrowser(runtime);
        Path file = browser.resolve(base, relative);
        JsonObject probe = runtime.probeMedia(file);
        JsonObject body = new JsonObject();
        body.addProperty("path", relative);
        body.addProperty("name", file.getFileName().toString());
        body.addProperty("kind", kind(file.getFileName().toString()));
        body.addProperty("size", Files.size(file));
        body.addProperty("modified", Files.getLastModifiedTime(file).toInstant().toString());

        JsonObject format = probe.has("format") && probe.get("format").isJsonObject()
                ? probe.getAsJsonObject("format") : new JsonObject();
        double duration = number(format, "duration", -1);
        if (duration <= 0) {
            duration = streamDuration(probe);
        }
        if (duration > 0) {
            body.addProperty("durationSeconds", duration);
        }
        body.addProperty("container", string(format, "format_name"));
        body.addProperty("bitrate", number(format, "bit_rate", 0));
        JsonObject tags = format.has("tags") && format.get("tags").isJsonObject()
                ? format.getAsJsonObject("tags") : new JsonObject();
        copyTag(tags, body, "title");
        copyTag(tags, body, "artist");
        copyTag(tags, body, "album");
        copyTag(tags, body, "album_artist");
        copyTag(tags, body, "track");
        copyTag(tags, body, "disc");
        copyTag(tags, body, "date");
        copyTag(tags, body, "genre");
        copyTag(tags, body, "comment");

        JsonArray streams = probe.has("streams") && probe.get("streams").isJsonArray()
                ? probe.getAsJsonArray("streams") : new JsonArray();
        boolean cover = false;
        String videoCodec = "";
        String audioCodec = "";
        int width = 0;
        int height = 0;
        int audioChannels = 0;
        for (JsonElement element : streams) {
            if (!element.isJsonObject()) continue;
            JsonObject stream = element.getAsJsonObject();
            String type = string(stream, "codec_type");
            JsonObject disposition = stream.has("disposition") && stream.get("disposition").isJsonObject()
                    ? stream.getAsJsonObject("disposition") : new JsonObject();
            if (number(disposition, "attached_pic", 0) > 0) {
                cover = true;
                continue;
            }
            if ("video".equals(type) && videoCodec.isEmpty()) {
                videoCodec = string(stream, "codec_name");
                width = (int) number(stream, "width", 0);
                height = (int) number(stream, "height", 0);
                copyTag(stream, body, "display_aspect_ratio");
                body.addProperty("pixFmt", string(stream, "pix_fmt"));
            } else if ("audio".equals(type) && audioCodec.isEmpty()) {
                audioCodec = string(stream, "codec_name");
                audioChannels = (int) number(stream, "channels", 0);
                body.addProperty("sampleRate", number(stream, "sample_rate", 0));
            }
        }
        body.addProperty("videoCodec", videoCodec);
        body.addProperty("audioCodec", audioCodec);
        body.addProperty("width", width);
        body.addProperty("height", height);
        body.addProperty("audioChannels", audioChannels);
        body.addProperty("hasCover", cover || siblingCover(file) != null);
        return body;
    }

    /// Extracts embedded cover art, or returns a sibling `cover.jpg`/`folder.jpg`.
    public @Nullable Path cover(Path root, String relative) throws IOException, InterruptedException {
        Path file = new MediaBrowser(runtime).resolve(root.toAbsolutePath().normalize(), relative);
        Path sibling = siblingCover(file);
        if (sibling != null) {
            return sibling;
        }
        Path cached = cached(file, "cover-" + hash(file) + ".jpg");
        if (Files.isRegularFile(cached)) {
            return cached;
        }
        JsonObject probe = runtime.probeMedia(file);
        int picture = attachedPicture(probe);
        if (picture < 0) {
            return null;
        }
        Files.createDirectories(cache);
        Path temp = cached.resolveSibling(cached.getFileName() + ".part");
        List<String> command = List.of(ffmpeg(), "-y", "-nostdin", "-hide_banner", "-loglevel", "error",
                "-i", file.toString(), "-map", "0:v:" + picture, "-frames:v", "1",
                "-c:v", "mjpeg", "-q:v", "3", "-f", "image2", temp.toString());
        run(command, 30, TimeUnit.SECONDS);
        Files.move(temp, cached, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return cached;
    }

    /// A video thumbnail at 10% of the duration, cached by path/mtime/size.
    public Path thumbnail(Path root, String relative, int width) throws IOException, InterruptedException {
        Path file = new MediaBrowser(runtime).resolve(root.toAbsolutePath().normalize(), relative);
        int w = Math.max(80, Math.min(1280, width));
        Path cached = cached(file, "thumb-" + hash(file) + "-" + w + ".jpg");
        if (Files.isRegularFile(cached)) {
            return cached;
        }
        JsonObject probe = runtime.probeMedia(file);
        double duration = number(probe.has("format") && probe.get("format").isJsonObject()
                ? probe.getAsJsonObject("format") : new JsonObject(), "duration", 0);
        double seek = duration > 0 ? Math.min(60, duration * 0.1) : 0;
        Files.createDirectories(cache);
        Path temp = cached.resolveSibling(cached.getFileName() + ".part");
        // 与 Studio 素材页共用同一条 ffmpeg 命令（shared/VideoFrames）。
        VideoFrames.Status status = VideoFrames.extract(Path.of(ffmpeg()), file, temp, w,
                seek, Duration.ofSeconds(30));
        if (status != VideoFrames.Status.OK) {
            Files.deleteIfExists(temp);
            throw new IOException(status == VideoFrames.Status.NO_FFMPEG
                    ? "ffmpeg is unavailable" : "ffmpeg could not extract a thumbnail");
        }
        Files.move(temp, cached, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return cached;
    }

    /// Whether the browser can be given the original file (the decision the
    /// playback planner refines with codecs).
    public static String kind(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        String ext = dot < 0 ? "" : lower.substring(dot + 1);
        if (SetHolder.VIDEO.contains(ext)) return "video";
        if (SetHolder.AUDIO.contains(ext)) return "audio";
        if (SetHolder.SUBTITLE.contains(ext)) return "subtitle";
        if (SetHolder.IMAGE.contains(ext)) return "image";
        return "other";
    }

    private static final class SetHolder {
        static final java.util.Set<String> VIDEO = java.util.Set.of(
                "mp4", "mkv", "mov", "avi", "flv", "ts", "m2ts", "webm", "wmv", "mpg", "mpeg", "m4v", "3gp", "ogv", "mxf");
        static final java.util.Set<String> AUDIO = java.util.Set.of(
                "mp3", "aac", "flac", "wav", "m4a", "ogg", "opus", "wma", "ac3", "eac3", "dts", "aiff", "ape");
        static final java.util.Set<String> SUBTITLE = java.util.Set.of("srt", "ass", "ssa", "vtt", "sub", "sup", "smi");
        static final java.util.Set<String> IMAGE = java.util.Set.of("jpg", "jpeg", "png", "webp", "bmp", "tif", "tiff", "avif", "jxl");
    }

    private Path cached(Path file, String name) {
        return cache.resolve(name);
    }

    private static String hash(Path file) {
        try {
            String value = file.toString() + "|" + Files.size(file) + "|" + Files.getLastModifiedTime(file).toMillis();
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 24);
        } catch (Exception e) {
            return Integer.toHexString(file.toString().hashCode());
        }
    }

    private static @Nullable Path siblingCover(Path file) {
        Path parent = file.getParent();
        if (parent == null) return null;
        String base = file.getFileName().toString();
        int dot = base.lastIndexOf('.');
        String stem = dot > 0 ? base.substring(0, dot) : base;
        for (String name : List.of("cover.jpg", "cover.png", "folder.jpg", "folder.png",
                "front.jpg", "front.png", stem + ".jpg", stem + ".png")) {
            Path candidate = parent.resolve(name);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static int attachedPicture(JsonObject probe) {
        JsonArray streams = probe.has("streams") && probe.get("streams").isJsonArray()
                ? probe.getAsJsonArray("streams") : new JsonArray();
        int videoIndex = 0;
        for (JsonElement element : streams) {
            if (!element.isJsonObject()) continue;
            JsonObject stream = element.getAsJsonObject();
            if (!"video".equals(string(stream, "codec_type"))) continue;
            JsonObject disposition = stream.has("disposition") && stream.get("disposition").isJsonObject()
                    ? stream.getAsJsonObject("disposition") : new JsonObject();
            if (number(disposition, "attached_pic", 0) > 0) {
                return videoIndex;
            }
            videoIndex++;
        }
        return -1;
    }

    private String ffmpeg() throws IOException {
        FfmpegProbe.FfmpegInfo info = runtime.info();
        if (info.ffmpeg() == null) {
            throw new IOException(info.error() == null ? "ffmpeg is unavailable" : info.error());
        }
        return info.ffmpeg().toString();
    }

    private static void run(List<String> command, long timeout, TimeUnit unit)
            throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        if (!process.waitFor(timeout, unit)) {
            process.destroyForcibly();
            throw new IOException("ffmpeg timed out");
        }
        if (process.exitValue() != 0) {
            throw new IOException("ffmpeg exited with " + process.exitValue());
        }
    }

    private static void copyTag(JsonObject tags, JsonObject target, String key) {
        String value = string(tags, key);
        if (!value.isBlank()) {
            target.addProperty(key, value);
        }
    }

    private static double streamDuration(JsonObject probe) {
        if (!probe.has("streams") || !probe.get("streams").isJsonArray()) return -1;
        for (JsonElement element : probe.getAsJsonArray("streams")) {
            if (!element.isJsonObject()) continue;
            double duration = number(element.getAsJsonObject(), "duration", -1);
            if (duration > 0) return duration;
        }
        return -1;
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
