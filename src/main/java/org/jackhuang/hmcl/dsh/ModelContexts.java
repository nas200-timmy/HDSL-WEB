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

    /// Output-token ceiling, used as `limit.output` / `max_output_size`.
    /// Sending the context window as the completion budget is what some
    /// providers reject (`Range of max_completion_tokens should be [1, …]`).
    private record OutRule(String needle, int output) {
    }

    /// Output ceilings from the same models.dev lab files, longest id first.
    /// Fallbacks at the end cover the families whose exact ids are not listed.
    private static final List<OutRule> OUTPUT_RULES = List.of(
            new OutRule("qwen3-coder-480b-a35b-instruct", 65536),
            new OutRule("autoglm-phone-9b-multilingual", 65536),
            new OutRule("qwen3-235b-a22b-instruct-2507", 16384),
            new OutRule("qwen3-235b-a22b-thinking-2507", 81920),
            new OutRule("deepseek-r1-distill-qwen-32b", 32768),
            new OutRule("deepseek-v4-flash-vision-exp", 384000),
            new OutRule("qwen3-coder-30b-a3b-instruct", 65536),
            new OutRule("qwen3-30b-a3b-instruct-2507", 16384),
            new OutRule("qwen3-next-80b-a3b-instruct", 32768),
            new OutRule("qwen3-next-80b-a3b-thinking", 32768),
            new OutRule("qwen3-omni-30b-a3b-thinking", 16384),
            new OutRule("qwen3-vl-235b-a22b-instruct", 32768),
            new OutRule("qwen3-vl-235b-a22b-thinking", 32768),
            new OutRule("minimax-m3.1-flash-preview", 512000),
            new OutRule("minimax-m4-highspeed", 262144),
            new OutRule("minimax-m4", 131072),
            new OutRule("minimax-m3", 131072),
            new OutRule("qwen2.5-coder-32b-instruct", 8192),
            new OutRule("deepseek-r1-0528-qwen3-8b", 32000),
            new OutRule("qwen3-vl-30b-a3b-instruct", 32768),
            new OutRule("deepseek-v4.1-flash-1017", 384000),
            new OutRule("kimi-k2.7-code-highspeed", 262144),
            new OutRule("mimo-v2.5-pro-ultraspeed", 131072),
            new OutRule("mimo-v2.6-pro-ultraspeed", 131072),
            new OutRule("kimi-k3.1-pro-highspeed", 1048576),
            new OutRule("qwen2-5-vl-72b-instruct", 8192),
            new OutRule("deepseek-v4-flash-0423", 384000),
            new OutRule("deepseek-v4-flash-0731", 384000),
            new OutRule("ernie-4.5-vl-424b-a47b", 16000),
            new OutRule("kimi-k2-thinking-turbo", 262144),
            new OutRule("minimax-m2.5-highspeed", 131072),
            new OutRule("minimax-m2.7-highspeed", 131072),
            new OutRule("deepseek-chat-v3-0324", 147456),
            new OutRule("seed-oss-36b-instruct", 524288),
            new OutRule("deepseek-v4-pro-0423", 384000),
            new OutRule("deepseek-v4-pro-0813", 384000),
            new OutRule("glm-5.3-flashx-legal", 131072),
            new OutRule("mimo-v2.6-flash-mopd", 131072),
            new OutRule("qwen2.5-72b-instruct", 8192),
            new OutRule("qwen3-vl-8b-instruct", 32768),
            new OutRule("qwen3.5-35b-a3b-base", 65536),
            new OutRule("step-1o-turbo-vision", 32768),
            new OutRule("deepseek-v4.1-flash", 384000),
            new OutRule("ernie-4.5-300b-a47b", 12000),
            new OutRule("glm-4-32b-0414-128k", 16384),
            new OutRule("qwen2.5-7b-instruct", 8192),
            new OutRule("qwen3.6-max-preview", 65536),
            new OutRule("qwen3.8-max-preview", 131072),
            new OutRule("step-3.5-flash-2603", 256000),
            new OutRule("deepseek-chat-v3.1", 32768),
            new OutRule("minimax-m3.1-flash", 512000),
            new OutRule("qwen2.5-coder-0.5b", 8192),
            new OutRule("qwen3.8-flash-next", 131072),
            new OutRule("qwen3.8-omni-flash", 131072),
            new OutRule("deepseek-reasoner", 384000),
            new OutRule("deepseek-v4-flash", 384000),
            new OutRule("ernie-4.5-21b-a3b", 8000),
            new OutRule("qwen3-coder-flash", 65536),
            new OutRule("qwen3-max-preview", 32768),
            new OutRule("qwen3.5-122b-a10b", 65536),
            new OutRule("qwen3.5-397b-a17b", 65536),
            new OutRule("qwen3.8-2.4t-a95b", 131072),
            new OutRule("qwen3.8-max-prime", 131072),
            new OutRule("qwen4-max-preview", 393216),
            new OutRule("deepseek-r1-0528", 32768),
            new OutRule("deepseek-v3-0324", 163840),
            new OutRule("kimi-k2-instruct", 32768),
            new OutRule("kimi-k2-thinking", 262144),
            new OutRule("qwen3-coder-next", 65536),
            new OutRule("qwen3-coder-plus", 65536),
            new OutRule("qwen3.8-max-0902", 131072),
            new OutRule("seed-translation", 3000),
            new OutRule("baichuan-m2-32b", 131072),
            new OutRule("deepseek-v4-pro", 384000),
            new OutRule("mimo-v2.6-flash", 131072),
            new OutRule("minimax-text-01", 131072),
            new OutRule("qwen-omni-turbo", 2048),
            new OutRule("qwen3-235b-a22b", 16384),
            new OutRule("qwen3.5-35b-a3b", 65536),
            new OutRule("qwen3.5-9b-base", 65536),
            new OutRule("qwen3.6-35b-a3b", 65536),
            new OutRule("seed-1-6-vision", 32000),
            new OutRule("deepseek-ocr-2", 8192),
            new OutRule("glm-4.6v-flash", 32768),
            new OutRule("glm-4.7-flashx", 131072),
            new OutRule("hy-mt2-30b-a3b", 4096),
            new OutRule("hy-mt3-30b-a3b", 4096),
            new OutRule("kimi-k2.7-code", 262144),
            new OutRule("minimax-m1-80k", 80000),
            new OutRule("minimax-m2-her", 2048),
            new OutRule("qwen3-vl-flash", 32768),
            new OutRule("seed-1-6-flash", 32000),
            new OutRule("seed-2.1-turbo", 256000),
            new OutRule("seed-character", 32000),
            new OutRule("step-3.5-flash", 256000),
            new OutRule("step-3.7-flash", 256000),
            new OutRule("step-5-preview", 65536),
            new OutRule("ui-tars-1.5-7b", 128000),
            new OutRule("deepseek-chat", 384000),
            new OutRule("deepseek-v3.1", 8192),
            new OutRule("deepseek-v3.2", 64000),
            new OutRule("glm-4.5-flash", 98304),
            new OutRule("glm-4.7-flash", 131072),
            new OutRule("glm-5.3-flash", 131072),
            new OutRule("kimi-k3.1-pro", 1048576),
            new OutRule("mimo-v2-flash", 65536),
            new OutRule("mimo-v2.5-pro", 131072),
            new OutRule("mimo-v2.6-pro", 131072),
            new OutRule("qwen3-30b-a3b", 16384),
            new OutRule("qwen3-vl-plus", 32768),
            new OutRule("qwen3.5-flash", 65536),
            new OutRule("qwen3.6-flash", 65536),
            new OutRule("qwen3.7-flash", 131072),
            new OutRule("qwen3.8-flash", 131072),
            new OutRule("seed-2.0-code", 131072),
            new OutRule("seed-2.0-lite", 131072),
            new OutRule("seed-2.0-mini", 131072),
            new OutRule("seed-2.1-lite", 256000),
            new OutRule("seed-evolving", 256000),
            new OutRule("glm-5v-turbo", 131072),
            new OutRule("kimi-k2-0905", 98304),
            new OutRule("mimo-v2-omni", 131072),
            new OutRule("minimax-m2.1", 131072),
            new OutRule("minimax-m2.5", 131072),
            new OutRule("minimax-m2.7", 131072),
            new OutRule("qwen-mt-plus", 8192),
            new OutRule("qwen-vl-plus", 8192),
            new OutRule("qwen3.5-0.8b", 81920),
            new OutRule("qwen3.5-plus", 65536),
            new OutRule("qwen3.6-plus", 65536),
            new OutRule("qwen3.7-plus", 131072),
            new OutRule("seed-2.0-pro", 128000),
            new OutRule("seed-2.1-pro", 256000),
            new OutRule("deepseek-r1", 32768),
            new OutRule("deepseek-v3", 8192),
            new OutRule("glm-4.5-air", 98304),
            new OutRule("glm-5-turbo", 131072),
            new OutRule("hy-mt2-1.8b", 4096),
            new OutRule("hy-mt3-1.8b", 4096),
            new OutRule("hy3-preview", 64000),
            new OutRule("hy4-preview", 65536),
            new OutRule("mimo-v2-pro", 131072),
            new OutRule("qwen-vl-max", 8192),
            new OutRule("qwen3.5-27b", 65536),
            new OutRule("qwen3.6-27b", 65536),
            new OutRule("qwen3.7-max", 131072),
            new OutRule("qwen3.8-27b", 32768),
            new OutRule("qwen3.8-max", 131072),
            new OutRule("minimax-m2", 131072),
            new OutRule("minimax-m3", 512000),
            new OutRule("qwen-flash", 32768),
            new OutRule("qwen-turbo", 16384),
            new OutRule("qwen3.5-2b", 81920),
            new OutRule("qwen3.5-4b", 81920),
            new OutRule("qwen3.5-9b", 65536),
            new OutRule("hy-mt2-7b", 4096),
            new OutRule("hy-mt3-7b", 4096),
            new OutRule("hy4-flash", 65536),
            new OutRule("kimi-k2.5", 262144),
            new OutRule("kimi-k2.6", 262144),
            new OutRule("mimo-v2.5", 131072),
            new OutRule("qwen-plus", 32768),
            new OutRule("qwen3-14b", 32768),
            new OutRule("qwen3-32b", 16384),
            new OutRule("qwen3-max", 65536),
            new OutRule("qwen4-max", 262144),
            new OutRule("glm-4.5v", 16384),
            new OutRule("glm-4.6v", 32768),
            new OutRule("qwen-max", 8192),
            new OutRule("qwen3-8b", 32768),
            new OutRule("qwq-plus", 8192),
            new OutRule("seed-1-6", 64000),
            new OutRule("seed-1-8", 64000),
            new OutRule("cobuddy", 65536),
            new OutRule("glm-4.5", 98304),
            new OutRule("glm-4.6", 131072),
            new OutRule("glm-4.7", 131072),
            new OutRule("glm-5.1", 131072),
            new OutRule("glm-5.2", 131072),
            new OutRule("glm-5.3", 131072),
            new OutRule("glm-5.4", 131072),
            new OutRule("kimi-k2", 98304),
            new OutRule("kimi-k3", 1048576),
            new OutRule("qwq-32b", 8192),
            new OutRule("glm-5", 131072),
            new OutRule("hy3", 128000),
            new OutRule("hy4", 65536),
            new OutRule("deepseek", 384000),
            new OutRule("kimi-k3", 1048576),
            new OutRule("kimi-k2", 262144),
            new OutRule("glm-4.6", 131072),
            new OutRule("glm-5", 131072),
            new OutRule("minimax-m3", 512000),
            new OutRule("step-5", 65536),
            new OutRule("qwen-max", 8192),
            new OutRule("qwen-plus", 32768),
            new OutRule("qwen", 65536)
    );

    /// Ordered: the first match wins, so put specific ids above families.
    ///
    /// Values are `[limit].context` from models.dev (anomalyco/models.dev,
    /// 2026-11-29) for the lab model each id names. Re-check there when a
    /// vendor ships a new generation; models.dev remains the source of truth
    /// once the catalogue is wired in.
    private static final List<Rule> RULES = List.of(
            // Kimi / Moonshot
            new Rule("k3.2-flash", 1048576),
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
            // TokenHub 官方最大输入：hy4 / hy4-flash 960K，hy3 192K，老 hunyuan 256K；
            // 与 ChatModelRules 的 ctx 口径一致，避免 Rescue 的窗口兜底抬过输入上限。
            new Rule("hy4", 960000),
            new Rule("hy3", 192000),
            new Rule("hunyuan", 256000),
            new Rule("step-5", 1000000),
            new Rule("step-3.5", 256000),
            new Rule("step-3.7", 256000),
            new Rule("step-3", 262144),
            new Rule("step-1o", 32768),
            new Rule("step", 131072),
            new Rule("mimo-v2.5-pro", 262144),
            new Rule("mimo-v2.5", 1048576),
            new Rule("mimo-v2.6", 1048576),
            new Rule("mimo-v2-pro", 1048576),
            new Rule("mimo-v2-flash", 262144),
            new Rule("mimo-v2", 262144),

            // Baidu, Baichuan, InternLM, iFlytek, 01.AI
            new Rule("ernie-4.5", 131072),
            new Rule("ernie", 131072),
            new Rule("baichuan", 131072),
            new Rule("internlm", 32768),
            new Rule("spark", 131072),
            new Rule("yi-", 131072)
    );

    /// The output-token ceiling to declare for a model id.
    ///
    /// @param modelId the id the endpoint listed
    /// @return a completion budget in tokens
    public static int outputOf(String modelId) {
        String id = modelId == null ? "" : modelId.toLowerCase(Locale.ROOT);
        for (OutRule rule : OUTPUT_RULES) {
            if (id.contains(rule.needle())) {
                return rule.output();
            }
        }
        return 65536;
    }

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
