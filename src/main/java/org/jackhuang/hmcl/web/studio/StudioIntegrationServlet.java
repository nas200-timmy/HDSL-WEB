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
import org.jackhuang.hmcl.dsh.DshAccount;
import org.jackhuang.hmcl.setting.LauncherSettings;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jackhuang.hmcl.web.brand.Brand;
import org.jackhuang.hmcl.web.brand.BrandInstance;
import org.jackhuang.hmcl.web.brand.BrandInstanceManager;
import org.jackhuang.hmcl.web.brand.BrandPaths;
import org.jackhuang.hmcl.web.brand.BrandRuntime;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * Studio 集成 API——让 Studio 实例复用面板的账户体系和发现同伴实例。
 *
 * <p>端点：
 * <ul>
 *   <li>{@code GET /api/studio/accounts} — 返回面板的账户列表（只读，不暴露完整 key）</li>
 *   <li>{@code GET /api/studio/peers} — 返回 Studio 可用的同伴实例：
 *     <ul>
 *       <li>ComfyUI 实例（图片/视频生成后端）</li>
 *       <li>Agent 实例（Kimi Code、OpenCode、Claude Web 等，可用于 CLI 代打）</li>
 *     </ul>
 *   </li>
 * </ul>
 *
 * <p>设计理念：Studio 完全融入面板后，不再需要独立的 LLM 账户管理。
 * 面板的账户体系是单一事实来源，Studio 只保留媒体供应商的独立 key 管理。
 */
public final class StudioIntegrationServlet extends HttpServlet {

    public StudioIntegrationServlet() {
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String path = req.getPathInfo();
        resp.setContentType("application/json");
        resp.setCharacterEncoding("UTF-8");

        if ("/accounts".equals(path)) {
            writeAccounts(resp);
        } else if ("/peers".equals(path)) {
            writePeers(resp);
        } else {
            resp.setStatus(HttpServletResponse.SC_NOT_FOUND);
            resp.getWriter().write("{\"error\":\"not_found\"}");
        }
    }

    private void writeAccounts(HttpServletResponse resp) throws IOException {
        JsonObject result = new JsonObject();
        JsonArray array = new JsonArray();

        LauncherSettings settings = SettingsManager.settings();
        for (DshAccount account : settings.getAccounts()) {
            JsonObject obj = new JsonObject();
            obj.addProperty("id", account.vendorId() + (account.label() != null ? "|" + account.label() : ""));
            obj.addProperty("vendor", account.vendorId());
            obj.addProperty("label", account.label());
            obj.addProperty("endpoint", account.baseUrl());
            obj.addProperty("model", account.model());
            // 只暴露 key 的尾部，不暴露完整 key（安全原则）
            String key = account.apiKey();
            obj.addProperty("keyTail", key != null && key.length() > 4
                    ? "…" + key.substring(key.length() - 4) : "…");
            obj.addProperty("kind", account.kind().name().toLowerCase());
            array.add(obj);
        }

        result.add("accounts", array);
        resp.getWriter().write(result.toString());
    }

    private void writePeers(HttpServletResponse resp) throws IOException {
        JsonObject result = new JsonObject();
        JsonArray peers = new JsonArray();

        // 1. ComfyUI 实例（图片/视频生成后端）
        Path comfyRoot = BrandPaths.root(Brand.COMFY);
        if (comfyRoot != null) {
            BrandInstanceManager manager = new BrandInstanceManager(Brand.COMFY, comfyRoot.resolve("instances"));
            for (BrandInstance instance : manager.list()) {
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
            for (BrandInstance instance : manager.list()) {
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
