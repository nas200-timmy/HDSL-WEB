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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/// The pasted-token parser used by the auth card's "paste token / prompt" path.
class RescueAuthTest {

    @Test
    void extractsABareTokenOrOneFromTheCopiedPrompt() {
        String token = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-abcd"; // 43 chars, same shape as a minted token
        assertEquals(token, RescueService.extractToken(token));
        assertEquals(token, RescueService.extractToken("  " + token + "\n"));

        String prompt = "你现在获得了一张 HDSL-web 面板的授权票。\n\n"
                + "面板：https://127.0.0.1:3080\n"
                + "用法：https://127.0.0.1:3080/api 请求带上 Authorization: Bearer " + token + "\n"
                + "范围：读取面板、创建/删除实例\n";
        assertEquals(token, RescueService.extractToken(prompt));
    }

    @Test
    void rejectsTextWithoutAToken() {
        assertNull(RescueService.extractToken(null));
        assertNull(RescueService.extractToken(""));
        assertNull(RescueService.extractToken("no token here"));
        assertNull(RescueService.extractToken("Bearer short"));
    }
}
