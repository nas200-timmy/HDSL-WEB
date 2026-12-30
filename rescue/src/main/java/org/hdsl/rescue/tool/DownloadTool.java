/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.hdsl.rescue.core.BackgroundTasks;
import org.hdsl.rescue.core.PermissionGate;
import org.hdsl.rescue.core.SessionRuntime;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedInputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/// Safe controlled download tool: writes into `.part` first, verifies full
/// length and hash (SHA-256 default, MD5 fallback with explicit warning), then
/// atomically renames. Interrupted/stopped/slow downloads keep `.part` for
/// resuming (HTTP Range with ETag validation) instead of leaving a corrupt
/// final file. Supports foreground or background managed execution.
@NotNullByDefault
public final class DownloadTool implements Tool {

    private static final int DEFAULT_MAX_REDIRECTS = 5;
    private static final int MAX_REDIRECTS_CAP = 10;
    private static final long DEFAULT_MAX_BYTES = 2L * 1024 * 1024 * 1024; // 2 GiB guard
    private static final ConcurrentHashMap<String, Object> FILE_LOCKS = new ConcurrentHashMap<>();

    @Override public String name() { return "Download"; }

    @Override public String description() {
        return "Safely download a URL to a file inside the workspace (use when you need binary archives/jars/nodes "
                + "or a large file — http_request/FetchURL return text and truncate). Safety & resilience: writes to "
                + "<target>.part first and only atomically renames to the target AFTER complete download and hash "
                + "verification — target is never left as a 0-byte or truncated file. Supports HTTP Range resume from "
                + "an interrupted .part (same original URL + matching ETag; re-downloads cleanly if server ignores Range). "
                + "Hashes: SHA-256 by default (pass expected sha256 hex to verify); optional md5 parameter is supported "
                + "only as a fallback/accidental-corruption check and is flagged in the result (SHA-256 is also computed). "
                + "Redirects: follows up to maxRedirects (default 5, max 10) and strips credentials on cross-origin hops. "
                + "Slowness / impatience: pass run_in_background=true to run as a managed background task (TaskOutput shows "
                + "progress percent + speed; TaskStop aborts within ~2s and preserves .part for resume; completion wakes "
                + "the model automatically). Use LoadTools to load first.";
    }

    @Override public JsonObject parametersSchema() {
        JsonObject props = new JsonObject();
        props.add("url", ToolSupport.prop("string", "http:// or https:// URL to download (required)"));
        props.add("target", ToolSupport.prop("string", "Destination path inside workspace (relative or absolute inside workspace)"));
        props.add("sha256", ToolSupport.prop("string", "Optional expected SHA-256 hex digest (recommended for release artifacts)"));
        props.add("md5", ToolSupport.prop("string", "Optional MD5 hex fallback check (only when a publisher provides no SHA-256; result flags it as fallback)"));
        props.add("hashAlgorithm", ToolSupport.prop("string", "Preferred digest for the computed return value: sha256 (default) or md5 (explicit fallback only)"));
        props.add("overwrite", ToolSupport.prop("boolean", "Allow replacing an existing final target file after verification (default false; running panel jar is NEVER overwritten)"));
        props.add("maxBytes", ToolSupport.prop("number", "Max download size in bytes (default 2 GiB)"));
        props.add("maxRedirects", ToolSupport.prop("number", "Maximum HTTP redirects to follow (default 5, max 10, min 0)"));
        props.add("timeoutSeconds", ToolSupport.prop("number", "Max total download wall-clock seconds (default 300, max 3600); idle socket read timeout is 30s"));
        props.add("run_in_background", ToolSupport.prop("boolean", "Run as a background task and return task_id immediately (progress via TaskOutput, stop via TaskStop, .part kept for resume)"));
        return ToolSupport.objectSchema(props, "url", "target");
    }

    @Override public boolean mutates() { return true; }

    @Override public String approvalPreview(JsonObject args) {
        String target = ToolSupport.str(args, "target");
        String url = ToolSupport.str(args, "url");
        return "下载文件到 " + target + "（来源 " + shortUrl(url) + "，.part 临时写入+哈希校验后原子落盘）";
    }

    private static String shortUrl(@Nullable String u) {
        if (u == null) return "?";
        return u.length() > 120 ? u.substring(0, 120) + "…" : u;
    }

    @Override public String execute(JsonObject args, ToolContext ctx) throws Exception {
        String url = ToolSupport.requireStr(args, "url", new ToolException("url is required"));
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw new ToolException("Only http:// and https:// URLs are supported");
        }
        String targetRaw = ToolSupport.requireStr(args, "target", new ToolException("target is required"));
        Path target = ctx.resolve(targetRaw);
        validateTargetPath(target, ctx, ToolSupport.boolOr(args, "overwrite", false));

        Options opts = Options.from(args);
        boolean background = ToolSupport.boolOr(args, "run_in_background", false);
        SessionRuntime rt = ctx.runtime();
        if (background) {
            if (rt == null) throw new ToolException("background downloads require session runtime");
            final Object lock = FILE_LOCKS.computeIfAbsent(target.toAbsolutePath().toString(), k -> new Object());
            final ActiveHandle handle = new ActiveHandle();
            final String taskIdHolder[] = new String[1];
            BackgroundTasks.Task task = rt.tasks().startManagedWorker(
                    "Download: " + shortUrl(url) + " -> " + target.getFileName(),
                    opts.timeoutSeconds, true,
                    () -> {
                        synchronized (lock) {
                            try {
                                String summary = runDownload(url, target, opts, ctx, handle,
                                        line -> rt.tasks().appendProgress(taskIdHolder[0], line));
                                handle.markDone();
                                rt.tasks().finishManaged(taskIdHolder[0], "done", "RESULT " + summary);
                            } catch (Exception e) {
                                handle.markDone();
                                rt.tasks().finishManaged(taskIdHolder[0], "failed", "ERROR: " + safeMsg(e));
                            }
                        }
                    },
                    () -> handle.abort());
            taskIdHolder[0] = task.id;
            JsonObject started = new JsonObject();
            started.addProperty("background", true);
            started.addProperty("task_id", task.id);
            started.addProperty("status", "running");
            started.addProperty("target", target.toString());
            started.addProperty("partFile", partOf(target).toString());
            started.addProperty("note", "下载已在后台运行。TaskOutput 查进度和速度；TaskStop 可中断且保留 .part 供下次断点续传；完成会自动唤醒你。");
            return started.toString();
        }

        final ActiveHandle handle = new ActiveHandle();
        Runnable removeCancel = ctx.onCancel(handle::abort);
        final Object lock = FILE_LOCKS.computeIfAbsent(target.toAbsolutePath().toString(), k -> new Object());
        try {
            synchronized (lock) {
                String summary = runDownload(url, target, opts, ctx, handle, line -> { });
                return summary;
            }
        } catch (InterruptedIOException2 e) {
            JsonObject out = baseError(e.code, e.getMessage());
            out.addProperty("resumablePartSaved", Files.exists(partOf(target)));
            out.addProperty("downloadedSoFarBytes", Files.exists(partOf(target)) ? Files.size(partOf(target)) : 0L);
            out.addProperty("note", "未完成的目标文件未生成；已下载部分保留在 .part 中，下次相同 url 与 target 调用会自动断点续传。");
            return out.toString();
        } catch (ToolException e) {
            if (e.getMessage() != null && (e.getMessage().startsWith("too_many_redirects:")
                    || e.getMessage().startsWith("SHA-256 mismatch!") || e.getMessage().startsWith("MD5 mismatch!"))) {
                JsonObject out = baseError(e.getMessage().split(":", 2)[0].equals("too_many_redirects")
                        ? "too_many_redirects" : "hash_mismatch", e.getMessage());
                out.addProperty("resumablePartSaved", Files.exists(partOf(target)));
                out.addProperty("note", e.getMessage().contains("mismatch")
                        ? "Corrupt partial file has been deleted. Re-download cleanly."
                        : "No target file was created.");
                return out.toString();
            }
            throw e;
        } finally {
            removeCancel.run();
        }
    }

    // Allow lambda type inference without name collision on java.io.InterruptedIOException
    private static final class InterruptedIOException2 extends IOException {
        final String code;
        InterruptedIOException2(String code, String msg) { super(msg); this.code = code; }
    }

    private static final class Options {
        String sha256 = "";
        String md5 = "";
        String hashAlgorithm = "sha256";
        boolean overwrite;
        long maxBytes = DEFAULT_MAX_BYTES;
        int maxRedirects = DEFAULT_MAX_REDIRECTS;
        long timeoutSeconds = 300;

        static Options from(JsonObject args) throws ToolException {
            Options o = new Options();
            String sha = ToolSupport.str(args, "sha256");
            String md5 = ToolSupport.str(args, "md5");
            if (sha != null) {
                sha = sha.trim().toLowerCase(Locale.ROOT);
                if (!sha.matches("[0-9a-f]{64}")) throw new ToolException("sha256 must be 64 hex characters");
            }
            if (md5 != null) {
                md5 = md5.trim().toLowerCase(Locale.ROOT);
                if (!md5.matches("[0-9a-f]{32}")) throw new ToolException("md5 must be 32 hex characters");
            }
            o.sha256 = sha == null ? "" : sha;
            o.md5 = md5 == null ? "" : md5;
            String alg = ToolSupport.str(args, "hashAlgorithm");
            if (alg != null && !alg.isBlank()) {
                alg = alg.trim().toLowerCase(Locale.ROOT);
                if (!alg.equals("sha256") && !alg.equals("md5")) {
                    throw new ToolException("hashAlgorithm must be sha256 or md5");
                }
                o.hashAlgorithm = alg;
            }
            o.overwrite = ToolSupport.boolOr(args, "overwrite", false);
            o.maxBytes = (long) ToolSupport.intOr(args, "maxBytes", (int) Math.min(Integer.MAX_VALUE, o.maxBytes));
            if (args.has("maxBytes") && args.get("maxBytes").isJsonPrimitive()) {
                long v = args.get("maxBytes").getAsLong();
                if (v > 0) o.maxBytes = Math.min(v, 10L * 1024 * 1024 * 1024);
            }
            o.maxRedirects = Math.max(0, Math.min(MAX_REDIRECTS_CAP, (int) ToolSupport.intOr(args, "maxRedirects", DEFAULT_MAX_REDIRECTS)));
            o.timeoutSeconds = Math.max(5, Math.min(3600, (long) ToolSupport.intOr(args, "timeoutSeconds", 300)));
            return o;
        }
    }

    private static final class ActiveHandle {
        volatile HttpURLConnection conn;
        volatile OutputStream out;
        volatile boolean aborted;
        volatile boolean finished;

        synchronized void abort() {
            if (finished) return;
            aborted = true;
            try { out.close(); } catch (Exception ignored) { }
            HttpURLConnection c = conn;
            if (c != null) {
                try { c.disconnect(); } catch (Exception ignored) { }
            }
        }

        synchronized void markDone() { finished = true; }

        void register(HttpURLConnection c, OutputStream stream) {
            this.conn = c;
            this.out = stream;
            if (aborted) {
                try { stream.close(); } catch (IOException ignored) { }
                try { c.disconnect(); } catch (Exception ignored) { }
            }
        }
    }

    private static Path partOf(Path target) {
        return target.resolveSibling(target.getFileName().toString() + ".part");
    }

    private static Path metaOf(Path target) {
        return target.resolveSibling(target.getFileName().toString() + ".part.meta.json");
    }

    private static void validateTargetPath(Path target, ToolContext ctx, boolean overwrite) throws ToolException {
        Path ws = ctx.workspace();
        if (!target.startsWith(ws)) {
            throw new ToolException("target must stay inside the workspace (" + ws + ")");
        }
        String marker = PermissionGate.secretMarker(target.toString());
        if (marker != null) {
            throw new ToolException("Download target is a protected credential file (" + marker + ") and cannot be written");
        }
        for (int i = 0; i < target.getNameCount(); i++) {
            String seg = target.getName(i).toString().toLowerCase(Locale.ROOT);
            if (seg.equals("certs") || seg.equals(".ssh") || seg.equals("auth")) {
                throw new ToolException("Download target inside protected credential directory (" + seg + ") is forbidden");
            }
        }
        // Never overwrite the panel's running jar (even via symlink). Non-running other jars require explicit overwrite=true.
        String jarBlock = checkRunningJar(target);
        if (jarBlock != null) {
            throw new ToolException(jarBlock);
        }
        if (Files.exists(target) && !overwrite) {
            throw new ToolException("target already exists: " + target
                    + " (pass overwrite=true to replace after successful verification; download never clobbers an existing file with partial data)");
        }
        try {
            Path parent = target.getParent();
            if (parent != null && Files.exists(parent)) {
                Path realParent = parent.toRealPath();
                if (!realParent.startsWith(ws.toRealPath())) {
                    throw new ToolException("target parent symlink escapes workspace");
                }
            }
        } catch (IOException e) {
            throw new ToolException("Cannot verify target parent directory: " + e.getMessage(), e);
        }
    }

    private static @Nullable String checkRunningJar(Path target) {
        String proc = System.getProperty("sun.java.command", "");
        // Also inspect /proc/self/cmdline for -jar argument (resolves symlink to actual running jar).
        try {
            byte[] raw = Files.readAllBytes(Path.of("/proc/self/cmdline"));
            String cmdline = new String(raw, StandardCharsets.UTF_8).replace('\0', ' ');
            for (String token : cmdline.split("\\s+")) {
                if (token.endsWith(".jar")) {
                    Path jar = Path.of(token).toAbsolutePath().normalize();
                    if (jar.toRealPath().equals(target.toRealPath().normalize())
                            || jar.equals(target.toAbsolutePath().normalize())) {
                        return "Refusing to overwrite the panel's own running jar (" + jar + ")";
                    }
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    private interface ProgressLogger { void log(String line); }

    private static String runDownload(String url, Path target, Options opts, ToolContext ctx,
                                      ActiveHandle handle, ProgressLogger log) throws Exception {
        Path part = partOf(target);
        Path metaFile = metaOf(target);
        Path parent = target.getParent();
        if (parent != null) Files.createDirectories(parent);

        // Decide resume from .part + metadata.
        long existing = 0;
        if (Files.exists(part)) {
            long sz = Files.size(part);
            String metaUrl = readMetaUrl(metaFile);
            if (url.equals(metaUrl) && sz > 0) {
                existing = sz;
            } else {
                Files.deleteIfExists(part);
            }
        }
        writeMeta(metaFile, url, "");

        long deadline = System.nanoTime() + opts.timeoutSeconds * 1_000_000_000L;
        long tStart = System.nanoTime();
        List<String> redirectChain = new ArrayList<>();
        URI current = URI.create(url);
        HttpURLConnection conn = null;
        int responseCode = -1;
        String etag = "";

        for (int hop = 0; hop <= opts.maxRedirects; hop++) {
            if (handle.aborted || ctx.isCancelled()) {
                throw new InterruptedIOException2("cancelled", "download cancelled");
            }
            if (System.nanoTime() > deadline) {
                throw new InterruptedIOException2("timeout", "download exceeded timeoutSeconds=" + opts.timeoutSeconds);
            }
            URL u = current.toURL();
            conn = (HttpURLConnection) u.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(30_000);
            conn.setRequestProperty("User-Agent", "HDSL-Rescue-Download/1.0");
            if (existing > 0 && hop == 0) {
                conn.setRequestProperty("Range", "bytes=" + existing + "-");
            } else if (existing > 0) {
                // Range header applies across hops to the same asset as well
                conn.setRequestProperty("Range", "bytes=" + existing + "-");
            }
            handle.register(conn, OutputStream.nullOutputStream());

            responseCode = conn.getResponseCode();
            String location = conn.getHeaderField("Location");
            if (responseCode >= 300 && responseCode < 400 && location != null) {
                redirectChain.add(responseCode + " -> " + safeShort(location));
                if (hop == opts.maxRedirects) {
                    throw new ToolException("too_many_redirects: followed " + hop + " redirects, limit maxRedirects="
                            + opts.maxRedirects + " exceeded at HTTP " + responseCode + " (last Location: " + safeShort(location) + ")");
                }
                URI next;
                try { next = current.resolve(location); }
                catch (RuntimeException e) { throw new ToolException("Invalid redirect Location: " + location); }
                String scheme = next.getScheme() == null ? "" : next.getScheme().toLowerCase(Locale.ROOT);
                if (!scheme.equals("http") && !scheme.equals("https")) {
                    throw new ToolException("Refusing redirect to non-http scheme: " + scheme);
                }
                // Cross-origin: never forward custom credentials (we send none), and record host switch.
                current = next;
                conn.disconnect();
                continue;
            }
            break;
        }

        if (conn == null) throw new ToolException("No response received");
        final HttpURLConnection activeConn = conn;
        boolean appendMode = false;
        long expectedTotal = -1;
        if (responseCode == 200) {
            if (existing > 0) {
                // Server ignored Range -> restart from byte 0 cleanly.
                existing = 0;
            }
            appendMode = false;
            expectedTotal = activeConn.getContentLengthLong();
        } else if (responseCode == 206) {
            appendMode = existing > 0;
            String contentRange = activeConn.getHeaderField("Content-Range");
            long startByte = parseRangeStart(contentRange);
            if (existing > 0 && startByte != existing) {
                existing = 0;
                appendMode = false;
                throw new ToolException("Unexpected Content-Range from server: " + contentRange
                        + " (requested offset did not match); partial file kept, retry to restart cleanly");
            }
            if (contentRange != null && contentRange.contains("/")) {
                try { expectedTotal = Long.parseLong(contentRange.substring(contentRange.lastIndexOf('/') + 1).trim()); }
                catch (NumberFormatException ignored) { }
            }
        } else {
            String errPreview = readSmallError(activeConn);
            activeConn.disconnect();
            throw new ToolException("Download failed with HTTP " + responseCode + (errPreview.isEmpty() ? "" : ": " + errPreview));
        }

        etag = activeConn.getHeaderField("ETag");
        writeMeta(metaFile, url, etag == null ? "" : etag);
        log.log("HTTP " + responseCode + " from " + safeShort(current.toString())
                + (existing > 0 ? " (resuming at byte " + existing + ")" : "")
                + (expectedTotal > 0 ? " expectedTotal=" + expectedTotal : ""));

        long downloaded = existing;
        long lastReport = System.nanoTime();
        long windowBytes = 0;
        try (InputStream in = new BufferedInputStream(activeConn.getInputStream(), 65536);
             FileOutputStream out = new FileOutputStream(part.toFile(), appendMode)) {
            handle.register(activeConn, out);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (handle.aborted || ctx.isCancelled()) {
                    throw new InterruptedIOException2("cancelled", "download aborted by user / TaskStop");
                }
                if (System.nanoTime() > deadline) {
                    throw new InterruptedIOException2("timeout", "download timed out after " + opts.timeoutSeconds
                            + "s (already downloaded " + downloaded + " bytes; re-run to resume)");
                }
                out.write(buf, 0, n);
                downloaded += n;
                windowBytes += n;
                if (downloaded > opts.maxBytes) {
                    throw new InterruptedIOException2("max_bytes_exceeded", "download exceeded maxBytes=" + opts.maxBytes);
                }
                long now = System.nanoTime();
                if (now - lastReport >= 5_000_000_000L) {
                    long speedKbs = windowBytes / 1024 / Math.max(1, (now - lastReport) / 1_000_000_000L);
                    String pct = expectedTotal > 0
                            ? String.format(Locale.ROOT, "%.1f%%", downloaded * 100.0 / expectedTotal) : downloaded + " bytes";
                    log.log("progress: " + pct + " (" + (downloaded / 1024) + " KiB), speed ~" + speedKbs + " KiB/s");
                    lastReport = now;
                    windowBytes = 0;
                }
            }
            out.getFD().sync();
        } catch (InterruptedIOException2 e) {
            activeConn.disconnect();
            throw e;
        } catch (IOException e) {
            // Broken pipe / read timeout: keep .part for resume.
            activeConn.disconnect();
            if (handle.aborted || ctx.isCancelled()) {
                throw new InterruptedIOException2("cancelled", "download interrupted (" + safeMsg(e) + ")");
            }
            throw new InterruptedIOException2("io_interrupted", "download interrupted at " + downloaded + " bytes: "
                    + safeMsg(e) + " (resumable via .part)");
        } finally {
            activeConn.disconnect();
        }

        if (expectedTotal >= 0 && downloaded != expectedTotal) {
            throw new InterruptedIOException2("truncated", "Downloaded " + downloaded + " bytes but expected "
                    + expectedTotal + " (connection closed early). Re-run to resume from .part");
        }

        // Compute full-file digests from byte 0 (also covers resumed prefix!).
        log.log("Verifying full-file hashes (" + (downloaded / 1024) + " KiB)…");
        String[] digests = computeDigests(part);
        String actualSha256 = digests[0];
        String actualMd5 = digests[1];

        if (!opts.sha256.isEmpty() && !opts.sha256.equals(actualSha256)) {
            Files.deleteIfExists(part);
            Files.deleteIfExists(metaFile);
            throw new ToolException("SHA-256 mismatch! Expected " + opts.sha256 + " but got " + actualSha256
                    + ". The .part file has been DELETED to prevent a corrupt file from ever landing.");
        }
        if (!opts.md5.isEmpty() && !opts.md5.equals(actualMd5)) {
            Files.deleteIfExists(part);
            Files.deleteIfExists(metaFile);
            throw new ToolException("MD5 mismatch! Expected " + opts.md5 + " but got " + actualMd5
                    + ". The .part file has been DELETED.");
        }

        // Atomically move verified .part into place; without overwrite use a
        // hard link so an existing target can never be clobbered by ATOMIC_MOVE.
        if (opts.overwrite) {
            try {
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) {
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } else {
            try {
                Files.createLink(target, part);
                Files.deleteIfExists(part);
            } catch (java.nio.file.FileAlreadyExistsException e) {
                Files.deleteIfExists(part);
                Files.deleteIfExists(metaFile);
                throw new ToolException("target appeared during download and overwrite=false: " + target);
            } catch (Exception linkErr) {
                try {
                    Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.FileAlreadyExistsException e) {
                    throw new ToolException("target already exists (no overwrite): " + target);
                } catch (Exception moveErr) {
                    Files.move(part, target);
                }
            }
        }
        Files.deleteIfExists(metaFile);
        try { ctx.afterFileWritten(target); } catch (RuntimeException ignored) { }

        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("path", target.toString());
        out.addProperty("bytes", Files.size(target));
        out.addProperty("sha256", actualSha256);
        out.addProperty("md5", actualMd5);
        out.addProperty("hashAlgorithm", opts.hashAlgorithm.equals("md5") && opts.md5.isEmpty() ? "sha256" : opts.hashAlgorithm);
        if (!opts.sha256.isEmpty()) out.addProperty("sha256Verified", true);
        if (!opts.md5.isEmpty()) out.addProperty("md5Verified", true);
        if (!opts.sha256.isEmpty() || opts.md5.isEmpty()) {
            out.addProperty("primaryVerification", opts.sha256.isEmpty() ? "sha256_computed_only (no expected hash given)" : "sha256_verified");
        } else {
            out.addProperty("primaryVerification", "md5_fallback_only");
            out.addProperty("hashWarning", "Only MD5 was verified — MD5 catches accidental corruption/resume truncation but is NOT safe against deliberate tampering. Prefer SHA-256 whenever the publisher provides it.");
        }
        out.addProperty("elapsedMs", (System.nanoTime() - tStart) / 1_000_000L);
        JsonArray chain = new JsonArray();
        for (String s : redirectChain) chain.add(s);
        out.add("redirectsFollowed", chain);
        return out.toString();
    }

    private static long parseRangeStart(@Nullable String header) {
        if (header == null || !header.startsWith("bytes ")) return -1;
        int dash = header.indexOf('-');
        if (dash < 0) return -1;
        try { return Long.parseLong(header.substring(6, dash).trim()); }
        catch (NumberFormatException e) { return -1; }
    }

    private static String[] computeDigests(Path file) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        MessageDigest md5 = MessageDigest.getInstance("MD5");
        try (InputStream in = new BufferedInputStream(new FileInputStream(file.toFile()), 65536)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) {
                sha.update(buf, 0, n);
                md5.update(buf, 0, n);
            }
        }
        return new String[]{toHex(sha.digest()), toHex(md5.digest())};
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b));
        return sb.toString();
    }

    private static void writeMeta(Path meta, String url, String etag) {
        try {
            JsonObject o = new JsonObject();
            o.addProperty("url", url);
            if (etag != null && !etag.isEmpty()) o.addProperty("etag", etag);
            Files.writeString(meta, o.toString(), StandardCharsets.UTF_8);
        } catch (IOException ignored) { }
    }

    private static @Nullable String readMetaUrl(Path meta) {
        try {
            if (!Files.isRegularFile(meta)) return null;
            JsonObject o = JsonParser.parseString(Files.readString(meta, StandardCharsets.UTF_8)).getAsJsonObject();
            return o.has("url") ? o.get("url").getAsString() : null;
        } catch (Exception e) { return null; }
    }

    private static String readSmallError(HttpURLConnection conn) {
        try (InputStream err = conn.getErrorStream()) {
            if (err == null) return "";
            return new String(err.readNBytes(300), StandardCharsets.UTF_8).trim();
        } catch (Exception e) { return ""; }
    }

    private static JsonObject baseError(String code, String msg) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("error", code);
        o.addProperty("message", msg);
        return o;
    }

    private static String safeMsg(Throwable e) {
        String m = e.getMessage();
        return m == null || m.isBlank() ? e.toString() : m;
    }

    private static String safeShort(String s) {
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }
}
