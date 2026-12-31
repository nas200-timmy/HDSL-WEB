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

import com.google.gson.JsonObject;
import org.hdsl.rescue.core.ModelConnection;
import org.hdsl.rescue.core.ReasoningMode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The thinking-level request fields, matching the panel chat's protocol
/// adapters: OpenAI-compatible `reasoning_effort`, DeepSeek's mapping, Zhipu's
/// `thinking.type`, DashScope's `enable_thinking` + budget, and Anthropic's
/// `thinking.budget_tokens` with a raised `max_tokens`.
class ReasoningParamsTest {

    private static final ReasoningMode EFFORT_LOW_MED_HIGH =
            new ReasoningMode("effort", true, List.of("low", "medium", "high"), 0, 0, "catalog");

    private static JsonObject body() {
        return new JsonObject();
    }

    @Test
    void noLevelLeavesTheBodyUntouched() {
        JsonObject b = body();
        ReasoningParams.applyOpenAi(b, "https://api.openai.com", "gpt-5", null, EFFORT_LOW_MED_HIGH);
        ReasoningParams.applyOpenAi(b, "https://api.openai.com", "gpt-5", "", EFFORT_LOW_MED_HIGH);
        assertTrue(b.entrySet().isEmpty(), b.toString());
        assertFalse(ReasoningParams.active(
                new ModelConnection("openai", "https://api.openai.com", "k", "gpt-5")));
    }

    @Test
    void genericEndpointSendsReasoningEffortMappedToDeclaredValues() {
        JsonObject b = body();
        ReasoningParams.applyOpenAi(b, "https://api.openai.com", "gpt-5", "high", EFFORT_LOW_MED_HIGH);
        assertEquals("high", b.get("reasoning_effort").getAsString());

        // xhigh not declared -> falls to the nearest declared value (high)
        JsonObject c = body();
        ReasoningParams.applyOpenAi(c, "https://api.openai.com", "gpt-5", "xhigh", EFFORT_LOW_MED_HIGH);
        assertEquals("high", c.get("reasoning_effort").getAsString());

        // off with a model that knows none -> none
        JsonObject d = body();
        ReasoningParams.applyOpenAi(d, "https://api.example.com", "m",
                "off", new ReasoningMode("effort", true, List.of("none", "low", "high"), 0, 0, "vendor"));
        assertEquals("none", d.get("reasoning_effort").getAsString());

        // off with unknown declaration -> nothing (relays reject unknown values)
        JsonObject e = body();
        ReasoningParams.applyOpenAi(e, "https://api.example.com", "m", "off", null);
        assertTrue(e.entrySet().isEmpty());

        // off with a model that cannot disable -> nothing
        JsonObject f = body();
        ReasoningParams.applyOpenAi(f, "https://api.example.com", "m", "off",
                new ReasoningMode("effort", false, List.of("low", "high"), 0, 0, "catalog"));
        assertTrue(f.entrySet().isEmpty());
    }

    @Test
    void deepSeekOfficialMapsMediumAndXhigh() {
        JsonObject low = body();
        ReasoningParams.applyOpenAi(low, "https://api.deepseek.com", "deepseek-chat", "minimal", null);
        assertEquals("low", low.get("reasoning_effort").getAsString());

        JsonObject med = body();
        ReasoningParams.applyOpenAi(med, "https://api.deepseek.com", "deepseek-chat", "medium", null);
        assertEquals("high", med.get("reasoning_effort").getAsString());

        JsonObject xh = body();
        ReasoningParams.applyOpenAi(xh, "https://api.deepseek.com", "deepseek-chat", "xhigh", null);
        assertEquals("high", xh.get("reasoning_effort").getAsString());

        JsonObject max = body();
        ReasoningParams.applyOpenAi(max, "https://api.deepseek.com", "deepseek-chat", "max", null);
        assertEquals("max", max.get("reasoning_effort").getAsString());

        JsonObject off = body();
        ReasoningParams.applyOpenAi(off, "https://api.deepseek.com", "deepseek-chat", "off", null);
        assertEquals("none", off.get("reasoning_effort").getAsString());
    }

    @Test
    void zhipuUsesThinkingType() {
        JsonObject on = body();
        ReasoningParams.applyOpenAi(on, "https://open.bigmodel.cn/api/paas/v4", "glm-4.6", "high", null);
        assertEquals("enabled", on.getAsJsonObject("thinking").get("type").getAsString());

        JsonObject off = body();
        ReasoningParams.applyOpenAi(off, "https://open.bigmodel.cn/api/paas/v4", "glm-4.6", "off", null);
        assertEquals("disabled", off.getAsJsonObject("thinking").get("type").getAsString());
    }

    @Test
    void qwenBehindGenericRelayAlsoGetsDashscopeThinkingFields() {
        // 支持 reasoning_effort 的新千问（qwen4-max）优先走 reasoning_effort；老款（qwen3-max）才走预算方言
        JsonObject on = body();
        ReasoningParams.applyOpenAi(on, "https://relay.example.com/v1", "qwen4-max", "high", null);
        assertEquals("high", on.get("reasoning_effort").getAsString());
        assertFalse(on.has("enable_thinking"));
        assertFalse(on.has("thinking_budget"));

        JsonObject legacyOn = body();
        ReasoningParams.applyOpenAi(legacyOn, "https://relay.example.com/v1", "qwen3-max", "high", null);
        assertTrue(legacyOn.get("enable_thinking").getAsBoolean());
        assertFalse(legacyOn.has("reasoning_effort"), "legacy qwen budget fallback: no mixed dialect");

        // 带厂商前缀与小写变体也认得出来
        JsonObject prefixed = body();
        ReasoningParams.applyOpenAi(prefixed, "https://relay.example.com/v1", "alibaba/Qwen3-Max", "low", null);
        assertTrue(prefixed.get("enable_thinking").getAsBoolean());
        assertEquals(4096, prefixed.get("thinking_budget").getAsInt());
        assertFalse(prefixed.has("reasoning_effort"));

        // off：只发 enable_thinking=false，不带 reasoning_effort（同款 400 风险）
        JsonObject off = body();
        ReasoningParams.applyOpenAi(off, "https://relay.example.com/v1", "qwen3-max", "off",
                new ReasoningMode("effort", true, List.of("low", "medium", "xhigh"), 0, 0, "catalog"));
        assertFalse(off.get("enable_thinking").getAsBoolean());
        assertFalse(off.has("reasoning_effort"));
        JsonObject effOff = body();
        ReasoningParams.applyOpenAi(effOff, "https://relay.example.com/v1", "qwen4-max", "off",
                new ReasoningMode("effort", true, List.of("low", "high", "xhigh"), 0, 0, "probe"));
        assertEquals("none", effOff.get("reasoning_effort").getAsString());
        assertFalse(off.has("thinking_budget"));

        // 非 qwen 模型不受影响：只有标准 reasoning_effort
        JsonObject other = body();
        ReasoningParams.applyOpenAi(other, "https://relay.example.com/v1", "gpt-5", "high", null);
        assertEquals("high", other.get("reasoning_effort").getAsString());
        assertFalse(other.has("enable_thinking"));
        assertFalse(other.has("thinking_budget"));

        assertTrue(ReasoningParams.isQwenModel("qwq-32b"));
        assertTrue(ReasoningParams.isQwenModel("QVQ-max"));
        assertFalse(ReasoningParams.isQwenModel("deepseek-v4.1-flash"));
        assertFalse(ReasoningParams.isQwenModel(null));
    }

    /// 档位映射按规范阶梯找最近档：并列取较高档（medium 在 [low, high] 上落
    /// high，与 DeepSeek 官方 medium→high 一致）；阶梯外的词回退到声明的中位，
    /// 不再取最后一个（声明不保证有序）。
    @Test
    void effortMappingUsesTheLadderWithHigherTiesAndMiddleFallback() {
        ReasoningMode lowHigh = new ReasoningMode("effort", true, List.of("low", "high"), 0, 0, "catalog");
        JsonObject tie = body();
        ReasoningParams.applyOpenAi(tie, "https://relay.example.com/v1", "some-model", "medium", lowHigh);
        assertEquals("high", tie.get("reasoning_effort").getAsString());

        JsonObject down = body();
        ReasoningParams.applyOpenAi(down, "https://relay.example.com/v1", "some-model", "minimal", lowHigh);
        assertEquals("low", down.get("reasoning_effort").getAsString());

        ReasoningMode unsorted = new ReasoningMode("effort", true,
                List.of("max", "low", "high"), 0, 0, "catalog");
        JsonObject unknown = body();
        ReasoningParams.applyOpenAi(unknown, "https://relay.example.com/v1", "some-model", "custom-level", unsorted);
        assertEquals("low", unknown.get("reasoning_effort").getAsString(),
                "a word off the ladder falls back to the middle of the declaration");
    }

    @Test
    void dashscopeUsesEnableThinkingAndBudget() {
        JsonObject on = body();
        ReasoningParams.applyOpenAi(on, "https://dashscope.aliyuncs.com/compatible-mode/v1",
                "qwen3-max", "high", null);
        assertTrue(on.get("enable_thinking").getAsBoolean());
        assertEquals(262_144, on.get("thinking_budget").getAsInt(), "high 对应官方高档区间（16385~262144）");

        JsonObject off = body();
        ReasoningParams.applyOpenAi(off, "https://dashscope.aliyuncs.com/compatible-mode/v1",
                "qwen3-max", "off", null);
        assertFalse(off.get("enable_thinking").getAsBoolean());
    }

    /// 探测出的方言压过模型名推断：同一个 qwen 模型在只认 reasoning_effort
    /// 的端点上也按探测结果发字段。
    @Test
    void probedDialectOverridesModelNameInference() {
        ReasoningMode effortDialect = new ReasoningMode("effort", true,
                List.of("low", "medium", "high"), 0, 0, "probe", "effort");
        JsonObject effort = body();
        ReasoningParams.applyOpenAi(effort, "https://relay.example.com/v1", "qwen4-35b-a3b",
                "high", effortDialect);
        assertEquals("high", effort.get("reasoning_effort").getAsString());
        assertFalse(effort.has("enable_thinking"));
        assertFalse(effort.has("thinking_budget"));

        ReasoningMode toggle = new ReasoningMode("toggle", true, List.of(), 0, 0, "probe",
                "dashscope-toggle");
        JsonObject on = body();
        ReasoningParams.applyOpenAi(on, "https://relay.example.com/v1", "qwen4-35b-a3b", "on", toggle);
        assertTrue(on.get("enable_thinking").getAsBoolean());
        assertFalse(on.has("thinking_budget"));

        ReasoningMode thinking = new ReasoningMode("toggle", true, List.of(), 0, 0, "probe", "thinking");
        JsonObject type = body();
        ReasoningParams.applyOpenAi(type, "https://relay.example.com/v1", "qwen4-35b-a3b", "high", thinking);
        assertEquals("enabled", type.getAsJsonObject("thinking").get("type").getAsString());
        assertFalse(type.has("enable_thinking"));
        assertFalse(type.has("reasoning_effort"));
    }

    /// The model name beats the host name: one relay serves several vendors'
    /// models through a single URL. A deepseek model on an aliyuncs relay must
    /// still get DeepSeek's `reasoning_effort` — the relay's deepseek channel
    /// ignores `enable_thinking`, leaving thinking silently off (the live
    /// symptom: 11% thinking via relay vs 100% via the official endpoint).
    @Test
    void modelNameBeatsHostNameOnMultiVendorRelays() {
        String relay = "https://token-plan.cn-beijing.maas.aliyuncs.com/compatible-mode/v1";

        JsonObject deepseek = body();
        ReasoningParams.applyOpenAi(deepseek, relay, "deepseek-v4.1-flash-1017", "high", null);
        assertEquals("high", deepseek.get("reasoning_effort").getAsString());
        assertFalse(deepseek.has("enable_thinking"),
                "a deepseek model must not get DashScope fields just because the relay is aliyuncs");
        assertFalse(deepseek.has("thinking_budget"));

        // …and the off level speaks the same dialect.
        JsonObject off = body();
        ReasoningParams.applyOpenAi(off, relay, "deepseek-v4.1-flash-1017", "off", null);
        assertEquals("none", off.get("reasoning_effort").getAsString());
        assertFalse(off.has("enable_thinking"));

        // GLM-5.3 on the relay: thinking.type 开关 + reasoning_effort 强度（GLM-5.2+ 才支持）
        JsonObject glm = body();
        ReasoningParams.applyOpenAi(glm, relay, "glm-5.3", "high", null);
        assertEquals("enabled", glm.getAsJsonObject("thinking").get("type").getAsString());
        assertEquals("high", glm.get("reasoning_effort").getAsString());
        assertFalse(glm.has("enable_thinking"));

        // A qwen model on the same relay gets ONLY the DashScope fields — never
        // both dialects (Bailian rejects `reasoning_effort` + `thinking_budget`
        // together with a 400).
        JsonObject qwen = body();
        ReasoningParams.applyOpenAi(qwen, relay, "qwen3-max", "high", null);
        assertTrue(qwen.get("enable_thinking").getAsBoolean());
        assertFalse(qwen.has("reasoning_effort"),
                "no mixed dialect: DashScope fields only");
    }

    /// The endpoint URL is never consulted for the dialect. Bailian sells
    /// deepseek/glm/kimi/minimax on the dashscope host itself, so a
    /// host-based guess would send DashScope fields to models that do not
    /// speak them.
    @Test
    void theDashscopeHostSellsOtherVendorsModelsToo() {
        String bailian = "https://dashscope.aliyuncs.com/compatible-mode/v1";

        // deepseek on the dashscope host still gets DeepSeek's field.
        JsonObject deepseek = body();
        ReasoningParams.applyOpenAi(deepseek, bailian, "deepseek-v4-pro", "high", null);
        assertEquals("high", deepseek.get("reasoning_effort").getAsString());
        assertFalse(deepseek.has("enable_thinking"));

        // minimax/mimo names declare no vendor: the generic field, not
        // the DashScope extensions a host guess would send.
        for (String model : List.of("MiniMax-M2.7", "mimo-v2.5-pro")) {
            JsonObject other = body();
            ReasoningParams.applyOpenAi(other, bailian, model, "high", null);
            assertEquals("high", other.get("reasoning_effort").getAsString(), model);
            assertFalse(other.has("enable_thinking"), model);
            assertFalse(other.has("thinking"), model);
        }
    }

    /// Kimi 两种方言（platform.kimi.com/docs/api/chat）：K3 系列始终开启思考、
    /// 只认顶层 reasoning_effort（low/high/max，默认 max）；K2.6/K2.7 是
    /// thinking.type 开关（默认 enabled，传 disabled 可关），没有 effort 档位。
    @Test
    void kimiK3UsesReasoningEffortWhileK2UsesThinkingType() {
        JsonObject k3 = body();
        ReasoningParams.applyOpenAi(k3, "https://api.moonshot.cn/v1", "kimi-k3.1-pro", "high", null);
        assertEquals("high", k3.get("reasoning_effort").getAsString());
        assertFalse(k3.has("thinking"), "K3 must not send the thinking object");

        JsonObject k3On = body();
        ReasoningParams.applyOpenAi(k3On, "https://api.moonshot.cn/v1", "kimi-k3", "on", null);
        assertEquals("max", k3On.get("reasoning_effort").getAsString());

        JsonObject k3Off = body();
        ReasoningParams.applyOpenAi(k3Off, "https://api.moonshot.cn/v1", "kimi-k3", "off",
                new ReasoningMode("effort", false, List.of("low", "high", "max"), 0, 0, "catalog"));
        assertTrue(k3Off.entrySet().isEmpty(), "K3 cannot disable thinking: nothing sent");

        JsonObject k27 = body();
        ReasoningParams.applyOpenAi(k27, "https://api.moonshot.cn/v1", "kimi-k2.7-code", "high", null);
        assertEquals("enabled", k27.getAsJsonObject("thinking").get("type").getAsString());
        assertFalse(k27.has("reasoning_effort"));

        JsonObject k27Off = body();
        ReasoningParams.applyOpenAi(k27Off, "https://api.moonshot.cn/v1", "kimi-k2.7-code", "off", null);
        assertEquals("disabled", k27Off.getAsJsonObject("thinking").get("type").getAsString());

        assertEquals("kimi", ReasoningParams.vendorFamily("kimi-k3.1-pro"));
        assertEquals("kimi", ReasoningParams.vendorFamily("moonshot/kimi-k2.7-code"));
        assertTrue(ReasoningParams.isKimiK3("kimi-k3"));
        assertFalse(ReasoningParams.isKimiK3("kimi-k2.7-code"));
        assertTrue(ReasoningParams.supportsZhipuEffort("glm-5.2"));
        assertFalse(ReasoningParams.supportsZhipuEffort("glm-4.6"));
    }

    /// `on` 是 toggle 类模型菜单里的「开」，不是任何端点的合法 wire 值：qwen →
    /// 只开不设预算；deepseek → 官方默认档 high；认不出方言的模型 → 不发字段。
    @Test
    void onIsNeverSentAsAWireValue() {
        JsonObject qwen = body();
        ReasoningParams.applyOpenAi(qwen, "https://dashscope.aliyuncs.com/compatible-mode/v1",
                "qwen4-max", "on", null);
        assertEquals("high", qwen.get("reasoning_effort").getAsString(), "qwen4-max on uses official default effort high");
        assertFalse(qwen.has("thinking_budget"));

        JsonObject deepseek = body();
        ReasoningParams.applyOpenAi(deepseek, "https://api.deepseek.com", "deepseek-flash", "on", null);
        assertEquals("high", deepseek.get("reasoning_effort").getAsString());

        JsonObject generic = body();
        ReasoningParams.applyOpenAi(generic, "https://relay.example.com/v1", "some-unknown-model", "on", null);
        assertTrue(generic.entrySet().isEmpty(), "on must never go out as reasoning_effort:\"on\"");
    }

    @Test
    void aModeThatCannotUseThinkingNeverSendsAnything() {
        JsonObject b = body();
        ReasoningParams.applyOpenAi(b, "https://api.openai.com", "o3", "high", ReasoningMode.FORCED);
        assertTrue(b.entrySet().isEmpty());
        ReasoningParams.applyOpenAi(b, "https://api.openai.com", "gpt-4o", "high", ReasoningMode.NONE);
        assertTrue(b.entrySet().isEmpty());
    }

    @Test
    void anthropicEnabledThinkingRaisesMaxTokensAndSendsBudget() {
        JsonObject b = body();
        int maxTokens = ReasoningParams.applyAnthropic(b, 8192, "claude-sonnet-4-5", "low",
                new ReasoningMode("budget", true, List.of(), 1024, 32768, "vendor"));
        assertEquals(1024, b.getAsJsonObject("thinking").get("budget_tokens").getAsInt());
        assertEquals("enabled", b.getAsJsonObject("thinking").get("type").getAsString());
        assertEquals(8192, maxTokens, "default 8192 already exceeds 1024 + 1024");

        JsonObject high = body();
        int highMax = ReasoningParams.applyAnthropic(high, 8192, "claude-sonnet-4-5", "xhigh",
                new ReasoningMode("budget", true, List.of(), 1024, 32768, "vendor"));
        assertEquals(32768, high.getAsJsonObject("thinking").get("budget_tokens").getAsInt());
        assertEquals(32768 + 1024, highMax, "max_tokens must exceed the thinking budget");
    }

    @Test
    void anthropicOffOrOldModelsDoNotEnableThinking() {
        JsonObject off = body();
        int max1 = ReasoningParams.applyAnthropic(off, 8192, "claude-sonnet-4-5", "off",
                new ReasoningMode("budget", true, List.of(), 1024, 32768, "vendor"));
        assertFalse(off.has("thinking"));
        assertEquals(8192, max1);

        JsonObject old = body();
        int max2 = ReasoningParams.applyAnthropic(old, 8192, "claude-3-5-sonnet", "high",
                new ReasoningMode("budget", true, List.of(), 1024, 32768, "vendor"));
        assertFalse(old.has("thinking"), "Claude 3.5 does not support extended thinking");
        assertEquals(8192, max2);

        JsonObject unknown = body();
        ReasoningParams.applyAnthropic(unknown, 8192, "some-model", "high", null);
        assertFalse(unknown.has("thinking"));

        assertTrue(ReasoningParams.supportsAnthropicThinking("claude-opus-4-1"));
        assertTrue(ReasoningParams.supportsAnthropicThinking("claude-3-7-sonnet"));
        assertTrue(ReasoningParams.supportsAnthropicThinking("my-thinking-model"));
        assertFalse(ReasoningParams.supportsAnthropicThinking("claude-3-opus"));

        // Qwen behind an Anthropic-protocol relay gets the thinking block too
        // (the relay translates it into the DashScope extension fields).
        JsonObject qwen = body();
        int qwenMax = ReasoningParams.applyAnthropic(qwen, 8192, "qwen3.7-plus", "high",
                new ReasoningMode("effort", true, List.of("low", "medium", "high"), 0, 0, "builtin"));
        assertEquals("enabled", qwen.getAsJsonObject("thinking").get("type").getAsString());
        assertEquals(16384, qwen.getAsJsonObject("thinking").get("budget_tokens").getAsInt());
        assertEquals(16384 + 1024, qwenMax);
        assertTrue(ReasoningParams.supportsAnthropicThinking("qwen4-max"));
    }

    /// MiniMax 官方（platform.minimax.cn）：M4/M4-Highspeed/M3.1-Flash 强制思考、
    /// reasoning_effort 五档，off 不发；M3 可开关（none 跳过）。
    @Test
    void minimaxFollowsOfficialOpenAiAndAnthropicMatrix() {
        ReasoningMode forced = new ReasoningMode("effort", false,
                List.of("low", "medium", "high", "xhigh", "max"), 0, 0, "vendor");
        JsonObject xhigh = body();
        ReasoningParams.applyOpenAi(xhigh, "https://api.minimax.cn/v1", "MiniMax-M4", "xhigh", forced);
        assertEquals("xhigh", xhigh.get("reasoning_effort").getAsString());
        assertFalse(xhigh.has("thinking"));

        JsonObject off = body();
        ReasoningParams.applyOpenAi(off, "https://api.minimax.cn/v1", "MiniMax-M4", "off", forced);
        assertFalse(off.has("reasoning_effort"));
        assertFalse(off.has("thinking"));

        JsonObject on = body();
        ReasoningParams.applyOpenAi(on, "https://api.minimax.cn/v1", "MiniMax-M4", "on", forced);
        assertEquals("max", on.get("reasoning_effort").getAsString());

        ReasoningMode toggle = new ReasoningMode("toggle", true, List.of(), 0, 0, "vendor");
        JsonObject m3Off = body();
        ReasoningParams.applyOpenAi(m3Off, "https://api.minimax.cn/v1", "MiniMax-M3", "off", toggle);
        assertEquals("disabled", m3Off.getAsJsonObject("thinking").get("type").getAsString());
        assertFalse(m3Off.has("reasoning_effort"));
        JsonObject m3On = body();
        ReasoningParams.applyOpenAi(m3On, "https://api.minimax.cn/v1", "MiniMax-M3", "high", toggle);
        assertFalse(m3On.has("reasoning_effort"));
        assertEquals("adaptive", m3On.getAsJsonObject("thinking").get("type").getAsString());

        // Anthropic 兼容接口：M4 用 output_config.effort，M3 用 thinking.type=adaptive/disabled。
        JsonObject anthropicM4 = body();
        int max = ReasoningParams.applyAnthropic(anthropicM4, 8192, "MiniMax-M4", "high", forced);
        assertEquals("high", anthropicM4.getAsJsonObject("output_config").get("effort").getAsString());
        assertFalse(anthropicM4.has("thinking"));
        assertEquals(8192, max, "output_config effort does not raise max_tokens");

        JsonObject anthropicM3 = body();
        ReasoningParams.applyAnthropic(anthropicM3, 8192, "MiniMax-M3", "on", toggle);
        assertEquals("adaptive", anthropicM3.getAsJsonObject("thinking").get("type").getAsString());
        assertFalse(anthropicM3.has("budget_tokens"));
        assertFalse(anthropicM3.getAsJsonObject("thinking").has("budget_tokens"));
    }

    /// 百炼转售的 MiniMax/MiniMax-M3：探测出的 thinking 方言在「开」时必须发
    /// adaptive（端点只认 adaptive/disabled，enabled 会 400 invalid thinking.type）。
    @Test
    void minimaxProbedThinkingDialectSendsAdaptiveOnOpenAi() {
        for (String dialect : new String[]{ReasoningMode.DIALECT_THINKING,
                ReasoningMode.DIALECT_ADAPTIVE_THINKING}) {
            ReasoningMode probed = new ReasoningMode("toggle", true, List.of(), 0, 0, "probe", dialect);
            JsonObject on = body();
            ReasoningParams.applyOpenAi(on, "https://dashscope.aliyuncs.com/compatible-mode/v1",
                    "MiniMax/MiniMax-M3", "on", probed);
            assertEquals("adaptive", on.getAsJsonObject("thinking").get("type").getAsString(),
                    "dialect=" + dialect);
            assertFalse(on.has("reasoning_effort"));

            JsonObject off = body();
            ReasoningParams.applyOpenAi(off, "https://dashscope.aliyuncs.com/compatible-mode/v1",
                    "MiniMax/MiniMax-M3", "off", probed);
            assertEquals("disabled", off.getAsJsonObject("thinking").get("type").getAsString(),
                    "dialect=" + dialect);
        }
        // 非 MiniMax 的 thinking 方言（智谱/Kimi K2）仍是 enabled/disabled。
        ReasoningMode zhipu = new ReasoningMode("toggle", true, List.of(), 0, 0, "probe",
                ReasoningMode.DIALECT_THINKING);
        JsonObject glm = body();
        ReasoningParams.applyOpenAi(glm, "https://open.bigmodel.cn/api/paas/v4", "glm-4.6", "on", zhipu);
        assertEquals("enabled", glm.getAsJsonObject("thinking").get("type").getAsString());
    }

    @Test
    void connectionCarriesLevelAndModeAndCanBeReset() {
        ReasoningMode mode = new ReasoningMode("effort", true, List.of("low", "high"), 0, 0, "vendor");
        ModelConnection base = new ModelConnection("openai", "https://api.deepseek.com", "k",
                "deepseek-chat", null, mode);
        ModelConnection picked = base.withReasoningLevel("high");
        assertEquals("high", picked.level());
        assertEquals(mode, picked.reasoningMode());
        assertTrue(ReasoningParams.active(picked));
        assertEquals("", picked.withReasoningLevel("").level());
        assertEquals("", picked.withoutReasoning().level());
        assertEquals(null, picked.withoutReasoning().reasoningMode());
        assertEquals("", base.level());
        assertFalse(ReasoningParams.active(base));
        // JSON round trip used by the connections API
        ReasoningMode parsed = ReasoningMode.fromJson(mode.toJson());
        assertEquals(mode, parsed);
    }
}
