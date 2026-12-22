/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.core;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/// How a model's thinking level is controlled — the same shape the panel
/// chat resolves from model declarations (`ChatCapabilities.ReasoningMode`),
/// carried into the rescue core so the model clients can apply a level without
/// depending on the panel's classes (the standalone TUI needs this too).
///
/// @param kind       `none` (no thinking), `forced` (always thinks), `toggle`
///                   (on/off), `effort` (named levels) or `budget` (token count)
/// @param canDisable whether "off" is a valid choice
/// @param efforts    the level names the model accepts (effort kind)
/// @param minBudget  minimum thinking budget in tokens (budget kind)
/// @param maxBudget  maximum thinking budget in tokens (budget kind)
/// @param source     where the declaration came from (catalog / vendor / builtin / probe)
/// @param dialect    the wire dialect measured by a real probe (`dashscope`,
///                   `dashscope-toggle`, `effort`, `thinking`, `none`), or
///                   empty to infer it from the model name
@NotNullByDefault
public record ReasoningMode(String kind, boolean canDisable, List<String> efforts,
                            int minBudget, int maxBudget, String source, String dialect) {

    public static final String DIALECT_DASHSCOPE = "dashscope";
    public static final String DIALECT_DASHSCOPE_TOGGLE = "dashscope-toggle";
    public static final String DIALECT_EFFORT = "effort";
    public static final String DIALECT_THINKING = "thinking";
    public static final String DIALECT_NONE = "none";
    /// Anthropic Messages: MiniMax 系用 output_config.effort 调思考深度
    /// （Claude 的 thinking.budget_tokens 对 MiniMax 无效/会被拒）。
    public static final String DIALECT_OUTPUT_CONFIG_EFFORT = "output-config-effort";
    /// thinking.type = adaptive / disabled（MiniMax M3 的开关语法，不是 enabled）。
    public static final String DIALECT_ADAPTIVE_THINKING = "adaptive-thinking";
    /// Anthropic Messages: Claude 的 thinking.type=enabled + budget_tokens。
    public static final String DIALECT_ANTHROPIC_BUDGET = "anthropic-budget";
    /// Kimi K3.2 Flash 的 Anthropic 口：output_config.effort 支持 none（关思考）。
    public static final String DIALECT_KIMI_OUTPUT_CONFIG = "kimi-output-config";

    public static final ReasoningMode NONE =
            new ReasoningMode("none", false, List.of(), 0, 0, "none");
    public static final ReasoningMode FORCED =
            new ReasoningMode("forced", false, List.of(), 0, 0, "builtin");

    /// Backwards-compatible constructor: dialect left empty (name-based inference).
    public ReasoningMode(String kind, boolean canDisable, List<String> efforts,
                         int minBudget, int maxBudget, String source) {
        this(kind, canDisable, efforts, minBudget, maxBudget, source, "");
    }

    public ReasoningMode {
        efforts = efforts == null ? List.of() : List.copyOf(efforts);
        dialect = dialect == null ? "" : dialect;
    }

    /// Whether a level chosen by the user can actually be sent to this model.
    public boolean usable() {
        return !"none".equals(kind) && !"forced".equals(kind);
    }

    /// The JSON shape the model picker reads (same names as the chat API).
    public com.google.gson.JsonObject toJson() {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        o.addProperty("kind", kind);
        o.addProperty("canDisable", canDisable);
        com.google.gson.JsonArray values = new com.google.gson.JsonArray();
        for (String effort : efforts) {
            values.add(effort);
        }
        o.add("efforts", values);
        o.addProperty("minBudget", minBudget);
        o.addProperty("maxBudget", maxBudget);
        o.addProperty("source", source);
        o.addProperty("dialect", dialect);
        return o;
    }

    /// Parses the JSON form, or null when absent/invalid.
    public static @Nullable ReasoningMode fromJson(@Nullable com.google.gson.JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            return null;
        }
        com.google.gson.JsonObject o = element.getAsJsonObject();
        if (!o.has("kind") || !o.get("kind").isJsonPrimitive()) {
            return null;
        }
        List<String> efforts = new java.util.ArrayList<>();
        if (o.has("efforts") && o.get("efforts").isJsonArray()) {
            for (com.google.gson.JsonElement el : o.getAsJsonArray("efforts")) {
                if (el.isJsonPrimitive()) {
                    efforts.add(el.getAsString());
                }
            }
        }
        return new ReasoningMode(
                o.get("kind").getAsString(),
                o.has("canDisable") && o.get("canDisable").isJsonPrimitive()
                        && o.get("canDisable").getAsBoolean(),
                efforts,
                o.has("minBudget") && o.get("minBudget").isJsonPrimitive()
                        ? o.get("minBudget").getAsInt() : 0,
                o.has("maxBudget") && o.get("maxBudget").isJsonPrimitive()
                        ? o.get("maxBudget").getAsInt() : 0,
                o.has("source") && o.get("source").isJsonPrimitive()
                        ? o.get("source").getAsString() : "builtin",
                o.has("dialect") && o.get("dialect").isJsonPrimitive()
                        ? o.get("dialect").getAsString() : "");
    }
}
