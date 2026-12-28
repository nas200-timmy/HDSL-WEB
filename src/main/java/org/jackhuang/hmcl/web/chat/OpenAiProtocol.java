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
import java.nio.file.Files;
import java.time.Duration;
import java.util.Base64;

/// `openai-completions` 适配器（docs/chat.md §5/§8.3）。
@NotNullByDefault
public final class OpenAiProtocol implements ChatProtocol {

    @Override
    public String id() {
        return ChatEndpoints.OPENAI_COMPLETIONS;
    }

    @Override
    public boolean supportsDocuments() {
        return false;
    }

    @Override
    public HttpRequest prepare(ChatEndpoints.Profile profile, ChatRequest request) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("model", request.model());
        body.addProperty("stream", true);
        JsonObject streamOptions = new JsonObject();
        streamOptions.addProperty("include_usage", true);
        body.add("stream_options", streamOptions);
        // K3.2 Flash 官方固定 temperature=1.0、top_p=0.95，文档明确要求不要显式传入。
        boolean fixedTempKimi = org.hdsl.rescue.model.ReasoningParams.isKimiK32Flash(request.model());
        if (request.temperature() != null && !fixedTempKimi) {
            body.addProperty("temperature", request.temperature());
        }
        if (request.maxTokens() != null && request.maxTokens() > 0) {
            if (isReasoningModel(request.model())) {
                body.addProperty("max_completion_tokens", request.maxTokens());
            } else {
                body.addProperty("max_tokens", request.maxTokens());
            }
        }
        applyReasoning(body, vendorFamily(request.model()), request.model(),
                request.reasoningLevel(), request.reasoning());

        JsonArray messages = new JsonArray();
        if (request.system() != null && !request.system().isBlank()) {
            JsonObject system = new JsonObject();
            system.addProperty("role", "system");
            system.addProperty("content", request.system());
            messages.add(system);
        }
        for (ChatMessage message : request.messages()) {
            JsonObject row = new JsonObject();
            row.addProperty("role", message.role());
            if ("tool".equals(message.role())) {
                row.addProperty("tool_call_id", message.toolCallId() == null ? "" : message.toolCallId());
                row.add("content", new com.google.gson.JsonPrimitive(
                        message.text() == null ? "" : message.text()));
                messages.add(row);
                continue;
            }
            if (message.hasToolCalls() && (message.text() == null || message.text().isEmpty())) {
                // 只带工具调用、没有正文的 assistant 消息：content 必须是 null，
                // 有些严格网关会拒绝空字符串。
                row.add("content", com.google.gson.JsonNull.INSTANCE);
            } else {
                row.add("content", content(message));
            }
            if (message.hasToolCalls()) {
                JsonArray calls = new JsonArray();
                for (ToolCall call : message.toolCalls()) {
                    JsonObject item = new JsonObject();
                    item.addProperty("id", call.id());
                    item.addProperty("type", "function");
                    JsonObject function = new JsonObject();
                    function.addProperty("name", call.name());
                    function.addProperty("arguments",
                            call.arguments() == null || call.arguments().isBlank() ? "{}" : call.arguments());
                    item.add("function", function);
                    calls.add(item);
                }
                row.add("tool_calls", calls);
            }
            messages.add(row);
        }
        body.add("messages", messages);
        if (request.hasTools()) {
            JsonArray tools = new JsonArray();
            for (ToolSpec spec : request.tools()) {
                JsonObject tool = new JsonObject();
                tool.addProperty("type", "function");
                JsonObject function = new JsonObject();
                function.addProperty("name", spec.name());
                function.addProperty("description", spec.description());
                function.add("parameters", JsonParser.parseString(spec.parametersJson()));
                tool.add("function", function);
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

    /// 思考挡位落到各家自己的参数上。只有用户显式选过才会走到这里；
    /// 认不出的模型沿用 OpenAI 的 `reasoning_effort`，`off` 不乱发参数，
    /// 免得把不认识的字段丢给中转站换一个 400。
    /// 模型说哪家的语法：只按模型名判定（端点 URL 不参与——一个端点卖多家
    /// 模型是常态，百炼的 aliyuncs 域名上同时有 qwen/deepseek/glm/kimi，
    /// 按域名猜方言会把 deepseek 的思考静默关掉）。认不出就是 generic。
    static String vendorFamily(@Nullable String model) {
        String id = model == null ? "" : model.toLowerCase(java.util.Locale.ROOT);
        if (id.contains("deepseek")) {
            return "deepseek";
        }
        if (id.contains("qwen") || id.contains("qwq") || id.contains("qvq")) {
            return "dashscope";
        }
        if (id.contains("glm")) {
            return "zhipu";
        }
        if (id.contains("kimi") || id.contains("moonshot") || isKimiBareId(id)) {
            return "kimi";
        }
        if (id.contains("minimax")) {
            return "minimax";
        }
        return "generic";
    }

    /// kimi-coding 订阅的裸模型 id（`k3`、`k3.1-pro`、`k3.2-flash` 等）
    /// 不带 `kimi-` 前缀，但走的是 Kimi 的规则。
    private static boolean isKimiBareId(String id) {
        String bare = id;
        int slash = bare.lastIndexOf('/');
        if (slash >= 0) {
            bare = bare.substring(slash + 1);
        }
        return bare.matches("k[23](?:[-.][a-z0-9]+)*");
    }

    static void applyReasoning(JsonObject body, String family, String model,
                               @Nullable String level,
                               @Nullable ChatCapabilities.ReasoningMode mode) {
        if (level == null || level.isBlank()) {
            return;
        }
        if (mode != null && !mode.usable()) {
            return;
        }
        String normalized = level.trim().toLowerCase(java.util.Locale.ROOT);
        boolean off = "off".equals(normalized) || "none".equals(normalized);
        // `on` 是 toggle 类模型（kimi/mimo 等）菜单里的「开」：不是任何端点的合法
        // wire 值，原样透传成 reasoning_effort:"on" 必然 400。
        boolean on = "on".equals(normalized);
        boolean canDisable = mode == null || mode.canDisable();
        String dialect = mode == null ? "" : mode.dialect();

        // 实测探测出的方言优先于按模型名推断：同一个模型名在不同端点上真正
        // 接受的字段可能不同（例如某个网关上的 qwen 只认 reasoning_effort），
        // 只有探测才知道。空串 = 没探测过，继续走下面的按名字规则。
        if (!dialect.isEmpty()) {
            switch (dialect) {
                case ChatCapabilities.ReasoningMode.DIALECT_NONE -> {
                    return;
                }
                case ChatCapabilities.ReasoningMode.DIALECT_DASHSCOPE_TOGGLE -> {
                    if (off) {
                        if (!canDisable) {
                            return;
                        }
                        body.addProperty("enable_thinking", false);
                        return;
                    }
                    body.addProperty("enable_thinking", true);
                    return;
                }
                case ChatCapabilities.ReasoningMode.DIALECT_THINKING,
                        ChatCapabilities.ReasoningMode.DIALECT_ADAPTIVE_THINKING -> {
                    if (off && !canDisable) {
                        return;
                    }
                    JsonObject thinking = new JsonObject();
                    // MiniMax（含百炼转售的 MiniMax/*）只认 adaptive/disabled，
                    // enabled 会 400（invalid thinking.type）。其他家（智谱/Kimi K2）
                    // 仍是 enabled/disabled。
                    boolean adaptive = ChatCapabilities.ReasoningMode.DIALECT_ADAPTIVE_THINKING
                            .equals(dialect)
                            || org.hdsl.rescue.model.ReasoningParams.isMinimaxModel(model);
                    thinking.addProperty("type", off ? "disabled" : adaptive ? "adaptive" : "enabled");
                    body.add("thinking", thinking);
                    return;
                }
                case ChatCapabilities.ReasoningMode.DIALECT_EFFORT -> {
                    if (on) {
                        return;
                    }
                    if (off) {
                        if (!canDisable) {
                            return;
                        }
                        // canDisable 已由探测/内置表确认（probe 测过 effort=none 真关掉思考）。
                        // 不要求 efforts 列表里含 "none"：probeEfforts 只收档位不收 none，
                        // 以前这里因此漏发 none，导致 Kimi K3/K3.1 等「关」失效。
                        body.addProperty("reasoning_effort", "none");
                        return;
                    }
                    body.addProperty("reasoning_effort", mapEffort(mode, normalized));
                    return;
                }
                case ChatCapabilities.ReasoningMode.DIALECT_DASHSCOPE -> {
                    // 落到下面的百炼分支（方言与模型名判定结果一致）
                }
                default -> {
                    // 未知方言：按模型名推断
                }
            }
        }

        // 千问优先原生 reasoning_effort（官方文档：支持档位的型号不与 thinking_budget 混发）
        if ("dashscope".equals(family) && !ChatCapabilities.ReasoningMode.DIALECT_DASHSCOPE.equals(dialect)
                && !ChatCapabilities.ReasoningMode.DIALECT_DASHSCOPE_TOGGLE.equals(dialect)
                && org.hdsl.rescue.model.ReasoningParams.supportsQwenEffort(model)) {
            if (off) {
                if (canDisable) body.addProperty("reasoning_effort", "none");
                return;
            }
            String def = model != null && model.toLowerCase(java.util.Locale.ROOT).contains("qwen4-") ? "high" : "xhigh";
            body.addProperty("reasoning_effort", on ? def : mapEffort(mode, normalized));
            return;
        }
        // 阿里百炼 / 通义老款 thinking_budget（仅端点/型号不支持 reasoning_effort 时使用）
        // 不再同时发 reasoning_effort：百炼端点明确拒绝两者并存
        // （'reasoning_effort' and 'thinking_budget' cannot be set simultaneously → 400）。
        if ("dashscope".equals(family)
                || ChatCapabilities.ReasoningMode.DIALECT_DASHSCOPE.equals(dialect)) {
            if (off) {
                if (!canDisable) {
                    return;
                }
                body.addProperty("enable_thinking", false);
                return;
            }
            body.addProperty("enable_thinking", true);
            if (!on) {
                body.addProperty("thinking_budget", qwenBudgetFor(normalized, mode));
            }
            return;
        }
        // 智谱：thinking.type 控开关；GLM-5.2+ 另认 reasoning_effort（文档：
        // 仅 GLM-5.2 及其以上模型支持，thinking 开启时生效，默认 max；
        // GLM-5.3/5.4 只支持 low/high/max）。
        if ("zhipu".equals(family)) {
            if (off && !canDisable) {
                return;
            }
            JsonObject thinking = new JsonObject();
            thinking.addProperty("type", off ? "disabled" : "enabled");
            body.add("thinking", thinking);
            if (!off && !on
                    && org.hdsl.rescue.model.ReasoningParams.supportsZhipuEffort(model)) {
                body.addProperty("reasoning_effort", mapEffort(mode, normalized));
            }
            return;
        }
        // Kimi（Moonshot）：K3 系列始终开启思考、只认顶层 reasoning_effort
        // （low/high/max，默认 max，不发 thinking）；K3.2 Flash 认五档 effort
        // 且 none 真能关思考（thinking.type=disabled 会 400）；K2.6/K2.7 是开关。
        if ("kimi".equals(family)) {
            if (org.hdsl.rescue.model.ReasoningParams.isKimiK32Flash(model)) {
                // K3.2 Flash 始终思考：off 不发字段（不发 none，尽管部分网关临时容忍）
                if (off) {
                    return;
                }
                body.addProperty("reasoning_effort",
                        on ? "max" : mapEffort(mode, normalized));
                return;
            }
            if (org.hdsl.rescue.model.ReasoningParams.isKimiK3(model)) {
                if (off) {
                    if (!canDisable) {
                        return;
                    }
                    body.addProperty("reasoning_effort", "low");
                    return;
                }
                body.addProperty("reasoning_effort", on ? "max" : mapEffort(mode, normalized));
                return;
            }
            if (off && !canDisable) {
                return;
            }
            JsonObject thinking = new JsonObject();
            thinking.addProperty("type", off ? "disabled" : "enabled");
            body.add("thinking", thinking);
            return;
        }
        // MiniMax（platform.minimax.cn 文档 + 实测）：
        //   - M4 / M4-Highspeed / M3.1-Flash：强制 adaptive，reasoning_effort 五档
        //     （low/medium/high/xhigh/max，默认 max）；不支持关闭（effort none 会 400）。
        //   - M3：可开关，不支持深度调节。实测 thinking.type=adaptive/disabled 才
        //     真正生效；reasoning_effort=none 会被接受但思考照旧（写进正文），
        //     省略字段也只是「模型自己决定」，所以开关必须显式发 thinking。
        //   - M2.x 历史模型：沿用通用 reasoning_effort。
        if ("minimax".equals(family)) {
            if (org.hdsl.rescue.model.ReasoningParams.isMinimaxForcedEffort(model)) {
                if (off) {
                    // 强制思考：不能发 disabled/none（会 400），宁可不发字段。
                    return;
                }
                body.addProperty("reasoning_effort", on ? "max" : mapEffort(mode, normalized));
                return;
            }
            if (org.hdsl.rescue.model.ReasoningParams.isMinimaxToggle(model)) {
                if (off && !canDisable) {
                    return;
                }
                JsonObject thinking = new JsonObject();
                thinking.addProperty("type", off ? "disabled" : "adaptive");
                body.add("thinking", thinking);
                return;
            }
        }
        // DeepSeek：reasoning_effort = none/low/high/max；medium/xhigh 按官方文档映射
        if ("deepseek".equals(family)) {
            if (off) {
                if (!canDisable) {
                    return;
                }
                body.addProperty("reasoning_effort", "none");
                return;
            }
            String canonical = on ? "high" : deepseekEffort(normalized);
            if (mode != null && !mode.efforts().isEmpty() && !mode.efforts().contains(canonical)) {
                canonical = mapEffort(mode, normalized);
            }
            body.addProperty("reasoning_effort", canonical);
            return;
        }
        if (on) {
            // 认不出方言的 toggle 模型：「开」= 用模型自己的默认（不发字段）
            return;
        }
        if (off) {
            if (!canDisable) {
                // 模型声明里没有「关」：宁可什么都不发，也不发一个会被拒的值
                return;
            }
            if (mode != null) {
                body.addProperty("reasoning_effort", "none");
            }
            return;
        }
        body.addProperty("reasoning_effort", mapEffort(mode, normalized));
    }

    /// DeepSeek 只认 none/low/high/max：minimal 归 low，medium 和 xhigh 归 high（官方映射）。
    private static String deepseekEffort(String level) {
        return switch (level) {
            case "minimal", "low" -> "low";
            case "medium", "high", "xhigh" -> "high";
            case "max" -> "max";
            default -> level;
        };
    }

    /// 把 UI 的四档映射到模型声明里真实存在的词：按规范阶梯（从低到高）找最近
    /// 的一档；并列时取较高的一档（提质更安全，DeepSeek 官方也是 medium→high
    /// 的映射）。不在阶梯上的词（厂商自定义名）回退到声明列表的中间，而不是
    /// 最后一个——声明不保证有序（kimi-code 同样取中位）。
    private static final java.util.List<String> EFFORT_LADDER =
            java.util.List.of("none", "minimal", "low", "medium", "high", "xhigh", "max");

    private static String mapEffort(@Nullable ChatCapabilities.ReasoningMode mode, String level) {
        if (mode == null || mode.efforts().isEmpty()) {
            return level;
        }
        java.util.List<String> efforts = mode.efforts();
        int target = EFFORT_LADDER.indexOf(level.trim().toLowerCase(java.util.Locale.ROOT));
        if (target < 0) {
            return efforts.get(efforts.size() / 2);
        }
        String best = null;
        int bestDistance = Integer.MAX_VALUE;
        int bestIndex = -1;
        for (String effort : efforts) {
            int index = EFFORT_LADDER.indexOf(effort.trim().toLowerCase(java.util.Locale.ROOT));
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
        return best != null ? best : efforts.get(efforts.size() / 2);
    }

    private static int budgetFor(@Nullable String level, @Nullable ChatCapabilities.ReasoningMode mode) {
        String value = level == null ? "" : level.trim().toLowerCase(java.util.Locale.ROOT);
        int budget = switch (value) {
            case "low" -> 1_024;
            case "high" -> 16_384;
            case "xhigh", "max" -> 32_768;
            default -> 4_096;
        };
        if (mode != null) {
            if (mode.minBudget() > 0) budget = Math.max(budget, mode.minBudget());
            if (mode.maxBudget() > 0) budget = Math.min(budget, mode.maxBudget());
        }
        return budget;
    }

    private static int qwenBudgetFor(String normalized, @Nullable ChatCapabilities.ReasoningMode mode) {
        int budget = switch (normalized) {
            case "low", "minimal" -> 4_096;
            case "medium" -> 16_384;
            default -> 262_144;
        };
        if (mode != null) {
            if (mode.minBudget() > 0) budget = Math.max(budget, mode.minBudget());
            if (mode.maxBudget() > 0) budget = Math.min(budget, mode.maxBudget());
        }
        return budget;
    }

    private static boolean isReasoningModel(String model) {
        String id = model == null ? "" : model.toLowerCase(java.util.Locale.ROOT);
        return id.startsWith("o1") || id.startsWith("o3") || id.startsWith("o4")
                || id.startsWith("gpt-5");
    }

    private static JsonElement content(ChatMessage message) throws IOException {
        StringBuilder text = new StringBuilder(message.text() == null ? "" : message.text());
        JsonArray images = new JsonArray();
        for (Attachment attachment : message.attachments()) {
            if ("image".equals(attachment.kind())) {
                byte[] bytes = Files.readAllBytes(attachment.path());
                String data = Base64.getEncoder().encodeToString(bytes);
                JsonObject image = new JsonObject();
                image.addProperty("type", "image_url");
                JsonObject url = new JsonObject();
                url.addProperty("url", "data:" + attachment.mime() + ";base64," + data);
                image.add("image_url", url);
                images.add(image);
            } else if ("document".equals(attachment.kind())) {
                byte[] bytes = Files.readAllBytes(attachment.path());
                JsonObject part = new JsonObject();
                part.addProperty("type", "file");
                JsonObject file = new JsonObject();
                file.addProperty("filename", attachment.name());
                file.addProperty("file_data", "data:" + attachment.mime() + ";base64,"
                        + Base64.getEncoder().encodeToString(bytes));
                part.add("file", file);
                images.add(part);
            } else {
                appendText(text, attachment);
            }
        }
        if (images.isEmpty()) {
            return new com.google.gson.JsonPrimitive(text.toString());
        }
        JsonArray parts = new JsonArray();
        if (!text.isEmpty()) {
            JsonObject part = new JsonObject();
            part.addProperty("type", "text");
            part.addProperty("text", text.toString());
            parts.add(part);
        }
        parts.addAll(images);
        return parts;
    }

    static void appendText(StringBuilder text, Attachment attachment) {
        if (!text.isEmpty()) {
            text.append("\n\n");
        }
        text.append("[附件: ").append(attachment.name()).append("]");
        String extracted = attachment.text();
        if (extracted == null || extracted.isBlank()) {
            text.append("\n（无法从该附件中抽取文本）");
        } else {
            text.append('\n').append(extracted);
        }
    }

    @Override
    public void read(InputStream body, ChatEventSink sink) throws IOException {
        String[] finish = {null};
        boolean[] done = {false};
        java.util.Map<Integer, ToolCallBuilder> pending = new java.util.LinkedHashMap<>();
        SseParser.parse(body, (event, data) -> {
            if ("[DONE]".equals(data.trim())) {
                emitToolCalls(sink, pending);
                sink.done(finish[0] == null ? "stop" : finish[0]);
                done[0] = true;
                return false;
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
            if (json.has("error") && !json.get("error").isJsonNull()) {
                sink.error("provider_error", ChatProtocol.errorMessage(data), true);
                return false;
            }
            JsonElement usage = json.get("usage");
            if (usage != null && usage.isJsonObject()) {
                JsonObject u = usage.getAsJsonObject();
                int input = promptTokens(u);
                int output = intOf(u, "completion_tokens", intOf(u, "output_tokens", 0));
                if (input > 0 || output > 0) {
                    sink.usage(input, output);
                }
                JsonElement details = u.get("completion_tokens_details");
                if (details != null && details.isJsonObject()) {
                    JsonElement rt = details.getAsJsonObject().get("reasoning_tokens");
                    if (rt != null && rt.isJsonPrimitive()) {
                        sink.reasoningUsage(rt.getAsInt());
                    }
                }
            }
            JsonElement choices = json.get("choices");
            if (choices == null || !choices.isJsonArray() || ((JsonArray) choices).isEmpty()) {
                return true;
            }
            JsonElement first = choices.getAsJsonArray().get(0);
            if (!first.isJsonObject()) {
                return true;
            }
            JsonObject choice = first.getAsJsonObject();
            JsonElement finishReason = choice.get("finish_reason");
            if (finishReason != null && finishReason.isJsonPrimitive()
                    && !finishReason.getAsString().isBlank()
                    && !"null".equals(finishReason.getAsString())) {
                finish[0] = finishReason.getAsString();
            }
            JsonElement delta = choice.get("delta");
            if (delta != null && delta.isJsonObject()) {
                JsonObject d = delta.getAsJsonObject();
                String reasoning = textOf(d.get("reasoning_content"));
                if (reasoning.isEmpty()) {
                    reasoning = textOf(d.get("reasoning"));
                }
                if (!reasoning.isEmpty()) {
                    sink.reasoning(reasoning);
                }
                String content = textOf(d.get("content"));
                if (!content.isEmpty()) {
                    sink.text(content);
                }
                JsonElement toolCalls = d.get("tool_calls");
                if (toolCalls != null && toolCalls.isJsonArray()) {
                    for (JsonElement item : toolCalls.getAsJsonArray()) {
                        if (!item.isJsonObject()) {
                            continue;
                        }
                        JsonObject call = item.getAsJsonObject();
                        int index = intOf(call, "index", 0);
                        ToolCallBuilder builder = pending.computeIfAbsent(index,
                                key -> new ToolCallBuilder());
                        String id = primitiveOf(call.get("id"));
                        if (!id.isEmpty()) {
                            builder.id = id;
                        }
                        JsonObject function = objectOf(call.get("function"));
                        if (function != null) {
                            String name = primitiveOf(function.get("name"));
                            if (!name.isEmpty()) {
                                // 名字通常是整段到达的；第一次见到就预告，前端立刻能
                                // 显示「准备调用 X」，不用等参数写完。
                                if (builder.name.isEmpty()) {
                                    sink.toolPrepare(name, index);
                                }
                                builder.name = name;
                            }
                            JsonElement arguments = function.get("arguments");
                            if (arguments != null && arguments.isJsonPrimitive()) {
                                builder.arguments.append(arguments.getAsString());
                            }
                        }
                    }
                }
            }
            return true;
        });
        if (!done[0]) {
            emitToolCalls(sink, pending);
            sink.done(finish[0] == null ? "stop" : finish[0]);
        }
    }

    private static void emitToolCalls(ChatEventSink sink,
                                      java.util.Map<Integer, ToolCallBuilder> pending) {
        if (pending.isEmpty()) {
            return;
        }
        java.util.List<ToolCall> calls = new java.util.ArrayList<>();
        for (ToolCallBuilder builder : pending.values()) {
            if (builder.name.isEmpty()) {
                continue;
            }
            String arguments = builder.arguments.toString();
            calls.add(new ToolCall(builder.id.isEmpty() ? "call_" + calls.size() : builder.id,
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

    private static String primitiveOf(JsonElement element) {
        return element != null && element.isJsonPrimitive() ? element.getAsString() : "";
    }

    private static int intOf(JsonObject object, String name, int fallback) {
        JsonElement element = object.get(name);
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber()
                ? element.getAsInt() : fallback;
    }

    /// Prompt-side tokens of one usage object. `prompt_tokens` on the OpenAI
    /// shape already includes cached input (`prompt_tokens_details.cached_tokens`
    /// is a subset and is never added). A gateway that reports the Anthropic
    /// shape under the OpenAI route exposes `input_tokens` without the cached
    /// prefix, so the cache fields are added only when `prompt_tokens` is absent.
    static int promptTokens(JsonObject usage) {
        int prompt = intOf(usage, "prompt_tokens", 0);
        if (prompt > 0) {
            return prompt;
        }
        return intOf(usage, "input_tokens", 0)
                + intOf(usage, "cache_read_input_tokens", 0)
                + intOf(usage, "cache_creation_input_tokens", 0);
    }

    /// OpenAI 的 delta.content 通常是字符串，但兼容网关有时给 parts 数组。
    private static String textOf(JsonElement element) {
        if (element == null || element.isJsonNull()) {
            return "";
        }
        if (element.isJsonPrimitive()) {
            return element.getAsString();
        }
        if (element.isJsonArray()) {
            StringBuilder text = new StringBuilder();
            for (JsonElement part : element.getAsJsonArray()) {
                if (part.isJsonObject()) {
                    String value = textOf(part.getAsJsonObject().get("text"));
                    text.append(value);
                }
            }
            return text.toString();
        }
        return "";
    }
}