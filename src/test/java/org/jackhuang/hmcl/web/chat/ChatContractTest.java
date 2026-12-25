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
package org.jackhuang.hmcl.web.chat;

import org.jackhuang.hmcl.dsh.DshAccount;
import org.jackhuang.hmcl.dsh.DshVendor;
import org.jackhuang.hmcl.web.developer.AgentScopes;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Chat is a human surface: no agent ticket may read or write it, and the
/// endpoint path table is data rather than a guessed `base + "/v1/chat"`.
class ChatContractTest {

    @Test
    void agentTicketsReachChatOnlyThroughChatScopes() {
        // The chat surface is no longer blanket-forbidden; the scope table
        // decides. Admin/config routes stay closed even to a chat grant.
        assertEquals(AgentScopes.CHAT_READ, AgentScopes.required("GET", "/api/chat/sessions"));
        assertEquals(AgentScopes.CHAT_READ, AgentScopes.required("GET", "/api/chat/assistants"));
        assertEquals(AgentScopes.CHAT_READ, AgentScopes.required("GET", "/api/chat/attachments/a"));
        assertEquals(AgentScopes.CHAT_READ, AgentScopes.required("GET", "/api/chat/attachments/a/text"));
        assertEquals(AgentScopes.CHAT_WRITE, AgentScopes.required("POST", "/api/chat/sessions"));
        assertEquals(AgentScopes.CHAT_WRITE, AgentScopes.required("POST", "/api/chat/sessions/a/messages"));
        assertEquals(AgentScopes.CHAT_WRITE, AgentScopes.required("POST", "/api/chat/sessions/a/edit"));
        assertEquals(AgentScopes.CHAT_WRITE, AgentScopes.required("POST", "/api/chat/turns/a/cancel"));
        assertEquals(AgentScopes.CHAT_SEARCH, AgentScopes.required("GET", "/api/chat/search/status"));
        assertEquals(AgentScopes.CHAT_SEARCH, AgentScopes.required("POST", "/api/chat/search/test"));
        assertEquals(AgentScopes.CHAT_PROBE, AgentScopes.required("POST", "/api/chat/accounts/moonshotai-cn/reasoning-test"));
        assertEquals(null, AgentScopes.required("GET", "/api/chat/accounts/moonshotai-cn/reasoning-test"));

        assertNull(AgentScopes.required("GET", "/api/chat"));
        assertNull(AgentScopes.required("GET", "/api/chat/settings"));
        assertNull(AgentScopes.required("POST", "/api/chat/settings"));
        assertNull(AgentScopes.required("GET", "/api/chat/profile"));
        assertNull(AgentScopes.required("POST", "/api/chat/assistants"));
        assertNull(AgentScopes.required("DELETE", "/api/chat/sessions/a"));
        // Other routes still behave as before.
        assertEquals(AgentScopes.READ, AgentScopes.required("GET", "/api/instances"));
    }

    @Test
    void defaultPathsFollowTheProtocolAndVendor() {
        DshAccount openai = new DshAccount(DshAccount.AccountKind.THIRD_PARTY, "openai",
                "k", "https://api.openai.com/v1", null, null, null);
        assertEquals("/models", ChatEndpoints.defaultPaths(openai,
                ChatEndpoints.OPENAI_COMPLETIONS, "https://api.openai.com/v1")[0]);
        assertEquals("/chat/completions", ChatEndpoints.defaultPaths(openai,
                ChatEndpoints.OPENAI_COMPLETIONS, "https://api.openai.com/v1")[1]);

        DshAccount anthropic = new DshAccount(DshAccount.AccountKind.THIRD_PARTY, "anthropic",
                "k", "https://api.anthropic.com", null, null, null);
        assertEquals("/v1/models?limit=1000", ChatEndpoints.defaultPaths(anthropic,
                ChatEndpoints.ANTHROPIC_MESSAGES, "https://api.anthropic.com")[0]);
        assertEquals("/v1/messages", ChatEndpoints.defaultPaths(anthropic,
                ChatEndpoints.ANTHROPIC_MESSAGES, "https://api.anthropic.com")[1]);

        DshAccount google = new DshAccount(DshAccount.AccountKind.THIRD_PARTY, "google",
                "k", "https://generativelanguage.googleapis.com/v1beta", null, null, null);
        assertEquals("/openai/chat/completions", ChatEndpoints.defaultPaths(google,
                ChatEndpoints.OPENAI_COMPLETIONS,
                "https://generativelanguage.googleapis.com/v1beta")[1]);
    }

    @Test
    void anAnthropicBaseWithTheOpenAiProtocolIsCalledOutInsteadOfJustFailing() {
        // MiniMax 的 Token Plan 端点是 …/anthropic/v1；配上 openai-completions 只会在
        // 服务商那边换一个 404 "404 page not found"，用户看不出该改哪里。
        String hint = ChatEndpoints.protocolMismatch(ChatEndpoints.OPENAI_COMPLETIONS,
                "https://api.minimax.cn/anthropic/v1");
        assertNotNull(hint, "这个组合必须被点名");
        assertTrue(hint.contains(ChatEndpoints.ANTHROPIC_MESSAGES), hint);

        // 协议选对了就没什么可说的；base 里没有 /anthropic 也不猜。
        assertNull(ChatEndpoints.protocolMismatch(ChatEndpoints.ANTHROPIC_MESSAGES,
                "https://api.minimax.cn/anthropic/v1"));
        assertNull(ChatEndpoints.protocolMismatch(ChatEndpoints.OPENAI_COMPLETIONS,
                "https://api.minimax.cn/v1"));
        assertNull(ChatEndpoints.protocolMismatch(ChatEndpoints.OPENAI_COMPLETIONS, null));
        assertNull(ChatEndpoints.protocolMismatch(ChatEndpoints.OPENAI_COMPLETIONS, "not a uri"));
    }

    @Test
    void theMiniMaxTokenPlanCardRoutesToTheMessagesEndpoint() {
        // 内置兜底表里的中国站 Token Plan：端点与协议必须配成一对，否则装完就是 404。
        org.jackhuang.hmcl.dsh.DshVendor vendor =
                org.jackhuang.hmcl.dsh.DshVendor.byId("minimax-cn-coding-plan");
        assertNotNull(vendor, "中国站的 Token Plan 要有内置卡片，否则用户只能手搓");
        assertEquals(ChatEndpoints.ANTHROPIC_MESSAGES, vendor.api());
        assertEquals("https://api.minimax.cn/anthropic", vendor.baseUrl());

        DshAccount account = new DshAccount(DshAccount.AccountKind.THIRD_PARTY,
                "minimax-cn-coding-plan", "k", null, null, null, null);
        String[] paths = ChatEndpoints.defaultPaths(account, vendor.api(), vendor.baseUrl());
        assertEquals("/v1/messages", paths[1]);
        assertEquals("https://api.minimax.cn/anthropic/v1/messages",
                vendor.baseUrl() + paths[1]);
    }

    @Test
    void baseAndPathValidationRefusesAmbiguousAddresses() {
        assertEquals("https://api.example.com/v1",
                ChatEndpoints.normalizeBase("https://api.example.com/v1/"));
        assertThrows(IllegalArgumentException.class,
                () -> ChatEndpoints.normalizeBase("ftp://api.example.com"));
        assertThrows(IllegalArgumentException.class,
                () -> ChatEndpoints.normalizeBase("https://user:pass@api.example.com"));
        assertThrows(IllegalArgumentException.class,
                () -> ChatEndpoints.normalizeBase("https://api.example.com?x=1"));
        assertThrows(IllegalArgumentException.class,
                () -> ChatEndpoints.normalizePath("chat/completions"));
        assertThrows(IllegalArgumentException.class,
                () -> ChatEndpoints.normalizePath("/../admin"));
    }

    @Test
    void privateAddressDetectionCoversLoopbackAndCgnat() throws Exception {
        assertTrue(ChatEndpoints.isPrivate(java.net.InetAddress.getByName("127.0.0.1")));
        assertTrue(ChatEndpoints.isPrivate(java.net.InetAddress.getByName("192.168.1.5")));
        assertTrue(ChatEndpoints.isPrivate(java.net.InetAddress.getByName("100.64.0.1")));
        assertTrue(ChatEndpoints.isPrivate(java.net.InetAddress.getByName("::1")));
    }

    @Test
    void nonVisionModelsOmitHistoricalImagesButStillRefuseTheCurrentOne() {
        assertTrue(ChatTurnManager.omitHistoricalAttachment("image", false, false));
        assertFalse(ChatTurnManager.omitHistoricalAttachment("image", false, true));
        assertFalse(ChatTurnManager.omitHistoricalAttachment("image", true, false));
        assertTrue(ChatTurnManager.omitHistoricalAttachment("audio", true, false));
        assertFalse(ChatTurnManager.omitHistoricalAttachment("audio", true, true));
        assertFalse(ChatTurnManager.omitHistoricalAttachment("document", false, false));
    }

    @Test
    void capabilityTableIsConservativeAndOverridable() {
        assertEquals(true, ChatCapabilities.knownModel("claude-sonnet-4-20250514").vision());
        assertEquals(true, ChatCapabilities.knownModel("deepseek-reasoner").reasoning());
        assertEquals(false, ChatCapabilities.knownModel("deepseek-chat").vision());
        assertEquals(true, ChatCapabilities.knownModel("gpt-4o").vision());
        // Native file blocks are opt-in for OpenAI-compatible services; Anthropic
        // PDF documents are the one place the protocol itself defines them.
        assertFalse(ChatCapabilities.knownModel("gpt-4o").files());
        assertEquals(true, ChatCapabilities.knownModel("claude-sonnet-4-20250514").files());
        assertEquals(true, ChatCapabilities.knownModel("qwen2.5-vl-72b").vision());
    }

    /// 国内模型的窗口/输出以官方规格为准，压过 models.dev 的投票条目
    /// （MiMo v2.6 被 free/中转条目投到 200K、MiniMax M3 被投到 131K 都不可信）。
    @Test
    void domesticModelWindowsFollowVendorSpecs() {
        // 小米 MiMo
        assertEquals(1_000_000, ChatCapabilities.knownModel("mimo-v2.6-pro").maxContext());
        assertEquals(131_072, ChatCapabilities.knownModel("mimo-v2.6-pro").maxOutput());
        assertTrue(ChatCapabilities.knownModel("mimo-v2.6-pro").vision());
        assertEquals(1_000_000, ChatCapabilities.knownModel("mimo-v2.6-flash").maxContext());
        assertEquals(1_000_000, ChatCapabilities.knownModel("mimo-v2.6-pro-ultraspeed").maxContext());
        assertEquals(262_144, ChatCapabilities.knownModel("mimo-v2.5-pro").maxContext());
        assertEquals(1_000_000, ChatCapabilities.knownModel("mimo-v2-pro").maxContext());
        assertEquals(262_144, ChatCapabilities.knownModel("mimo-v2-flash").maxContext());
        // MiniMax：M2 系 200K，M3 起 1M
        assertEquals(204_800, ChatCapabilities.knownModel("minimax-m2.7").maxContext());
        assertEquals(131_072, ChatCapabilities.knownModel("minimax-m2.7").maxOutput());
        assertEquals(204_800, ChatCapabilities.knownModel("minimax-m2.1-lightning").maxContext());
        assertEquals(1_000_000, ChatCapabilities.knownModel("minimax-m3").maxContext());
        assertEquals(1_000_000, ChatCapabilities.knownModel("minimax-m3.1-flash").maxContext());
        assertEquals(1_000_000, ChatCapabilities.knownModel("minimax-m4").maxContext());
        // 智谱 GLM：4.6 起 200K，5.2 起 1M
        assertEquals(200_000, ChatCapabilities.knownModel("glm-4.6").maxContext());
        assertEquals(200_000, ChatCapabilities.knownModel("glm-4.7").maxContext());
        assertEquals(200_000, ChatCapabilities.knownModel("glm-5.1").maxContext());
        assertEquals(1_000_000, ChatCapabilities.knownModel("glm-5.2").maxContext());
        assertEquals(1_000_000, ChatCapabilities.knownModel("glm-5.3").maxContext());
        assertEquals(1_000_000, ChatCapabilities.knownModel("glm-5.3-flash").maxContext());
        // Kimi：k2 系 256K，k2.8 / k3 起 1M
        assertEquals(256_000, ChatCapabilities.knownModel("kimi-k2.6").maxContext());
        assertEquals(256_000, ChatCapabilities.knownModel("kimi-k2.7-code").maxContext());
        assertEquals(1_000_000, ChatCapabilities.knownModel("kimi-k2.8").maxContext());
        assertEquals(1_000_000, ChatCapabilities.knownModel("kimi-k3.1-pro").maxContext());
        assertEquals(131_072, ChatCapabilities.knownModel("kimi-k3").maxOutput());
        // 豆包 2.x 输出上限 128K；阶跃 / 混元 / 长猫
        assertEquals(131_072, ChatCapabilities.knownModel("doubao-seed-2-0-pro").maxOutput());
        assertEquals(1_000_000, ChatCapabilities.knownModel("step-5").maxContext());
        assertEquals(262_144, ChatCapabilities.knownModel("step-3.7-flash").maxContext());
        // 腾讯混元：TokenHub 官方规格（hy4 1M 窗口 / 960K 输入 / 64K 输出 + 图片理解；
        // hy3 256K 窗口 / 192K 输入 / 128K 输出）。ctx 用最大输入口径避免压缩阈值越界。
        assertEquals(960_000, ChatCapabilities.knownModel("hy4-flash").maxContext());
        assertEquals(65_536, ChatCapabilities.knownModel("hy4-flash").maxOutput());
        assertTrue(ChatCapabilities.knownModel("hy4-flash").vision());
        assertEquals(960_000, ChatCapabilities.knownModel("hunyuan-4").maxContext());
        assertEquals(192_000, ChatCapabilities.knownModel("hy3").maxContext());
        assertEquals(131_072, ChatCapabilities.knownModel("hy3").maxOutput());
        assertEquals(1_000_000, ChatCapabilities.knownModel("longcat-2.0").maxContext());
    }

    /// Anthropic 协议中转上的非 Claude 模型（MiniMax-M4、mimo、qwen、kimi 等）
    /// 必须落到内置模型表，不能被 Claude 的 200K/8K 预设压住。
    @Test
    void anthropicRelayModelsUseTheBuiltInTableNotTheClaudePreset() throws Exception {
        // 走 Messages 协议的中转模型：窗口/输出/reasoning 来自内置表
        var m4 = ChatCapabilities.resolve(null, null, "MiniMax-M4", "anthropic-messages");
        assertEquals(1_000_000, m4.maxContext());
        assertEquals(131_072, m4.maxOutput());
        assertTrue(m4.reasoning());
        assertEquals("builtin", m4.source());

        var mimo = ChatCapabilities.resolve(null, null, "mimo-v2.6-pro", "anthropic-messages");
        assertEquals(1_000_000, mimo.maxContext());
        assertTrue(mimo.reasoning());

        // Claude 自己仍然用预设
        var claude = ChatCapabilities.resolve(null, null, "claude-sonnet-4-5", "anthropic-messages");
        assertEquals(200_000, claude.maxContext());
        assertEquals(32_000, claude.maxOutput());
        assertEquals("vendor", claude.source());

        // DeepSeek 官方扩展模式不受影响
        var ds = ChatCapabilities.resolve(null, null, "deepseek-chat",
                ChatEndpoints.DEEPSEEK_ANTHROPIC);
        assertEquals(1_000_000, ds.maxContext());
        assertEquals("vendor", ds.source());

        // 同一模型在两种协议下得到同一份内置表结果
        assertEquals(ChatCapabilities.resolve(null, null, "MiniMax-M4", "openai-completions").maxContext(),
                m4.maxContext());
    }

    @Test
    void capabilityRulesPickUpModelsThatDoReadImages() {
        // 面板上真实挂着的模型：能识图的默认就要是 true，不该逼用户手改。
        assertTrue(ChatCapabilities.knownModel("qwen3.8-flash").vision());
        assertTrue(ChatCapabilities.knownModel("qwen3.8-max").vision());
        assertEquals(1_000_000, ChatCapabilities.knownModel("qwen3.8-max").maxContext());
        assertEquals(131_072, ChatCapabilities.knownModel("qwen3.8-max").maxOutput());
        assertFalse(ChatCapabilities.knownModel("glm-5.2").vision());
        assertTrue(ChatCapabilities.knownModel("glm-5.3-flash").vision());
        assertTrue(ChatCapabilities.knownModel("deepseek-v4.1-flash-1017").vision());
        assertFalse(ChatCapabilities.knownModel("deepseek-v4-pro").vision());
        assertTrue(ChatCapabilities.knownModel("deepseek-flash").vision());
        assertTrue(ChatCapabilities.knownModel("kimi-k2.6").vision());
        assertTrue(ChatCapabilities.knownModel("kimi-k3.1-pro-highspeed").vision());
        assertFalse(ChatCapabilities.knownModel("kimi-k2").vision());
        assertTrue(ChatCapabilities.knownModel("qwen3-omni").vision());
        assertTrue(ChatCapabilities.knownModel("qwen3-vl-plus").vision());
        assertTrue(ChatCapabilities.knownModel("doubao-1.6-vision").vision());
        assertTrue(ChatCapabilities.knownModel("grok-4").vision());
        assertTrue(ChatCapabilities.knownModel("gpt-5.4-mini").vision());
        assertFalse(ChatCapabilities.knownModel("gpt-5-chat").vision());
        // 8b 是参数量不是版本号：qwen3-8b 不能当成 qwen 3.8 吃图
        assertFalse(ChatCapabilities.knownModel("qwen3-8b").vision());
        // 认不出来的仍然留空，让用户覆盖，而不是瞎猜
        assertNull(ChatCapabilities.knownModel("some-unknown-model"));
        // 具体变体的分数更高时，家族通配不会把它带跑
        assertTrue(ChatCapabilities.knownModel("deepseek-v4-flash-vision-exp").vision());
        assertTrue(ChatCapabilities.knownModel("claude-sonnet-4-5-20250929").reasoning());
        assertTrue(ChatCapabilities.knownModel("claude-sonnet-4-5-20250929").files());
    }

    @Test
    void visionProbeVerdictsFollowThePictureAnswer() {
        assertEquals("supported", ChatProbeService.verdict(200, "7314", null));
        assertEquals("supported", ChatProbeService.verdict(200, "图上的数字是：7314", null));
        assertEquals("unsupported",
                ChatProbeService.verdict(400, "", "model does not support image input"));
        assertEquals("unsupported", ChatProbeService.verdict(200, "抱歉，我无法查看图片。", null));
        assertEquals("unsupported", ChatProbeService.verdict(200, "I can't see images.", null));
        assertEquals("uncertain", ChatProbeService.verdict(200, "这是一张白底黑字的图。", null));
        // 限流/超时是「这次没测成」，不能写成「不支持」
        assertEquals("error", ChatProbeService.verdict(429, "", "rate limited"));
        assertEquals("error", ChatProbeService.verdict(null, "", "connect timeout"));
    }

    @Test
    void bundledVisionProbeImageIsAPng() throws IOException {
        try (InputStream in = ChatProbeService.class.getResourceAsStream("vision-probe.png")) {
            assertNotNull(in, "vision-probe.png 必须打进 jar");
            assertArrayEquals(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A},
                    in.readNBytes(8));
        }
    }

    @Test
    void modelCatalogReadsItsOwnCacheFormat() throws IOException {
        Path dir = Files.createTempDirectory("hdsl-catalog");
        Files.writeString(dir.resolve("models.dev.json"), """
                {"updatedAt": 123, "models": {
                  "qwen3.8-flash": {"vision": true, "tools": true, "reasoning": true, "context": 1000000, "output": 65536},
                  "text-only-model": {"vision": false, "tools": false, "reasoning": false, "context": 8192, "output": 2048}
                }}""");
        ChatModelCatalog.install(dir);
        assertEquals(2, ChatModelCatalog.size());
        ChatCapabilities.Capabilities caps = ChatModelCatalog.resolve("qwen3.8-flash");
        assertNotNull(caps);
        assertTrue(caps.vision());
        assertTrue(caps.reasoning());
        assertEquals("catalog", caps.source());
        assertEquals(1_000_000, caps.maxContext());
        assertNull(ChatModelCatalog.resolve("not-in-the-catalog"));
        // 目录是全局状态，测完清掉，别影响同 JVM 的其他用例
        ChatModelCatalog.install(Files.createTempDirectory("hdsl-catalog-empty"));
    }

    /// models.dev 的上下文是外部数据（同一 id 多家供应商投票取最小）：阿里云
    /// token plan 之类把 1M 的 `deepseek-v4.1-flash-1017` 报成 256K。内置知名
    /// 模型表认识它时必须按表（1M）算，否则占用环会显示超 100% 并提前自动压缩。
    @Test
    void knownModelTableWinsOverCatalogForContext() throws Exception {
        Path dir = Files.createTempDirectory("hdsl-catalog-wrong");
        try {
            Files.writeString(dir.resolve("models.dev.json"), """
                    {"updatedAt": 123, "models": {
                      "deepseek-v4.1-flash-1017": {"vision": true, "tools": true, "reasoning": true, "context": 256000, "output": 32768}
                    }}""");
            ChatModelCatalog.install(dir);
            // 目录本身确实把它报成 256K（问题存在）
            ChatCapabilities.Capabilities fromCatalog = ChatModelCatalog.resolve("deepseek-v4.1-flash-1017");
            assertNotNull(fromCatalog);
            assertEquals(256_000, fromCatalog.maxContext());

            // 但能力解析先查内置表：1M，source=builtin
            ChatCapabilities.Capabilities resolved =
                    ChatCapabilities.resolve(null, null, "deepseek-v4.1-flash-1017", "openai-completions");
            assertEquals(1_000_000, resolved.maxContext());
            assertEquals("builtin", resolved.source());

            // 表里没有的新模型仍然由目录补上
            Files.writeString(dir.resolve("models.dev.json"), """
                    {"updatedAt": 123, "models": {
                      "brand-new-model-9b": {"vision": true, "tools": true, "reasoning": false, "context": 512000, "output": 16000}
                    }}""");
            ChatModelCatalog.install(dir);
            ChatCapabilities.Capabilities fromCatalogOnly =
                    ChatCapabilities.resolve(null, null, "brand-new-model-9b", "openai-completions");
            assertEquals(512_000, fromCatalogOnly.maxContext());
            assertEquals("catalog", fromCatalogOnly.source());
        } finally {
            ChatModelCatalog.install(Files.createTempDirectory("hdsl-catalog-empty"));
        }
    }
}