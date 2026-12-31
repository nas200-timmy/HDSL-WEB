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
package org.jackhuang.hmcl.web.chat;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/// `anthropic-messages` 适配器（docs/chat.md §5/§8.3）。
@NotNullByDefault
public final class AnthropicProtocol implements ChatProtocol {

    @Override
    public String id() {
        return ChatEndpoints.ANTHROPIC_MESSAGES;
    }

    @Override
    public boolean supportsDocuments() {
        return true;
    }

    @Override
    public HttpRequest prepare(ChatEndpoints.Profile profile, ChatRequest request) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("model", request.model());
        body.addProperty("stream", true);
        int maxTokens = request.maxTokens() == null || request.maxTokens() <= 0
                ? 4096 : request.maxTokens();
        // 思考挡位：Claude 3.7/4/5 走 thinking.type=enabled + budget_tokens
        // （且 max_tokens 要大于 budget_tokens，开了 thinking 不能给 temperature）。
        // MiniMax 的 Anthropic 兼容接口是另一套：M4/M3.1-Flash 用 output_config.effort
        // （low/medium/high/xhigh/max，强制思考），M3 用 thinking.type=adaptive/disabled；
        // 对 MiniMax 不发 budget_tokens，也不发 temperature（M4 固定 1 / 0.95）。
        ChatCapabilities.ReasoningMode mode = request.reasoning();
        String dialect = mode == null ? "" : mode.dialect();
        boolean minimax = ChatCapabilities.isMinimaxModel(request.model());
        String normalized = request.reasoningLevel() == null ? ""
                : request.reasoningLevel().trim().toLowerCase(java.util.Locale.ROOT);
        boolean off = "off".equals(normalized) || "none".equals(normalized);
        boolean on = "on".equals(normalized);
        boolean canDisable = mode == null || mode.canDisable();
        boolean thinking = false;
        // 显式声明的方言（如探针测出的 thinking / adaptive-thinking 开关）优先于模型名硬编码：
        // 避免模型名包含 K3.2 就把探针测出的其他方言覆盖成 output_config。
        boolean explicitDialect = !dialect.isEmpty()
                && !ChatCapabilities.ReasoningMode.DIALECT_OUTPUT_CONFIG_EFFORT.equals(dialect)
                && !ChatCapabilities.ReasoningMode.DIALECT_NONE.equals(dialect);
        if (!explicitDialect && (ChatCapabilities.ReasoningMode.DIALECT_OUTPUT_CONFIG_EFFORT.equals(dialect)
                || org.hdsl.rescue.model.ReasoningParams.isKimiK32Flash(request.model())
                || (minimax && org.hdsl.rescue.model.ReasoningParams.isMinimaxForcedEffort(request.model())
                        && dialect.isEmpty()))) {
            // output_config.effort 方言：MiniMax M4/M3.1 强制思考（off 不发字段，effort=none 会 400）；
            // Kimi（K3.2 Flash 等，探测出 canDisable=true）off 发 effort=none 关思考。
            if (off) {
                if (canDisable) {
                    JsonObject outputConfig = new JsonObject();
                    outputConfig.addProperty("effort", "none");
                    body.add("output_config", outputConfig);
                }
            } else if (levelOn(request.reasoningLevel())) {
                JsonObject outputConfig = new JsonObject();
                outputConfig.addProperty("effort",
                        mapEffort(mode, on ? "max" : normalized));
                body.add("output_config", outputConfig);
            }
        } else if (ChatCapabilities.ReasoningMode.DIALECT_ADAPTIVE_THINKING.equals(dialect)
                || ChatCapabilities.ReasoningMode.DIALECT_THINKING.equals(dialect)) {
            // 纯开关方言：MiniMax M3 用 adaptive/disabled；Kimi K3、GLM、K2 等用 enabled/disabled。
            // 兼容旧库误存标签：非 MiniMax 的 adaptive-thinking（早期 Kimi K3 探针存错了标签名）也按 enabled/disabled 发。
            boolean adaptive = minimax;
            if (!off || canDisable) {
                JsonObject thinkingBody = new JsonObject();
                thinkingBody.addProperty("type", off ? "disabled" : (adaptive ? "adaptive" : "enabled"));
                body.add("thinking", thinkingBody);
            }
        } else if (minimax) {
            // MiniMax 未探测（dialect 为空）：M3 开关用 adaptive/disabled，不可关则不发。
            if (!off || canDisable) {
                JsonObject thinkingBody = new JsonObject();
                thinkingBody.addProperty("type", off ? "disabled" : "adaptive");
                body.add("thinking", thinkingBody);
            }
        } else {
            thinking = supportsThinking(request.model()) && levelOn(request.reasoningLevel())
                    && (mode == null || mode.usable());
            int budget = thinking ? budget(request.reasoningLevel(), mode) : 0;
            if (thinking) {
                maxTokens = Math.max(maxTokens, budget + 1_024);
                JsonObject thinkingBody = new JsonObject();
                thinkingBody.addProperty("type", "enabled");
                thinkingBody.addProperty("budget_tokens", budget);
                body.add("thinking", thinkingBody);
            }
        }
        body.addProperty("max_tokens", maxTokens);
        if (request.system() != null && !request.system().isBlank()) {
            body.addProperty("system", request.system());
        }
        boolean fixedTempKimi = org.hdsl.rescue.model.ReasoningParams.isKimiK32Flash(request.model());
        if (request.temperature() != null && !thinking && !minimax && !fixedTempKimi) {
            body.addProperty("temperature", request.temperature());
        }

        // 历史里空回复、连续同角色都可能出现（停止、错误重试、跨协议切换）。
        // 注意：Anthropic 要求 tool_result 块紧跟对应的 assistant tool_use 消息，且 id 必须配对。
        // 多条连续 tool 消息（多个并行工具结果）应合并进同一条 user 消息的 content 数组里（保留各自
        // tool_use_id），绝不能像旧逻辑那样只拼接 text 导致 toolCallId 全部丢失变成空字符串。
        List<JsonObject> messages = new ArrayList<>();
        for (ChatMessage message : request.messages()) {
            if ("assistant".equals(message.role()) && !message.hasToolCalls()
                    && (message.text() == null || message.text().isBlank())) {
                continue;
            }
            if (messages.isEmpty() && "assistant".equals(message.role())) {
                continue;
            }
            String wireRole = "tool".equals(message.role()) ? "user" : message.role();
            JsonArray blocks = content(message);
            if (!messages.isEmpty()
                    && messages.get(messages.size() - 1).get("role").getAsString().equals(wireRole)) {
                JsonArray existingBlocks = messages.get(messages.size() - 1).getAsJsonArray("content");
                for (var el : blocks) {
                    existingBlocks.add(el);
                }
            } else {
                JsonObject row = new JsonObject();
                row.addProperty("role", wireRole);
                row.add("content", blocks);
                messages.add(row);
            }
        }
        if (messages.isEmpty()) {
            JsonObject row = new JsonObject();
            row.addProperty("role", "user");
            row.add("content", content(new ChatMessage("user", "", List.of())));
            messages.add(row);
        }
        JsonArray messagesJson = new JsonArray();
        for (JsonObject row : messages) {
            messagesJson.add(row);
        }
        body.add("messages", messagesJson);
        if (request.hasTools()) {
            JsonArray tools = new JsonArray();
            for (ToolSpec spec : request.tools()) {
                JsonObject tool = new JsonObject();
                tool.addProperty("name", spec.name());
                tool.addProperty("description", spec.description());
                tool.add("input_schema", JsonParser.parseString(spec.parametersJson()));
                tools.add(tool);
            }
            body.add("tools", tools);
        }

        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(profile.chatUri().toString()))
                .timeout(Duration.ofMinutes(10))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .header("User-Agent", org.jackhuang.hmcl.Metadata.NAME + "/" + org.jackhuang.hmcl.Metadata.VERSION)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
        ChatEndpoints.applyAuth(builder, profile);
        return builder.build();
    }

    /// claude-sonnet-4-5 / claude-3-7 这类写法里版本号不在固定位置，
    /// 统一抓「claude 后面第一组数字」：>= 4 或 3.7+ 才认 extended thinking。
    private static boolean supportsThinking(String model) {
        String id = model == null ? "" : model.toLowerCase(java.util.Locale.ROOT);
        if (id.contains("thinking")) {
            return true;
        }
        Matcher matcher = Pattern.compile("claude[^0-9]*(\\d+)(?:[.-](\\d+))?").matcher(id);
        if (!matcher.find()) {
            return false;
        }
        int major = Integer.parseInt(matcher.group(1));
        int minor = matcher.group(2) == null ? 0 : Integer.parseInt(matcher.group(2));
        return major >= 4 || (major == 3 && minor >= 7);
    }

    private static boolean levelOn(@Nullable String level) {
        if (level == null || level.isBlank()) {
            return false;
        }
        String value = level.trim().toLowerCase(java.util.Locale.ROOT);
        return !"off".equals(value) && !"none".equals(value);
    }

    private static int budget(@Nullable String level, @Nullable ChatCapabilities.ReasoningMode mode) {
        String value = level == null ? "" : level.trim().toLowerCase(java.util.Locale.ROOT);
        int budget = switch (value) {
            case "low" -> 1_024;
            case "high" -> 16_384;
            case "xhigh", "max" -> 32_768;
            default -> 4_096;
        };
        if (mode != null) {
            if (mode.minBudget() > 0) {
                budget = Math.max(budget, mode.minBudget());
            }
            if (mode.maxBudget() > 0) {
                budget = Math.min(budget, mode.maxBudget());
            }
        }
        return budget;
    }

    /// Maps the picker level onto the nearest value the model declared
    /// (same ladder as OpenAiProtocol.mapEffort; tie goes higher).
    private static String mapEffort(@Nullable ChatCapabilities.ReasoningMode mode, String level) {
        if (mode == null || mode.efforts().isEmpty()) {
            return level;
        }
        java.util.List<String> ladder =
                java.util.List.of("none", "minimal", "low", "medium", "high", "xhigh", "max");
        int target = ladder.indexOf(level == null ? "" : level.trim().toLowerCase(java.util.Locale.ROOT));
        if (target < 0) {
            return mode.efforts().get(mode.efforts().size() / 2);
        }
        String best = null;
        int bestDistance = Integer.MAX_VALUE;
        int bestIndex = -1;
        for (String effort : mode.efforts()) {
            int index = ladder.indexOf(effort.trim().toLowerCase(java.util.Locale.ROOT));
            if (index < 0) {
                continue;
            }
            int distance = Math.abs(index - target);
            if (distance < bestDistance || (distance == bestDistance && index > bestIndex)) {
                best = effort;
                bestDistance = distance;
                bestIndex = index;
            }
        }
        return best != null ? best : mode.efforts().get(mode.efforts().size() / 2);
    }

    private static JsonArray content(ChatMessage message) throws IOException {
        JsonArray parts = new JsonArray();
        if ("tool".equals(message.role())) {
            JsonObject block = new JsonObject();
            block.addProperty("type", "tool_result");
            block.addProperty("tool_use_id",
                    message.toolCallId() == null ? "" : message.toolCallId());
            block.addProperty("content", message.text() == null ? "" : message.text());
            parts.add(block);
            return parts;
        }
        StringBuilder text = new StringBuilder(message.text() == null ? "" : message.text());
        for (Attachment attachment : message.attachments()) {
            if ("image".equals(attachment.kind())) {
                byte[] bytes = Files.readAllBytes(attachment.path());
                JsonObject block = new JsonObject();
                block.addProperty("type", "image");
                JsonObject source = new JsonObject();
                source.addProperty("type", "base64");
                source.addProperty("media_type", attachment.mime());
                source.addProperty("data", Base64.getEncoder().encodeToString(bytes));
                block.add("source", source);
                parts.add(block);
            } else if ("document".equals(attachment.kind())
                    && "application/pdf".equals(attachment.mime())) {
                byte[] bytes = Files.readAllBytes(attachment.path());
                JsonObject block = new JsonObject();
                block.addProperty("type", "document");
                JsonObject source = new JsonObject();
                source.addProperty("type", "base64");
                source.addProperty("media_type", "application/pdf");
                source.addProperty("data", Base64.getEncoder().encodeToString(bytes));
                block.add("source", source);
                parts.add(block);
            } else {
                OpenAiProtocol.appendText(text, attachment);
            }
        }
        if (!text.isEmpty()) {
            JsonObject block = new JsonObject();
            block.addProperty("type", "text");
            block.addProperty("text", text.toString());
            parts.add(block);
        }
        for (ToolCall call : message.toolCalls()) {
            JsonObject block = new JsonObject();
            block.addProperty("type", "tool_use");
            block.addProperty("id", call.id());
            block.addProperty("name", call.name());
            block.add("input", parseArguments(call.arguments()));
            parts.add(block);
        }
        if (parts.isEmpty()) {
            JsonObject block = new JsonObject();
            block.addProperty("type", "text");
            block.addProperty("text", " ");
            parts.add(block);
        }
        return parts;
    }

    /// tool_use 的 input 必须是对象；模型偶尔给出非法 JSON，退回空对象而不是让整轮 400。
    private static JsonObject parseArguments(@Nullable String arguments) {
        if (arguments != null && !arguments.isBlank()) {
            try {
                JsonElement parsed = JsonParser.parseString(arguments);
                if (parsed.isJsonObject()) {
                    return parsed.getAsJsonObject();
                }
            } catch (RuntimeException ignored) {
                // Fall through to an empty object.
            }
        }
        return new JsonObject();
    }

    @Override
    public void read(InputStream body, ChatEventSink sink) throws IOException {
        String[] stop = {null};
        boolean[] done = {false};
        java.util.Map<Integer, ToolCallBuilder> pending = new java.util.LinkedHashMap<>();
        SseParser.parse(body, (event, data) -> {
            if (data.isBlank()) {
                return true;
            }
            JsonObject json;
            try {
                JsonElement parsed = JsonParser.parseString(data);
                if (!parsed.isJsonObject()) {
                    return true;
                }
                json = parsed.getAsJsonObject();
            } catch (RuntimeException e) {
                return true;
            }
            String type = event;
            if (type == null || "message".equals(type)) {
                JsonElement declared = json.get("type");
                type = declared != null && declared.isJsonPrimitive() ? declared.getAsString() : "message";
            }
            switch (type) {
                case "message_start" -> {
                    JsonObject message = objectOf(json.get("message"));
                    JsonObject usage = message == null ? null : objectOf(message.get("usage"));
                    int input = usage == null ? 0 : promptTokens(usage);
                    int output = usage == null ? 0 : intOf(usage, "output_tokens", 0);
                    if (input > 0 || output > 0) {
                        sink.usage(input, output);
                    }
                }
                case "content_block_delta" -> {
                    JsonObject delta = objectOf(json.get("delta"));
                    if (delta == null) {
                        return true;
                    }
                    String deltaType = stringOf(delta.get("type"));
                    if ("text_delta".equals(deltaType)) {
                        String text = stringOf(delta.get("text"));
                        if (!text.isEmpty()) {
                            sink.text(text);
                        }
                    } else if ("thinking_delta".equals(deltaType)) {
                        String thinking = stringOf(delta.get("thinking"));
                        if (!thinking.isEmpty()) {
                            sink.reasoning(thinking);
                        }
                    } else if ("input_json_delta".equals(deltaType)) {
                        ToolCallBuilder builder = pending.get(intOf(json, "index", 0));
                        String partial = stringOf(delta.get("partial_json"));
                        if (builder != null && !partial.isEmpty()) {
                            builder.arguments.append(partial);
                        }
                    }
                }
                case "message_delta" -> {
                    JsonObject delta = objectOf(json.get("delta"));
                    if (delta != null) {
                        String reason = stringOf(delta.get("stop_reason"));
                        if (!reason.isEmpty()) {
                            stop[0] = reason;
                        }
                    }
                    JsonObject usage = objectOf(json.get("usage"));
                    if (usage != null) {
                        int output = intOf(usage, "output_tokens", 0);
                        int input = promptTokens(usage);
                        if (output > 0 || input > 0) {
                            sink.usage(input, output);
                        }
                        // MiniMax 的 Anthropic 兼容口在 output_tokens_details
                        // 里报 thinking_tokens；思考健康观测用它兜底。
                        JsonObject details = objectOf(usage.get("output_tokens_details"));
                        if (details != null) {
                            JsonElement tt = details.get("thinking_tokens");
                            if (tt != null && tt.isJsonPrimitive()) {
                                sink.reasoningUsage(tt.getAsInt());
                            }
                        }
                    }
                }
                case "message_stop" -> {
                    emitToolCalls(sink, pending);
                    sink.done(stop[0] == null ? "stop" : stop[0]);
                    done[0] = true;
                    return false;
                }
                case "error" -> {
                    JsonObject error = objectOf(json.get("error"));
                    String message = error == null ? ChatProtocol.errorMessage(data)
                            : stringOf(error.get("message"));
                    String errorType = error == null ? "" : stringOf(error.get("type"));
                    boolean retryable = "overloaded_error".equals(errorType)
                            || "api_error".equals(errorType);
                    sink.error("provider_error", message, retryable);
                    return false;
                }
                case "ping", "content_block_stop" -> {
                    // Nothing to forward.
                }
                case "content_block_start" -> {
                    JsonObject block = objectOf(json.get("content_block"));
                    if (block != null && "tool_use".equals(stringOf(block.get("type")))) {
                        ToolCallBuilder builder = new ToolCallBuilder();
                        builder.id = stringOf(block.get("id"));
                        builder.name = stringOf(block.get("name"));
                        int index = intOf(json, "index", 0);
                        pending.put(index, builder);
                        // Anthropic 在 content_block_start 就给全名，直接预告。
                        if (!builder.name.isEmpty()) {
                            sink.toolPrepare(builder.name, index);
                        }
                    }
                }
                default -> {
                    // Unknown event types are ignored.
                }
            }
            return true;
        });
        if (!done[0]) {
            emitToolCalls(sink, pending);
            sink.done(stop[0] == null ? "stop" : stop[0]);
        }
    }

    private static void emitToolCalls(ChatEventSink sink,
                                      java.util.Map<Integer, ToolCallBuilder> pending) {
        if (pending.isEmpty()) {
            return;
        }
        List<ToolCall> calls = new ArrayList<>();
        for (ToolCallBuilder builder : pending.values()) {
            if (builder.name.isEmpty()) {
                continue;
            }
            String arguments = builder.arguments.toString();
            calls.add(new ToolCall(builder.id.isEmpty() ? "toolu_" + calls.size() : builder.id,
                    builder.name, arguments.isBlank() ? "{}" : arguments));
        }
        pending.clear();
        if (!calls.isEmpty()) {
            sink.toolCalls(calls);
        }
    }

    private static final class ToolCallBuilder {
        String id = "";
        String name = "";
        final StringBuilder arguments = new StringBuilder();
    }

    private static JsonObject objectOf(JsonElement element) {
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    private static String stringOf(JsonElement element) {
        return element != null && element.isJsonPrimitive() ? element.getAsString() : "";
    }

    private static int intOf(JsonObject object, String name, int fallback) {
        JsonElement element = object.get(name);
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber()
                ? element.getAsInt() : fallback;
    }

    /// Prompt-side tokens of one Anthropic usage object: `input_tokens` counts
    /// only the uncached part of the prompt, so the cached prefix reported as
    /// `cache_read_input_tokens` (hits) and `cache_creation_input_tokens`
    /// (writes) must be added — otherwise a cached conversation looks tiny.
    static int promptTokens(JsonObject usage) {
        return intOf(usage, "input_tokens", 0)
                + intOf(usage, "cache_read_input_tokens", 0)
                + intOf(usage, "cache_creation_input_tokens", 0);
    }
}