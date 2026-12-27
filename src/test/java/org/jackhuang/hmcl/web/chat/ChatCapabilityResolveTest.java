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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatCapabilityResolveTest {

    @Test
    void staleProbeLimitsDoNotOverrideBuiltInKnownModel(@TempDir Path data) throws Exception {
        try (ChatStore store = new ChatStore(data)) {
            String model = "k3.2-flash";
            String reasoningJson = new ChatCapabilities.ReasoningMode("effort", false,
                    ChatCapabilities.minimaxEfforts(), 0, 0, "probe", "effort").toJson().toString();
            store.saveCapability(new ChatStore.Capability("acct", model,
                    false, true, false, true, 32_768, 4_096,
                    "probe", System.currentTimeMillis(), reasoningJson));

            ChatCapabilities.Capabilities caps = ChatCapabilities.resolve(
                    store, "acct", model, "openai-completions");

            assertEquals(1_000_000, caps.maxContext());
            assertEquals(131_072, caps.maxOutput());
            assertEquals("probe", caps.source());
            assertFalse(caps.vision(), "probe 实测的 vision=false 开关仍需保留");
            assertTrue(caps.files());
            assertTrue(caps.reasoning(), "内置表 reasoning=true 不能被旧的 vision probe false 关掉");
            assertNotNull(caps.probedReasoning());
            assertEquals("effort", caps.probedReasoning().dialect());
        }
    }

    @Test
    void reasoningFloorRaisesTinyBudgetForNonManualOnly(@TempDir Path data) throws Exception {
        try (ChatStore store = new ChatStore(data)) {
            store.saveCapability(new ChatStore.Capability("acct", "custom-reasoner",
                    false, false, true, true, 32_768, 4_096,
                    "probe", System.currentTimeMillis()));
            ChatCapabilities.Capabilities thinking = ChatCapabilities.resolve(
                    store, "acct", "custom-reasoner", "openai-completions");
            assertEquals(16_384, thinking.maxOutput());
            assertEquals(32_768, thinking.maxContext());

            store.saveCapability(new ChatStore.Capability("acct", "custom-plain",
                    false, false, false, true, 32_768, 4_096,
                    "probe", System.currentTimeMillis()));
            ChatCapabilities.Capabilities plain = ChatCapabilities.resolve(
                    store, "acct", "custom-plain", "openai-completions");
            assertEquals(4_096, plain.maxOutput(), "非思考模型不套用 16K 下限");

            store.saveCapability(new ChatStore.Capability("acct", "custom-reasoner",
                    false, false, true, true, 32_768, 8_192,
                    "manual", System.currentTimeMillis()));
            ChatCapabilities.Capabilities manual = ChatCapabilities.resolve(
                    store, "acct", "custom-reasoner", "openai-completions");
            assertEquals(8_192, manual.maxOutput(), "manual 手动覆盖必须尊重用户原值");
        }
    }

    @Test
    void builtInOutputLimitsFollowOfficialVendorDocs() {
        assertEquals(393_216, ChatCapabilities.knownModel("deepseek-flash").maxOutput());
        assertEquals(393_216, ChatCapabilities.knownModel("deepseek-v4-pro").maxOutput());
        assertEquals(65_536, ChatCapabilities.knownModel("deepseek-v3.2").maxOutput());
        assertEquals(131_072, ChatCapabilities.knownModel("glm-4.6").maxOutput());
        assertEquals(131_072, ChatCapabilities.knownModel("glm-4.7-flash").maxOutput());
        assertEquals(131_072, ChatCapabilities.knownModel("glm-5.1").maxOutput());
        assertEquals(98_304, ChatCapabilities.knownModel("glm-4.5").maxOutput());
        assertEquals(32_768, ChatCapabilities.knownModel("glm-4.6v").maxOutput());
        assertEquals(16_384, ChatCapabilities.knownModel("glm-4.5v").maxOutput());
        assertEquals(262_144, ChatCapabilities.knownModel("qwen4-max").maxOutput());
        assertEquals(131_072, ChatCapabilities.knownModel("qwen3.7-plus").maxOutput());
        assertEquals(65_536, ChatCapabilities.knownModel("qwen3.5-plus").maxOutput());
        assertEquals(32_768, ChatCapabilities.knownModel("qwen-flash").maxOutput());
        assertEquals(262_144, ChatCapabilities.knownModel("kimi-k2.6").maxOutput());
        assertEquals(64_000, ChatCapabilities.knownModel("doubao-seed-1-8-250628").maxOutput());
        assertEquals(64_000, ChatCapabilities.knownModel("doubao-seed-1-6-250615").maxOutput());
        assertEquals(32_000, ChatCapabilities.knownModel("doubao-seed-1-6-flash-250715").maxOutput());
        assertEquals(30_000, ChatCapabilities.knownModel("grok-4.3").maxOutput());
        assertEquals(262_144, ChatCapabilities.knownModel("MiniMax-M4").maxOutput());
        assertEquals(524_288, ChatCapabilities.knownModel("MiniMax-M3.1-Flash").maxOutput());
        assertEquals(65_536, ChatCapabilities.knownModel("step-3.5-flash").maxOutput());
        assertEquals(65_536, ChatCapabilities.knownModel("step-3.7-flash").maxOutput());

        ChatCapabilities.Capabilities sonnet37 = ChatCapabilities.knownModel("claude-3-7-sonnet-latest");
        assertTrue(sonnet37.reasoning());
        assertEquals(64_000, sonnet37.maxOutput());
        assertEquals(64_000, ChatCapabilities.knownModel("claude-sonnet-4-20250514").maxOutput());
        assertEquals(128_000, ChatCapabilities.knownModel("claude-opus-4-6").maxOutput());
    }
}
