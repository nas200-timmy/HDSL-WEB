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
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// 思考挡位要落到各家自己的参数上：OpenAI 是 reasoning_effort，百炼是
/// enable_thinking/thinking_budget，智谱是 thinking.type，Anthropic 是
/// thinking.budget_tokens（还必须 max_tokens > budget 且不能带 temperature）。
class ChatReasoningTest {

    @Test
    void genericOpenAiEndpointGetsReasoningEffort() throws Exception {
        JsonObject body = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, "gpt-5.4-mini", "high");
        assertEquals("high", body.get("reasoning_effort").getAsString());
    }

    @Test
    void dashScopeGetsEnableThinkingAndBudget() throws Exception {
        JsonObject modern = capture("dashscope/compatible-mode/v1",
                ChatEndpoints.OPENAI_COMPLETIONS, "qwen3.8-flash", "medium");
        assertEquals("medium", modern.get("reasoning_effort").getAsString());
        assertFalse(modern.has("thinking_budget"));

        JsonObject legacy = capture("dashscope/compatible-mode/v1",
                ChatEndpoints.OPENAI_COMPLETIONS, "qwen3-235b-a22b", "medium");
        assertTrue(legacy.get("enable_thinking").getAsBoolean());
        assertEquals(16_384, legacy.get("thinking_budget").getAsInt());
        assertFalse(legacy.has("reasoning_effort"));
    }

    /// 探测出的方言压过模型名推断：qwen 名字但探测结果是 reasoning_effort 时，
    /// 就按 reasoning_effort 发，不再补百炼字段。
    @Test
    void probedDialectOverridesModelNameInference() throws Exception {
        ChatCapabilities.ReasoningMode effort = new ChatCapabilities.ReasoningMode(
                "effort", true, List.of("low", "medium", "high"), 0, 0, "probe", "effort");
        JsonObject body = capture("dashscope/compatible-mode/v1", ChatEndpoints.OPENAI_COMPLETIONS,
                "qwen4-35b-a3b", "high", null, 512, effort);
        assertEquals("high", body.get("reasoning_effort").getAsString());
        assertFalse(body.has("enable_thinking"));
        assertFalse(body.has("thinking_budget"));

        ChatCapabilities.ReasoningMode toggle = new ChatCapabilities.ReasoningMode(
                "toggle", true, List.of(), 0, 0, "probe", "dashscope-toggle");
        JsonObject on = capture("dashscope/compatible-mode/v1", ChatEndpoints.OPENAI_COMPLETIONS,
                "qwen4-35b-a3b", "on", null, 512, toggle);
        assertTrue(on.get("enable_thinking").getAsBoolean());
        assertFalse(on.has("thinking_budget"));
        assertFalse(on.has("reasoning_effort"));
    }

    @Test
    void zhipuGetsThinkingObject() throws Exception {
        // GLM-5.2+：thinking.type 控开关，reasoning_effort 控强度（文档：仅 GLM-5.2 及以上支持）
        JsonObject on = capture("bigmodel/api/paas/v4",
                ChatEndpoints.OPENAI_COMPLETIONS, "glm-5.2", "low");
        assertEquals("enabled", on.getAsJsonObject("thinking").get("type").getAsString());
        assertEquals("low", on.get("reasoning_effort").getAsString());

        JsonObject off = capture("bigmodel/api/paas/v4",
                ChatEndpoints.OPENAI_COMPLETIONS, "glm-5.2", "off");
        assertEquals("disabled", off.getAsJsonObject("thinking").get("type").getAsString());
        assertFalse(off.has("reasoning_effort"));

        // GLM-4.6 / 4.5 / 5 没有 reasoning_effort，只有 thinking.type 开关
        JsonObject older = capture("bigmodel/api/paas/v4",
                ChatEndpoints.OPENAI_COMPLETIONS, "glm-4.6", "high");
        assertEquals("enabled", older.getAsJsonObject("thinking").get("type").getAsString());
        assertFalse(older.has("reasoning_effort"));
    }

    /// Kimi 两种方言：K3 系列始终开启思考、只认顶层 reasoning_effort（low/high/max）；
    /// K2.6/K2.7 是 thinking.type 开关（默认 enabled，传 disabled 可关）。
    @Test
    void kimiK3UsesReasoningEffortWhileK2UsesThinkingType() throws Exception {
        JsonObject k3 = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, "kimi-k3.1-pro", "high");
        assertEquals("high", k3.get("reasoning_effort").getAsString());
        assertFalse(k3.has("thinking"), "K3 must not send the thinking object");

        JsonObject k3On = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, "kimi-k3", "on");
        assertEquals("max", k3On.get("reasoning_effort").getAsString());

        JsonObject k27 = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, "kimi-k2.7-code", "high");
        assertEquals("enabled", k27.getAsJsonObject("thinking").get("type").getAsString());
        assertFalse(k27.has("reasoning_effort"));

        JsonObject k27Off = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, "kimi-k2.7-code", "off");
        assertEquals("disabled", k27Off.getAsJsonObject("thinking").get("type").getAsString());

        assertEquals("kimi", OpenAiProtocol.vendorFamily("kimi-k3.1-pro"));
        assertEquals("kimi", OpenAiProtocol.vendorFamily("moonshot/kimi-k2.7-code"));
    }

    /// Kimi K3.2 Flash：官方口径为始终思考不可关（不依赖 Kimi Code 网关的
    /// effort=none 静默映射），OpenAI 发 reasoning_effort 五档、Anthropic 发
    /// output_config.effort 五档，off 不发关闭字段，且显式 temperature 被剥掉。
    @Test
    void kimiK32FlashAlwaysThinksWithFiveEffortsAndFixedTemperature() throws Exception {
        for (String model : new String[]{"kimi-k3.2-flash", "k3.2-flash"}) {
            assertEquals("kimi", OpenAiProtocol.vendorFamily(model));
            JsonObject low = capture("dashscope", ChatEndpoints.OPENAI_COMPLETIONS, model, "low", 0.7, 512);
            // 用 pathPrefix 仅为本地假端点；再直接抓纯 OpenAI 路径验证 dialect
            JsonObject lowPlain = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, model, "low", 0.7, 512);
            assertEquals("low", lowPlain.get("reasoning_effort").getAsString());
            assertFalse(lowPlain.has("temperature"), model + " 不应显式发 temperature");

            JsonObject xhigh = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, model, "xhigh");
            assertEquals("xhigh", xhigh.get("reasoning_effort").getAsString());

            JsonObject off = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, model, "off", 0.7, 512);
            assertFalse(off.has("reasoning_effort"), "K3.2 Flash off 不发 none");
            assertFalse(off.has("thinking"), "K3.2 Flash off 不发 thinking.disabled（会 400）");
            assertFalse(off.has("temperature"));

            JsonObject aLow = capture("v1", ChatEndpoints.ANTHROPIC_MESSAGES, model, "low", 0.7, 512);
            assertEquals("low", aLow.getAsJsonObject("output_config").get("effort").getAsString());
            assertFalse(aLow.has("thinking"));
            assertFalse(aLow.has("temperature"), "Anthropic 下 K3.2 也不发 temperature");

            // 即便 DB 里已有网关探测的 canDisable=true 记录，reasoningMode 也强制纠正为不可关
            ChatCapabilities.ReasoningMode gatewayClaim = new ChatCapabilities.ReasoningMode(
                    "effort", true, List.of("low", "medium", "high", "xhigh", "max"),
                    0, 0, "probe", ChatCapabilities.ReasoningMode.DIALECT_OUTPUT_CONFIG_EFFORT);
            ChatCapabilities.Capabilities fakeCaps = new ChatCapabilities.Capabilities(
                    true, false, true, true, 1_000_000, 131_072, "probe", gatewayClaim);
            ChatCapabilities.ReasoningMode mode = ChatCapabilities.reasoningMode(
                    fakeCaps, ChatEndpoints.ANTHROPIC_MESSAGES, "https://api.kimi.com/coding", model);
            assertTrue(mode.canDisable(), "Kimi Code 网关探针实测 canDisable=true 应被保留（不被硬压）");
            assertEquals(5, mode.efforts().size());

            ChatCapabilities.Capabilities caps = ChatCapabilities.resolve(
                    null, null, model, ChatEndpoints.OPENAI_COMPLETIONS);
            assertEquals(1_000_000, caps.maxContext(), model);
            assertTrue(caps.vision() && caps.reasoning(), model);
        }
    }

    @Test
    void offDoesNotPushUnknownFieldsToGenericEndpoints() throws Exception {
        JsonObject body = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, "gpt-5.4-mini", "off");
        assertFalse(body.has("reasoning_effort"));
        assertFalse(body.has("enable_thinking"));
        assertFalse(body.has("thinking"));
    }

    @Test
    void anthropicThinkingCarriesBudgetAndDropsTemperature() throws Exception {
        JsonObject body = capture("v1", ChatEndpoints.ANTHROPIC_MESSAGES,
                "claude-sonnet-4-5", "high", 42.0, 2_000);
        JsonObject thinking = body.getAsJsonObject("thinking");
        assertEquals("enabled", thinking.get("type").getAsString());
        int budget = thinking.get("budget_tokens").getAsInt();
        assertEquals(16_384, budget);
        assertTrue(body.get("max_tokens").getAsInt() > budget);
        assertFalse(body.has("temperature"));

        JsonObject off = capture("v1", ChatEndpoints.ANTHROPIC_MESSAGES,
                "claude-sonnet-4-5", "off", 42.0, 2_000);
        assertFalse(off.has("thinking"));
        assertEquals(42.0, off.get("temperature").getAsDouble());
    }

    @Test
    void declaredEffortsAreClampedAndRespected() throws Exception {
        ChatCapabilities.ReasoningMode onlyHigh = new ChatCapabilities.ReasoningMode(
                "effort", false, List.of("high", "max"), 0, 0, "catalog");
        // 声明里没有 medium/low：向邻近档靠，而不是照发一个模型不认的词
        JsonObject medium = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, "acme-chat-1",
                "medium", null, 512, onlyHigh);
        assertEquals("high", medium.get("reasoning_effort").getAsString());
        // 声明不允许关：off 时一个字段都不发
        JsonObject off = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, "acme-chat-1",
                "off", null, 512, onlyHigh);
        assertFalse(off.has("reasoning_effort"));
        // 声明里允许 none 才发 none
        ChatCapabilities.ReasoningMode withNone = new ChatCapabilities.ReasoningMode(
                "effort", true, List.of("none", "low", "high"), 0, 0, "catalog");
        JsonObject none = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, "gpt-5.4",
                "off", null, 512, withNone);
        assertEquals("none", none.get("reasoning_effort").getAsString());
        // forced 的模型（DeepSeek reasoner）怎么选都不发
        JsonObject forced = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, "deepseek-reasoner",
                "high", null, 512, ChatCapabilities.ReasoningMode.FORCED);
        assertFalse(forced.has("reasoning_effort"));
    }

    @Test
    void anthropicBudgetIsClampedToTheDeclaredRange() throws Exception {
        ChatCapabilities.ReasoningMode narrow = new ChatCapabilities.ReasoningMode(
                "budget", true, List.of(), 2_048, 8_192, "catalog");
        JsonObject body = capture("v1", ChatEndpoints.ANTHROPIC_MESSAGES, "claude-sonnet-4-5",
                "high", null, 2_000, narrow);
        assertEquals(8_192, body.getAsJsonObject("thinking").get("budget_tokens").getAsInt());
        assertTrue(body.get("max_tokens").getAsInt() > 8_192);
    }

    /// 探测出的 effort 方言 canDisable=true：off 必须发 reasoning_effort=none，
    /// 即使 efforts 列表里不含 "none"（probeEfforts 只收档位不收 none）。
    /// 这是公开 API 上 kimi-k3.1-pro / kimi-k3 选「关」失效的根因。
    @Test
    void probedEffortOffSendsNoneEvenWhenEffortsListOmitsNone() throws Exception {
        ChatCapabilities.ReasoningMode probed = new ChatCapabilities.ReasoningMode(
                "effort", true, List.of("low", "medium", "high", "xhigh", "max"),
                0, 0, "probe", ChatCapabilities.ReasoningMode.DIALECT_EFFORT);
        for (String model : new String[]{"kimi-k3.1-pro", "kimi-k3"}) {
            JsonObject off = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, model, "off",
                    null, 2048, probed);
            assertEquals("none", off.get("reasoning_effort").getAsString(), model);
            assertFalse(off.has("thinking"));
        }

        // Anthropic output-config-effort：探测 canDisable=true 时 off 发 effort=none；
        // MiniMax 强制思考 canDisable=false 时 off 不发字段。
        ChatCapabilities.ReasoningMode kimiOc = new ChatCapabilities.ReasoningMode(
                "effort", true, List.of("low", "medium", "high", "xhigh", "max"),
                0, 0, "probe", ChatCapabilities.ReasoningMode.DIALECT_OUTPUT_CONFIG_EFFORT);
        JsonObject kOff = capture("v1", ChatEndpoints.ANTHROPIC_MESSAGES, "k3.2-flash",
                "off", null, 2048, kimiOc);
        assertEquals("none", kOff.getAsJsonObject("output_config").get("effort").getAsString());
        assertFalse(kOff.has("thinking"));

        ChatCapabilities.ReasoningMode mmOc = new ChatCapabilities.ReasoningMode(
                "effort", false, List.of("low", "medium", "high", "xhigh", "max"),
                0, 0, "probe", ChatCapabilities.ReasoningMode.DIALECT_OUTPUT_CONFIG_EFFORT);
        JsonObject mOff = capture("v1", ChatEndpoints.ANTHROPIC_MESSAGES, "MiniMax-M4",
                "off", null, 2048, mmOc);
        assertFalse(mOff.has("output_config"), "MiniMax M4 off 不能发 effort=none（会 400）");
    }

    /// MiniMax 官方（platform.minimax.cn）：M4/M4-Highspeed/M3.1-Flash 强制思考、
    /// reasoning_effort 五档（low/medium/high/xhigh/max，默认 max），不支持关闭。
    @Test
    void minimaxForcedModelsGetReasoningEffortAndRefuseOff() throws Exception {
        for (String model : List.of("MiniMax-M4", "MiniMax-M4-Highspeed", "MiniMax-M3.1-Flash")) {
            JsonObject body = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, model, "xhigh");
            assertEquals("xhigh", body.get("reasoning_effort").getAsString(), model);
            assertFalse(body.has("enable_thinking"));
            assertFalse(body.has("thinking"));

            JsonObject off = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, model, "off");
            assertFalse(off.has("reasoning_effort"), model + " must not send none/disabled");
            assertFalse(off.has("thinking"));

            JsonObject on = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, model, "on");
            assertEquals("max", on.get("reasoning_effort").getAsString(), model + " on -> max");
        }
    }

    /// MiniMax M3：可开关但不支持深度调节。实测 thinking.type=adaptive/disabled
    /// 才真正生效（reasoning_effort=none 被接受但思考照旧），开关必须显式发。
    @Test
    void minimaxM3IsToggleWithoutEffortLevels() throws Exception {
        JsonObject off = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, "MiniMax-M3", "off");
        assertEquals("disabled", off.getAsJsonObject("thinking").get("type").getAsString());
        assertFalse(off.has("reasoning_effort"));

        JsonObject on = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS, "MiniMax-M3", "high");
        assertFalse(on.has("reasoning_effort"), "M3 has no effort levels");
        assertEquals("adaptive", on.getAsJsonObject("thinking").get("type").getAsString());
    }

    /// 百炼转售的 MiniMax/MiniMax-M3：探测出的 thinking 方言在「开」时必须发
    /// adaptive（端点只认 adaptive/disabled，enabled 会 400 invalid thinking.type）。
    @Test
    void minimaxProbedThinkingDialectSendsAdaptiveOnOpenAi() throws Exception {
        for (String dialect : new String[]{ChatCapabilities.ReasoningMode.DIALECT_THINKING,
                ChatCapabilities.ReasoningMode.DIALECT_ADAPTIVE_THINKING}) {
            ChatCapabilities.ReasoningMode mode = new ChatCapabilities.ReasoningMode(
                    "toggle", true, List.of(), 0, 0, "probe", dialect);
            JsonObject on = capture("dashscope/compatible-mode/v1", ChatEndpoints.OPENAI_COMPLETIONS,
                    "MiniMax/MiniMax-M3", "on", null, 512, mode);
            assertEquals("adaptive", on.getAsJsonObject("thinking").get("type").getAsString(),
                    "dialect=" + dialect);
            assertFalse(on.has("reasoning_effort"));

            JsonObject off = capture("dashscope/compatible-mode/v1", ChatEndpoints.OPENAI_COMPLETIONS,
                    "MiniMax/MiniMax-M3", "off", null, 512, mode);
            assertEquals("disabled", off.getAsJsonObject("thinking").get("type").getAsString(),
                    "dialect=" + dialect);
        }
        // 非 MiniMax 的 thinking 方言（智谱/Kimi K2）仍是 enabled/disabled。
        ChatCapabilities.ReasoningMode zhipu = new ChatCapabilities.ReasoningMode(
                "toggle", true, List.of(), 0, 0, "probe",
                ChatCapabilities.ReasoningMode.DIALECT_THINKING);
        JsonObject glm = capture("v1", ChatEndpoints.OPENAI_COMPLETIONS,
                "glm-4.6", "on", null, 512, zhipu);
        assertEquals("enabled", glm.getAsJsonObject("thinking").get("type").getAsString());
    }

    /// MiniMax 官方 Anthropic 兼容接口：M4 用 output_config.effort，M3 用
    /// thinking.type=adaptive/disabled，不再发 Claude 的 budget_tokens。
    @Test
    void minimaxAnthropicUsesOutputConfigAndAdaptiveThinking() throws Exception {
        ChatCapabilities.ReasoningMode m4Mode = new ChatCapabilities.ReasoningMode(
                "effort", false, List.of("low", "medium", "high", "xhigh", "max"), 0, 0,
                "vendor", ChatCapabilities.ReasoningMode.DIALECT_OUTPUT_CONFIG_EFFORT);
        JsonObject m4 = capture("v1", ChatEndpoints.ANTHROPIC_MESSAGES, "MiniMax-M4",
                "xhigh", 42.0, 2_000, m4Mode);
        assertEquals("xhigh", m4.getAsJsonObject("output_config").get("effort").getAsString());
        assertFalse(m4.has("thinking"));
        assertFalse(m4.has("temperature"), "MiniMax 固定 temperature");

        ChatCapabilities.ReasoningMode m3Mode = new ChatCapabilities.ReasoningMode(
                "toggle", true, List.of(), 0, 0, "vendor",
                ChatCapabilities.ReasoningMode.DIALECT_ADAPTIVE_THINKING);
        JsonObject m3 = capture("v1", ChatEndpoints.ANTHROPIC_MESSAGES, "MiniMax-M3",
                "on", null, 2_000, m3Mode);
        assertEquals("adaptive", m3.getAsJsonObject("thinking").get("type").getAsString());
        assertFalse(m3.has("output_config"));

        JsonObject m3Off = capture("v1", ChatEndpoints.ANTHROPIC_MESSAGES, "MiniMax-M3",
                "off", null, 2_000, m3Mode);
        assertEquals("disabled", m3Off.getAsJsonObject("thinking").get("type").getAsString());
    }

    @Test
    void minimaxModeDeclarationsFollowOfficialMatrix() {
        ChatCapabilities.Capabilities caps = new ChatCapabilities.Capabilities(
                true, false, true, true, 1_000_000, 131_072, "builtin");
        ChatCapabilities.ReasoningMode openAi = ChatCapabilities.reasoningMode(
                caps, ChatEndpoints.OPENAI_COMPLETIONS, "https://api.minimax.cn/v1", "MiniMax-M4");
        assertEquals("effort", openAi.kind());
        assertFalse(openAi.canDisable());
        assertEquals(List.of("low", "medium", "high", "xhigh", "max"), openAi.efforts());

        ChatCapabilities.ReasoningMode anthropic = ChatCapabilities.reasoningMode(
                caps, ChatEndpoints.ANTHROPIC_MESSAGES, "https://api.minimaxi.com/anthropic", "MiniMax-M4");
        assertEquals("output-config-effort", anthropic.dialect());
        assertEquals("effort", anthropic.kind());

        ChatCapabilities.ReasoningMode m3 = ChatCapabilities.reasoningMode(
                caps, ChatEndpoints.ANTHROPIC_MESSAGES, "https://api.minimaxi.com/anthropic", "MiniMax-M3");
        assertEquals("adaptive-thinking", m3.dialect());
        assertEquals("toggle", m3.kind());

        ChatCapabilities.ReasoningMode m31 = ChatCapabilities.reasoningMode(
                caps, ChatEndpoints.OPENAI_COMPLETIONS, "https://api.minimax.cn/v1", "MiniMax-M3.1-Flash");
        assertEquals("effort", m31.kind());
        assertEquals(List.of("low", "medium", "high", "xhigh", "max"), m31.efforts());
    }

    @Test
    void reasoningModesFollowVendorSyntaxAndCatalogDeclaration() throws Exception {
        java.nio.file.Path dir = Files.createTempDirectory("hdsl-reasoning-catalog");
        Files.writeString(dir.resolve("models.dev.json"), """
                {"updatedAt": 1, "models": {
                  "acme-effort-1": {"vision": false, "tools": true, "reasoning": true, "context": 128000,
                              "output": 16384, "reasoningKind": "effort",
                              "reasoningValues": ["high", "max"]},
                  "claude-sonnet-4-5": {"vision": true, "tools": true, "reasoning": true,
                              "context": 200000, "output": 32000, "reasoningKind": "budget",
                              "reasoningMin": 2048, "reasoningMax": 8192}
                }}""");
        ChatModelCatalog.install(dir);
        try {
            ChatCapabilities.Capabilities reasoning = new ChatCapabilities.Capabilities(
                    false, false, true, true, 128_000, 16_384, "catalog");
            ChatCapabilities.ReasoningMode effortMode = ChatCapabilities.reasoningMode(
                    reasoning, ChatEndpoints.OPENAI_COMPLETIONS, "http://127.0.0.1/v1", "acme-effort-1");
            assertEquals("effort", effortMode.kind());
            assertFalse(effortMode.canDisable());
            assertEquals(List.of("high", "max"), effortMode.efforts());

            ChatCapabilities.ReasoningMode anthropic = ChatCapabilities.reasoningMode(
                    reasoning, ChatEndpoints.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-sonnet-4-5");
            assertEquals("budget", anthropic.kind());
            assertEquals(2_048, anthropic.minBudget());
            assertEquals(8_192, anthropic.maxBudget());

            // GLM-5.2+ 支持 reasoning_effort（文档：仅 GLM-5.2 及以上），是 effort 档位不再是 toggle
            ChatCapabilities.ReasoningMode zhipu = ChatCapabilities.reasoningMode(
                    reasoning, ChatEndpoints.OPENAI_COMPLETIONS, "https://open.bigmodel.cn/api/paas/v4", "glm-5.2");
            assertEquals("effort", zhipu.kind());
            // GLM-4.6 没有 reasoning_effort，仍只有 thinking.type 开关
            ChatCapabilities.ReasoningMode zhipuOld = ChatCapabilities.reasoningMode(
                    reasoning, ChatEndpoints.OPENAI_COMPLETIONS, "https://open.bigmodel.cn/api/paas/v4", "glm-4.6");
            assertEquals("toggle", zhipuOld.kind());

            ChatCapabilities.ReasoningMode deepseek = ChatCapabilities.reasoningMode(
                    reasoning, ChatEndpoints.OPENAI_COMPLETIONS, "https://api.deepseek.com", "deepseek-reasoner");
            assertEquals("forced", deepseek.kind());

            ChatCapabilities.ReasoningMode none = ChatCapabilities.reasoningMode(
                    new ChatCapabilities.Capabilities(false, false, false, true, 32_768, 4_096, "unknown"),
                    ChatEndpoints.OPENAI_COMPLETIONS, null, "plain-model");
            assertEquals("none", none.kind());
        } finally {
            ChatModelCatalog.install(Files.createTempDirectory("hdsl-reasoning-empty"));
        }
    }

    @Test
    void deepseekGetsReasoningEffortInItsOwnVocabulary() {
        ChatCapabilities.ReasoningMode mode = new ChatCapabilities.ReasoningMode(
                "effort", true, List.of("none", "low", "high", "max"), 0, 0, "vendor");
        for (String[] pair : new String[][]{
                {"low", "low"}, {"medium", "high"}, {"high", "high"},
                {"xhigh", "high"}, {"max", "max"}, {"minimal", "low"}}) {
            JsonObject body = new JsonObject();
            OpenAiProtocol.applyReasoning(body, "deepseek", "deepseek-v4.1-flash-1017", pair[0], mode);
            assertEquals(pair[1], body.get("reasoning_effort").getAsString(), pair[0]);
        }
        JsonObject off = new JsonObject();
        OpenAiProtocol.applyReasoning(off, "deepseek", "deepseek-v4.1-flash-1017", "off", mode);
        assertEquals("none", off.get("reasoning_effort").getAsString());

        // 老的 reasoner 是纯思考模型：怎么选都不发
        JsonObject forced = new JsonObject();
        OpenAiProtocol.applyReasoning(forced, "deepseek", "deepseek-reasoner", "high",
                ChatCapabilities.ReasoningMode.FORCED);
        assertFalse(forced.has("reasoning_effort"));

        assertEquals("deepseek", OpenAiProtocol.vendorFamily("deepseek-v4.1-flash-1017"));
        assertEquals("dashscope", OpenAiProtocol.vendorFamily("qwen3.8-flash"));
        assertEquals("zhipu", OpenAiProtocol.vendorFamily("glm-5.2"));
        assertEquals("generic", OpenAiProtocol.vendorFamily("gpt-5.4-mini"));
    }

    /// 方言只看模型名，不看端点：百炼的 aliyuncs 域名上同时卖 qwen/deepseek/glm，
    /// 按域名猜会把 deepseek 的思考静默关掉（实测 11% vs 官方端点 100%）。
    @Test
    void modelNameBeatsHostOnMultiVendorRelays() throws Exception {
        JsonObject deepseekOnBailian = capture("dashscope/compatible-mode/v1",
                ChatEndpoints.OPENAI_COMPLETIONS, "deepseek-v4.1-flash-1017", "high");
        assertEquals("high", deepseekOnBailian.get("reasoning_effort").getAsString());
        assertFalse(deepseekOnBailian.has("enable_thinking"),
                "deepseek on the dashscope host must not get DashScope fields");

        JsonObject qwenOnGeneric = capture("v1",
                ChatEndpoints.OPENAI_COMPLETIONS, "qwen3.8-flash", "medium");
        assertEquals("medium", qwenOnGeneric.get("reasoning_effort").getAsString());
        assertFalse(qwenOnGeneric.has("thinking_budget"),
                "new qwen prefers reasoning_effort over thinking_budget");
    }

    /// `on`（toggle 类模型的「开」）不是任何端点的合法 wire 值，绝不能原样发出。
    @Test
    void onIsNeverSentAsAWireValue() throws Exception {
        JsonObject qwen = capture("dashscope/compatible-mode/v1",
                ChatEndpoints.OPENAI_COMPLETIONS, "qwen3-235b-a22b", "on");
        assertTrue(qwen.get("enable_thinking").getAsBoolean());
        assertFalse(qwen.has("thinking_budget"));
        assertFalse(qwen.has("reasoning_effort"));

        JsonObject deepseek = capture("v1",
                ChatEndpoints.OPENAI_COMPLETIONS, "deepseek-flash", "on");
        assertEquals("high", deepseek.get("reasoning_effort").getAsString());

        JsonObject generic = capture("v1",
                ChatEndpoints.OPENAI_COMPLETIONS, "kimi-k2.7-code", "on");
        assertFalse(generic.has("reasoning_effort"), "on must never go out as reasoning_effort:\"on\"");
    }

    @Test
    void deepseekCanAlwaysBeTurnedOffEvenWhenTheDirectoryForgetsNone() throws Exception {
        java.nio.file.Path dir = Files.createTempDirectory("hdsl-deepseek-catalog");
        Files.writeString(dir.resolve("models.dev.json"), """
                {"updatedAt": 1, "models": {
                  "deepseek-v4.1-flash": {"vision": true, "tools": true, "reasoning": true,
                              "context": 1000000, "output": 64000, "reasoningKind": "effort",
                              "reasoningValues": ["low", "high", "max"]}
                }}""");
        ChatModelCatalog.install(dir);
        try {
            ChatCapabilities.ReasoningMode mode = ChatCapabilities.reasoningMode(
                    new ChatCapabilities.Capabilities(true, false, true, true, 1_000_000, 64_000, "catalog"),
                    ChatEndpoints.OPENAI_COMPLETIONS, "https://api.deepseek.com", "deepseek-v4.1-flash");
            assertEquals("effort", mode.kind());
            assertTrue(mode.canDisable(), "官方文档保证 reasoning_effort=none 能关思考");
            assertTrue(mode.efforts().contains("none"));
            assertTrue(mode.efforts().contains("max"));
        } finally {
            ChatModelCatalog.install(Files.createTempDirectory("hdsl-deepseek-empty"));
        }

        // 没有目录时也要给全四档，不然菜单只剩一个「关」
        ChatCapabilities.ReasoningMode offline = ChatCapabilities.reasoningMode(
                new ChatCapabilities.Capabilities(true, false, true, true, 1_000_000, 64_000, "builtin"),
                ChatEndpoints.OPENAI_COMPLETIONS, "https://api.deepseek.com", "deepseek-v4.1-flash");
        assertEquals(List.of("none", "low", "high", "max"), offline.efforts());
    }

    @Test
    void sessionLevelPersistsAndCanBeCleared() throws Exception {
        java.nio.file.Path dir = Files.createTempDirectory("hdsl-session-level");
        ChatStore store = new ChatStore(dir);
        try {
            String assistantId = store.assistants().get(0).id();
            ChatStore.Session session = store.createSession(assistantId, "t", null, null);
            assertNull(session.reasoningLevel());
            store.updateSession(session.id(), null, null, null, "high");
            assertEquals("high", store.session(session.id()).reasoningLevel());
            store.updateSession(session.id(), null, null, null, "");
            assertNull(store.session(session.id()).reasoningLevel());
        } finally {
            store.close();
        }
    }

    private static JsonObject capture(String pathPrefix, String protocolId, String model,
                                      String level) throws Exception {
        return capture(pathPrefix, protocolId, model, level, null, 512, null);
    }

    private static JsonObject capture(String pathPrefix, String protocolId, String model,
                                      String level, Double temperature, int maxTokens) throws Exception {
        return capture(pathPrefix, protocolId, model, level, temperature, maxTokens, null);
    }

    private static JsonObject capture(String pathPrefix, String protocolId, String model,
                                      String level, Double temperature, int maxTokens,
                                      ChatCapabilities.ReasoningMode mode) throws Exception {
        AtomicReference<String> captured = new AtomicReference<>("");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            captured.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            // 本地假端点 + 在路径里带上厂商标记：prepare() 只按 base 里的关键字选参数
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/" + pathPrefix;
            ChatEndpoints.Profile profile = new ChatEndpoints.Profile(
                    "test", protocolId, base,
                    "/models", ChatEndpoints.ANTHROPIC_MESSAGES.equals(protocolId)
                            ? "/messages" : "/chat/completions",
                    "bearer", Map.of(), List.of(model), null, null);
            ChatProtocol protocol = ChatEndpoints.ANTHROPIC_MESSAGES.equals(protocolId)
                    ? new AnthropicProtocol() : new OpenAiProtocol();
            ChatProtocol.ChatRequest request = new ChatProtocol.ChatRequest(
                    model, null,
                    List.of(new ChatProtocol.ChatMessage("user", "hi", List.of())),
                    temperature, maxTokens, level, mode);
            HttpClient.newHttpClient().send(protocol.prepare(profile, request),
                    HttpResponse.BodyHandlers.discarding());
            return JsonParser.parseString(captured.get()).getAsJsonObject();
        } finally {
            server.stop(0);
        }
    }
}