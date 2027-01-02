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
package org.jackhuang.hmcl.web.minimax;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jackhuang.hmcl.dsh.DshNodeRuntime;
import org.jackhuang.hmcl.util.ProcessTree;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.jackhuang.hmcl.util.platform.VirtualThreads;
import org.jackhuang.hmcl.web.brand.Brand;
import org.jackhuang.hmcl.web.terminal.BrandTui;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// One per-instance `mcode app-server --stdio` child process.
///
/// The outer stream is newline-delimited JSON-RPC on stdin/stdout. Business
/// calls are tunneled as `desktopService/transport` notifications whose `frame`
/// is an HTTP request/response exchange (`request` → `response-start` followed
/// by zero or more `stream-chunk` frames and `stream-done` / `stream-error`).
///
/// Why stdio rather than a TCP port: no listening port to protect, and closing
/// stdin (including on parent JVM exit when the OS closes the pipe) makes the
/// child exit on its own — verified with MiniMax 0.8.9 and 0.9.4. Closing this
/// handle additionally stops the whole process tree via [ProcessTree].
///
/// Flow control: each request asks for a `streamWindow` and replenishes exactly
/// one credit per chunk handed to the consumer, so a slow browser never lets
/// upstream buffers grow unboundedly on the heap.
@NotNullByDefault
public final class MiniMaxServerProcess {

    private static final int STREAM_WINDOW = 64;
    private static final int MAX_STDERR_LINES = 300;
    private static final int MAX_JSON_LINE_CHARS = 32 * 1024 * 1024;
    private static final JsonObject EOF_FRAME = new JsonObject();

    static {
        EOF_FRAME.addProperty("type", "__hdsl_eof");
    }

    public record HttpHead(int status, Map<String, String> headers) {
    }

    private static final class RpcCall {
        final CompletableFuture<JsonObject> future = new CompletableFuture<>();
    }

    /// One in-flight tunneled HTTP exchange. Created by [#openRequest] and
    /// closed by [#close] on stream end or caller disconnect.
    public final class HttpExchange implements AutoCloseable {
        private final String id;
        private volatile boolean finished;
        private volatile int status = 200;
        private volatile Map<String, String> headers = Map.of();

        private HttpExchange(String id) {
            this.id = id;
        }

        public HttpHead awaitHead(long timeoutMillis) throws IOException {
            long deadline = System.currentTimeMillis() + timeoutMillis;
            while (true) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    close();
                    throw new IOException("等待 MiniMax 运行时响应头超时");
                }
                JsonObject frame = pollFrame(remaining);
                if (frame == null) {
                    continue;
                }
                String type = stringOf(frame.get("type"));
                if ("response-start".equals(type)) {
                    if (frame.has("status") && frame.get("status").isJsonPrimitive()) {
                        status = frame.get("status").getAsInt();
                    }
                    headers = readHeaders(frame.get("headers"));
                    return new HttpHead(status, headers);
                }
                if ("stream-done".equals(type)) {
                    finished = true;
                    return new HttpHead(status, headers);
                }
                if ("stream-error".equals(type)) {
                    finished = true;
                    removeStream(id);
                    throw new IOException("MiniMax 运行时流启动失败: " + frame);
                }
            }
        }

        /// Reads the next body chunk, replenishing one flow-control credit per
        /// chunk. Returns an empty array when the read timed out without data so
        /// SSE callers can emit a keep-alive comment. Returns `null` only when
        /// the upstream stream has genuinely finished.
        public @Nullable byte[] nextChunk(long timeoutMillis) throws IOException {
            long deadline = System.currentTimeMillis() + timeoutMillis;
            while (!finished) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    return new byte[0];
                }
                JsonObject frame = pollFrame(remaining);
                if (frame == null) {
                    return new byte[0];
                }
                if (frame == EOF_FRAME) {
                    finished = true;
                    throw new IOException("MiniMax 运行时进程已退出");
                }
                String type = stringOf(frame.get("type"));
                if ("stream-chunk".equals(type)) {
                    byte[] bytes = decodePayload(frame.get("payload"));
                    sendCredit(id, 1);
                    touch();
                    if (bytes.length > 0) {
                        return bytes;
                    }
                    continue;
                }
                if ("stream-done".equals(type)) {
                    finished = true;
                    removeStream(id);
                    return null;
                }
                if ("stream-error".equals(type)) {
                    finished = true;
                    removeStream(id);
                    throw new IOException("MiniMax 运行时流中断: " + frame);
                }
                if ("__hdsl_eof".equals(type)) {
                    finished = true;
                    removeStream(id);
                    throw new IOException("MiniMax 运行时进程已退出");
                }
            }
            return null;
        }

        @Override
        public void close() {
            if (finished) {
                removeStream(id);
                return;
            }
            finished = true;
            removeStream(id);
            try {
                JsonObject abort = new JsonObject();
                abort.addProperty("type", "abort");
                abort.addProperty("id", id);
                sendFrame(abort);
            } catch (IOException ignored) {
                // Process already gone; nothing left to abort.
            }
        }

        private @Nullable JsonObject pollFrame(long timeoutMillis) throws IOException {
            ArrayBlockingQueue<JsonObject> queue = streamQueues.get(id);
            if (queue == null) {
                throw new IOException("MiniMax 运行时请求已结束");
            }
            try {
                JsonObject frame = queue.poll(timeoutMillis, TimeUnit.MILLISECONDS);
                if (frame == null) {
                    return null;
                }
                if (frame == EOF_FRAME || "__hdsl_eof".equals(stringOf(frame.get("type")))) {
                    throw new IOException("MiniMax 运行时进程已退出");
                }
                return frame;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("读取 MiniMax 响应被中断", e);
            }
        }
    }

    private static Map<String, String> readHeaders(@Nullable JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            return Map.of();
        }
        Map<String, String> map = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
            if (entry.getValue().isJsonPrimitive()) {
                map.put(entry.getKey().toLowerCase(java.util.Locale.ROOT), entry.getValue().getAsString());
            }
        }
        return Map.copyOf(map);
    }

    static byte[] decodePayload(@Nullable JsonElement payload) {
        if (payload == null || payload.isJsonNull()) {
            return new byte[0];
        }
        if (payload.isJsonPrimitive()) {
            return payload.getAsString().getBytes(StandardCharsets.UTF_8);
        }
        if (payload.isJsonObject()) {
            JsonObject obj = payload.getAsJsonObject();
            JsonElement data = obj.get("data");
            if (data != null && data.isJsonPrimitive()) {
                String text = data.getAsString();
                String encoding = stringOf(obj.get("encoding"));
                if ("base64".equals(encoding)) {
                    try {
                        return Base64.getDecoder().decode(text);
                    } catch (IllegalArgumentException e) {
                        return text.getBytes(StandardCharsets.UTF_8);
                    }
                }
                return text.getBytes(StandardCharsets.UTF_8);
            }
            return new byte[0];
        }
        return new byte[0];
    }

    private static String stringOf(@Nullable JsonElement element) {
        return element != null && element.isJsonPrimitive() ? element.getAsString() : "";
    }

    private final String instanceId;
    private final String region;
    private final Process process;
    private final Writer stdinWriter;
    private final Object writeLock = new Object();
    private final AtomicLong nextId = new AtomicLong(1);
    private final Map<String, RpcCall> pendingRpc = new ConcurrentHashMap<>();
    private final Map<String, ArrayBlockingQueue<JsonObject>> streamQueues = new ConcurrentHashMap<>();
    private final List<String> logLines = new ArrayList<>();
    private final long startedAtMs = System.currentTimeMillis();
    private volatile long lastActivityMs = startedAtMs;
    private volatile boolean closed;

    private MiniMaxServerProcess(String instanceId, String region, Process process, Writer stdinWriter) {
        this.instanceId = instanceId;
        this.region = region;
        this.process = process;
        this.stdinWriter = stdinWriter;
    }

    public static MiniMaxServerProcess launch(String instanceId, Path packageDir, Path home, Path workspace,
                                             String region) throws IOException {
        Path entry = packageDir.resolve("node_modules/@minimax-ai/code/cli.js");
        if (!Files.isRegularFile(entry)) {
            throw new IOException("MiniMax Code 入口文件不存在：" + entry + "，请先安装或升级该实例");
        }
        Path dataDir = home.resolve(".minimax").toAbsolutePath().normalize();
        Files.createDirectories(dataDir);
        Files.createDirectories(workspace);
        DshNodeRuntime runtime = BrandTui.node(packageDir, Brand.MINIMAX);

        List<String> command = new ArrayList<>(List.of(
                runtime.node().toString(), entry.toString(),
                "app-server", "--stdio",
                "--data-dir", dataDir.toString(),
                "--workspace", workspace.toString(),
                "--auth-mode", "remote-oauth",
                "--region", region));

        ProcessBuilder builder = Privileges.agentProcessBuilder(command);
        builder.directory(workspace.toFile());
        Map<String, String> env = new LinkedHashMap<>(BrandTui.environment(home));
        env.putAll(runtime.pathEnvironment());
        env.put("MINIMAX_DATA_DIR", dataDir.toString());
        env.put("MAVIS_DATA_DIR", dataDir.toString());
        builder.environment().putAll(env);
        builder.redirectErrorStream(false);
        Process process = builder.start();

        MiniMaxServerProcess handle = new MiniMaxServerProcess(instanceId, region, process,
                new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        handle.startReaders();
        try {
            handle.handshake();
            return handle;
        } catch (IOException e) {
            handle.close();
            throw new IOException("MiniMax 运行时启动失败：" + e.getMessage()
                    + handle.logSummarySuffix(), e);
        }
    }

    private void startReaders() {
        VirtualThreads.start(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.length() > MAX_JSON_LINE_CHARS) {
                        addLog("[stdout truncated] line exceeds limit");
                        continue;
                    }
                    dispatchLine(line.trim());
                }
            } catch (IOException e) {
                if (!closed) {
                    addLog("[stdout] " + e.getMessage());
                }
            } finally {
                markClosedFromIo();
            }
        });
        VirtualThreads.start(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    addLog(line);
                }
            } catch (IOException e) {
                if (!closed) {
                    addLog("[stderr] " + e.getMessage());
                }
            }
        });
        process.onExit().thenRun(this::markClosedFromIo);
    }

    private void dispatchLine(String line) {
        if (line.isEmpty()) {
            return;
        }
        if (line.charAt(0) != '{') {
            addLog("[stdout] " + (line.length() > 300 ? line.substring(0, 300) : line));
            return;
        }
        JsonObject message;
        try {
            JsonElement parsed = JsonParser.parseString(line);
            if (!parsed.isJsonObject()) {
                addLog("[stdout] non-object JSON line");
                return;
            }
            message = parsed.getAsJsonObject();
        } catch (RuntimeException e) {
            addLog("[stdout] " + (line.length() > 300 ? line.substring(0, 300) : line));
            return;
        }

        String method = stringOf(message.get("method"));
        if (!method.isEmpty()) {
            if ("desktopService/transport".equals(method)) {
                JsonObject params = message.get("params") instanceof JsonObject p ? p : null;
                JsonObject frame = params != null && params.get("frame") instanceof JsonObject f ? f : null;
                if (frame != null) {
                    String id = stringOf(frame.get("id"));
                    ArrayBlockingQueue<JsonObject> queue = streamQueues.get(id);
                    if (queue != null) {
                        queue.offer(frame);
                    }
                }
                return;
            }
            if (message.has("id") && message.get("id") != null && !message.get("id").isJsonNull()) {
                JsonObject reply = new JsonObject();
                reply.add("id", message.get("id"));
                JsonObject error = new JsonObject();
                error.addProperty("code", -32601);
                error.addProperty("message", "Method not supported by panel client: " + method);
                reply.add("error", error);
                try {
                    writeJson(reply);
                } catch (IOException ignored) {
                    // Child went away while answering its request.
                }
            }
            return;
        }

        JsonElement idElement = message.get("id");
        if (idElement != null && !idElement.isJsonNull() && idElement.isJsonPrimitive()) {
            RpcCall call = pendingRpc.remove(idElement.getAsString());
            if (call != null) {
                call.future.complete(message);
            }
        }
    }

    private void handshake() throws IOException {
        JsonObject caps = new JsonObject();
        JsonObject desktopService = new JsonObject();
        desktopService.addProperty("transportProtocolVersion", 2);
        com.google.gson.JsonArray encodings = new com.google.gson.JsonArray();
        encodings.add("base64");
        desktopService.add("binaryPayloadEncodings", encodings);
        caps.add("desktopService", desktopService);

        JsonObject params = new JsonObject();
        params.addProperty("protocolVersion", 1);
        JsonObject info = new JsonObject();
        info.addProperty("name", "hdsl-web");
        info.addProperty("title", "HDSL Web MiniMax Workbench");
        info.addProperty("version", "1.0");
        params.add("clientInfo", info);
        params.add("capabilities", caps);

        JsonObject response = callRpc("initialize", params, 60_000);
        if (response.has("error")) {
            throw new IOException("initialize 被拒绝: " + response.get("error"));
        }
        writeNotification("initialized", new JsonObject());
        touch();
    }

    public JsonObject callRpc(String method, @Nullable JsonObject params, long timeoutMillis) throws IOException {
        ensureAlive();
        String id = "rpc-" + nextId.getAndIncrement();
        RpcCall call = new RpcCall();
        pendingRpc.put(id, call);
        JsonObject message = new JsonObject();
        message.addProperty("jsonrpc", "2.0");
        message.addProperty("id", id);
        message.addProperty("method", method);
        if (params != null) {
            message.add("params", params);
        }
        try {
            writeJson(message);
        } catch (IOException e) {
            pendingRpc.remove(id);
            throw e;
        }
        touch();
        try {
            JsonObject response = call.future.get(timeoutMillis, TimeUnit.MILLISECONDS);
            touch();
            return response;
        } catch (TimeoutException e) {
            pendingRpc.remove(id);
            throw new IOException("MiniMax 控制接口超时：" + method, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pendingRpc.remove(id);
            throw new IOException("调用 MiniMax 控制接口被中断：" + method, e);
        } catch (ExecutionException e) {
            pendingRpc.remove(id);
            throw new IOException("MiniMax 运行时连接已断开：" + method, e.getCause());
        }
    }

    public HttpExchange openRequest(String method, String rawPathAndQuery,
                                    Map<String, String> headers, @Nullable byte[] body) throws IOException {
        ensureAlive();
        String id = "http-" + nextId.getAndIncrement();
        ArrayBlockingQueue<JsonObject> queue = new ArrayBlockingQueue<>(STREAM_WINDOW + 8);
        streamQueues.put(id, queue);

        JsonObject frame = new JsonObject();
        frame.addProperty("type", "request");
        frame.addProperty("id", id);
        frame.addProperty("method", method);
        frame.addProperty("url", "http://local-runtime" + rawPathAndQuery);
        JsonObject headerObj = new JsonObject();
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getValue() != null && !e.getKey().equalsIgnoreCase("host")
                    && !e.getKey().equalsIgnoreCase("content-length")
                    && !e.getKey().equalsIgnoreCase("connection")) {
                headerObj.addProperty(e.getKey(), e.getValue());
            }
        }
        frame.add("headers", headerObj);
        frame.addProperty("streamWindow", STREAM_WINDOW);
        if (body != null && body.length > 0) {
            JsonObject encoded = new JsonObject();
            encoded.addProperty("encoding", "base64");
            encoded.addProperty("data", Base64.getEncoder().encodeToString(body));
            frame.add("body", encoded);
        }

        HttpExchange exchange = new HttpExchange(id);
        try {
            sendFrame(frame);
            touch();
            return exchange;
        } catch (IOException e) {
            streamQueues.remove(id);
            throw e;
        }
    }

    private void removeStream(String id) {
        streamQueues.remove(id);
    }

    private void sendCredit(String id, int credits) {
        JsonObject credit = new JsonObject();
        credit.addProperty("type", "stream-credit");
        credit.addProperty("id", id);
        credit.addProperty("credits", credits);
        try {
            sendFrame(credit);
        } catch (IOException ignored) {
            // Process gone; stream consumer will see EOF immediately after.
        }
    }

    private void sendFrame(JsonObject frame) throws IOException {
        writeNotification("desktopService/transport", frameWrapper(frame));
    }

    private static JsonObject frameWrapper(JsonObject frame) {
        JsonObject params = new JsonObject();
        params.add("frame", frame);
        return params;
    }

    private void writeNotification(String method, @Nullable JsonObject params) throws IOException {
        JsonObject message = new JsonObject();
        message.addProperty("jsonrpc", "2.0");
        message.addProperty("method", method);
        if (params != null) {
            message.add("params", params);
        }
        writeJson(message);
    }

    private void writeJson(JsonObject message) throws IOException {
        String line = message.toString();
        synchronized (writeLock) {
            if (closed || !process.isAlive()) {
                throw new IOException("MiniMax 运行时进程已退出");
            }
            stdinWriter.write(line);
            stdinWriter.write("\n");
            stdinWriter.flush();
        }
    }

    public void touch() {
        lastActivityMs = System.currentTimeMillis();
    }

    public long lastActivityMs() {
        return lastActivityMs;
    }

    public int activeStreamCount() {
        return streamQueues.size();
    }

    public String region() {
        return region;
    }

    public long pid() {
        return process.pid();
    }

    public long startedAtMs() {
        return startedAtMs;
    }

    public boolean isRunning() {
        return !closed && process.isAlive();
    }

    public List<String> logTail(int max) {
        int n = Math.max(1, Math.min(max, MAX_STDERR_LINES));
        synchronized (logLines) {
            int from = Math.max(0, logLines.size() - n);
            return List.copyOf(logLines.subList(from, logLines.size()));
        }
    }

    private void addLog(String line) {
        String trimmed = line.length() > 1000 ? line.substring(0, 1000) : line;
        synchronized (logLines) {
            logLines.add(trimmed);
            if (logLines.size() > MAX_STDERR_LINES) {
                logLines.remove(0);
            }
        }
    }

    private String logSummarySuffix() {
        List<String> tail = logTail(8);
        if (tail.isEmpty()) {
            return "";
        }
        return "\n最近日志：\n" + String.join("\n", tail);
    }

    private void ensureAlive() throws IOException {
        if (closed || !process.isAlive()) {
            throw new IOException("MiniMax 运行时已停止");
        }
    }

    private void markClosedFromIo() {
        closed = true;
        for (RpcCall call : pendingRpc.values()) {
            call.future.completeExceptionally(new IOException("MiniMax 运行时进程已退出"));
        }
        pendingRpc.clear();
        for (ArrayBlockingQueue<JsonObject> queue : streamQueues.values()) {
            queue.offer(EOF_FRAME);
        }
    }

    public void close() {
        if (closed && !process.isAlive()) {
            return;
        }
        closed = true;
        try {
            stdinWriter.close();
        } catch (IOException ignored) {
            // Ignore close race.
        }
        try {
            if (process.isAlive()) {
                process.waitFor(4, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (process.isAlive()) {
            ProcessTree.terminate(process, 5);
        }
        markClosedFromIo();
        LOG.info("MiniMax app-server stopped for instance " + instanceId + " (pid " + process.pid() + ")");
    }
}
