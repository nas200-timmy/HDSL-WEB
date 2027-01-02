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
package org.jackhuang.hmcl.web.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// 默认输出预算上限规则。
class ChatTurnManagerToolMarkupTest {

    @Test
    void defaultMaxTokensUsesTheModelsOwnLimit() {
        // 模型的真实输出上限原样使用，不再压到 8192/16384。
        assertEquals(131_072, ChatTurnManager.defaultMaxTokens(131_072));
        assertEquals(16_384, ChatTurnManager.defaultMaxTokens(16_384));
        // 只兜一个 128K 的防呆天花板。
        assertEquals(131_072, ChatTurnManager.defaultMaxTokens(1_000_000));
        // 能力表异常值退回保守默认，避免必然被拒的 max_tokens。
        assertEquals(8_192, ChatTurnManager.defaultMaxTokens(0));
    }
}
