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
package org.jackhuang.hmcl.web.studio;

import com.google.gson.JsonObject;
import org.jackhuang.hmcl.dsh.DshAccount;
import org.jackhuang.hmcl.dsh.DshVendor;
import org.jackhuang.hmcl.web.chat.ChatEndpoints;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// 面板 → Studio 的协议交接：Anthropic 账户必须把协议/端点原样带过去，
/// 否则 Studio 会拿 OpenAI 的 `/chat/completions` 去请求 `/messages`，必定 404。
class StudioModelFeedTest {

    private static DshVendor minimaxCodingPlan() {
        return new DshVendor("minimax-cn-coding-plan", "minimax-cn-coding-plan",
                "MINIMAX_CN_CODING_PLAN_API_KEY", "anthropic-messages",
                "https://api.minimax.cn/anthropic/v1", false);
    }

    @Test
    void customAnthropicVendorIsHandedOffAsAnthropicMessages() {
        DshAccount account = new DshAccount(DshAccount.AccountKind.THIRD_PARTY,
                "minimax-cn-coding-plan", "sk-cp-test-key", null, null,
                "MiniMax-M4", null);
        JsonObject json = StudioModelFeed.accountJson(account, false, List.of(minimaxCodingPlan()));

        assertEquals(ChatEndpoints.ANTHROPIC_MESSAGES, json.get("protocol").getAsString());
        assertEquals("https://api.minimax.cn/anthropic/v1", json.get("baseUrl").getAsString());
        // 面板的鉴权语义：`anthropic` / `x-api-key` 都表示 x-api-key 头。
        assertEquals("anthropic", json.get("authStyle").getAsString());
        assertEquals("/messages", json.get("chatPath").getAsString());
        assertEquals("/models", json.get("modelsPath").getAsString());
        assertFalse(json.has("apiKey"), "includeKey=false 时不能带 key");
        assertEquals(1, json.getAsJsonArray("models").size(),
                "默认模型应作为兜底出现在 models 里");
        assertEquals("MiniMax-M4", json.getAsJsonArray("models").get(0)
                .getAsJsonObject().get("id").getAsString());
    }

    @Test
    void offeredAnthropicVendorKeepsClaudePaths() {
        DshAccount account = new DshAccount("anthropic", "sk-ant-test", null, null);
        JsonObject json = StudioModelFeed.accountJson(account, true, List.of());

        assertEquals(ChatEndpoints.ANTHROPIC_MESSAGES, json.get("protocol").getAsString());
        assertEquals("https://api.anthropic.com", json.get("baseUrl").getAsString());
        assertEquals("/v1/messages", json.get("chatPath").getAsString());
        assertTrue(json.has("apiKey"), "内部交接要带 key");
    }

    @Test
    void openAiAccountsRemainOpenAiCompletions() {
        DshAccount account = new DshAccount("deepseek", "sk-test", null, null);
        JsonObject json = StudioModelFeed.accountJson(account, false, List.of());

        assertEquals(ChatEndpoints.OPENAI_COMPLETIONS, json.get("protocol").getAsString());
        assertEquals("https://api.deepseek.com", json.get("baseUrl").getAsString());
        assertEquals("/chat/completions", json.get("chatPath").getAsString());
        assertEquals("bearer", json.get("authStyle").getAsString());
    }
}
