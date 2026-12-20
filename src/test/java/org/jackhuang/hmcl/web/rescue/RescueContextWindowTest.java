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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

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
}
