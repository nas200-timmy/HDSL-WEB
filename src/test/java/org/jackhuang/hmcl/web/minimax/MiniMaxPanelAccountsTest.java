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
package org.jackhuang.hmcl.web.minimax;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jackhuang.hmcl.dsh.DshAccount;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MiniMaxPanelAccountsTest {

    @Test
    void visionModelDeclaresImageInputAndAttachment() {
        DshAccount account = new DshAccount("moonshot-cn", "key-1", "https://api.moonshot.cn/v1", "minimark-test");
        JsonObject mi = MiniMaxPanelAccounts.modelInputFor(account, "kimi-k3.2-flash");

        assertEquals("kimi-k3.2-flash", mi.get("model_id").getAsString());
        assertTrue(mi.get("attachment").getAsBoolean(), "视觉模型必须 attachment=true");
        JsonObject modalities = mi.getAsJsonObject("modalities");
        JsonArray input = modalities.getAsJsonArray("input");
        assertTrue(contains(input, "text") && contains(input, "image"), "modalities.input 必须含 image: " + input);
        assertTrue(mi.get("reasoning").getAsBoolean(), "视觉同步不能破坏原有思考能力同步");
    }

    @Test
    void nonVisionModelDoesNotAdvertiseImage() {
        DshAccount account = new DshAccount("deepseek", "key-2", "https://api.deepseek.com", "deepseek");
        JsonObject mi = MiniMaxPanelAccounts.modelInputFor(account, "deepseek-v4-pro");

        assertFalse(mi.has("modalities"), "纯文本模型不应声明 modalities");
        assertFalse(mi.has("attachment"), "纯文本模型不应声明 attachment=true");
    }

    private static boolean contains(JsonArray arr, String value) {
        for (int i = 0; i < arr.size(); i++) {
            if (value.equals(arr.get(i).getAsString())) return true;
        }
        return false;
    }
}
