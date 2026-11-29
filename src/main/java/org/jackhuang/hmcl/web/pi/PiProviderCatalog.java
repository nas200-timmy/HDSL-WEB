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
package org.jackhuang.hmcl.web.pi;

import org.jetbrains.annotations.NotNullByDefault;

import java.util.List;

/// The providers Pi ships with, for the native page's "add an API key" form.
///
/// Only the id, label and environment variable are copied from Pi's provider
/// registry (`packages/ai/src/providers/*`): the panel writes `auth.json` and
/// lets Pi resolve the rest, so this table must never grow model or endpoint
/// knowledge of its own. A provider missing here can still be added by typing
/// its id, which is the only thing `auth.json` needs.
@NotNullByDefault
public final class PiProviderCatalog {

    /// @param id   the provider id written to `auth.json`
    /// @param name the display name
    /// @param env  the environment variable Pi also accepts for this provider
    public record Provider(String id, String name, String env) {
    }

    public static final List<Provider> PROVIDERS = List.of(
            new Provider("anthropic", "Anthropic", "ANTHROPIC_API_KEY"),
            new Provider("openai", "OpenAI", "OPENAI_API_KEY"),
            new Provider("google", "Google Gemini", "GEMINI_API_KEY"),
            new Provider("deepseek", "DeepSeek", "DEEPSEEK_API_KEY"),
            new Provider("moonshotai", "Moonshot AI", "MOONSHOT_API_KEY"),
            new Provider("moonshotai-cn", "Moonshot AI CN", "MOONSHOT_API_KEY"),
            new Provider("zai", "Z.AI", "ZAI_API_KEY"),
            new Provider("zai-coding-cn", "Z.AI Coding CN", "ZAI_CODING_CN_API_KEY"),
            new Provider("openrouter", "OpenRouter", "OPENROUTER_API_KEY"),
            new Provider("minimax", "MiniMax", "MINIMAX_API_KEY"),
            new Provider("minimax-cn", "MiniMax CN", "MINIMAX_CN_API_KEY"),
            new Provider("kimi-coding", "Kimi For Coding", "KIMI_API_KEY"),
            new Provider("qwen-token-plan", "Qwen Token Plan Team", "QWEN_TOKEN_PLAN_API_KEY"),
            new Provider("qwen-token-plan-cn", "Qwen Token Plan Team CN", "QWEN_TOKEN_PLAN_CN_API_KEY"),
            new Provider("xiaomi", "Xiaomi", "XIAOMI_API_KEY"),
            new Provider("xiaomi-token-plan-cn", "Xiaomi Token Plan CN", "XIAOMI_TOKEN_PLAN_CN_API_KEY"),
            new Provider("groq", "Groq", "GROQ_API_KEY"),
            new Provider("mistral", "Mistral", "MISTRAL_API_KEY"),
            new Provider("xai", "xAI", "XAI_API_KEY"),
            new Provider("cerebras", "Cerebras", "CEREBRAS_API_KEY"),
            new Provider("fireworks", "Fireworks", "FIREWORKS_API_KEY"),
            new Provider("together", "Together", "TOGETHER_API_KEY"),
            new Provider("huggingface", "Hugging Face", "HF_TOKEN"),
            new Provider("baseten", "Baseten", "BASETEN_API_KEY"),
            new Provider("nvidia", "NVIDIA", "NVIDIA_API_KEY"),
            new Provider("meta", "Meta", "META_API_KEY"),
            new Provider("ant-ling", "Ant Ling", "ANT_LING_API_KEY"),
            new Provider("opencode", "OpenCode Zen", "OPENCODE_API_KEY"),
            new Provider("opencode-go", "OpenCode Go", "OPENCODE_API_KEY"),
            new Provider("vercel-ai-gateway", "Vercel AI Gateway", "AI_GATEWAY_API_KEY"),
            new Provider("azure", "Azure OpenAI", "AZURE_OPENAI_API_KEY"),
            new Provider("github-copilot", "GitHub Copilot", "COPILOT_GITHUB_TOKEN"));

    private PiProviderCatalog() {
    }
}
