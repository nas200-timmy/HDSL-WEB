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

import org.jackhuang.hmcl.dsh.DshAccount;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KimiAccountConfigTest {

    private static DshAccount account() {
        return new DshAccount(DshAccount.AccountKind.THIRD_PARTY, "deepseek", "sk-secret",
                "https://gw.example.com/v1", "work", null, null);
    }

    @Test
    void writesEveryModelAndRestoresTheOriginal(@TempDir Path home) throws IOException {
        Path dir = home.resolve(".kimi-code");
        Files.createDirectories(dir);
        Path config = dir.resolve("config.toml");
        String original = "default_model = \"old\"\n\n[providers.user]\ntype = \"openai\"\n";
        Files.writeString(config, original, StandardCharsets.UTF_8);

        Map<String, String> env = KimiAccountConfig.prepare("inst-1", home, account(),
                List.of("deepseek-chat", "deepseek-reasoner"));
        assertEquals("sk-secret", env.get(KimiAccountConfig.KEY_ENV));

        String written = Files.readString(config, StandardCharsets.UTF_8);
        assertTrue(written.contains("default_model = \"hdsl/deepseek-chat\""));
        assertTrue(written.contains("[models.\"hdsl/deepseek-chat\"]"));
        assertTrue(written.contains("[models.\"hdsl/deepseek-reasoner\"]"));
        assertTrue(written.contains("api_key_env = \"HDSL_ACCOUNT_KEY\""));
        assertTrue(written.contains("[providers.user]"));
        assertFalse(written.contains("sk-secret"), "the key must stay in the environment");
        assertTrue(Files.isRegularFile(dir.resolve("config.toml.hdsl-orig")));

        KimiAccountConfig.restore("inst-1");
        assertEquals(original, Files.readString(config, StandardCharsets.UTF_8));
        assertFalse(Files.exists(dir.resolve("config.toml.hdsl-state")));
    }

    @Test
    void aSecondPrepareReplacesItsOwnBlock(@TempDir Path home) throws IOException {
        KimiAccountConfig.prepare("inst-2", home, account(), List.of("a"));
        String second = KimiAccountConfig.compose(
                Files.readString(home.resolve(".kimi-code/config.toml")),
                account(), "b", List.of("b"));
        assertEquals(1, second.split("hdsl account injection", -1).length - 1 - 1);
        assertTrue(second.contains("[models.\"hdsl/b\"]"));
        assertFalse(second.contains("[models.\"hdsl/a\"]"));
        KimiAccountConfig.restore("inst-2");
    }

    @Test
    void noCatalogueWritesNothing(@TempDir Path home) throws IOException {
        assertTrue(KimiAccountConfig.prepare("inst-3", home, account(), List.of()).isEmpty());
        assertFalse(Files.exists(home.resolve(".kimi-code/config.toml")));
    }

    @Test
    void writesThinkingControlsPerVendor(@TempDir Path home) throws IOException {
        String qwen = KimiAccountConfig.compose("", account(), "qwen3.8-max",
                List.of("qwen3.8-max", "qwen3.7-max", "qwen-max"));
        assertTrue(qwen.contains("support_efforts = [\"low\", \"medium\", \"xhigh\"]"));
        assertTrue(qwen.contains("default_effort = \"xhigh\""));
        assertTrue(qwen.contains("[models.\"hdsl/qwen3.7-max\"]\nprovider = \"hdsl\""));
        assertFalse(qwen.contains("[models.\"hdsl/qwen3.7-max\"]\nprovider = \"hdsl\"\nmodel = \"qwen3.7-max\"\nmax_context_size = 262144\ncapabilities = [\"tool_use\", \"thinking\"]\nsupport_efforts"));

        KimiAccountConfig.prepare("inst-traits", home, account(),
                List.of("qwen3.8-max", "qwen3.7-max", "qwen-max"));
        String written = Files.readString(home.resolve(".kimi-code/config.toml"));
        assertTrue(written.contains("support_efforts = [\"low\", \"medium\", \"xhigh\"]"));
        // qwen3.7 has no effort list; qwen-max has no thinking at all.
        assertTrue(written.contains("[models.\"hdsl/qwen3.7-max\"]"));
        assertTrue(written.contains("capabilities = [\"tool_use\", \"thinking\"]"));
        assertTrue(written.contains("capabilities = [\"tool_use\"]"));
        KimiAccountConfig.restore("inst-traits");
    }

    @Test
    void deepSeekAndKimiDeclareTheirEfforts(@TempDir Path home) throws IOException {
        KimiAccountConfig.prepare("inst-traits-2", home, account(),
                List.of("deepseek-chat", "kimi-k3"));
        String written = Files.readString(home.resolve(".kimi-code/config.toml"));
        assertTrue(written.contains("[models.\"hdsl/deepseek-chat\"]"));
        assertTrue(written.contains("support_efforts = [\"low\", \"high\", \"max\"]"));
        assertTrue(written.contains("default_effort = \"high\""));
        assertTrue(written.contains("default_effort = \"max\""));
        KimiAccountConfig.restore("inst-traits-2");
    }
}
