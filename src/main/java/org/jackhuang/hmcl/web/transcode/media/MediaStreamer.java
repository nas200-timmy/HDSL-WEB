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

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

/// Serves one media file with HTTP Range support.
///
/// Media playback is the one place where a browser needs byte ranges to seek,
/// and Safari will not play a file at all without them. The implementation only
/// supports single ranges (what every browser asks for); multi-range responses
/// would be more code than any player here uses.
@NotNullByDefault
public final class MediaStreamer {

    private static final int BUFFER = 64 * 1024;

    private MediaStreamer() {
    }

    /// Serves `file` as `mime`; the caller has already resolved and checked it.
    public static void serve(Path file, String mime, HttpServletRequest request,
                             HttpServletResponse response) throws IOException {
        long length = Files.size(file);
        String etag = "\"" + length + "-" + Files.getLastModifiedTime(file).toMillis() + "\"";
        String ifNoneMatch = request.getHeader("If-None-Match");
        if (etag.equals(ifNoneMatch)) {
            response.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
            return;
        }
        response.setHeader("ETag", etag);
        response.setHeader("Accept-Ranges", "bytes");
        response.setHeader("Cache-Control", "private, max-age=0, must-revalidate");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setContentType(mime);

        String range = request.getHeader("Range");
        long start = 0;
        long end = length - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=")) {
            String value = range.substring("bytes=".length()).split(",", 2)[0].trim();
            int dash = value.indexOf('-');
            if (dash >= 0) {
                try {
                    if (dash == 0) {
                        long suffix = Long.parseLong(value.substring(1));
                        if (suffix > 0) {
                            start = Math.max(0, length - suffix);
                            partial = true;
                        }
                    } else {
                        start = Long.parseLong(value.substring(0, dash));
                        if (dash < value.length() - 1) {
                            end = Long.parseLong(value.substring(dash + 1));
                        }
                        if (start < 0 || start >= length || end < start) {
                            rangeError(response, length);
                            return;
                        }
                        end = Math.min(end, length - 1);
                        partial = true;
                    }
                } catch (NumberFormatException e) {
                    rangeError(response, length);
                    return;
                }
            }
        }

        long count = end - start + 1;
        response.setStatus(partial ? HttpServletResponse.SC_PARTIAL_CONTENT : HttpServletResponse.SC_OK);
        if (partial) {
            response.setHeader("Content-Range", "bytes " + start + "-" + end + "/" + length);
        }
        response.setContentLengthLong(count);
        if ("HEAD".equalsIgnoreCase(request.getMethod())) {
            return;
        }
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
             OutputStream out = response.getOutputStream()) {
            channel.position(start);
            ByteBuffer buffer = ByteBuffer.allocate(BUFFER);
            long remaining = count;
            while (remaining > 0) {
                buffer.clear();
                buffer.limit((int) Math.min(buffer.capacity(), remaining));
                int read = channel.read(buffer);
                if (read < 0) {
                    break;
                }
                buffer.flip();
                out.write(buffer.array(), 0, read);
                remaining -= read;
            }
        }
    }

    private static void rangeError(HttpServletResponse response, long length) throws IOException {
        response.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
        response.setHeader("Content-Range", "bytes */" + length);
        response.setContentLengthLong(0);
    }

    /// The MIME a browser can use for a filename, or `application/octet-stream`.
    public static String mimeOf(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        String ext = dot < 0 ? "" : lower.substring(dot + 1);
        return switch (ext) {
            case "mp4", "m4v" -> "video/mp4";
            case "webm" -> "video/webm";
            case "ogv", "ogg" -> "video/ogg";
            case "mov" -> "video/quicktime";
            case "mkv" -> "video/x-matroska";
            case "avi" -> "video/x-msvideo";
            case "ts", "m2ts" -> "video/mp2t";
            case "mp3" -> "audio/mpeg";
            case "m4a", "aac" -> "audio/mp4";
            case "flac" -> "audio/flac";
            case "wav" -> "audio/wav";
            case "opus" -> "audio/ogg";
            case "oga" -> "audio/ogg";
            case "jpg", "jpeg" -> "image/jpeg";
            case "png" -> "image/png";
            case "webp" -> "image/webp";
            default -> "application/octet-stream";
        };
    }
}
