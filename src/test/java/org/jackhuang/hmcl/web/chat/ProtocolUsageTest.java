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
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// Prompt-side usage parsing: the panel chat's context meter must count the
/// cached prefix too (Anthropic reports it outside `input_tokens`), and must
/// not double-count it on the OpenAI shape where `prompt_tokens` already
/// includes it.
class ProtocolUsageTest {

    private static final class Sink implements ChatProtocol.ChatEventSink {
        int input;
        int output;
        int reasoningTokens = -1;

        @Override
        public void reasoningUsage(int tokens) {
            reasoningTokens = tokens;
        }

        @Override
        public void text(String delta) {
        }

        @Override
        public void reasoning(String delta) {
        }

        @Override
        public void usage(int input, int output) {
            if (input > 0) {
                this.input = input;
            }
            if (output > 0) {
                this.output = output;
            }
        }

        @Override
        public void done(String finishReason) {
        }

        @Override
        public void error(String code, String message, boolean retryable) {
            throw new AssertionError(code + ": " + message);
        }
    }

    private static ByteArrayInputStream body(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void anthropicPromptTokensAddCacheReadAndWrite() throws Exception {
        String stream = "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{"
                + "\"usage\":{\"input_tokens\":50,\"cache_read_input_tokens\":4000,"
                + "\"cache_creation_input_tokens\":250,\"output_tokens\":1}}}\n\n"
                + "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
                + "\"usage\":{\"output_tokens\":30}}\n\n"
                + "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
        Sink sink = new Sink();
        new AnthropicProtocol().read(body(stream), sink);
        assertEquals(4300, sink.input);
        assertEquals(30, sink.output);
    }

    @Test
    void deepseekAnthropicModeAddsCacheFields() throws Exception {
        String stream = "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{"
                + "\"usage\":{\"input_tokens\":100,\"cache_read_input_tokens\":3500,"
                + "\"cache_creation_input_tokens\":400,\"output_tokens\":0}}}\n\n"
                + "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
                + "\"usage\":{\"output_tokens\":12}}\n\n"
                + "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
        Sink sink = new Sink();
        new DeepseekProtocol().read(body(stream), sink);
        assertEquals(4000, sink.input);
        assertEquals(12, sink.output);
    }

    @Test
    void openAiPromptTokensAlreadyIncludeCachedSoTheyAreNotAdded() throws Exception {
        String stream = "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":5000,\"completion_tokens\":40,"
                + "\"prompt_tokens_details\":{\"cached_tokens\":4000}}}\n\n"
                + "data: [DONE]\n\n";
        Sink sink = new Sink();
        new OpenAiProtocol().read(body(stream), sink);
        assertEquals(5000, sink.input);
        assertEquals(40, sink.output);
    }

    @Test
    void openAiPromptTokensFallsBackToAnthropicShapeWhenPromptTokensIsAbsent() {
        JsonObject usage = new JsonObject();
        usage.addProperty("input_tokens", 30);
        usage.addProperty("cache_read_input_tokens", 70);
        assertEquals(100, OpenAiProtocol.promptTokens(usage));

        JsonObject openAi = new JsonObject();
        openAi.addProperty("prompt_tokens", 90);
        openAi.addProperty("cache_read_input_tokens", 70);
        assertEquals(90, OpenAiProtocol.promptTokens(openAi), "OpenAI prompt_tokens wins and is not double-counted");

        JsonObject anthropic = new JsonObject();
        anthropic.addProperty("input_tokens", 10);
        anthropic.addProperty("cache_read_input_tokens", 20);
        anthropic.addProperty("cache_creation_input_tokens", 5);
        assertEquals(35, AnthropicProtocol.promptTokens(anthropic));
    }

    /// MiniMax coding-plan 把思考写进正文（reasoning_content 恒空），usage 里的
    /// reasoning_tokens / thinking_tokens 是「真的思考了」的唯一证据，必须透出。
    @Test
    void reasoningTokensAreSurfacedFromUsageDetails() throws Exception {
        String openAi = "data: {\"choices\":[{\"delta\":{\"content\":\"4,3\"}}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":200,\"completion_tokens\":80,"
                + "\"completion_tokens_details\":{\"reasoning_tokens\":66}}}\n\n"
                + "data: [DONE]\n\n";
        Sink sink = new Sink();
        new OpenAiProtocol().read(body(openAi), sink);
        assertEquals(66, sink.reasoningTokens);

        String anthropic = "event: message_delta\ndata: {\"type\":\"message_delta\","
                + "\"delta\":{\"stop_reason\":\"end_turn\"},"
                + "\"usage\":{\"output_tokens\":69,"
                + "\"output_tokens_details\":{\"thinking_tokens\":63}}}\n\n"
                + "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
        Sink anthropicSink = new Sink();
        new AnthropicProtocol().read(body(anthropic), anthropicSink);
        assertEquals(63, anthropicSink.reasoningTokens);

        // 没报 details 的端点：保持 -1（未知），不能当成 0。
        Sink plain = new Sink();
        new OpenAiProtocol().read(body("data: {\"choices\":[],\"usage\":"
                + "{\"prompt_tokens\":10,\"completion_tokens\":5}}\n\ndata: [DONE]\n\n"), plain);
        assertEquals(-1, plain.reasoningTokens);
    }
}
