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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Grok's `$GROK_HOME/config.toml` block: the model tables the TUI's `/model`
/// lists, the key kept in the environment, and the stash/restore contract.
class GrokAccountConfigTest {

    @TempDir
    Path home;

    private static DshAccount account(String vendor, String model, String base) {
        return new DshAccount(DshAccount.AccountKind.THIRD_PARTY, vendor, "sk-secret", base,
                "work", model, null);
    }

    @Test
    void prepareWritesModelsWithoutTheKey() throws Exception {
        Map<String, String> env = GrokAccountConfig.prepare("i1", home,
                account("deepseek", "deepseek-chat", "https://gateway.example.com/v1"),
                List.of("deepseek-chat", "kimi-k3"));

        assertEquals("sk-secret", env.get("XAI_API_KEY"));
        assertTrue(env.get("GROK_CONFIG").contains("\"default\":\"hdsl\""));

        String config = Files.readString(home.resolve(".grok/config.toml"));
        assertTrue(config.contains("[model.\"hdsl\"]"));
        assertTrue(config.contains("model = \"deepseek-chat\""));
        assertTrue(config.contains("[model.\"hdsl-2\"]"));
        assertTrue(config.contains("model = \"kimi-k3\""));
        assertTrue(config.contains("env_key = \"XAI_API_KEY\""));
        assertTrue(config.contains("api_backend = \"chat_completions\""));
        assertFalse(config.contains("sk-secret"), "the key must stay out of the file");
    }

    @Test
    void prepareKeepsTheUsersOwnTextAndDoesNotCompound() throws Exception {
        Path directory = Files.createDirectories(home.resolve(".grok"));
        Path config = directory.resolve("config.toml");
        Files.writeString(config, "[features]\ntelemetry = false\n");

        GrokAccountConfig.prepare("i1", home, account("xai", "grok-4.6", null), List.of());
        GrokAccountConfig.prepare("i1", home, account("xai", "grok-4.5", null), List.of());

        String updated = Files.readString(config);
        assertTrue(updated.startsWith("[features]\ntelemetry = false"), updated);
        assertEquals(1, updated.split(">>> hdsl account injection", -1).length - 1,
                "a second launch must not append a second block");
        assertTrue(updated.contains("model = \"grok-4.5\""), "the newest block wins");
    }

    @Test
    void restorePutsTheOriginalFileBack() throws Exception {
        Path directory = Files.createDirectories(home.resolve(".grok"));
        Path config = directory.resolve("config.toml");
        Files.writeString(config, "telemetry = false\n");

        GrokAccountConfig.prepare("i1", home, account("xai", "grok-4.6", null), List.of());
        assertTrue(Files.readString(config).contains("[model.\"hdsl\"]"));

        GrokAccountConfig.restore("i1");
        assertEquals("telemetry = false\n", Files.readString(config));
        assertFalse(Files.exists(directory.resolve("config.toml.hdsl-orig")));
    }

    @Test
    void restoreRemovesAConfigTheLaunchCreated() {
        GrokAccountConfig.prepare("i1", home, account("xai", "grok-4.6", null), List.of());
        assertTrue(Files.isRegularFile(home.resolve(".grok/config.toml")));

        GrokAccountConfig.restore("i1");
        assertFalse(Files.exists(home.resolve(".grok/config.toml")));
    }

    @Test
    void noModelAndNoCatalogWritesNothing() {
        assertTrue(GrokAccountConfig.prepare("i1", home, account("xai", "", null), List.of())
                .isEmpty());
        assertFalse(Files.exists(home.resolve(".grok/config.toml")));
    }
}
