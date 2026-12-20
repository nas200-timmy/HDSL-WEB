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
package org.jackhuang.hmcl.web.rescue;

import org.hdsl.rescue.core.ModelConnection;
import org.jackhuang.hmcl.web.chat.ChatModelCatalog;
import org.jackhuang.hmcl.web.chat.ChatStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The rescue session's context window: an account's manual override applies,
/// the built-in known-model table beats the models.dev catalogue, and a window
/// that the provider has already exceeded is never shown as >100% nor used to
/// trigger auto-compaction.
class RescueContextWindowTest {

    @TempDir
    Path dataDir;

    @BeforeEach
    void noCatalog() throws Exception {
        ChatModelCatalog.install(Files.createTempDirectory("hdsl-catalog-empty"));
    }

    @Test
    void anAccountsManualOverrideIsUsedWhenTheConnectionNamesThatAccount() throws Exception {
        ChatStore store = new ChatStore(dataDir);
        try {
            store.saveCapability(new ChatStore.Capability(
                    "alibaba-token-plan", "deepseek-v4.1-flash-1017",
                    true, false, true, true, 400_000, 32_768, "manual", 1L));
            ModelConnection conn = new ModelConnection("openai",
                    "https://token-plan.cn-beijing.maas.aliyuncs.com/compatible-mode/v1",
                    "sk-test", "deepseek-v4.1-flash-1017");
            // Same account as the connection id: the manual override wins over the 1M table.
            assertEquals(400_000,
                    RescueService.resolveContextWindow(store, conn, "account:alibaba-token-plan"));
            // No account context (env/local connection): the row does not apply, builtin table 1M.
            assertEquals(1_000_000, RescueService.resolveContextWindow(store, conn, null));
            // Another account: its override is not this account's.
            assertEquals(1_000_000,
                    RescueService.resolveContextWindow(store, conn, "account:deepseek|deepseek"));
        } finally {
            store.close();
        }
    }

    @Test
    void theKnownModelTableResolvesTheAlibabaTokenPlanModelToOneMillion() {
        ModelConnection conn = new ModelConnection("openai",
                "https://token-plan.cn-beijing.maas.aliyuncs.com/compatible-mode/v1",
                "sk-test", "deepseek-v4.1-flash-1017");
        assertEquals(1_000_000,
                RescueService.resolveContextWindow(null, conn, "account:alibaba-token-plan"));
    }

    @Test
    void connectionIdAccountParsing() {
        assertEquals("alibaba-token-plan", RescueService.accountNameOf("account:alibaba-token-plan"));
        assertEquals("dashscope-aliyuncs-com|阿里云百炼",
                RescueService.accountNameOf("account:dashscope-aliyuncs-com|阿里云百炼"));
        assertNull(RescueService.accountNameOf("env:OPENAI"));
        assertNull(RescueService.accountNameOf("local:http://127.0.0.1:11434/v1"));
        assertNull(RescueService.accountNameOf(null));
    }

    @Test
    void aWindowAlreadyExceededByProviderUsageIsNeverShownAsOver100Percent() {
        // Catalogue said 256K but the provider accepted 260K tokens: trust the 1M table.
        assertEquals(1_000_000,
                RescueService.effectiveWindow(262_144, 270_000, "deepseek-v4.1-flash-1017"));
        // Unknown model: at minimum the accepted usage, never the smaller wrong window.
        assertEquals(300_000,
                RescueService.effectiveWindow(262_144, 300_000, "some-unknown-model"));
        // Normal case: the resolved window is kept as is.
        assertEquals(1_000_000,
                RescueService.effectiveWindow(1_000_000, 260_000, "deepseek-v4.1-flash-1017"));
        // No usage reported yet: unchanged.
        assertEquals(262_144, RescueService.effectiveWindow(262_144, 0, "some-unknown-model"));
    }

    /// The resolved window carries its source, which the context popup shows as
    /// 「上限来源」: a manual override says manual, the built-in table says builtin.
    @Test
    void resolveContextReportsWhereTheWindowCameFrom() throws Exception {
        ModelConnection conn = new ModelConnection("openai",
                "https://token-plan.cn-beijing.maas.aliyuncs.com/compatible-mode/v1",
                "sk-test", "deepseek-v4.1-flash-1017");
        var builtin = RescueService.resolveContext(null, conn, "account:alibaba-token-plan");
        assertEquals(1_000_000, builtin.maxContext());
        assertEquals("builtin", builtin.source());

        ChatStore store = new ChatStore(dataDir);
        try {
            store.saveCapability(new ChatStore.Capability(
                    "alibaba-token-plan", "deepseek-v4.1-flash-1017",
                    true, false, true, true, 400_000, 32_768, "manual", 1L));
            var manual = RescueService.resolveContext(store, conn, "account:alibaba-token-plan");
            assertEquals(400_000, manual.maxContext());
            assertEquals("manual", manual.source());
        } finally {
            store.close();
        }
    }

    /// The context popup splits the estimate into system (prompt + tool
    /// declarations), history messages, and attachments (extracted text +
    /// images) — the same buckets the chat page shows.
    @Test
    void estimateContextSplitsSystemHistoryAndAttachments() {
        List<org.hdsl.rescue.core.Message> history = List.of(
                org.hdsl.rescue.core.Message.user("请看附件",
                        List.of("data:image/png;base64,AAAA"),
                        List.of(new org.hdsl.rescue.core.Message.Attachment(
                                "att-1", "notes.md", "text/markdown", "text", 100, "抽取出来的正文内容".repeat(10)))),
                org.hdsl.rescue.core.Message.assistant("收到", null));
        var tools = org.hdsl.rescue.tool.CommonTools.registry().all();
        var est = RescueService.estimateContext("系统提示".repeat(3), tools, history);
        // System includes the prompt plus every declared tool's name/description/schema.
        assertTrue(est.system() > 0, "system prompt and tool declarations count");
        // History = user text + assistant text (attachment text is in its own bucket).
        assertEquals((("请看附件".length() + "收到".length()) / 3), est.history());
        // Attachments = extracted text / 3 + one image at 1000 tokens.
        assertEquals(("抽取出来的正文内容".repeat(10).length() / 3) + 1000, est.attachments());
        assertEquals(1, est.images());
        // The total is system + history + attachments.
        assertEquals(est.system() + est.history() + est.attachments(), est.total());
    }
}
