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

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jackhuang.hmcl.dsh.DshAccount;
import org.jackhuang.hmcl.dsh.ModelContexts;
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

class PiAccountConfigTest {

    private static DshAccount account(String vendor, String model, String base) {
        return new DshAccount(DshAccount.AccountKind.THIRD_PARTY, vendor, "sk-secret", base,
                "work", model, null);
    }

    private static DshAccount deepseek() {
        return account("deepseek", "deepseek-chat", "https://gw.example.com/v1");
    }

    private static JsonObject read(Path file) throws IOException {
        return JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8))
                .getAsJsonObject();
    }

    @Test
    void writesEveryModelAndRestoresTheOriginal(@TempDir Path home) throws IOException {
        Path dir = home.resolve(".pi/agent");
        Files.createDirectories(dir);
        Path models = dir.resolve("models.json");
        String original = """
                {
                  "providers": {
                    "user": {
                      "baseUrl": "https://user.example.com/v1",
                      "api": "openai-completions",
                      "models": [{ "id": "keep" }]
                    }
                  }
                }
                """;
        Files.writeString(models, original, StandardCharsets.UTF_8);
        Path settings = dir.resolve("settings.json");
        Files.writeString(settings, """
                {
                  "theme": "dark",
                  "defaultProvider": "user",
                  "defaultModel": "keep"
                }
                """, StandardCharsets.UTF_8);

        Map<String, String> env = PiAccountConfig.prepare("inst-1", home, deepseek(),
                List.of("deepseek-chat", "deepseek-reasoner"));
        assertEquals("sk-secret", env.get(PiAccountConfig.KEY_ENV));

        String written = Files.readString(models, StandardCharsets.UTF_8);
        assertTrue(written.contains("\"user\""), "the person's provider must survive");
        assertTrue(written.contains("\"hdsl\""));
        assertTrue(written.contains("\"apiKey\": \"$HDSL_ACCOUNT_KEY\""));
        assertFalse(written.contains("sk-secret"), "the key must stay in the environment");
        assertTrue(written.contains("\"contextWindow\": " + ModelContexts.contextOf("deepseek-chat")));
        assertTrue(written.contains("\"maxTokens\": " + ModelContexts.outputOf("deepseek-chat")));
        assertTrue(written.contains("\"maxTokensField\": \"max_tokens\""));
        assertTrue(written.contains("\"thinkingFormat\": \"deepseek\""));

        JsonObject settingsNow = read(settings);
        assertEquals("hdsl", settingsNow.get("defaultProvider").getAsString());
        assertEquals("deepseek-chat", settingsNow.get("defaultModel").getAsString());
        assertEquals("dark", settingsNow.get("theme").getAsString());

        PiAccountConfig.restore("inst-1");
        assertEquals(original, Files.readString(models, StandardCharsets.UTF_8));
        JsonObject restored = read(settings);
        assertEquals("user", restored.get("defaultProvider").getAsString());
        assertEquals("keep", restored.get("defaultModel").getAsString());
        assertEquals("dark", restored.get("theme").getAsString());
        assertFalse(Files.exists(dir.resolve("models.json.hdsl-state")));
        assertFalse(Files.exists(dir.resolve("settings.json.hdsl-state")));
    }

    @Test
    void anExplicitModelNeedsNoCatalogue(@TempDir Path home) throws IOException {
        Map<String, String> env = PiAccountConfig.prepare("inst-2", home, deepseek(), List.of());
        assertEquals("sk-secret", env.get(PiAccountConfig.KEY_ENV));
        JsonObject models = read(home.resolve(".pi/agent/models.json"));
        assertEquals(1, models.getAsJsonObject("providers").getAsJsonObject("hdsl")
                .getAsJsonArray("models").size());
        PiAccountConfig.restore("inst-2");
    }

    @Test
    void noModelAndNoCatalogueWritesNothing(@TempDir Path home) {
        assertTrue(PiAccountConfig.prepare("inst-3", home,
                account("deepseek", "", "https://gw.example.com/v1"), List.of()).isEmpty());
        assertFalse(Files.exists(home.resolve(".pi/agent/models.json")));
    }

    @Test
    void anAccountWithoutABaseUrlWritesNothing(@TempDir Path home) {
        assertTrue(PiAccountConfig.prepare("inst-4", home,
                account("unknown-vendor", "some-model", null), List.of()).isEmpty());
        assertFalse(Files.exists(home.resolve(".pi/agent/models.json")));
    }

    @Test
    void qwenDeclaresItsEffortsAndItsCompatSwitches(@TempDir Path home) throws IOException {
        PiAccountConfig.prepare("inst-5", home,
                account("alibaba-cn", "qwen3.8-max",
                        "https://dashscope.aliyuncs.com/compatible-mode/v1"),
                List.of("qwen3.8-max", "qwen3.7-max", "qwen-max"));

        JsonObject provider = read(home.resolve(".pi/agent/models.json"))
                .getAsJsonObject("providers").getAsJsonObject("hdsl");
        JsonObject compat = provider.getAsJsonObject("compat");
        assertEquals("qwen", compat.get("thinkingFormat").getAsString());
        assertEquals("max_tokens", compat.get("maxTokensField").getAsString());
        assertFalse(compat.get("supportsReasoningEffort").getAsBoolean());

        JsonObject effort = provider.getAsJsonArray("models").get(0).getAsJsonObject();
        JsonObject map = effort.getAsJsonObject("thinkingLevelMap");
        assertEquals("low", map.get("low").getAsString());
        assertEquals("medium", map.get("medium").getAsString());
        assertEquals("xhigh", map.get("xhigh").getAsString());
        assertTrue(map.get("high").isJsonNull(), "qwen3.8 does not take `high`");
        assertTrue(map.get("max").isJsonNull());

        JsonObject toggle = provider.getAsJsonArray("models").get(1).getAsJsonObject();
        assertTrue(toggle.get("reasoning").getAsBoolean());
        assertFalse(toggle.has("thinkingLevelMap"), "toggle-only models keep Pi's defaults");

        JsonObject plain = provider.getAsJsonArray("models").get(2).getAsJsonObject();
        assertFalse(plain.has("reasoning"), "qwen-max does not think");

        PiAccountConfig.restore("inst-5");
    }

    @Test
    void anthropicVendorsDoNotGetOpenAiCompat(@TempDir Path home) throws IOException {
        // zai-coding-cn 是套餐端点、协议 anthropic-messages；zai 已改成按量端点
        // （openai-completions），拿它测这条就测不到「Anthropic 供应商不该拿到 OpenAI compat」。
        PiAccountConfig.prepare("inst-6", home,
                account("zai-coding-cn", "glm-4.6", "https://open.bigmodel.cn/api/coding/paas/v4"),
                List.of("glm-4.6"));
        JsonObject provider = read(home.resolve(".pi/agent/models.json"))
                .getAsJsonObject("providers").getAsJsonObject("hdsl");
        assertEquals("anthropic-messages", provider.get("api").getAsString());
        assertFalse(provider.has("compat"));
        PiAccountConfig.restore("inst-6");
    }

    @Test
    void aSecondPrepareReplacesOnlyItsOwnProvider(@TempDir Path home) throws IOException {
        PiAccountConfig.prepare("inst-7", home, deepseek(), List.of("deepseek-chat"));
        PiAccountConfig.prepare("inst-7", home,
                account("moonshotai", "kimi-k3", "https://api.moonshot.ai/v1"),
                List.of("kimi-k3"));
        JsonObject providers = read(home.resolve(".pi/agent/models.json"))
                .getAsJsonObject("providers");
        assertEquals(1, providers.size(), "one `hdsl` provider, not an accumulated list");
        assertEquals("kimi-k3", providers.getAsJsonObject("hdsl")
                .getAsJsonArray("models").get(0).getAsJsonObject().get("id").getAsString());
        PiAccountConfig.restore("inst-7");
    }

    @Test
    void aModelPickedDuringTheRunIsKept(@TempDir Path home) throws IOException {
        Path settings = home.resolve(".pi/agent/settings.json");
        PiAccountConfig.prepare("inst-8", home, deepseek(), List.of("deepseek-chat", "other"));

        JsonObject edited = read(settings);
        edited.addProperty("defaultModel", "other");
        Files.writeString(settings, edited.toString(), StandardCharsets.UTF_8);

        PiAccountConfig.restore("inst-8");
        JsonObject restored = read(settings);
        assertEquals("hdsl", restored.get("defaultProvider").getAsString());
        assertEquals("other", restored.get("defaultModel").getAsString(),
                "a model the person picked in the TUI must not be reset");
    }

    @Test
    void aStaleModelIsReplacedWhenTheAccountChanges(@TempDir Path home) throws IOException {
        Path settings = home.resolve(".pi/agent/settings.json");
        PiAccountConfig.prepare("inst-10", home, deepseek(), List.of("deepseek-chat"));

        JsonObject edited = read(settings);
        edited.addProperty("defaultModel", "from-the-old-account");
        Files.writeString(settings, edited.toString(), StandardCharsets.UTF_8);

        PiAccountConfig.prepare("inst-10", home,
                account("moonshotai", "kimi-k3", "https://api.moonshot.ai/v1"),
                List.of("kimi-k3"));
        JsonObject after = read(settings);
        assertEquals("kimi-k3", after.get("defaultModel").getAsString());
        PiAccountConfig.restore("inst-10");
    }

    @Test
    void invalidJsonIsLeftAlone(@TempDir Path home) throws IOException {
        Path dir = home.resolve(".pi/agent");
        Files.createDirectories(dir);
        Path models = dir.resolve("models.json");
        String broken = "{ this is not json";
        Files.writeString(models, broken, StandardCharsets.UTF_8);

        assertTrue(PiAccountConfig.prepare("inst-9", home, deepseek(),
                List.of("deepseek-chat")).isEmpty());
        assertEquals(broken, Files.readString(models, StandardCharsets.UTF_8));
        assertFalse(Files.exists(dir.resolve("settings.json")));
    }
}
