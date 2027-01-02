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
package org.jackhuang.hmcl.web.codex;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CodexAccountConfigTest {

    @Test
    void managedBlocksKeepTopLevelKeysAboveAllTablesAndNeverContainKey() {
        String original = """
                sandbox_mode = "danger-full-access"
                approval_policy = "on-request"

                [model_providers.custom]
                name = "用户自己的供应商"
                base_url = "https://example.test/v1"
                """;
        String merged = CodexAccountConfig.compose(original, "DeepSeek", "https://api.deepseek.com/v1", "responses", "deepseek-chat");

        assertTrue(merged.indexOf("model_provider = \"hdsl\"") < merged.indexOf("sandbox_mode"),
                "model_provider 必须出现在所有 [table] 之前");
        assertTrue(merged.indexOf("sandbox_mode") < merged.indexOf("[model_providers.hdsl]"),
                "用户原有顶层键必须留在 provider 表之前");
        assertTrue(merged.indexOf("[model_providers.custom]") < merged.indexOf("[model_providers.hdsl]"));
        assertTrue(merged.contains("wire_api = \"responses\""));
        assertTrue(merged.contains("env_key = \"" + CodexAccountConfig.KEY_ENV + "\""));
        assertFalse(merged.contains("sk-test-key"));
        int ctx = org.jackhuang.hmcl.dsh.ModelContexts.contextOf("deepseek-chat");
        assertTrue(merged.contains("model_context_window = " + ctx + "\n"));
        assertTrue(merged.contains("model_auto_compact_token_limit = " + (ctx * 75L / 100L) + "\n"));
        assertTrue(merged.indexOf("model_context_window = ") < merged.indexOf("sandbox_mode"),
                "窗口覆盖也必须是 TOML 顶层键");

        String cleared = CodexAccountConfig.stripManaged(merged);
        assertEquals(original, cleared, "解绑后必须还原用户原配置");
    }

    @Test
    void rePrepareReplacesOldManagedBlockWithoutDuplicatingTables() {
        String first = CodexAccountConfig.compose("", "A", "https://a.test/v1", "chat", "m1");
        String second = CodexAccountConfig.compose(first, "B", "https://b.test/v1", "responses", "m2");
        assertEquals(1, count(second, "[model_providers.hdsl]"));
        assertEquals(1, count(second, "model_provider = "));
        assertFalse(second.contains("https://a.test"));
        assertTrue(second.contains("wire_api = \"responses\""));
    }

    @Test
    void baseUrlNormalizationHandlesBareHostsAndFullEndpoints() {
        assertEquals("https://api.deepseek.com/v1", CodexAccountConfig.normalizeBaseUrl("https://api.deepseek.com"));
        assertEquals("https://api.deepseek.com/v1", CodexAccountConfig.normalizeBaseUrl("https://api.deepseek.com/v1/"));
        assertEquals("https://api.deepseek.com/v1",
                CodexAccountConfig.normalizeBaseUrl("https://api.deepseek.com/v1/chat/completions"));
        assertEquals("https://open.bigmodel.cn/api/coding/paas/v4",
                CodexAccountConfig.normalizeBaseUrl("https://open.bigmodel.cn/api/coding/paas/v4"));
        assertEquals("", CodexAccountConfig.normalizeBaseUrl(null));
    }

    private static int count(String s, String needle) {
        int n = 0;
        int i = 0;
        while ((i = s.indexOf(needle, i)) >= 0) {
            n++;
            i += needle.length();
        }
        return n;
    }
}
