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
/// - `minimax*`: M4/M3.1-Flash `reasoning_effort` (low/medium/high/xhigh/max,
///   forced, default max); M3 toggle (adaptive/disabled); Anthropic Messages
///   uses `output_config.effort` (M4/M3.1) or `thinking.type` (M3);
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
        // `on` is what the picker offers for toggle-style models: "thinking on,
        // the model's own intensity". It is not a wire value anywhere — sending
        // it through as `reasoning_effort: "on"` is a guaranteed 400.
        boolean on = "on".equals(normalized);
        boolean canDisable = mode == null || mode.canDisable();
        String family = vendorFamily(model);
        String dialect = mode == null ? "" : mode.dialect();

        // 实测探测出的方言优先于按模型名推断：同一模型名在不同端点上真正接受的
        // 字段可能不同，只有探测才知道。空串 = 未探测，走下面的名字规则。
        if (!dialect.isEmpty()) {
            switch (dialect) {
                case ReasoningMode.DIALECT_NONE -> {
                    return;
                }
                case ReasoningMode.DIALECT_DASHSCOPE_TOGGLE -> {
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
                case ReasoningMode.DIALECT_THINKING, ReasoningMode.DIALECT_ADAPTIVE_THINKING -> {
                    if (off && !canDisable) {
                        return;
                    }
                    JsonObject thinking = new JsonObject();
                    // MiniMax（含百炼转售的 MiniMax/*）只认 adaptive/disabled，
                    // enabled 会 400（invalid thinking.type）。其他家（智谱/Kimi K2）
                    // 仍是 enabled/disabled。
                    boolean adaptive = ReasoningMode.DIALECT_ADAPTIVE_THINKING.equals(dialect)
                            || isMinimaxModel(model);
                    thinking.addProperty("type", off ? "disabled" : adaptive ? "adaptive" : "enabled");
                    body.add("thinking", thinking);
                    return;
                }
                case ReasoningMode.DIALECT_EFFORT -> {
                    if (on) {
                        return;
                    }
                    if (off) {
                        if (!canDisable) {
                            return;
                        }
                        body.addProperty("reasoning_effort", "none");
                        return;
                    }
                    body.addProperty("reasoning_effort", mapEffort(mode, normalized));
                    return;
                }
                default -> {
                    // dashscope / 未知方言：按模型名规则继续
                }
            }
        }

        // 千问优先原生 reasoning_effort（官方支持档位的型号）：仅当端点不支持 effort（方言为 dashscope）才退回预算
        if ("dashscope".equals(family) && !ReasoningMode.DIALECT_DASHSCOPE.equals(dialect)
                && !ReasoningMode.DIALECT_DASHSCOPE_TOGGLE.equals(dialect)
                && supportsQwenEffort(model)) {
            if (off) {
                if (canDisable) body.addProperty("reasoning_effort", "none");
                return;
            }
            body.addProperty("reasoning_effort", on ? qwenDefaultEffort(model) : mapEffort(mode, normalized));
            return;
        }
        // DashScope / Qwen thinking_budget（仅不支持 reasoning_effort 的老款 Qwen 或探针确认退回预算时）
        if ("dashscope".equals(family) || ReasoningMode.DIALECT_DASHSCOPE.equals(dialect)) {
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
            // 只发 DashScope 方言，不再同时补 reasoning_effort：百炼端点明确拒绝
            // `'reasoning_effort' and 'thinking_budget' cannot be set simultaneously`
            // （HTTP 400）。单方言是唯一安全做法。`on` 不带 budget，让端点用自己的默认预算。
            return;
        }
        // Zhipu GLM (any endpoint serving a glm model).
        // 文档（docs.bigmodel.cn）：thinking 控制开关；reasoning_effort 控制强度
        // （GLM-5.2+ 才支持，默认 max；GLM-5.3/5.4 只认 low/high/max；GLM-5.2 把
        // low/medium 映射为 high、xhigh 映射为 max）。GLM-4.5/4.6/5 只认 thinking.type。
        if ("zhipu".equals(family)) {
            if (off && !canDisable) {
                return;
            }
            JsonObject thinking = new JsonObject();
            thinking.addProperty("type", off ? "disabled" : "enabled");
            body.add("thinking", thinking);
            if (!off && !on && supportsZhipuEffort(model)) {
                body.addProperty("reasoning_effort", mapEffort(mode, normalized));
            }
            return;
        }
        // Kimi（Moonshot）：
        //   - K3.2 Flash：reasoning_effort 五档 low/medium/high/xhigh/max，none 可关；
        //   - K3 系列：始终开启思考，顶层 reasoning_effort（low/high/max，默认 max）；
        //   - K2.6 / K2.7：thinking.type（默认 enabled，传 disabled 可关），没有 effort。
        if ("kimi".equals(family)) {
            if (isKimiK32Flash(model)) {
                if (off) {
                    return;
                }
                body.addProperty("reasoning_effort", on ? "max" : mapEffort(mode, normalized));
                return;
            }
            if (isKimiK3(model)) {
                if (off) {
                    if (!canDisable) {
                        return;
                    }
                    // K3 无法关闭思考（alwaysThinking），只能压到最低档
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
        //     真正生效；reasoning_effort=none 被接受但思考照旧（写进正文），
        //     省略字段也只是「模型自己决定」，所以开关必须显式发 thinking。
        //   - M2.x 历史模型：沿用通用 reasoning_effort。
        if ("minimax".equals(family)) {
            if (isMinimaxForcedEffort(model)) {
                if (off) {
                    // 强制思考：不接受 disabled / none，宁可不发字段。
                    return;
                }
                body.addProperty("reasoning_effort", on ? "max" : mapEffort(mode, normalized));
                return;
            }
            if (isMinimaxToggle(model)) {
                if (off && !canDisable) {
                    return;
                }
                JsonObject thinking = new JsonObject();
                thinking.addProperty("type", off ? "disabled" : "adaptive");
                body.add("thinking", thinking);
                return;
            }
        }
        // DeepSeek (any endpoint serving a deepseek model): reasoning_effort =
        // none/low/high/max. `on` maps to the official default effort, high.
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
            // A toggle-style model on an unknown dialect: no field is valid
            // everywhere, so "on" means "the model's own default" (silent).
            return;
        }
        if (off) {
            if (!canDisable) {
                return;
            }
            // Qwen never reaches here: vendorFamily() routes every qwen*/qwq*/qvq*
            // model to the dashscope branch above. No additive pairing — mixing
            // the two dialects is a hard 400 on DashScope (`reasoning_effort`
            // and `thinking_budget` cannot be set simultaneously).
            if (mode != null) {
                body.addProperty("reasoning_effort", "none");
            }
            return;
        }
        body.addProperty("reasoning_effort", mapEffort(mode, normalized));
    }

    /// Whether a model id looks like a Qwen-family model (qwen3/qwen4/qwq/qvq,
    /// any casing, optional vendor prefix like `alibaba/qwen-max`). Kept as a
    /// helper for tests / callers; vendorFamily() decides the dialect from the
    /// model name.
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

    /// 阿里云百炼官方《OpenAI 兼容-Chat》文档：支持原生 reasoning_effort 档位（而非仅 thinking_budget）
    /// 的千问型号。qwen4-max / qwen4-35b-a3b 为 low/high/xhigh；qwen3.8 系列（max/flash/27b/2.4t-a95b/
    /// omni-flash）与 qwen3.6-flash 为 low/medium/xhigh。其余老款 Qwen3 / Qwen3.5 只支持 thinking_budget。
    public static boolean supportsQwenEffort(@Nullable String model) {
        if (!isQwenModel(model)) return false;
        String id = model == null ? "" : model.toLowerCase(java.util.Locale.ROOT);
        int slash = id.lastIndexOf('/');
        if (slash >= 0) id = id.substring(slash + 1);
        return id.startsWith("qwen4-max") || id.startsWith("qwen4-35b-a3b")
                || id.startsWith("qwen3.8-max") || id.startsWith("qwen3.8-flash")
                || id.startsWith("qwen3.8-27b") || id.startsWith("qwen3.8-2.4t-a95b")
                || id.startsWith("qwen3.8-omni-flash") || id.startsWith("qwen3.6-flash");
    }

    /// 官方 reasoning_effort 真实档位：qwen4 系为 low/high/xhigh；qwen3.8 / qwen3.6-flash 为 low/medium/xhigh。
    private static String qwenDefaultEffort(String model) {
        String id = model == null ? "" : model.toLowerCase(java.util.Locale.ROOT);
        return id.contains("qwen4-") ? "high" : "xhigh";
    }

    public static java.util.List<String> qwenEfforts(@Nullable String model) {
        String id = model == null ? "" : model.toLowerCase(java.util.Locale.ROOT);
        int slash = id.lastIndexOf('/');
        if (slash >= 0) id = id.substring(slash + 1);
        if (id.startsWith("qwen4-")) return java.util.List.of("low", "high", "xhigh");
        return java.util.List.of("low", "medium", "xhigh");
    }

    /// Applies the thinking level to an Anthropic Messages request body and
    /// returns the `max_tokens` to use (raised to fit the budget when thinking
    /// is on). Mirrors `AnthropicProtocol.prepare`.
    public static int applyAnthropic(JsonObject body, int maxTokens, @Nullable String model,
                                     @Nullable String level, @Nullable ReasoningMode mode) {
        String dialect = mode == null ? "" : mode.dialect();
        String normalized = level == null ? "" : level.trim().toLowerCase(Locale.ROOT);
        boolean off = "off".equals(normalized) || "none".equals(normalized);
        boolean on = "on".equals(normalized);
        boolean canDisable = mode == null || mode.canDisable();
        // MiniMax Anthropic 兼容接口：输出深度用 output_config.effort，
        // M3 开关用 thinking.type=adaptive/disabled（不是 Claude 的 enabled+budget_tokens）。
        boolean minimax = isMinimaxModel(model);
        boolean explicitDialect = !dialect.isEmpty()
                && !ReasoningMode.DIALECT_OUTPUT_CONFIG_EFFORT.equals(dialect)
                && !ReasoningMode.DIALECT_NONE.equals(dialect);
        if (!explicitDialect && (ReasoningMode.DIALECT_OUTPUT_CONFIG_EFFORT.equals(dialect)
                || isKimiK32Flash(model)
                || (minimax && isMinimaxForcedEffort(model) && dialect.isEmpty()))) {
            // output_config.effort：MiniMax 强制思考（off 不发字段）；Kimi 若探测 canDisable 则 off 发 none。
            if (off) {
                if (canDisable) {
                    JsonObject outputConfig = new JsonObject();
                    outputConfig.addProperty("effort", "none");
                    body.add("output_config", outputConfig);
                }
                return maxTokens;
            }
            if (!levelOn(level)) {
                return maxTokens;
            }
            JsonObject outputConfig = new JsonObject();
            outputConfig.addProperty("effort", mapEffort(mode, on ? "max" : normalized));
            body.add("output_config", outputConfig);
            return maxTokens;
        }
        if (ReasoningMode.DIALECT_ADAPTIVE_THINKING.equals(dialect)
                || ReasoningMode.DIALECT_THINKING.equals(dialect)) {
            boolean adaptive = minimax;
            if (off) {
                if (!canDisable) {
                    return maxTokens;
                }
                JsonObject thinkingBody = new JsonObject();
                thinkingBody.addProperty("type", "disabled");
                body.add("thinking", thinkingBody);
                return maxTokens;
            }
            JsonObject thinkingBody = new JsonObject();
            thinkingBody.addProperty("type", adaptive ? "adaptive" : "enabled");
            body.add("thinking", thinkingBody);
            return maxTokens;
        }
        if (minimax && dialect.isEmpty() && (isMinimaxToggle(model) || !isMinimaxForcedEffort(model))) {
            if (off) {
                if (!canDisable) {
                    return maxTokens;
                }
                JsonObject thinkingBody = new JsonObject();
                thinkingBody.addProperty("type", "disabled");
                body.add("thinking", thinkingBody);
                return maxTokens;
            }
            JsonObject thinkingBody = new JsonObject();
            thinkingBody.addProperty("type", "adaptive");
            body.add("thinking", thinkingBody);
            return maxTokens;
        }
        // Dialect probed as Claude budget, or old Claude model detection.
        boolean thinking = (ReasoningMode.DIALECT_ANTHROPIC_BUDGET.equals(dialect)
                || (!minimax && supportsAnthropicThinking(model)))
                && levelOn(level) && (mode == null || mode.usable());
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

    /// Whether a model id is a MiniMax family model (any spelling/prefix).
    public static boolean isMinimaxModel(@Nullable String model) {
        return model != null && model.toLowerCase(Locale.ROOT).contains("minimax");
    }

    /// MiniMax M4 / M4-Highspeed / M3.1-Flash: forced adaptive thinking with
    /// five effort levels (low/medium/high/xhigh/max, default max).
    public static boolean isMinimaxForcedEffort(@Nullable String model) {
        if (!isMinimaxModel(model)) {
            return false;
        }
        String id = model.toLowerCase(Locale.ROOT);
        return id.contains("m4") || id.contains("m3.1");
    }

    /// MiniMax M3 (not M3.1): toggle thinking (adaptive/disabled), no effort levels.
    public static boolean isMinimaxToggle(@Nullable String model) {
        if (!isMinimaxModel(model)) {
            return false;
        }
        String id = model.toLowerCase(Locale.ROOT);
        return id.contains("m3") && !id.contains("m3.1");
    }

    /// MiniMax effort ladder (official matrix: low/medium/high/xhigh/max).
    public static List<String> minimaxEfforts() {
        return List.of("low", "medium", "high", "xhigh", "max");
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
        if (id.contains("kimi") || id.contains("moonshot") || isKimiBareId(id)) {
            return "kimi";
        }
        if (id.contains("minimax")) {
            return "minimax";
        }
        return "generic";
    }

    private static boolean isKimiBareId(String id) {
        String bare = id;
        int slash = bare.lastIndexOf('/');
        if (slash >= 0) {
            bare = bare.substring(slash + 1);
        }
        return bare.matches("k[23](?:[-.][a-z0-9]+)*");
    }

    /// Kimi K3 系列（K3 / K3.1-pro 等，不含 K3.2 Flash）：始终开启思考，只认顶层
    /// reasoning_effort（low/high/max），没有 thinking 开关。K2.6 / K2.7 是开关。
    public static boolean isKimiK3(@Nullable String model) {
        if (isKimiK32Flash(model)) {
            return false;
        }
        String id = model == null ? "" : model.toLowerCase(Locale.ROOT);
        int slash = id.lastIndexOf('/');
        String bare = slash >= 0 ? id.substring(slash + 1) : id;
        return bare.startsWith("kimi-k3") || bare.startsWith("k3") || bare.contains("-k3");
    }

    /// Kimi K3.2 Flash（id 可能是 `kimi-k3.2-flash` 或 kimi-coding 的裸 `k3.2-flash`）：
    /// 实测（2026-12-22，kimi-coding 账户）与 K3 不同——OpenAI Chat 认
    /// reasoning_effort 五档 low/medium/high/xhigh/max，`none` 真能关思考；
    /// Anthropic Messages 认 output_config.effort（五档 + none 关思考），而
    /// thinking.type=disabled 会 400（does not support disabled thinking mode）。
    public static boolean isKimiK32Flash(@Nullable String model) {
        if (model == null) {
            return false;
        }
        String id = model.toLowerCase(Locale.ROOT);
        int slash = id.lastIndexOf('/');
        String bare = slash >= 0 ? id.substring(slash + 1) : id;
        return bare.startsWith("kimi-k3.2") || bare.startsWith("k3.2")
                || bare.contains("-k3.2");
    }

    /// K3.2 Flash 五档思考强度（OpenAI reasoning_effort / Anthropic output_config.effort）。
    public static List<String> kimiK32FlashEfforts() {
        return List.of("low", "medium", "high", "xhigh", "max");
    }

    /// 智谱 reasoning_effort 只在其 GLM-5.2 及以上支持（文档原话：仅 GLM-5.2 及其
    /// 以上模型支持）；GLM-4.5/4.6/5 只有 thinking.type 开关。
    public static boolean supportsZhipuEffort(@Nullable String model) {
        String id = model == null ? "" : model.toLowerCase(Locale.ROOT);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("glm-(\\d+)(?:\\.(\\d+))?").matcher(id);
        if (!m.find()) {
            return false;
        }
        int major = Integer.parseInt(m.group(1));
        int minor = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
        return major > 5 || (major == 5 && minor >= 2);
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

    /// 千问 thinking_budget 官方档位预算区间（用于不支持 reasoning_effort 的老款 Qwen）：
    /// low=4096（官方 0~4096 区间）、medium=16384（官方 4097~16384 区间）、xhigh=262144（官方最高档）。
    private static int qwenBudgetFor(String normalized, @Nullable ReasoningMode mode) {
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
