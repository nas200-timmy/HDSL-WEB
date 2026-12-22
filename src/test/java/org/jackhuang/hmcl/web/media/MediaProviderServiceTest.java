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
package org.jackhuang.hmcl.web.media;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jackhuang.hmcl.dsh.DshAccount;
import org.jackhuang.hmcl.setting.LauncherSettings;
import org.jackhuang.hmcl.setting.MediaProviderKey;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// 服务分组要按厂商合并：MiniMax 一个账户同时喂 H3 图片与海螺视频，左列表只能
/// 出现一次；没有配置任何东西时才允许「内置演示」占位。
class MediaProviderServiceTest {

    private final LauncherSettings settings = SettingsManager.settings();
    private List<DshAccount> accounts;
    private List<MediaProviderKey> keys;
    private java.util.Map<String, String> bindings;

    @BeforeEach
    void isolateSettings() {
        accounts = new ArrayList<>(settings.getAccounts());
        keys = new ArrayList<>(settings.getMediaProviderKeys());
        bindings = new java.util.LinkedHashMap<>(settings.getMediaProviderBindings());
        settings.getAccounts().clear();
        settings.getMediaProviderKeys().clear();
        settings.getMediaProviderBindings().clear();
    }

    @AfterEach
    void restoreSettings() {
        settings.getAccounts().clear();
        settings.getAccounts().addAll(accounts);
        settings.getMediaProviderKeys().clear();
        settings.getMediaProviderKeys().addAll(keys);
        settings.getMediaProviderBindings().clear();
        settings.getMediaProviderBindings().putAll(bindings);
    }

    @Test
    void explicitBindingPicksWhichAccountFeedsEachProvider() {
        DshAccount first = new DshAccount("dashscope-aliyuncs-com", "sk-payg-first", null, "按量A");
        DshAccount second = new DshAccount("dashscope-aliyuncs-com", "sk-payg-second", null, "按量B");
        settings.getAccounts().add(first);
        settings.getAccounts().add(second);

        assertEquals("sk-payg-first", MediaProviderService.bindingFor("bailian").resolved().apiKey(),
                "auto binding is deterministic instead of last-write-wins");

        MediaProviderService.bindAccount("bailian", second.key());
        assertEquals("sk-payg-second", MediaProviderService.bindingFor("bailian").resolved().apiKey());
        assertTrue(MediaProviderService.bindingFor("bailian").explicit());
        assertEquals("sk-payg-first", MediaProviderService.bindingFor("qianwen-paid").resolved().apiKey(),
                "binding bailian must not hijack qianwen-paid");

        MediaProviderService.bindAccount("bailian", null);
        assertEquals("sk-payg-first", MediaProviderService.bindingFor("bailian").resolved().apiKey());
    }

    @Test
    void wanAccessKeyOnlyFeedsTheWanProvider() {
        settings.getAccounts().add(new DshAccount("wan-custom", "wan-sk.test-key", null, "万相"));
        assertEquals("wan-sk.test-key", MediaProviderService.bindingFor("wan").resolved().apiKey());
        assertEquals(null, MediaProviderService.bindingFor("bailian"));
        assertEquals(null, MediaProviderService.bindingFor("qianwen-paid"));
        assertEquals(null, MediaProviderService.bindingFor("qianwen"));
    }

    @Test
    void oneMinimaxAccountFeedsImageAndVideoProviders() {
        settings.getAccounts().add(new DshAccount("minimax-cn", "sk-minimax-test", null, null));

        JsonObject minimax = group(MediaProviderService.services(), "minimax");
        assertNotNull(minimax);
        assertEquals(1, minimax.getAsJsonArray("llm").size());
        JsonArray media = minimax.getAsJsonArray("media");
        assertEquals(2, media.size());
        for (var element : media) {
            JsonObject provider = element.getAsJsonObject();
            assertTrue(provider.get("configured").getAsBoolean(), provider.get("id").getAsString());
            assertEquals(1, provider.getAsJsonArray("keys").size());
            assertEquals("account", provider.getAsJsonArray("keys").get(0)
                    .getAsJsonObject().get("source").getAsString());
        }

        // 有真实 key 时演示项必须消失。
        assertNullDemo(MediaProviderService.services());
    }

    @Test
    void codingPlanDoesNotInheritVideo() {
        settings.getAccounts().add(new DshAccount(
                "minimax-cn-coding-plan", "sk-coding-test", null, null));
        JsonObject minimax = group(MediaProviderService.services(), "minimax");
        assertNotNull(minimax);
        for (var element : minimax.getAsJsonArray("media")) {
            JsonObject provider = element.getAsJsonObject();
            if ("minimax".equals(provider.get("id").getAsString())) {
                assertFalse(provider.get("configured").getAsBoolean());
            }
        }
    }

    @Test
    void explicitKeyWinsAndOnlyTheDemoIsOfferedWhenNothingIsConfigured() {
        settings.getMediaProviderKeys().add(new MediaProviderKey(
                "fal", "sk-fal-test", "https://fal.run", "mine", 1L));
        JsonObject fal = group(MediaProviderService.services(), "fal");
        assertNotNull(fal);
        JsonObject provider = fal.getAsJsonArray("media").get(0).getAsJsonObject();
        assertTrue(provider.get("configured").getAsBoolean());
        assertEquals("panel", provider.getAsJsonArray("keys").get(0)
                .getAsJsonObject().get("source").getAsString());

        settings.getMediaProviderKeys().clear();
        JsonObject demo = group(MediaProviderService.services(), "placeholder");
        assertNotNull(demo);
        assertTrue(demo.get("demo").getAsBoolean());
    }

    private static JsonObject group(JsonArray services, String id) {
        for (var element : services) {
            JsonObject group = element.getAsJsonObject();
            if (id.equals(group.get("id").getAsString())) return group;
        }
        return null;
    }

    private static void assertNullDemo(JsonArray services) {
        for (var element : services) {
            JsonObject group = element.getAsJsonObject();
            assertFalse("placeholder".equals(group.get("id").getAsString()));
        }
    }
}
