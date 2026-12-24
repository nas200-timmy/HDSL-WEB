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
import java.util.logging.Logger;

/// An OpenAI Chat Completions client (`/v1/chat/completions`), covering
/// DeepSeek, Kimi, Qwen, OpenAI and the vast majority of compatible gateways.
///
/// Streaming tool calls arrive as fragments: the first delta carries the call
/// id and name, later deltas carry pieces of the JSON argument string keyed by
/// the call's `index`. They are reassembled here before `onToolCall` fires, so
/// the loop only ever sees complete calls. Text that is actually a DSML tool
/// call block is held back during streaming and converted into calls at the
/// end instead of leaking into the visible reply.
@NotNullByDefault
public final class OpenAiClient implements ModelClient {

    private static final Logger LOG = Logger.getLogger(OpenAiClient.class.getName());
    /// Thinking-field signatures already logged once (see streamChat).
    private static final Set<String> LOGGED_THINKING_SIGNATURES = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final Gson GSON = new Gson();
    private final CancellableHttpStream transport;
    private final Duration readTimeout;

    public OpenAiClient() {
        this(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .build(), Duration.ofMinutes(3));
    }

    OpenAiClient(HttpClient http, Duration readTimeout) {
        this.transport = new CancellableHttpStream(http);
        this.readTimeout = readTimeout;
    }

    @Override
    public void cancelCurrent() {
        transport.cancelCurrent();
    }

    @Override
    public void streamChat(ModelConnection connection, List<Message> messages,
                           List<Tool> tools, StreamHandler handler)
            throws IOException, InterruptedException {
        JsonObject body = new JsonObject();
        body.addProperty("model", connection.model());
        body.addProperty("stream", true);
        // Streaming usage is opt-in on the OpenAI API: without it the final
        // usage chunk is omitted and the context meter has no provider number
        // to show (the panel chat already sends this).
        JsonObject streamOptions = new JsonObject();
        streamOptions.addProperty("include_usage", true);
        body.add("stream_options", streamOptions);
        body.add("messages", toMessagesJson(messages, supportsReasoningEcho(connection)));
        if (tools != null && !tools.isEmpty()) {
            body.add("tools", toToolsJson(tools));
            // Do NOT send tool_choice:"auto" unconditionally: several OpenAI-compatible
            // gateways (e.g. Alibaba Bailian's stepfun models) reject or mishandle it,
            // and "auto" is the documented default when omitted.
        }
        // The thinking level picked in the model picker (same vendor rules as
        // the panel chat: reasoning_effort / thinking.type / enable_thinking).
        ReasoningParams.applyOpenAi(body, connection.base(), connection.model(),
                connection.reasoningLevel(), connection.reasoningMode());

        // Debug: log the thinking fields once per (model, endpoint, level) so a
        // relay that silently drops them can be diagnosed from the panel log
        // without flooding it on every request.
        if (body.has("enable_thinking") || body.has("thinking_budget") || body.has("reasoning_effort")) {
            String signature = connection.model() + " @ " + connection.base() + " level="
                    + connection.reasoningLevel() + " -> enable_thinking="
                    + (body.has("enable_thinking") ? body.get("enable_thinking") : "absent")
                    + ", thinking_budget=" + (body.has("thinking_budget") ? body.get("thinking_budget") : "absent")
                    + ", reasoning_effort=" + (body.has("reasoning_effort") ? body.get("reasoning_effort") : "absent");
            if (LOGGED_THINKING_SIGNATURES.add(signature)) {
                LOG.info("OpenAI request thinking fields: " + signature);
            }
        }

        HttpRequest firstReq = buildRequest(connection, body);

        HttpRequest first = firstReq;
        try {
            transport.execute(first, (response, responseBody) -> {
                if (response.statusCode() / 100 != 2) {
                    String detail = readBody(responseBody);
                    throw new ModelHttpException(response.statusCode(), abbreviate(detail),
                            ModelHttpException.parseRetryAfter(
                                    response.headers().firstValue("Retry-After").orElse(null)));
                }
                StreamOutcome outcome = streamBody(responseBody, tools, UntrustedContent.sanitizing(handler));
                // Some gateways (StepFun behind Bailian) stream content only and omit
                // tool_calls even when the model intended a tool. Recover once via a
                // non-streaming request and synthesize only the missing tool calls.
                if (outcome.missingToolCalls && tools != null && !tools.isEmpty()) {
                    tryNonStreamingToolRecovery(body, first, handler);
                }
            });
        } catch (ModelHttpException e) {
            // Older gateways reject stream_options.include_usage; retry once without it.
            if (e.statusCode() == 400 && body.has("stream_options")) {
                body.remove("stream_options");
                HttpRequest retryReq = buildRequest(connection, body);
                transport.execute(retryReq, (response, responseBody) -> {
                    if (response.statusCode() / 100 != 2) {
                        String detail = readBody(responseBody);
                        throw new ModelHttpException(response.statusCode(), abbreviate(detail),
                                ModelHttpException.parseRetryAfter(
                                        response.headers().firstValue("Retry-After").orElse(null)));
                    }
                    streamBody(responseBody, tools, UntrustedContent.sanitizing(handler));
                });
                return;
            }
            throw e;
        }
    }

    private HttpRequest buildRequest(ModelConnection connection, JsonObject body) {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(chatCompletionsUrl(connection.base())))
                .timeout(readTimeout)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)));
        if (connection.hasKey()) {
            b.header("Authorization", "Bearer " + connection.apiKey());
        }
        return b.build();
    }

    private record StreamOutcome(boolean missingToolCalls) {
    }

    private StreamOutcome streamBody(InputStream in, List<Tool> tools, StreamHandler handler) throws IOException {
        Map<Integer, StringBuilder> argBuffers = new HashMap<>();
        Map<Integer, String> callIds = new HashMap<>();
        Map<Integer, String> callNames = new HashMap<>();
        Set<String> declaredNames = new LinkedHashSet<>();
        if (tools != null) {
            for (Tool tool : tools) declaredNames.add(tool.name());
        }
        Long[] usage = new Long[2];
        StringBuilder held = new StringBuilder();
        final String[] finishReason = {null};

        SseReader.read(in, event -> {
            String data = event.data();
            if (data == null || data.isBlank() || "[DONE]".equals(data.trim())) {
                return;
            }
            JsonObject root;
            try {
                root = com.google.gson.JsonParser.parseString(data).getAsJsonObject();
            } catch (RuntimeException e) {
                return;
            }
            if (root.has("usage") && root.get("usage").isJsonObject()) {
                JsonObject usageObj = root.getAsJsonObject("usage");
                Long in2 = promptTokens(usageObj);
                Long out2 = longOrNull(usageObj, "completion_tokens");
                if (out2 == null) {
                    out2 = longOrNull(usageObj, "output_tokens");
                }
                if (in2 != null) {
                    usage[0] = in2;
                }
                if (out2 != null) {
                    usage[1] = out2;
                }
                if (usageObj.has("completion_tokens_details")
                        && usageObj.get("completion_tokens_details").isJsonObject()) {
                    Long rt = longOrNull(usageObj.getAsJsonObject("completion_tokens_details"),
                            "reasoning_tokens");
                    if (rt != null) {
                        handler.onThinkingUsage(rt);
                    }
                }
            }
            JsonArray choices = root.has("choices") && root.get("choices").isJsonArray()
                    ? root.getAsJsonArray("choices") : null;
            if (choices == null || choices.isEmpty()) {
                return;
            }
            JsonObject choice = choices.get(0).getAsJsonObject();
            if (choice.has("finish_reason") && choice.get("finish_reason").isJsonPrimitive()) {
                finishReason[0] = choice.get("finish_reason").getAsString();
            }
            JsonObject delta = choice.has("delta") && choice.get("delta").isJsonObject()
                    ? choice.getAsJsonObject("delta") : null;
            if (delta == null) {
                return;
            }
            if (delta.has("reasoning_content") && delta.get("reasoning_content").isJsonPrimitive()) {
                handler.onThinkingDelta(delta.get("reasoning_content").getAsString());
            } else if (delta.has("reasoning") && delta.get("reasoning").isJsonPrimitive()) {
                handler.onThinkingDelta(delta.get("reasoning").getAsString());
            }
            if (delta.has("content") && delta.get("content").isJsonPrimitive()) {
                held.append(delta.get("content").getAsString());
                int safe = PseudoSearchCalls.safeEmitLength(held);
                if (safe > 0) {
                    String emit = held.substring(0, safe);
                    held.delete(0, safe);
                    handler.onTextDelta(emit);
                }
            }
            if (delta.has("tool_calls") && delta.get("tool_calls").isJsonArray()) {
                for (JsonElement el : delta.getAsJsonArray("tool_calls")) {
                    JsonObject tc = el.getAsJsonObject();
                    int index = tc.has("index") ? tc.get("index").getAsInt() : 0;
                    if (tc.has("id") && tc.get("id").isJsonPrimitive()
                            && !tc.get("id").getAsString().isBlank()) {
                        callIds.put(index, tc.get("id").getAsString());
                    }
                    JsonObject fn = tc.has("function") && tc.get("function").isJsonObject()
                            ? tc.getAsJsonObject("function") : null;
                    if (fn != null) {
                        if (fn.has("name") && fn.get("name").isJsonPrimitive()) {
                            String name = fn.get("name").getAsString();
                            if (!name.isBlank() && !callNames.containsKey(index)) {
                                handler.onToolPrepare(name);
                            }
                            callNames.put(index, name);
                        }
                        if (fn.has("arguments") && fn.get("arguments").isJsonPrimitive()) {
                            argBuffers.computeIfAbsent(index, k -> new StringBuilder())
                                    .append(fn.get("arguments").getAsString());
                        }
                    }
                }
            }
        });

        List<ToolCall> calls = new ArrayList<>();
        TreeSet<Integer> indices = new TreeSet<>();
        indices.addAll(callIds.keySet());
        indices.addAll(callNames.keySet());
        indices.addAll(argBuffers.keySet());
        for (int index : indices) {
            String name = callNames.get(index);
            if (name == null || name.isBlank()) {
                continue;
            }
            String id = callIds.get(index);
            if (id == null || id.isBlank()) {
                id = "call_" + UUID.randomUUID();
            }
            StringBuilder args = argBuffers.get(index);
            String arguments = args == null || args.length() == 0 ? "{}" : args.toString();
            calls.add(new ToolCall(id, name, arguments));
        }

        // Flush the held tail. Only parse pseudo tool calls when there are no
        // native calls and the markup names a tool actually declared for this
        // request; anything that is not a call is emitted as plain text so no
        // part of the answer is ever dropped.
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
        boolean expectsTools = "tool_calls".equalsIgnoreCase(String.valueOf(finishReason[0]))
                || "tool_use".equalsIgnoreCase(String.valueOf(finishReason[0]));
        return new StreamOutcome(calls.isEmpty() && expectsTools);
    }

    private void tryNonStreamingToolRecovery(JsonObject requestBody, HttpRequest template,
                                             StreamHandler handler) {
        // Recovery needs a fresh HTTP request with stream=false; reuse URI/headers from template.
        try {
            JsonObject body = GSON.fromJson(requestBody, JsonObject.class);
            body.addProperty("stream", false);
            body.remove("stream_options");
            HttpRequest.Builder b = HttpRequest.newBuilder()
                    .uri(template.uri())
                    .timeout(Duration.ofMinutes(2))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)));
            String auth = template.headers().firstValue("Authorization").orElse(null);
            if (auth != null) b.header("Authorization", auth);
            HttpClient plain = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
            HttpResponse<String> resp = plain.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) return;
            JsonObject root = GSON.fromJson(resp.body(), JsonObject.class);
            if (!root.has("choices") || root.getAsJsonArray("choices").isEmpty()) return;
            JsonObject msg = root.getAsJsonArray("choices").get(0).getAsJsonObject().getAsJsonObject("message");
            if (msg == null || !msg.has("tool_calls") || !msg.get("tool_calls").isJsonArray()) return;
            LOG.info("Recovered missing tool calls via non-streaming fallback");
            for (JsonElement el : msg.getAsJsonArray("tool_calls")) {
                JsonObject tc = el.getAsJsonObject();
                JsonObject fn = tc.has("function") && tc.get("function").isJsonObject()
                        ? tc.getAsJsonObject("function") : null;
                if (fn == null || !fn.has("name")) continue;
                String id = tc.has("id") && tc.get("id").isJsonPrimitive()
                        ? tc.get("id").getAsString() : "call_recovery_" + UUID.randomUUID();
                String args = fn.has("arguments") && fn.get("arguments").isJsonPrimitive()
                        ? fn.get("arguments").getAsString() : "{}";
                handler.onToolCall(new ToolCall(id, fn.get("name").getAsString(), args));
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            LOG.warning("Non-streaming tool-call recovery failed: " + e.getMessage());
        }
    }

    /// Joins a base URL with the Chat Completions path, tolerating both
    /// `https://host` and `https://host/v1` style endpoints.
    static String chatCompletionsUrl(String base) {
        String clean = base;
        while (clean.endsWith("/")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        try {
            String path = URI.create(clean).getPath();
            if (path == null || path.isEmpty() || path.equals("/")) {
                return clean + "/v1/chat/completions";
            }
        } catch (RuntimeException ignored) {
        }
        return clean + "/chat/completions";
    }

    /// Only echo `reasoning_content` on gateways/models documented to require or
    /// benefit from it (DeepSeek reasoner tool loops, Alibaba Bailian StepFun).
    static boolean supportsReasoningEcho(ModelConnection connection) {
        String m = connection.model() == null ? "" : connection.model().toLowerCase(java.util.Locale.ROOT);
        String base = connection.base() == null ? "" : connection.base().toLowerCase(java.util.Locale.ROOT);
        return m.startsWith("deepseek") || m.contains("stepfun") || m.startsWith("step-")
                || m.contains("/step-") || base.contains("stepfun");
    }

    static JsonArray toMessagesJson(List<Message> messages, boolean echoReasoning) {
        JsonArray out = new JsonArray();
        for (Message m : messages) {
            JsonObject o = new JsonObject();
            switch (m.role()) {
                case SYSTEM -> o.addProperty("role", "system");
                case USER -> o.addProperty("role", "user");
                case ASSISTANT -> o.addProperty("role", "assistant");
                case TOOL -> o.addProperty("role", "tool");
            }
            if (m.role() == Message.Role.TOOL) {
                o.addProperty("tool_call_id", m.toolCallId());
                o.addProperty("content", m.content());
            } else if (m.role() == Message.Role.USER && m.images() != null && !m.images().isEmpty()) {
                JsonArray parts = new JsonArray();
                String text = m.textWithAttachments();
                if (!text.isEmpty()) {
                    JsonObject textPart = new JsonObject();
                    textPart.addProperty("type", "text");
                    textPart.addProperty("text", text);
                    parts.add(textPart);
                }
                for (String img : m.images()) {
                    JsonObject part = new JsonObject();
                    part.addProperty("type", "image_url");
                    JsonObject url = new JsonObject();
                    url.addProperty("url", img);
                    part.add("image_url", url);
                    parts.add(part);
                }
                o.add("content", parts);
            } else {
                o.addProperty("content", m.role() == Message.Role.USER
                        ? m.textWithAttachments() : m.content());
                if (m.role() == Message.Role.ASSISTANT && echoReasoning
                        && m.thinking() != null && !m.thinking().isBlank()) {
                    o.addProperty("reasoning_content", m.thinking());
                }
                if (m.role() == Message.Role.ASSISTANT && !m.calls().isEmpty()) {
                    JsonArray calls = new JsonArray();
                    for (ToolCall c : m.calls()) {
                        JsonObject call = new JsonObject();
                        call.addProperty("id", c.id());
                        call.addProperty("type", "function");
                        JsonObject fn = new JsonObject();
                        fn.addProperty("name", c.name());
                        fn.addProperty("arguments", c.argumentsJson());
                        call.add("function", fn);
                        calls.add(call);
                    }
                    o.add("tool_calls", calls);
                }
            }
            out.add(o);
        }
        return out;
    }

    private static JsonArray toToolsJson(List<Tool> tools) {
        JsonArray out = new JsonArray();
        for (Tool tool : tools) {
            JsonObject t = new JsonObject();
            t.addProperty("type", "function");
            JsonObject fn = new JsonObject();
            fn.addProperty("name", tool.name());
            fn.addProperty("description", tool.description());
            fn.add("parameters", tool.parametersSchema());
            t.add("function", fn);
            out.add(t);
        }
        return out;
    }

    private static @Nullable Long longOrNull(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive()
                ? o.get(key).getAsLong() : null;
    }

    /// Prompt-side tokens of one usage object. The OpenAI shape's
    /// `prompt_tokens` already includes cached input (the `cached_tokens`
    /// detail is a subset and must not be added again). Gateways that speak an
    /// Anthropic-shaped usage under the OpenAI route report `input_tokens`
    /// without the cached prefix, so the Anthropic-style cache fields are
    /// added only when `prompt_tokens` is absent.
    static @Nullable Long promptTokens(JsonObject usage) {
        Long prompt = longOrNull(usage, "prompt_tokens");
        if (prompt != null && prompt > 0) {
            return prompt;
        }
        Long input = longOrNull(usage, "input_tokens");
        Long cacheRead = longOrNull(usage, "cache_read_input_tokens");
        Long cacheWrite = longOrNull(usage, "cache_creation_input_tokens");
        if (input == null && cacheRead == null && cacheWrite == null) {
            return prompt;
        }
        return (input == null ? 0 : input)
                + (cacheRead == null ? 0 : cacheRead)
                + (cacheWrite == null ? 0 : cacheWrite);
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
