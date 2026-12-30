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

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.hdsl.rescue.core.BackgroundTasks;
import org.hdsl.rescue.core.DefaultToolContext;
import org.hdsl.rescue.core.SessionRuntime;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.hdsl.rescue.core.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DiagnosticAndDownloadToolsTest {

    @TempDir
    Path workspace;

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x));
        return sb.toString();
    }

    private static String sha256(byte[] b) throws Exception {
        return hex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    private static String md5(byte[] b) throws Exception {
        return hex(MessageDigest.getInstance("MD5").digest(b));
    }

    private ToolContext ctx(SessionRuntime rt) {
        return new DefaultToolContext(workspace, () -> false, rt);
    }

    private static JsonObject runTool(org.hdsl.rescue.core.Tool tool, JsonObject args, ToolContext ctx) throws Exception {
        return JsonParser.parseString(tool.execute(args, ctx)).getAsJsonObject();
    }

    private static JsonObject json(String s) { return JsonParser.parseString(s).getAsJsonObject(); }

    @Test
    void jvmDiagAndNetProbeWorkWithoutExternalProcesses() throws Exception {
        JvmDiagTool jvm = new JvmDiagTool();
        JsonObject threads = runTool(jvm, json("{\"action\":\"threads\"}"), ctx(null));
        assertTrue(threads.get("threadCount").getAsInt() > 0);
        assertTrue(threads.has("stateCounts"));
        assertTrue(threads.has("deadlocked"));
        assertEquals(0, threads.getAsJsonArray("stacksShown").size(), "default threads action is summary-only");

        // Regression: filter/all must return non-empty stack frames (previously reused maxDepth=0 ThreadInfo).
        String selfName = Thread.currentThread().getName();
        JsonObject filterArgs = args("action", "threads", "filter", selfName);
        JsonObject byFilter = runTool(jvm, filterArgs, ctx(null));
        boolean foundSelf = false;
        for (var el : byFilter.getAsJsonArray("stacksShown")) {
            JsonObject o = el.getAsJsonObject();
            if (o.get("name").getAsString().equals(selfName)) {
                foundSelf = true;
                assertTrue(o.getAsJsonArray("stack").size() > 0, "filter stack must be non-empty: " + o);
            }
        }
        assertTrue(foundSelf, "filter should match current thread '" + selfName + "'");

        JsonObject allStacks = runTool(jvm, json("{\"action\":\"threads\",\"all\":true}"), ctx(null));
        assertTrue(allStacks.getAsJsonArray("stacksShown").size() > 0);
        int nonEmpty = 0;
        for (var el : allStacks.getAsJsonArray("stacksShown")) {
            JsonObject o = el.getAsJsonObject();
            // JVM native threads like "Signal Dispatcher" legitimately have no Java frames.
            if (o.getAsJsonArray("stack").size() > 0) nonEmpty++;
        }
        assertTrue(nonEmpty >= allStacks.getAsJsonArray("stacksShown").size() / 2,
                "all=true should include Java stacks for Java threads: " + allStacks);

        JsonObject mem = runTool(jvm, json("{\"action\":\"memory\"}"), ctx(null));
        assertTrue(mem.get("heap").getAsJsonObject().get("usedBytes").getAsLong() > 0);
        assertTrue(mem.getAsJsonArray("gc").size() > 0);

        JsonObject props = runTool(jvm, json("{\"action\":\"props\"}"), ctx(null));
        assertTrue(props.has("jvmArgs"));
        assertTrue(props.getAsJsonObject("systemProperties").has("java.version"));

        NetProbeTool np = new NetProbeTool();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok", ex -> {
            byte[] body = "hello".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try {
            String port = String.valueOf(server.getAddress().getPort());
            JsonObject tcp = runTool(np, json("{\"action\":\"tcp\",\"host\":\"127.0.0.1\",\"port\":" + port + "}"), ctx(null));
            assertTrue(tcp.get("ok").getAsBoolean(), tcp.toString());
            JsonObject http = runTool(np, json("{\"action\":\"http\",\"url\":\"http://127.0.0.1:" + port + "/ok\"}"), ctx(null));
            assertTrue(http.get("ok").getAsBoolean());
            assertEquals(200, http.get("httpStatus").getAsInt());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void downloadFollowsRedirectsVerifiesSha256AndMd5AndProtectsExistingTargets() throws Exception {
        byte[] payload = new byte[64 * 1024];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i * 31 % 251);
        String sha = sha256(payload);
        String md5 = md5(payload);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/start", ex -> {
            ex.getResponseHeaders().set("Location", "/payload");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.createContext("/payload", ex -> {
            ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
            ex.getResponseHeaders().set("ETag", "\"v1\"");
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.close();
        });
        server.start();
        DownloadTool dl = new DownloadTool();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/start";
            JsonObject ok = runTool(dl, args("url", url, "target", "a/out.bin", "sha256", sha, "md5", md5), ctx(null));
            assertTrue(ok.get("ok").getAsBoolean(), ok.toString());
            assertEquals("sha256_verified", ok.get("primaryVerification").getAsString());
            assertEquals(1, ok.getAsJsonArray("redirectsFollowed").size());
            assertArrayEquals(payload, Files.readAllBytes(workspace.resolve("a/out.bin")));
            assertFalse(Files.exists(workspace.resolve("a/out.bin.part")), ".part removed after atomic link");

            // Refuse overwrite by default.
            assertThrows(ToolException.class, () -> dl.execute(args("url", url, "target", "a/out.bin"), ctx(null)));
            assertTrue(Files.exists(workspace.resolve("a/out.bin")), "existing target untouched");

            // Wrong sha256 -> target never created and .part deleted.
            JsonObject bad = runTool(dl, args("url", url, "target", "bad.bin", "sha256",
                    "0000000000000000000000000000000000000000000000000000000000000000"), ctx(null));
            assertTrue(bad.get("message").getAsString().contains("SHA-256 mismatch"), bad.toString());
            assertFalse(Files.exists(workspace.resolve("bad.bin")));
            assertFalse(Files.exists(workspace.resolve("bad.bin.part")));

            // MD5-only fallback returns explicit warning.
            JsonObject md5Only = runTool(dl, args("url", url, "target", "md5only.bin", "md5", md5, "hashAlgorithm", "md5"), ctx(null));
            assertTrue(md5Only.get("ok").getAsBoolean());
            assertEquals("md5_fallback_only", md5Only.get("primaryVerification").getAsString());
            assertTrue(md5Only.has("hashWarning"));

            // Forbidden targets rejected before any network request.
            assertThrows(ToolException.class, () -> dl.execute(args("url", url, "target", "auth/token.txt"), ctx(null)));
            assertThrows(ToolException.class, () -> dl.execute(args("url", url, "target", "certs/server.key"), ctx(null)));
            assertThrows(ToolException.class, () -> dl.execute(args("url", url, "target", "../escape.bin"), ctx(null)));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void redirectLimitExceededLeavesNoTargetAndNoPartialFile() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/loop", ex -> {
            ex.getResponseHeaders().set("Location", "/loop");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/loop";
            String out = new DownloadTool().execute((args("url", url, "target", "loop.bin", "maxRedirects", 3)), ctx(null)).toString();
            assertFalse(Files.exists(workspace.resolve("loop.bin")));
            assertFalse(Files.exists(workspace.resolve("loop.bin.part")));
            assertTrue(out.contains("too_many_redirects"), out);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void backgroundStopKeepsPartAndNextCallResumesWithRangeAndValidFullSha256() throws Exception {
        byte[] full = new byte[256 * 1024];
        for (int i = 0; i < full.length; i++) full[i] = (byte) (i % 127);
        String fullSha = sha256(full);
        AtomicInteger rangeRequests = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/big", ex -> {
            String range = ex.getRequestHeaders().getFirst("Range");
            int start = 0;
            if (range != null && range.startsWith("bytes=")) {
                start = Integer.parseInt(range.substring(6).split("-")[0]);
                if (start > 0) rangeRequests.incrementAndGet();
            }
            byte[] body = java.util.Arrays.copyOfRange(full, start, full.length);
            ex.getResponseHeaders().set("ETag", "\"big-1\"");
            ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
            if (start > 0) {
                ex.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + (full.length - 1) + "/" + full.length);
                ex.sendResponseHeaders(206, body.length);
            } else {
                ex.sendResponseHeaders(200, body.length);
            }
            if (start == 0) {
                // Slow trickle on first call so TaskStop can interrupt it mid-way.
                int chunk = 8192;
                int written = 0;
                for (int off = 0; off < body.length && written < 64 * 1024; off += chunk) {
                    ex.getResponseBody().write(body, off, chunk);
                    ex.getResponseBody().flush();
                    written += chunk;
                    try { Thread.sleep(120); } catch (InterruptedException ignored) { break; }
                }
                // Keep connection open (do NOT close) so the client stays blocked in read()
                // and remains 'running' until TaskStop disconnects it.
                try { Thread.sleep(30_000); } catch (InterruptedException ignored) { }
                return;
            } else {
                ex.getResponseBody().write(body);
            }
            ex.close();
        });
        server.start();
        SessionRuntime rt = new SessionRuntime();
        DownloadTool dl = new DownloadTool();
        ToolContext c = ctx(rt);
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/big";
        try {
            JsonObject started = runTool(dl, args("url", url, "target", "resumable.bin", "run_in_background", true, "timeoutSeconds", 60), c);
            String taskId = started.get("task_id").getAsString();
            Thread.sleep(1600);
            assertTrue(rt.tasks().stop(taskId), "TaskStop should stop running background download");
            Thread.sleep(500);
            assertEquals("stopped", rt.tasks().find(taskId).status);
            assertFalse(Files.exists(workspace.resolve("resumable.bin")), "final target not written for stopped download");
            long partSize = Files.size(workspace.resolve("resumable.bin.part"));
            assertTrue(partSize > 16_384 && partSize < full.length, "partial data retained in .part: " + partSize);

            // Second call: server serves full remaining Range quickly -> resume and verify full sha256.
            JsonObject resumed = runTool(dl, args("url", url, "target", "resumable.bin", "sha256", fullSha), c);
            assertTrue(resumed.get("ok").getAsBoolean(), resumed.toString());
            assertTrue(rangeRequests.get() >= 1, "server received HTTP Range request on resume");
            assertArrayEquals(full, Files.readAllBytes(workspace.resolve("resumable.bin")));
            assertFalse(Files.exists(workspace.resolve("resumable.bin.part")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void deferredToolsAreHiddenByDefaultAndLoadableViaLoadTools() throws Exception {
        ToolRegistry full = CommonTools.registry();
        org.hdsl.rescue.core.ToolActivation activation = new org.hdsl.rescue.core.ToolActivation(
                org.hdsl.rescue.core.ToolActivation.defaultDeferredCandidates(full), null);
        java.util.List<org.hdsl.rescue.core.Tool> visible = activation.visibleTools(full.all());
        for (String n : new String[]{"jvm_diag", "net_probe", "Download"}) {
            assertTrue(full.all().stream().anyMatch(t -> t.name().equals(n)), n + " registered");
            assertTrue(visible.stream().noneMatch(t -> t.name().equals(n)), n + " not inline by default");
            assertTrue(activation.isDeferredUnloaded(n));
        }
        org.hdsl.rescue.core.Tool loadTool = activation.visibleTools(full.all()).stream()
                .filter(t -> t.name().equals("LoadTools")).findFirst().orElseThrow();
        JsonObject loadArgs = new JsonObject();
        com.google.gson.JsonArray names = new com.google.gson.JsonArray();
        names.add("jvm_diag"); names.add("net_probe"); names.add("Download");
        loadArgs.add("names", names);
        loadTool.execute(loadArgs, ctx(null));
        for (String n : new String[]{"jvm_diag", "net_probe", "Download"}) {
            assertFalse(activation.isDeferredUnloaded(n), n + " loaded after LoadTools");
        }
    }

    private static JsonObject args(Object... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < kv.length; i += 2) {
            String k = String.valueOf(kv[i]);
            Object v = kv[i + 1];
            if (v instanceof Boolean b) o.addProperty(k, b);
            else if (v instanceof Number n) o.addProperty(k, n);
            else o.addProperty(k, String.valueOf(v));
        }
        return o;
    }

    private static JsonObject empty() { return new JsonObject(); }
}
