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
package org.jackhuang.hmcl.dsh;

import org.jetbrains.annotations.NotNullByDefault;

import java.util.List;
import java.util.Locale;

/// Thinking controls for the models the panel injects, from models.dev's
/// provider files (2026-11-29).
///
/// Kimi's `[models.*]` accepts `capabilities`, `support_efforts` and
/// `default_effort`. Without them Kimi may send a global effort the provider
/// does not accept (Alibaba's qwen3.8 only takes `low|medium|xhigh`; `high`
/// comes back as HTTP 400). Declaring the list lets Kimi fall back to
/// `default_effort` instead.
///
/// The table is deliberately conservative: a model whose provider files do not
/// declare a control gets no thinking metadata, so nothing is sent that the
/// endpoint never advertised.
@NotNullByDefault
public final class ModelTraits {

    /// @param thinking      whether the provider declares reasoning support
    /// @param alwaysThinking whether reasoning is always on (no toggle)
    /// @param efforts       the accepted effort values, or empty for none
    /// @param defaultEffort the value to fall back to, or empty
    public record Traits(boolean thinking, boolean alwaysThinking,
                         List<String> efforts, String defaultEffort) {

        public static final Traits NONE = new Traits(false, false, List.of(), "");
    }

    private record Rule(String needle, Traits traits) {
    }

    private static final Traits THINKING = new Traits(true, false, List.of(), "");
    private static final Traits ALWAYS = new Traits(true, true, List.of(), "");

    /// Ordered: specific ids before families.
    private static final List<Rule> RULES = List.of(
            // Alibaba Qwen: 3.8 effort models first, then toggle-only generations.
            new Rule("qwen4-max", new Traits(true, false,
                    List.of("none", "low", "high", "xhigh"), "high")),
            new Rule("qwen3.8-omni-flash", new Traits(true, false,
                    List.of("none", "low", "medium", "xhigh"), "xhigh")),
            new Rule("qwen3.8-flash-next", THINKING),
            new Rule("qwen3.8-max", new Traits(true, false,
                    List.of("low", "medium", "xhigh"), "xhigh")),
            new Rule("qwen3.8-27b", new Traits(true, false,
                    List.of("low", "medium", "xhigh"), "xhigh")),
            new Rule("qwen3.8-2.4t-a95b", new Traits(true, false,
                    List.of("low", "medium", "xhigh"), "xhigh")),
            new Rule("qwen3.8-flash", new Traits(true, false,
                    List.of("low", "medium", "xhigh"), "xhigh")),
            new Rule("qwen3.7", THINKING),
            new Rule("qwen3.6", THINKING),
            new Rule("qwen3.5", THINKING),
            new Rule("qwen3-coder-flash", ALWAYS),
            new Rule("qwen3-coder", THINKING),
            new Rule("qwen3-vl", THINKING),
            new Rule("qwen3", THINKING),
            new Rule("qwen-plus", THINKING),
            new Rule("qwen-flash", THINKING),
            new Rule("qwen-max", Traits.NONE),
            new Rule("qwq", THINKING),

            // DeepSeek: toggle + low/high/max.
            new Rule("deepseek", new Traits(true, false,
                    List.of("low", "high", "max"), "high")),

            // Kimi: k3.2-flash 支持五档 + none；k3 accepts low/high/max; k2.7-code is always-on.
            new Rule("k3.2-flash", new Traits(true, false,
                    List.of("none", "low", "medium", "high", "xhigh", "max"), "max")),
            new Rule("kimi-k3", new Traits(true, false,
                    List.of("low", "high", "max"), "max")),
            new Rule("kimi-k2.7-code", ALWAYS),
            new Rule("kimi-k2", THINKING),

            // Zhipu GLM
            new Rule("glm-5.3", new Traits(true, false,
                    List.of("low", "high", "max"), "max")),
            new Rule("glm-5.4", new Traits(true, false,
                    List.of("low", "high", "max"), "max")),
            new Rule("glm-5.2", new Traits(true, false,
                    List.of("high", "max"), "max")),
            new Rule("glm-5", THINKING),
            new Rule("glm-4.7", THINKING),
            new Rule("glm-4.6", THINKING),
            new Rule("glm-4.5", THINKING),

            // MiniMax, StepFun, Xiaomi MiMo
            new Rule("minimax-m3", THINKING),
            new Rule("minimax-m2", THINKING),
            new Rule("minimax", THINKING),
            new Rule("step-5", new Traits(true, false,
                    List.of("low", "medium", "high"), "high")),
            new Rule("step-3", THINKING),
            new Rule("mimo-v2", THINKING)
    );

    private ModelTraits() {
    }

    /// The controls to declare for a model id.
    ///
    /// @param modelId the id the endpoint listed
    /// @return the traits, or [Traits#NONE] when nothing is known
    public static Traits of(String modelId) {
        String id = modelId == null ? "" : modelId.toLowerCase(Locale.ROOT);
        for (Rule rule : RULES) {
            if (id.contains(rule.needle())) {
                return rule.traits();
            }
        }
        return Traits.NONE;
    }
}
