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

import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/// 协议适配的公共模型（docs/chat.md §5）。
///
/// 会话、turn 和存储只说这一套结构；OpenAI 与 Anthropic 的差异全部留在各自的
/// adapter 里。
@NotNullByDefault
public interface ChatProtocol {

    String id();

    HttpRequest prepare(ChatEndpoints.Profile profile, ChatRequest request) throws IOException;

    void read(InputStream body, ChatEventSink sink) throws IOException;

    boolean supportsDocuments();

    record ChatRequest(
            String model,
            String system,
            List<ChatMessage> messages,
            Double temperature,
            Integer maxTokens,
            String reasoningLevel,
            @Nullable ChatCapabilities.ReasoningMode reasoning,
            List<ToolSpec> tools,
            boolean searchEnabled,
            boolean titleEnabled) {

        public ChatRequest(String model, String system, List<ChatMessage> messages,
                           Double temperature, Integer maxTokens, String reasoningLevel,
                           @Nullable ChatCapabilities.ReasoningMode reasoning) {
            this(model, system, messages, temperature, maxTokens, reasoningLevel, reasoning,
                    List.of(), false, false);
        }

        public ChatRequest(String model, String system, List<ChatMessage> messages,
                           Double temperature, Integer maxTokens, String reasoningLevel,
                           @Nullable ChatCapabilities.ReasoningMode reasoning,
                           List<ToolSpec> tools) {
            this(model, system, messages, temperature, maxTokens, reasoningLevel, reasoning,
                    tools, false, false);
        }

        public boolean hasTools() {
            return !tools.isEmpty();
        }
    }

    /// 下发给模型的工具声明。`parametersJson` 是 JSON Schema 文本，由适配器转成
    /// 各家自己的形状（OpenAI 的 `function.parameters`、Anthropic 的 `input_schema`）。
    record ToolSpec(String name, String description, String parametersJson) {
    }

    /// 模型请求的一次工具调用。`arguments` 是模型给的原始 JSON 文本，可能不是合法 JSON，
    /// 执行方自己兜底。
    record ToolCall(String id, String name, String arguments) {
    }

    record ChatMessage(String role, String text, List<Attachment> attachments,
                       List<ToolCall> toolCalls, @Nullable String toolCallId,
                       List<JsonObject> blocks) {

        public ChatMessage(String role, String text, List<Attachment> attachments) {
            this(role, text, attachments, List.of(), null, List.of());
        }

        public ChatMessage(String role, String text, List<Attachment> attachments,
                           List<ToolCall> toolCalls, @Nullable String toolCallId) {
            this(role, text, attachments, toolCalls, toolCallId, List.of());
        }

        public boolean hasToolCalls() {
            return !toolCalls.isEmpty();
        }
    }

    /// 一条附件在发送时的形态。`text` 是抽取出来的文字（Office/PDF/长文本），
    /// `path` 是原文件（图片与原生 document 用）；`remoteId` 是 DeepSeek Files API
    /// 返回的 `file_id`，有它时图片按 file block 引用。
    record Attachment(
            String name, String mime, String kind, long size, Path path, String text,
            @Nullable String remoteId) {

        public Attachment(String name, String mime, String kind, long size, Path path, String text) {
            this(name, mime, kind, size, path, text, null);
        }
    }

    interface ChatEventSink {
        void text(String delta);

        void reasoning(String delta);

        void usage(int input, int output);

        /// 服务商在 usage 里单独报的思考 token 数（OpenAI 的
        /// `completion_tokens_details.reasoning_tokens`、Anthropic 的
        /// `output_tokens_details.thinking_tokens`）。有的端点把思考写在
        /// 正文里（如 MiniMax coding-plan 的 M3），reasoning 事件是 0 字，
        /// 只有这个数字能证明「真的思考了」。-1 = 服务商没报。
        default void reasoningUsage(int tokens) {
        }

        void done(String finishReason);

        void error(String code, String message, boolean retryable);

        /// 本轮结束时模型请求的工具调用。默认空实现，适配器之外没人需要关心。
        default void toolCalls(List<ToolCall> calls) {
        }

        /// 流式过程中第一次看到一个工具调用的名字（参数还没到）。
        ///
        /// tool_calls 的 delta 要累积到整段流结束才组装成 calls，没有它的话，模型
        /// 边想边写的那几十秒里前端收不到任何工具事件，看起来就是「一直在思考」。
        default void toolPrepare(String name, int index) {
        }

        /// 一个完整的内容块。DeepSeek 的服务端工具、思考签名和正文引用都走这里；
        /// 其他协议的适配器不会调用。
        default void block(JsonObject block) {
        }

        /// 内容块的开始与结束。DeepSeek 用它们标记思考段的边界；
        /// 前端据此把“思考 → 搜索 → 思考”画成多段，其他协议不调用。
        default void blockStart(JsonObject block) {
        }

        default void blockEnd(JsonObject block) {
        }

        /// 服务端生成的会话标题。
        default void title(String title) {
        }
    }

    /// 把非 2xx 的应答体压成一句话；key 已经不在 URL 上，正文里的版本号之类不需要。
    static String httpError(int status, InputStream body) {
        String text;
        try {
            text = new String(body.readNBytes(8192), StandardCharsets.UTF_8)
                    .replaceAll("\\s+", " ").trim();
        } catch (IOException e) {
            text = "";
        }
        if (text.length() > 300) {
            text = text.substring(0, 300) + "…";
        }
        String code;
        boolean retryable;
        if ((status == 400 || status == 413) && isContextOverflow(text)) {
            code = "context_exceeded";
            retryable = false;
        } else if (status == 401 || status == 403) {
            code = "auth_failed";
            retryable = false;
        } else if (status == 429) {
            code = "rate_limited";
            retryable = true;
        } else if (status == 408 || status >= 500) {
            code = "provider_unavailable";
            retryable = true;
        } else if (status == 404) {
            code = "endpoint_not_found";
            retryable = false;
        } else {
            code = "bad_request";
            retryable = false;
        }
        String message = code.equals("context_exceeded")
                ? contextOverflowMessage(text)
                : "provider answered HTTP " + status + (text.isEmpty() ? "" : ": " + text);
        return code + "\u0000" + retryable + "\u0000" + message;
    }

    static void emitHttpError(int status, InputStream body, ChatEventSink sink) {
        emitHttpError(status, body, sink, null);
    }

    /// @param hint 追加在服务商原话后面的说明（比如「协议与端点配错了」）；
    ///             `null` 表示没有可补充的
    static void emitHttpError(int status, InputStream body, ChatEventSink sink, @Nullable String hint) {
        String encoded = httpError(status, body);
        String[] parts = encoded.split("\u0000", 3);
        String message = parts[2];
        if (hint != null && !hint.isBlank()) {
            message = message + "（" + hint + "）";
        }
        sink.error(parts[0], message, Boolean.parseBoolean(parts[1]));
    }

    /// 服务商对「上下文超限」的措辞不统一。只认最常见的几种，宁可漏判也不要
    /// 把普通的 400 误报成上下文满。
    static boolean isContextOverflow(@Nullable String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("context_length_exceeded")
                || lower.contains("maximum context length")
                || lower.contains("context length")
                || lower.contains("context window")
                || lower.contains("prompt is too long")
                || lower.contains("input is too long")
                || lower.contains("too many tokens")
                || lower.contains("maximum number of tokens")
                || lower.contains("request too large");
    }

    /// 面向用户的文案：说清楚「满了」和「下一步」，服务商原文附在后面便于排查。
    static String contextOverflowMessage(@Nullable String detail) {
        if (detail != null && detail.startsWith("上下文已满")) {
            return detail;
        }
        String suffix = "";
        if (detail != null && !detail.isBlank()) {
            String trimmed = detail.strip();
            if (trimmed.length() > 120) {
                trimmed = trimmed.substring(0, 120) + "…";
            }
            suffix = "（" + trimmed + "）";
        }
        return "上下文已满：这轮请求超过了模型的上限，请新建会话或从这里分支后再试。" + suffix;
    }

    /// 提取 `error.message` / `message` / 字符串 `error`，给 SSE 内的错误事件用。
    static String errorMessage(String json) {
        try {
            com.google.gson.JsonElement parsed = com.google.gson.JsonParser.parseString(json);
            if (!parsed.isJsonObject()) {
                return json.length() > 300 ? json.substring(0, 300) : json;
            }
            com.google.gson.JsonObject root = parsed.getAsJsonObject();
            com.google.gson.JsonElement error = root.get("error");
            if (error != null) {
                if (error.isJsonObject()) {
                    com.google.gson.JsonElement message = error.getAsJsonObject().get("message");
                    if (message != null && message.isJsonPrimitive()) {
                        return message.getAsString();
                    }
                    com.google.gson.JsonElement code = error.getAsJsonObject().get("code");
                    if (code != null && code.isJsonPrimitive()) {
                        return code.getAsString();
                    }
                } else if (error.isJsonPrimitive()) {
                    return error.getAsString();
                }
            }
            com.google.gson.JsonElement message = root.get("message");
            if (message != null && message.isJsonPrimitive()) {
                return message.getAsString();
            }
        } catch (RuntimeException ignored) {
            // Fall through.
        }
        return json.length() > 300 ? json.substring(0, 300) : json;
    }
}