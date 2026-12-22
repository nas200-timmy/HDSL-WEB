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
package org.jackhuang.hmcl.web.brand;

import org.jackhuang.hmcl.dsh.AccountModels;
import org.jackhuang.hmcl.dsh.DshAccount;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The account → environment mapping: which brands take one, which variables
/// each reads, and the cases that must produce nothing rather than half a
/// configuration.
class BrandAccountsTest {

    @org.junit.jupiter.api.BeforeEach
    void bindModelStore(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        AccountModels.bind(dir.resolve("accounts-models.json"));
    }

    private static DshAccount account(String vendor, String model, String base) {
        return new DshAccount(DshAccount.AccountKind.THIRD_PARTY, vendor, "sk-test", base,
                "work", model, null);
    }

    @Test
    void kimiGetsTheModelProviderContract() {
        Map<String, String> env = BrandAccounts.environmentFor(Brand.KIMI, null,
                account("deepseek", "deepseek-chat", "https://gateway.example.com/v1"));
        assertEquals("deepseek-chat", env.get("KIMI_MODEL_NAME"));
        assertEquals("sk-test", env.get("KIMI_MODEL_API_KEY"));
        assertEquals("https://gateway.example.com/v1", env.get("KIMI_MODEL_BASE_URL"));
        assertEquals("openai", env.get("KIMI_MODEL_PROVIDER_TYPE"));
    }

    @Test
    void grokInjectsThroughItsConfigFile() {
        assertEquals("file", BrandAccounts.mechanism(Brand.GROK));
    }

    @Test
    void grokGetsTheKeyWithoutNeedingAModel() {
        // Grok starts on its own default model, so an account with no model
        // must still hand over the key; requiring one would silently drop it.
        Map<String, String> env = BrandAccounts.environmentFor(Brand.GROK, null,
                account("xai", "", "https://gateway.example.com/v1"));
        assertEquals("sk-test", env.get("XAI_API_KEY"));
        // The endpoint belongs in the config's [model.*] entry, not in
        // GROK_XAI_API_BASE_URL (which would move the built-in grok models too).
        assertEquals(null, env.get("GROK_XAI_API_BASE_URL"));
    }

    @Test
    void qwenPicksTheProtocolPrefix() {
        Map<String, String> openai = BrandAccounts.environmentFor(Brand.QWEN, null,
                account("deepseek", "deepseek-chat", null));
        assertEquals("sk-test", openai.get("OPENAI_API_KEY"));
        assertEquals("deepseek-chat", openai.get("OPENAI_MODEL"));
        assertEquals("https://api.deepseek.com", openai.get("OPENAI_BASE_URL"));

        Map<String, String> anthropic = BrandAccounts.environmentFor(Brand.QWEN, null,
                account("anthropic", "claude-sonnet", "https://gw.example.com/anthropic"));
        assertEquals("sk-test", anthropic.get("ANTHROPIC_API_KEY"));
        assertEquals("claude-sonnet", anthropic.get("ANTHROPIC_MODEL"));
        assertEquals("https://gw.example.com/anthropic", anthropic.get("ANTHROPIC_BASE_URL"));
    }

    @Test
    void claudeWebPrefersTheInstanceEndpoint() {
        Map<String, String> env = BrandAccounts.environmentFor(Brand.CLAUDE_WEB,
                "https://instance.example.com/anthropic",
                account("anthropic", "claude-sonnet", "https://account.example.com/anthropic"));
        assertEquals("sk-test", env.get("ANTHROPIC_AUTH_TOKEN"));
        assertEquals("claude-sonnet", env.get("ANTHROPIC_MODEL"));
        assertEquals("https://instance.example.com/anthropic", env.get("ANTHROPIC_BASE_URL"));
    }

    @Test
    void anAccountWithoutAModelInjectsNothing() {
        assertTrue(BrandAccounts.environmentFor(Brand.KIMI, null,
                account("deepseek", "", null)).isEmpty());
    }

    @Test
    void brandsWithoutAContractStayUnsupported() {
        assertFalse(BrandAccounts.supports(Brand.OCTOP));
        assertFalse(BrandAccounts.supports(Brand.MINIMAX));
        assertTrue(BrandAccounts.environmentFor(Brand.OCTOP, null,
                account("anthropic", "claude-sonnet", null)).isEmpty());
    }

    /// Pi has no environment contract: its provider is written to
    /// `~/.pi/agent/models.json`, and the only variable is the key.
    @Test
    void piWebIsFileBacked() {
        assertEquals("file", BrandAccounts.mechanism(Brand.PI_WEB));
        assertTrue(BrandAccounts.supports(Brand.PI_WEB));
        assertTrue(BrandAccounts.environmentFor(Brand.PI_WEB, null,
                account("deepseek", "deepseek-chat", "https://gw.example.com/v1")).isEmpty());
    }

    @Test
    void unboundInstancesReportNone() {
        BrandInstance instance = new BrandInstance("abc", "kimi", "demo", "2.1.1", null, 0, 1, null);
        assertEquals("none", BrandAccounts.status(Brand.KIMI, instance, false).state());
        assertEquals("unsupported", BrandAccounts.status(Brand.OCTOP, instance, false).state());
    }

    @Test
    void vanishedAccountsAreNamed() {
        BrandInstance instance = new BrandInstance("abc", "kimi", "demo", "2.1.1", null, 0, 1, null)
                .withAccount("deepseek|gone");
        assertEquals("missing_account", BrandAccounts.status(Brand.KIMI, instance, false).state());
    }

    @Test
    void openCodeOneXGetsTheProviderSchema() {
        Map<String, String> env = BrandAccounts.environmentFor(Brand.OPENCODE, null,
                account("deepseek", "deepseek-chat", "https://gw.example.com/v1"), "1.19.6");
        String json = env.get("OPENCODE_CONFIG_CONTENT");
        assertTrue(json.contains("\"provider\""));
        assertTrue(json.contains("\"npm\":\"@ai-sdk/openai-compatible\""));
        assertTrue(json.contains("\"model\":\"hdsl/deepseek-chat\""));
        assertTrue(json.contains("\"baseURL\":\"https://gw.example.com/v1\""));
    }

    @Test
    void openCodeTwoXGetsTheProvidersSchema() {
        Map<String, String> env = BrandAccounts.environmentFor(Brand.OPENCODE, null,
                account("anthropic", "claude-sonnet", "https://gw.example.com/anthropic"), "2.4.2");
        String json = env.get("OPENCODE_CONFIG_CONTENT");
        assertTrue(json.contains("\"providers\""));
        assertTrue(json.contains("\"package\":\"@ai-sdk/anthropic\""));
        assertTrue(json.contains("\"settings\""));
        assertTrue(json.contains("\"model\":\"hdsl/claude-sonnet\""));
    }

    @Test
    void openCodeNeedsAModel() {
        assertTrue(BrandAccounts.environmentFor(Brand.OPENCODE, null,
                account("deepseek", "", "https://gw.example.com/v1"), "2.4.2").isEmpty());
    }

    /// 注入永远以账户里**显式写下的**模型为准：没有模型就不注入，也绝不去
    /// `/models` 拉一份列表替用户挑一个。自动补全会把「账户没配好」变成一个
    /// 看起来成功、实际用了另一个模型的启动。
    @Test
    void accountsWithoutAModelNeverInject() {
        DshAccount noModel = account("deepseek", "", "https://gw.example.com/v1");
        for (Brand brand : java.util.List.of(Brand.KIMI, Brand.QWEN, Brand.CLAUDE_WEB, Brand.OPENCODE)) {
            for (String version : java.util.List.of("1.19.6", "2.4.2")) {
                assertTrue(BrandAccounts.environmentFor(brand, null, noModel, version).isEmpty(),
                        brand + " " + version + " injected an account with no model");
            }
        }
    }

    /// 拉取过的模型目录要整体带进 OpenCode：默认模型为空时用目录第一个，
    /// provider 的 models map 里是全部 id，而不是只有一个。
    @Test
    void openCodeInjectsTheWholeCatalogue() {
        DshAccount account = account("deepseek", "", "https://gw.example.com/v1");
        AccountModels.remember(account.key(), java.util.List.of("deepseek-chat", "deepseek-reasoner"));
        Map<String, String> env = BrandAccounts.environmentFor(Brand.OPENCODE, null, account, "2.4.2");
        String json = env.get("OPENCODE_CONFIG_CONTENT");
        assertTrue(json.contains("\"deepseek-chat\":{"));
        assertTrue(json.contains("\"deepseek-reasoner\":{"));
        assertTrue(json.contains("\"model\":\"hdsl/deepseek-chat\""));
    }

    @Test
    void claudeWebMapsKnownOpenAiBaseUrlsToAnthropicEndpoints() {
        assertEquals("https://api.deepseek.com/anthropic",
                BrandAccounts.anthropicBaseUrl("https://api.deepseek.com"));
        assertEquals("https://api.deepseek.com/anthropic",
                BrandAccounts.anthropicBaseUrl("https://api.deepseek.com/v1/"));
        assertEquals("https://api.moonshot.cn/anthropic",
                BrandAccounts.anthropicBaseUrl("https://api.moonshot.cn/v1"));
        assertEquals("https://api.deepseek.com/anthropic",
                BrandAccounts.anthropicBaseUrl("https://api.deepseek.com/anthropic"));
        assertEquals("https://gateway.example.com/v1",
                BrandAccounts.anthropicBaseUrl("https://gateway.example.com/v1"));

        Map<String, String> env = BrandAccounts.environmentFor(Brand.CLAUDE_WEB, null,
                account("deepseek", "deepseek-chat", "https://api.deepseek.com"));
        assertEquals("https://api.deepseek.com/anthropic", env.get("ANTHROPIC_BASE_URL"));
    }

    @Test
    void missingExplicitBaseUrlFallsBackToTheVendorDefault() {
        DshAccount noEndpoint = account("deepseek", "deepseek-chat", null);
        assertEquals("https://api.deepseek.com", noEndpoint.endpoint());
        Map<String, String> kimi = BrandAccounts.environmentFor(Brand.KIMI, null, noEndpoint);
        assertEquals("https://api.deepseek.com", kimi.get("KIMI_MODEL_BASE_URL"));
        Map<String, String> qwen = BrandAccounts.environmentFor(Brand.QWEN, null, noEndpoint);
        assertEquals("https://api.deepseek.com", qwen.get("OPENAI_BASE_URL"));
    }
}
