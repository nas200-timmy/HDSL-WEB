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
    ///
    /// Values are `[limit].context` from models.dev (anomalyco/models.dev,
    /// 2026-11-29) for the lab model each id names. Re-check there when a
    /// vendor ships a new generation; models.dev remains the source of truth
    /// once the catalogue is wired in.
    private static final List<Rule> RULES = List.of(
            // Kimi / Moonshot
            new Rule("kimi-k3", 1048576),
            new Rule("kimi-k2.8", 1048576),
            new Rule("kimi-k2-instruct", 131072),
            new Rule("kimi-k2", 262144),
            new Rule("kimi-for-coding", 262144),
            new Rule("moonshot-v1-128k", 131072),
            new Rule("moonshot-v1-32k", 32768),
            new Rule("moonshot", 131072),
            new Rule("kimi", 262144),

            // DeepSeek
            new Rule("deepseek-chat-v3", 163840),
            new Rule("deepseek-v4", 1000000),
            new Rule("deepseek-chat", 1000000),
            new Rule("deepseek-reasoner", 1000000),
            new Rule("deepseek-v3.2", 128000),
            new Rule("deepseek-v3.1", 131072),
            new Rule("deepseek-v3", 131072),
            new Rule("deepseek-r1", 128000),
            new Rule("deepseek", 131072),

            // Alibaba Qwen: one rule per model in models.dev, longest id first,
            // so a specific variant wins over its family fallback.
            new Rule("qwen3-coder-480b-a35b-instruct", 262144),
            new Rule("qwen3-235b-a22b-instruct-2507", 262144),
            new Rule("qwen3-235b-a22b-thinking-2507", 262144),
            new Rule("qwen3-coder-30b-a3b-instruct", 262144),
            new Rule("qwen3-30b-a3b-instruct-2507", 262144),
            new Rule("qwen3-next-80b-a3b-instruct", 262144),
            new Rule("qwen3-next-80b-a3b-thinking", 262144),
            new Rule("qwen3-omni-30b-a3b-thinking", 65536),
            new Rule("qwen3-vl-235b-a22b-instruct", 131072),
            new Rule("qwen3-vl-235b-a22b-thinking", 131072),
            new Rule("qwen2.5-coder-32b-instruct", 131072),
            new Rule("qwen3-vl-30b-a3b-instruct", 262144),
            new Rule("qwen2-5-vl-72b-instruct", 131072),
            new Rule("qwen2.5-72b-instruct", 131072),
            new Rule("qwen3-vl-8b-instruct", 262144),
            new Rule("qwen3.5-35b-a3b-base", 262144),
            new Rule("qwen2.5-7b-instruct", 131072),
            new Rule("qwen3.6-max-preview", 262144),
            new Rule("qwen3.8-max-preview", 1000000),
            new Rule("qwen2.5-coder-0.5b", 32768),
            new Rule("qwen3.8-flash-next", 262144),
            new Rule("qwen3.8-omni-flash", 1000000),
            new Rule("qwen3-coder-flash", 1000000),
            new Rule("qwen3-max-preview", 262144),
            new Rule("qwen3.5-122b-a10b", 262144),
            new Rule("qwen3.5-397b-a17b", 262144),
            new Rule("qwen3.8-2.4t-a95b", 262144),
            new Rule("qwen3.8-max-prime", 1000000),
            new Rule("qwen4-max-preview", 1000000),
            new Rule("qwen3-coder-next", 262144),
            new Rule("qwen3-coder-plus", 1048576),
            new Rule("qwen3.8-max-0902", 1000000),
            new Rule("qwen-omni-turbo", 32768),
            new Rule("qwen3-235b-a22b", 131072),
            new Rule("qwen3.5-35b-a3b", 262144),
            new Rule("qwen3.5-9b-base", 262144),
            new Rule("qwen3.6-35b-a3b", 262144),
            new Rule("qwen3-vl-flash", 262144),
            new Rule("qwen3-30b-a3b", 131072),
            new Rule("qwen3-vl-plus", 262144),
            new Rule("qwen3.5-flash", 1000000),
            new Rule("qwen3.6-flash", 1000000),
            new Rule("qwen3.7-flash", 1000000),
            new Rule("qwen3.8-flash", 1000000),
            new Rule("qwen-mt-plus", 16384),
            new Rule("qwen-vl-plus", 131072),
            new Rule("qwen3.5-0.8b", 262144),
            new Rule("qwen3.5-plus", 1000000),
            new Rule("qwen3.6-plus", 1000000),
            new Rule("qwen3.7-plus", 1000000),
            new Rule("qwen-vl-max", 131072),
            new Rule("qwen3.5-27b", 262144),
            new Rule("qwen3.6-27b", 262144),
            new Rule("qwen3.7-max", 1000000),
            new Rule("qwen3.8-27b", 262144),
            new Rule("qwen3.8-max", 1000000),
            new Rule("qwen-flash", 1000000),
            new Rule("qwen-turbo", 1000000),
            new Rule("qwen3.5-2b", 262144),
            new Rule("qwen3.5-4b", 262144),
            new Rule("qwen3.5-9b", 262144),
            new Rule("qwen-plus", 1000000),
            new Rule("qwen3-14b", 131072),
            new Rule("qwen3-32b", 131072),
            new Rule("qwen3-max", 262144),
            new Rule("qwen4-max", 1000000),
            new Rule("qwen-max", 32768),
            new Rule("qwen3-8b", 32768),
            new Rule("qwq-plus", 131072),
            new Rule("qwq-32b", 131072),
            // Qwen family fallbacks, after every specific id above.
            new Rule("qwen-long", 1000000),
            new Rule("qwen-max", 32768),
            new Rule("qwen3", 131072),
            new Rule("qwq", 131072),
            new Rule("qwen", 131072),

            // Zhipu / GLM
            new Rule("glm-5.2", 1000000),
            new Rule("glm-5.3", 1000000),
            new Rule("glm-5.4", 1000000),
            new Rule("glm-5.1", 200000),
            new Rule("glm-5", 204800),
            new Rule("glm-4.7", 200000),
            new Rule("glm-4.6", 204800),
            new Rule("glm-4.5", 131072),
            new Rule("glm-4", 131072),
            new Rule("glm", 131072),

            // ByteDance Seed / Doubao
            new Rule("seed-2.1", 1024000),
            new Rule("seed-evolving", 1024000),
            new Rule("seed-2.0-code", 262144),
            new Rule("seed-2.0", 256000),
            new Rule("seed-1-6", 256000),
            new Rule("seed-oss", 524288),
            new Rule("doubao-seed", 262144),
            new Rule("doubao", 131072),
            new Rule("seed", 256000),

            // MiniMax
            new Rule("minimax-m3", 1048576),
            new Rule("minimax-m2", 204800),
            new Rule("minimax-text", 1000000),
            new Rule("minimax", 204800),

            // Tencent Hunyuan, StepFun, Xiaomi MiMo
            new Rule("hy4", 1048576),
            new Rule("hy3", 256000),
            new Rule("hunyuan", 256000),
            new Rule("step-5", 1000000),
            new Rule("step-3.5", 256000),
            new Rule("step-3.7", 256000),
            new Rule("step-3", 262144),
            new Rule("step-1o", 32768),
            new Rule("step", 131072),
            new Rule("mimo-v2.5", 1048576),
            new Rule("mimo-v2.6", 1048576),
            new Rule("mimo-v2-pro", 1048576),
            new Rule("mimo-v2", 262144),

            // Baidu, Baichuan, InternLM, iFlytek, 01.AI
            new Rule("ernie-4.5", 131072),
            new Rule("ernie", 131072),
            new Rule("baichuan", 131072),
            new Rule("internlm", 32768),
            new Rule("spark", 131072),
            new Rule("yi-", 131072)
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
