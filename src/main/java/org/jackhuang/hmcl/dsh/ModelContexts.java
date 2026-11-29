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

/// A small, hand-maintained context-window table for models the panel is
/// likely to inject, until models.dev is wired in.
///
/// Kimi's `models` entries require `max_context_size`, and vendor `/models`
/// answers do not carry it. Claiming a too-small window makes the harness
/// compact early; claiming too large makes it overflow. These are conservative
/// values taken from the vendors' public model pages; the table is ordered, so
/// a specific name wins over its family.
///
/// Update this file when a vendor changes a window or a new line ships; the
/// models.dev catalogue will replace it later (its values win over this table).
@NotNullByDefault
public final class ModelContexts {

    /// What an unknown id gets: 256 K, the window most current domestic coding
    /// models offer and the value Kimi's own examples use.
    public static final int FALLBACK = 262144;

    private record Rule(String needle, int context) {
    }

    /// Ordered: the first match wins, so put specific ids above families.
    private static final List<Rule> RULES = List.of(
            // Kimi / Moonshot
            new Rule("kimi-k3", 1048576),
            new Rule("kimi-for-coding", 262144),
            new Rule("kimi-k2", 262144),
            new Rule("kimi-k1.5", 131072),
            new Rule("moonshot-v1-128k", 131072),
            new Rule("moonshot-v1-32k", 32768),
            new Rule("moonshot", 131072),
            new Rule("kimi", 262144),

            // DeepSeek
            new Rule("deepseek-reasoner", 131072),
            new Rule("deepseek-chat", 131072),
            new Rule("deepseek-v3", 131072),
            new Rule("deepseek", 131072),

            // Alibaba Qwen
            new Rule("qwen-long", 1000000),
            new Rule("qwen3-coder", 262144),
            new Rule("qwen3-max", 262144),
            new Rule("qwen3", 262144),
            new Rule("qwen-max", 32768),
            new Rule("qwen-plus", 131072),
            new Rule("qwen-turbo", 1000000),
            new Rule("qwen", 131072),

            // Zhipu / GLM
            new Rule("glm-5", 200000),
            new Rule("glm-4.6", 200000),
            new Rule("glm-4.5", 131072),
            new Rule("glm-4", 131072),
            new Rule("glm", 131072),

            // ByteDance Doubao
            new Rule("doubao-seed", 262144),
            new Rule("doubao-1.6", 262144),
            new Rule("doubao", 131072),

            // MiniMax
            new Rule("minimax-m3", 204800),
            new Rule("minimax-m2", 204800),
            new Rule("minimax", 204800),

            // Tencent Hunyuan, StepFun, Baidu, iFlytek, 01.AI, Baichuan, InternLM
            new Rule("hunyuan", 131072),
            new Rule("step-3", 262144),
            new Rule("step-2", 262144),
            new Rule("step", 131072),
            new Rule("ernie", 131072),
            new Rule("spark", 131072),
            new Rule("yi-", 131072),
            new Rule("baichuan", 32768),
            new Rule("internlm", 32768)
    );

    private ModelContexts() {
    }

    /// The context window to declare for a model id.
    ///
    /// @param modelId the id the endpoint listed
    /// @return a context size in tokens
    public static int contextOf(String modelId) {
        String id = modelId == null ? "" : modelId.toLowerCase(Locale.ROOT);
        for (Rule rule : RULES) {
            if (id.contains(rule.needle())) {
                return rule.context();
            }
        }
        return FALLBACK;
    }
}
