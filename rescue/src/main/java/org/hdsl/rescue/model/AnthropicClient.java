/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.model;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.hdsl.rescue.core.Message;
import org.hdsl.rescue.core.ModelClient;
import org.hdsl.rescue.core.ModelConnection;
import org.hdsl.rescue.core.StreamHandler;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolCall;
import org.hdsl.rescue.core.UntrustedContent;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/// An Anthropic Messages client (`/v1/messages`).
///
/// Streaming tool calls arrive as `content_block_start` (a `tool_use` block
/// carrying the id and name) followed by `input_json_delta` events carrying
/// fragments of the argument JSON. The fragments are reassembled per content
/// block index before `onToolCall` fires.
@NotNullByDefault
public final class AnthropicClient implements ModelClient {

    private static final Gson GSON = new Gson();
    private static final String API_VERSION = "2023-06-01";

    private final HttpClient http;
    private final Duration readTimeout;

    public AnthropicClient() {
        this(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .build(), Duration.ofMinutes(3));
    }

    AnthropicClient(HttpClient http, Duration readTimeout) {
        this.http = http;
        this.readTimeout = readTimeout;
    }

    @Override
    public void streamChat(ModelConnection connection, List<Message> messages,
                           List<Tool> tools, StreamHandler handler)
            throws IOException, InterruptedException {
        JsonObject body = new JsonObject();
        body.addProperty("model", connection.model());
        body.addProperty("stream", true);
        // Thinking level: extended thinking on Claude 3.7/4/5 raises max_tokens
        // above the budget (mirrors the panel chat's Anthropic protocol).
        int maxTokens = ReasoningParams.applyAnthropic(body, 8192, connection.model(),
                connection.reasoningLevel(), connection.reasoningMode());
        body.addProperty("max_tokens", maxTokens);

        StringBuilder system = new StringBuilder();
        JsonArray messageArray = new JsonArray();
        for (Message m : messages) {
            if (m.role() == Message.Role.SYSTEM) {
                if (system.length() > 0) {
                    system.append('\n');
                }
                system.append(m.content());
                continue;
            }
            if (m.role() == Message.Role.TOOL && messageArray.size() > 0
                    && lastIsToolResult(messageArray)) {
                // Consecutive tool results belong in the same user message so the
                // roles alternate; strict gateways reject separate user turns.
                JsonObject last = messageArray.get(messageArray.size() - 1).getAsJsonObject();
                JsonArray content = last.getAsJsonArray("content");
                content.add(toolResultBlock(m));
                continue;
            }
            messageArray.add(toMessageJson(m));
        }
        if (system.length() > 0) {
            body.addProperty("system", system.toString());
        }
        body.add("messages", messageArray);
        if (tools != null && !tools.isEmpty()) {
            body.add("tools", toToolsJson(tools));
        }

        HttpRequest.Builder request = HttpRequest.newBuilder()
                .uri(URI.create(messagesUrl(connection.base())))
                .timeout(readTimeout)
                .header("Content-Type", "application/json")
                .header("anthropic-version", API_VERSION)
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)));
        if (connection.hasKey()) {
            request.header("x-api-key", connection.apiKey());
        }

        HttpResponse<InputStream> response = http.send(request.build(),
                HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() / 100 != 2) {
            String detail = readBody(response.body());
            // A typed failure carries the status and `Retry-After`: Anthropic
            // uses 429 + `retry-after` for both rate limits and overload.
            throw new ModelHttpException(response.statusCode(), abbreviate(detail),
                    ModelHttpException.parseRetryAfter(
                            response.headers().firstValue("Retry-After").orElse(null)));
        }

        // Every emitted text/thinking delta is sanitized (control characters,
        // bidi overrides, zero-width, lone surrogates removed) so nothing
        // read from a web page can garble the transcript or the terminal.
        streamBody(response.body(), tools, UntrustedContent.sanitizing(handler));
    }

    private static boolean lastIsToolResult(JsonArray messageArray) {
        JsonObject last = messageArray.get(messageArray.size() - 1).getAsJsonObject();
        JsonElement content = last.get("content");
        if (content == null || !content.isJsonArray() || content.getAsJsonArray().isEmpty()) {
            return false;
        }
        JsonElement first = content.getAsJsonArray().get(0);
        return first.isJsonObject()
                && first.getAsJsonObject().has("type")
                && "tool_result".equals(first.getAsJsonObject().get("type").getAsString());
    }

    private void streamBody(InputStream in, List<Tool> tools, StreamHandler handler) throws IOException {
        Map<Integer, String> blockIds = new HashMap<>();
        Map<Integer, String> blockNames = new HashMap<>();
        Map<Integer, StringBuilder> blockJson = new HashMap<>();
        Map<Integer, Boolean> blockIsTool = new HashMap<>();
        Set<String> declaredNames = new LinkedHashSet<>();
        if (tools != null) {
            for (Tool tool : tools) declaredNames.add(tool.name());
        }
        Long[] usage = new Long[2];
        StringBuilder held = new StringBuilder();

        SseReader.read(in, event -> {
            String data = event.data();
            if (data == null || data.isBlank()) {
                return;
            }
            JsonObject root;
            try {
                root = JsonParser.parseString(data).getAsJsonObject();
            } catch (RuntimeException e) {
                return;
            }
            String type = root.has("type") ? root.get("type").getAsString() : "";
            switch (type) {
                case "content_block_start" -> {
                    int index = root.get("index").getAsInt();
                    JsonObject block = root.getAsJsonObject("content_block");
                    String blockType = block.has("type") ? block.get("type").getAsString() : "";
                    if ("tool_use".equals(blockType)) {
                        blockIsTool.put(index, true);
                        String id = block.has("id") && block.get("id").isJsonPrimitive()
                                ? block.get("id").getAsString() : "";
                        blockIds.put(index, id);
                        String name = block.has("name") && block.get("name").isJsonPrimitive()
                                ? block.get("name").getAsString() : "";
                        blockNames.put(index, name);
                        blockJson.put(index, new StringBuilder());
                        if (!name.isBlank()) {
                            handler.onToolPrepare(name);
                        }
                    }
                }
                case "content_block_delta" -> {
                    int index = root.get("index").getAsInt();
                    JsonObject delta = root.getAsJsonObject("delta");
                    String deltaType = delta.has("type") ? delta.get("type").getAsString() : "";
                    if ("text_delta".equals(deltaType)) {
                        held.append(delta.get("text").getAsString());
                        int safe = PseudoSearchCalls.safeEmitLength(held);
                        if (safe > 0) {
                            String emit = held.substring(0, safe);
                            held.delete(0, safe);
                            handler.onTextDelta(emit);
                        }
                    } else if ("thinking_delta".equals(deltaType)) {
                        if (delta.has("thinking") && delta.get("thinking").isJsonPrimitive()) {
                            handler.onThinkingDelta(delta.get("thinking").getAsString());
                        }
                    } else if ("input_json_delta".equals(deltaType)) {
                        StringBuilder buf = blockJson.get(index);
                        if (buf != null && delta.has("partial_json")) {
                            buf.append(delta.get("partial_json").getAsString());
                        }
                    }
                }
                case "message_delta" -> {
                    if (root.has("usage") && root.get("usage").isJsonObject()) {
                        JsonObject u = root.getAsJsonObject("usage");
                        Long out = longOrNull(u, "output_tokens");
                        if (out != null) {
                            usage[1] = out;
                        }
                        // Some gateways repeat the prompt side in message_delta;
                        // take it only when it names a non-zero count.
                        Long promptAgain = promptTokens(u);
                        if (promptAgain != null && promptAgain > 0) {
                            usage[0] = promptAgain;
                        }
                        // MiniMax's Anthropic-compatible route reports the
                        // thinking tokens separately; health observation uses
                        // it when no thinking_delta ever arrived.
                        if (u.has("output_tokens_details")
                                && u.get("output_tokens_details").isJsonObject()) {
                            Long tt = longOrNull(u.getAsJsonObject("output_tokens_details"),
                                    "thinking_tokens");
                            if (tt != null) {
                                handler.onThinkingUsage(tt);
                            }
                        }
                    }
                }
                case "message_start" -> {
                    JsonObject msg = root.getAsJsonObject("message");
                    if (msg != null && msg.has("usage") && msg.get("usage").isJsonObject()) {
                        JsonObject u = msg.getAsJsonObject("usage");
                        Long input = promptTokens(u);
                        if (input != null) {
                            usage[0] = input;
                        }
                        Long out = longOrNull(u, "output_tokens");
                        if (out != null) {
                            usage[1] = out;
                        }
                    }
                }
                default -> {
                }
            }
        });

        List<ToolCall> calls = new ArrayList<>();
        TreeSet<Integer> indices = new TreeSet<>(blockNames.keySet());
        for (int index : indices) {
            if (Boolean.TRUE.equals(blockIsTool.get(index))) {
                String name = blockNames.get(index);
                if (name == null || name.isBlank()) {
                    continue;
                }
                String id = blockIds.get(index);
                if (id == null || id.isBlank()) {
                    id = "toolu_" + UUID.randomUUID();
                }
                StringBuilder json = blockJson.get(index);
                calls.add(new ToolCall(id, name,
                        json == null || json.length() == 0 ? "{}" : json.toString()));
            }
        }
        if (held.length() > 0) {
            String tail = held.toString();
            List<DsmlToolCalls.Call> recovered = calls.isEmpty() && !declaredNames.isEmpty()
                    ? DsmlToolCalls.parse(tail, declaredNames) : List.of();
            if (recovered.isEmpty()) {
                List<DsmlToolCalls.Call> searchCalls = calls.isEmpty() && !declaredNames.isEmpty()
                        ? PseudoSearchCalls.parse(tail, declaredNames) : List.of();
                if (searchCalls.isEmpty()) {
                    handler.onTextDelta(tail);
                } else {
                    String before = PseudoSearchCalls.strip(tail, declaredNames);
                    if (!before.isEmpty()) {
                        handler.onTextDelta(before);
                    }
                    for (DsmlToolCalls.Call call : searchCalls) {
                        calls.add(new ToolCall("call_search_" + calls.size(),
                                call.name(), call.argumentsJson()));
                    }
                }
            } else {
                String before = DsmlToolCalls.strip(tail, declaredNames);
                if (!before.isEmpty()) {
                    handler.onTextDelta(before);
                }
                for (DsmlToolCalls.Call call : recovered) {
                    calls.add(new ToolCall("call_dsml_" + calls.size(),
                            call.name(), call.argumentsJson()));
                }
            }
        }
        for (ToolCall call : calls) {
            handler.onToolCall(call);
        }
        handler.onDone(usage[0], usage[1]);
    }

    /// Joins a base URL with the Messages path. `https://api.anthropic.com`
    /// needs `/v1/messages`; endpoints that already carry a version segment
    /// (`.../v1`, `.../v4`) only need `/messages`.
    static String messagesUrl(String base) {
        String clean = base;
        while (clean.endsWith("/")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        try {
            String path = URI.create(clean).getPath();
            if (path != null && path.matches(".*/v\\d+$")) {
                return clean + "/messages";
            }
        } catch (RuntimeException ignored) {
        }
        return clean + "/v1/messages";
    }

    private static JsonObject toolResultBlock(Message m) {
        JsonObject result = new JsonObject();
        result.addProperty("type", "tool_result");
        result.addProperty("tool_use_id", m.toolCallId());
        result.addProperty("content", m.content());
        if (m.isError()) {
            result.addProperty("is_error", true);
        }
        return result;
    }

    private static JsonObject toMessageJson(Message m) {
        JsonObject o = new JsonObject();
        switch (m.role()) {
            case USER -> {
                o.addProperty("role", "user");
                if (m.images() != null && !m.images().isEmpty()) {
                    JsonArray content = new JsonArray();
                    String text = m.textWithAttachments();
                    if (!text.isEmpty()) {
                        JsonObject textPart = new JsonObject();
                        textPart.addProperty("type", "text");
                        textPart.addProperty("text", text);
                        content.add(textPart);
                    }
                    for (String img : m.images()) {
                        String mediaType = "image/png";
                        String data = img;
                        int comma = img.indexOf(',');
                        if (img.startsWith("data:") && comma > 0) {
                            String head = img.substring(5, comma);
                            int semi = head.indexOf(';');
                            if (semi > 0) mediaType = head.substring(0, semi);
                            data = img.substring(comma + 1);
                        }
                        JsonObject block = new JsonObject();
                        block.addProperty("type", "image");
                        JsonObject source = new JsonObject();
                        source.addProperty("type", "base64");
                        source.addProperty("media_type", mediaType);
                        source.addProperty("data", data);
                        block.add("source", source);
                        content.add(block);
                    }
                    o.add("content", content);
                } else {
                    o.addProperty("content", m.textWithAttachments());
                }
            }
            case ASSISTANT -> {
                o.addProperty("role", "assistant");
                if (!m.calls().isEmpty()) {
                    JsonArray content = new JsonArray();
                    if (m.content() != null && !m.content().isEmpty()) {
                        JsonObject text = new JsonObject();
                        text.addProperty("type", "text");
                        text.addProperty("text", m.content());
                        content.add(text);
                    }
                    for (ToolCall c : m.calls()) {
                        JsonObject toolUse = new JsonObject();
                        toolUse.addProperty("type", "tool_use");
                        toolUse.addProperty("id", c.id());
                        toolUse.addProperty("name", c.name());
                        JsonElement input;
                        try {
                            input = JsonParser.parseString(
                                    c.argumentsJson() == null || c.argumentsJson().isBlank()
                                            ? "{}" : c.argumentsJson());
                        } catch (RuntimeException e) {
                            input = new JsonObject();
                        }
                        toolUse.add("input", input);
                        content.add(toolUse);
                    }
                    o.add("content", content);
                } else {
                    o.addProperty("content", m.content());
                }
            }
            case TOOL -> {
                // Anthropic wraps tool results in a user message.
                o.addProperty("role", "user");
                JsonArray content = new JsonArray();
                content.add(toolResultBlock(m));
                o.add("content", content);
            }
            default -> o.addProperty("role", "user");
        }
        return o;
    }

    private static JsonArray toToolsJson(List<Tool> tools) {
        JsonArray out = new JsonArray();
        for (Tool tool : tools) {
            JsonObject t = new JsonObject();
            t.addProperty("name", tool.name());
            t.addProperty("description", tool.description());
            t.add("input_schema", tool.parametersSchema());
            out.add(t);
        }
        return out;
    }

    private static @Nullable Long longOrNull(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive()
                ? o.get(key).getAsLong() : null;
    }

    /// Prompt-side tokens of one Anthropic usage object.
    ///
    /// On the Anthropic Messages API `input_tokens` counts only the **uncached**
    /// part of the prompt: the cached prefix is reported separately as
    /// `cache_read_input_tokens` (cache hits) and `cache_creation_input_tokens`
    /// (cache writes). All three are part of what the model saw, so the context
    /// meter must add them — otherwise a long cached conversation looks a
    /// fraction of its real size and the meter never moves.
    static @Nullable Long promptTokens(JsonObject usage) {
        Long input = longOrNull(usage, "input_tokens");
        Long cacheRead = longOrNull(usage, "cache_read_input_tokens");
        Long cacheWrite = longOrNull(usage, "cache_creation_input_tokens");
        if (input == null && cacheRead == null && cacheWrite == null) {
            return null;
        }
        long total = (input == null ? 0 : input)
                + (cacheRead == null ? 0 : cacheRead)
                + (cacheWrite == null ? 0 : cacheWrite);
        return total;
    }

    private static String readBody(InputStream in) {
        try {
            return new String(in.readNBytes(4096), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        String oneLine = text.replace('\n', ' ').trim();
        return oneLine.length() > 400 ? oneLine.substring(0, 400) + "…" : oneLine;
    }
}
