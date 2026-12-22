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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// 内置媒体目录必须能被读出来：它是面板媒体页在 Studio 停止时也能显示的
/// 唯一来源，资源路径写错会安静地退化成空列表。
class MediaCatalogTest {

    @Test
    void catalogueLoadsWithModels() {
        var groups = MediaCatalog.groups();
        assertFalse(groups.isEmpty(), "media-catalog.json 没有加载出来");

        MediaCatalog.Group minimax = groups.stream()
                .filter(group -> "minimax".equals(group.id()))
                .findFirst().orElse(null);
        assertNotNull(minimax);
        assertEquals("MiniMax", minimax.label());
        assertTrue(minimax.providers().stream()
                .anyMatch(provider -> "minimax-image".equals(provider.id())));
        assertTrue(minimax.providers().stream()
                .flatMap(provider -> provider.models().stream())
                .anyMatch(model -> "MiniMax-H3-Image".equals(model.id())));
    }

    @Test
    void vendorIdsFindTheirGroupByPrefix() {
        assertEquals("minimax", MediaCatalog.groupForVendor("minimax-cn").id());
        assertEquals("alibaba", MediaCatalog.groupForVendor("qwen-token-plan-cn").id());
        assertEquals("alibaba", MediaCatalog.groupForVendor("dashscope-aliyuncs-com").id());
        assertNull(MediaCatalog.groupForVendor("deepseek"));
    }
}
