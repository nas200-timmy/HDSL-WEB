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
package org.jackhuang.hmcl.dsh;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelContextsTest {

    @Test
    void knownDomesticModelsGetTheirWindow() {
        assertEquals(1048576, ModelContexts.contextOf("kimi-k3"));
        assertEquals(262144, ModelContexts.contextOf("kimi-k2-0905"));
        assertEquals(1000000, ModelContexts.contextOf("deepseek-chat"));
        assertEquals(1048576, ModelContexts.contextOf("qwen3-coder-plus"));
        assertEquals(1000000, ModelContexts.contextOf("qwen3.8-max"));
        assertEquals(1000000, ModelContexts.contextOf("qwen3.5-flash"));
        assertEquals(1000000, ModelContexts.contextOf("qwen3.7-plus"));
        assertEquals(262144, ModelContexts.contextOf("qwen3.8-flash-next"));
        assertEquals(262144, ModelContexts.contextOf("qwen3.8-27b"));
        assertEquals(32768, ModelContexts.contextOf("qwen3-8b"));
        assertEquals(32768, ModelContexts.contextOf("qwen-max"));
        assertEquals(204800, ModelContexts.contextOf("glm-4.6"));
        // 小米 / MiniMax：与 ChatModelRules 的官方规格对齐
        assertEquals(1048576, ModelContexts.contextOf("mimo-v2.6-pro"));
        assertEquals(1048576, ModelContexts.contextOf("mimo-v2.6-flash"));
        assertEquals(262144, ModelContexts.contextOf("mimo-v2.5-pro"));
        assertEquals(262144, ModelContexts.contextOf("mimo-v2-flash"));
        assertEquals(1048576, ModelContexts.contextOf("minimax-m3.1-flash"));
        assertEquals(204800, ModelContexts.contextOf("minimax-m2.7"));
        // 腾讯混元：与 ChatModelRules 的 TokenHub 最大输入口径一致
        assertEquals(960000, ModelContexts.contextOf("hy4-flash"));
        assertEquals(960000, ModelContexts.contextOf("hy4"));
        assertEquals(192000, ModelContexts.contextOf("hy3"));
    }

    @Test
    void outputCeilingsComeFromTheSameCatalogue() {
        assertEquals(131072, ModelContexts.outputOf("qwen3.8-max"));
        assertEquals(384000, ModelContexts.outputOf("deepseek-chat"));
        assertEquals(8192, ModelContexts.outputOf("qwen-max"));
        assertEquals(1048576, ModelContexts.outputOf("kimi-k3"));
        assertEquals(131072, ModelContexts.outputOf("mimo-v2.6-pro"));
        assertEquals(131072, ModelContexts.outputOf("minimax-m4"));
        assertEquals(262144, ModelContexts.outputOf("minimax-m4-highspeed"));
    }

    @Test
    void unknownIdsFallBackConservatively() {
        assertTrue(ModelContexts.contextOf("some-unlisted-model") >= 65536);
        assertEquals(ModelContexts.FALLBACK, ModelContexts.contextOf("some-unlisted-model"));
    }
}
