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
package org.jackhuang.hmcl.web.studio;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jackhuang.hmcl.web.brand.Brand;
import org.jackhuang.hmcl.web.brand.BrandInstance;
import org.jackhuang.hmcl.web.brand.BrandInstanceManager;
import org.jackhuang.hmcl.web.brand.BrandPaths;
import org.jackhuang.hmcl.web.brand.BrandRuntime;
import org.jackhuang.hmcl.web.server.HdslServer;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * Studio 同伴发现 API——让 Studio 实例知道面板上有哪些可用的"同伴"。
 *
 * <p>端点：
 * <ul>
 *   <li>{@code GET /api/studio/peers} — 返回 Studio 可用的同伴列表：
 *     <ul>
 *       <li>ComfyUI 实例（带 endpoint，可用于图片/视频生成）</li>
 *       <li>其他 agent 实例（Kimi Code、OpenCode 等，可用于 CLI 代打）</li>
 *     </ul>
 *   </li>
 * </ul>
 *
 * <p>这个 API 让 Studio 的 agent 在自身能力不足时，可以调用面板上的其他工具。
 * 例如：Studio 的内置 agent 生成质量不够，可以调用 Kimi Code 或 ComfyUI 代打。
 */
public final class StudioPeerServlet extends HttpServlet {

    private final HdslServer server;

    public StudioPeerServlet(HdslServer server) {
        this.server = server;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("application/json");
        resp.setCharacterEncoding("UTF-8");

        JsonObject result = new JsonObject();
        JsonArray peers = new JsonArray();

        // 1. ComfyUI 实例（图片/视频生成后端）
        Path comfyRoot = BrandPaths.root(Brand.COMFY);
        if (comfyRoot != null) {
            BrandInstanceManager manager = new BrandInstanceManager(Brand.COMFY, comfyRoot.resolve("instances"));
            List<BrandInstance> instances = manager.list();
            for (BrandInstance instance : instances) {
                if (BrandRuntime.status(instance.id()).state() == BrandRuntime.State.RUNNING) {
                    JsonObject peer = new JsonObject();
                    peer.addProperty("kind", "comfyui");
                    peer.addProperty("instanceId", instance.id());
                    peer.addProperty("name", instance.name());
                    peer.addProperty("endpoint", "/i/" + instance.id() + "/");
                    peer.addProperty("capabilities", "T2I,I2V,FLF2V");
                    peers.add(peer);
                }
            }
        }

        // 2. Agent 实例（CLI 代打）
        for (Brand brand : List.of(Brand.KIMI, Brand.OPENCODE, Brand.CLAUDE_WEB)) {
            Path brandRoot = BrandPaths.root(brand);
            if (brandRoot == null) continue;
            BrandInstanceManager manager = new BrandInstanceManager(brand, brandRoot.resolve("instances"));
            List<BrandInstance> instances = manager.list();
            for (BrandInstance instance : instances) {
                if (BrandRuntime.status(instance.id()).state() == BrandRuntime.State.RUNNING) {
                    JsonObject peer = new JsonObject();
                    peer.addProperty("kind", "agent");
                    peer.addProperty("brand", brand.id());
                    peer.addProperty("instanceId", instance.id());
                    peer.addProperty("name", instance.name());
                    peer.addProperty("endpoint", "/i/" + instance.id() + "/");
                    peers.add(peer);
                }
            }
        }

        result.add("peers", peers);
        resp.getWriter().write(result.toString());
    }
}
