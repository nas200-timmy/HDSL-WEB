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
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// Turns the thinking level a user picked into each vendor's request fields.
/// A port of the panel chat's `OpenAiProtocol.applyReasoning` and
/// `AnthropicProtocol` thinking block, so the rescue agent's model picker
/// behaves the same as chat's. The dialect is chosen from the MODEL NAME
/// alone — never from the endpoint URL, because one endpoint routinely
/// serves several vendors' models (Bailian sells qwen/deepseek/glm/kimi/
/// minimax on one host) and a host-based guess silently sends the wrong
/// fields (thinking then stays off):
///
/// - `deepseek*`: `reasoning_effort` = none/low/high/max with the official
///   mapping (minimal→low, medium/xhigh→high), any endpoint;
/// - `qwen*/qwq*/qvq*`: DashScope `enable_thinking` + `thinking_budget`,
///   plus `reasoning_effort` alongside (relays differ in which they honour);
/// - `glm*`: Zhipu `thinking: {type: enabled|disabled}`;
/// - anything else: the generic `reasoning_effort` form (only when the model
///   declared the value — an unknown relay rejects unknown fields with a
///   400); `off` sends nothing unless the declaration knows `none`, and
///   `off` is never sent when the model cannot disable thinking;
/// - Anthropic Messages: `thinking: {type: enabled, budget_tokens}` for Claude
///   3.7/4/5, with `max_tokens` raised above the budget.
///
/// No level means no change to the request: the model keeps its own default.
@NotNullByDefault
public final class ReasoningParams {

    private ReasoningParams() {
    }

    /// Applies the thinking level to an OpenAI-compatible request body.
    ///
    /// @param base the endpoint URL — kept for signature stability and
    ///             logging, but deliberately NOT used to pick the dialect
    ///             (one endpoint serves several vendors' models; see
    ///             [#vendorFamily])
    public static void applyOpenAi(JsonObject body, @Nullable String base, @Nullable String model,
                                   @Nullable String level, @Nullable ReasoningMode mode) {
        if (level == null || level.isBlank()) {
            return;
        }
        if (mode != null && !mode.usable()) {
            return;
        }
        String normalized = level.trim().toLowerCase(Locale.ROOT);
        boolean off = "off".equals(normalized) || "none".equals(normalized);
        boolean canDisable = mode == null || mode.canDisable();
        String family = vendorFamily(model);

        // DashScope / Qwen (compatible-mode extension fields)
        if ("dashscope".equals(family)) {
            if (off) {
                if (!canDisable) {
                    return;
                }
                body.addProperty("enable_thinking", false);
                // The standard field goes along for relays that map effort but
                // drop the extensions (when the declaration knows `none`).
                if (allowsEffort(mode, "none")) {
                    body.addProperty("reasoning_effort", "none");
                }
                return;
            }
            body.addProperty("enable_thinking", true);
            body.addProperty("thinking_budget", budgetFor(normalized, mode));
            // Qwen always also carries `reasoning_effort`: relays differ in
            // which of the two they honour, and unknown fields are ignored by
            // OpenAI-compatible servers, so the pair is additive, not a guess.
            body.addProperty("reasoning_effort", mapEffort(mode, normalized));
            return;
        }
        // Zhipu GLM-4.5+ (any endpoint serving a glm model)
        if ("zhipu".equals(family)) {
            if (off && !canDisable) {
                return;
            }
            JsonObject thinking = new JsonObject();
            thinking.addProperty("type", off ? "disabled" : "enabled");
            body.add("thinking", thinking);
            return;
        }
        // DeepSeek (any endpoint serving a deepseek model): reasoning_effort =
        // none/low/high/max
        if ("deepseek".equals(family)) {
            if (off) {
                if (!canDisable) {
                    return;
                }
                body.addProperty("reasoning_effort", "none");
                return;
            }
            String canonical = deepseekEffort(normalized);
            if (mode != null && !mode.efforts().isEmpty() && !mode.efforts().contains(canonical)) {
                canonical = mapEffort(mode, normalized);
            }
            body.addProperty("reasoning_effort", canonical);
            return;
        }
        if (off) {
            if (!canDisable) {
                return;
            }
            // A Qwen served behind a generic relay (not a dashscope/aliyuncs
            // host) still speaks the DashScope extension fields; send them so
            // the relay can turn the thinking stream on/off. The standard
            // reasoning_effort=none goes along for relays that map it.
            if (isQwenModel(model)) {
                body.addProperty("enable_thinking", false);
            }
            if (allowsEffort(mode, "none")) {
                body.addProperty("reasoning_effort", "none");
            }
            return;
        }
        body.addProperty("reasoning_effort", mapEffort(mode, normalized));
        // Qwen behind a generic relay: also send the DashScope extension
        // fields (enable_thinking + thinking_budget) — many relays only look
        // at those and drop reasoning_effort, which silently disables the
        // visible thinking stream. Unknown fields are ignored by other
        // OpenAI-compatible servers, so this is additive, not a replacement.
        if (isQwenModel(model)) {
            body.addProperty("enable_thinking", true);
            body.addProperty("thinking_budget", budgetFor(normalized, mode));
        }
    }

    /// Whether a model id looks like a Qwen-family model (qwen3/qwen4/qwq/qvq,
    /// any casing, optional vendor prefix like `alibaba/qwen-max`). Used to add
    /// DashScope thinking extension fields on generic OpenAI-compatible relays.
    static boolean isQwenModel(@Nullable String model) {
        if (model == null) {
            return false;
        }
        String value = model.toLowerCase(Locale.ROOT);
        int slash = value.lastIndexOf('/');
        if (slash >= 0) {
            value = value.substring(slash + 1);
        }
        return value.startsWith("qwen") || value.startsWith("qwq") || value.startsWith("qvq")
                || value.contains("-qwen") || value.contains("qwen3") || value.contains("qwen4");
    }

    /// Applies the thinking level to an Anthropic Messages request body and
    /// returns the `max_tokens` to use (raised to fit the budget when thinking
    /// is on). Mirrors `AnthropicProtocol.prepare`.
    public static int applyAnthropic(JsonObject body, int maxTokens, @Nullable String model,
                                     @Nullable String level, @Nullable ReasoningMode mode) {
        boolean thinking = supportsAnthropicThinking(model) && levelOn(level)
                && (mode == null || mode.usable());
        if (!thinking) {
            return maxTokens;
        }
        int budget = budgetFor(level, mode);
        int effectiveMax = Math.max(maxTokens, budget + 1_024);
        JsonObject thinkingBody = new JsonObject();
        thinkingBody.addProperty("type", "enabled");
        thinkingBody.addProperty("budget_tokens", budget);
        body.add("thinking", thinkingBody);
        return effectiveMax;
    }

    /// Whether this connection's thinking level actually goes out on the wire
    /// (used by tests and capabilities display).
    public static boolean active(ModelConnection connection) {
        return levelOn(connection.level())
                && (connection.reasoningMode() == null || connection.reasoningMode().usable());
    }

    /// Which vendor's syntax this model speaks, from the model name alone.
    /// The base URL is NOT consulted: one endpoint routinely serves several
    /// vendors' models (Bailian sells qwen/deepseek/glm/kimi/minimax on the
    /// same `aliyuncs` host), so the host says nothing about the dialect a
    /// model expects. Unknown names fall back to the generic
    /// `reasoning_effort` form — the de-facto standard every OpenAI-compatible
    /// server either understands or safely ignores.
    static String vendorFamily(@Nullable String model) {
        String id = model == null ? "" : model.toLowerCase(Locale.ROOT);
        if (id.contains("deepseek")) {
            return "deepseek";
        }
        if (id.contains("qwen") || id.contains("qwq") || id.contains("qvq")) {
            return "dashscope";
        }
        if (id.contains("glm")) {
            return "zhipu";
        }
        return "generic";
    }

    /// DeepSeek only accepts none/low/high/max (its docs map medium→high and
    /// xhigh→high, minimal→low).
    static String deepseekEffort(String level) {
        return switch (level) {
            case "minimal", "low" -> "low";
            case "medium", "high", "xhigh" -> "high";
            case "max" -> "max";
            default -> level;
        };
    }

    private static boolean allowsEffort(@Nullable ReasoningMode mode, String value) {
        // Unknown declaration: better to send nothing than a value the relay rejects.
        return mode != null && (mode.efforts().isEmpty() || mode.efforts().contains(value));
    }

    /// The canonical effort ladder, lowest to highest. Used to pick the
    /// nearest declared level when the model does not offer the requested
    /// word. (`xhigh` lives on the ladder because catalogues declare it for
    /// some models; `none` so an off request can be matched to it.)
    static final List<String> EFFORT_LADDER =
            List.of("none", "minimal", "low", "medium", "high", "xhigh", "max");

    /// Maps the picker's level onto the nearest value the model declared.
    /// Distance is measured on [EFFORT_LADDER]; a tie goes to the higher level
    /// (upgrading thinking is the safer default — DeepSeek maps medium→high by
    /// the same rule). A word that is not on the ladder (a vendor-specific
    /// name) falls back to the middle of the declaration, not its last entry:
    /// a declaration is not guaranteed to be sorted (kimi-code does the same).
    private static String mapEffort(@Nullable ReasoningMode mode, String level) {
        if (mode == null || mode.efforts().isEmpty()) {
            return level;
        }
        List<String> efforts = mode.efforts();
        int target = EFFORT_LADDER.indexOf(level.trim().toLowerCase(Locale.ROOT));
        if (target < 0) {
            return efforts.get(efforts.size() / 2);
        }
        String best = null;
        int bestDistance = Integer.MAX_VALUE;
        int bestIndex = -1;
        for (String effort : efforts) {
            int index = EFFORT_LADDER.indexOf(effort.trim().toLowerCase(Locale.ROOT));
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

    /// Budget in tokens for a level (used by DashScope and Anthropic).
    static int budgetFor(@Nullable String level, @Nullable ReasoningMode mode) {
        String value = level == null ? "" : level.trim().toLowerCase(Locale.ROOT);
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

    private static boolean levelOn(@Nullable String level) {
        if (level == null || level.isBlank()) {
            return false;
        }
        String value = level.trim().toLowerCase(Locale.ROOT);
        return !"off".equals(value) && !"none".equals(value);
    }

    private static final Pattern CLAUDE_VERSION = Pattern.compile("claude[^0-9]*(\\d+)(?:[.-](\\d+))?");

    /// Extended thinking is supported by Claude 3.7 / 4 / 5 (and anything
    /// explicitly named `*thinking*`), and by Qwen-family models served behind
    /// an Anthropic-protocol relay — those relays translate the Messages
    /// `thinking` block into the DashScope extension fields, the same bet the
    /// OpenAI path already makes with `enable_thinking`.
    static boolean supportsAnthropicThinking(@Nullable String model) {
        String id = model == null ? "" : model.toLowerCase(Locale.ROOT);
        if (id.contains("thinking")) {
            return true;
        }
        if (isQwenModel(id)) {
            return true;
        }
        Matcher matcher = CLAUDE_VERSION.matcher(id);
        if (!matcher.find()) {
            return false;
        }
        int major = Integer.parseInt(matcher.group(1));
        int minor = matcher.group(2) == null ? 0 : Integer.parseInt(matcher.group(2));
        return major >= 4 || (major == 3 && minor >= 7);
    }
}
