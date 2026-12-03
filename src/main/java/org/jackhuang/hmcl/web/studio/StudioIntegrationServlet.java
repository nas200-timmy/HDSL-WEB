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

import java.io.IOException;

/**
 * Studio 集成 API——让 Studio 实例复用面板的账户体系。
 *
 * <p>端点：
 * <ul>
 *   <li>{@code GET /api/studio/accounts} — 返回面板的账户列表（只读，不暴露完整 key）</li>
 * </ul>
 *
 * <p>设计理念：Studio 完全融入面板后，不再需要独立的 LLM 账户管理。
 * 面板的账户体系是单一事实来源，Studio 只保留媒体供应商的独立 key 管理。
 *
 * <p>运行中的 ComfyUI 实例不走这个浏览器端点，而是由面板在启动 Studio 时
 * 通过 stdin 交接（见 {@code StudioSource.handoffJson}）；本端点不再下发
 * 同伴实例，也不再有任何 agent 代打条目。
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
            // 浏览器只读视图：不返回完整 key，但模型/能力与交接同源，
            // 设置页不必再为了徽标去逐个账户拉 /models。
            JsonObject obj = StudioModelFeed.accountJson(account, false);
            // 浏览器视图沿用旧的 endpoint 字段（= 补全后的 baseUrl）。
            obj.addProperty("endpoint", obj.has("baseUrl") && obj.get("baseUrl").isJsonPrimitive()
                    ? obj.get("baseUrl").getAsString() : account.baseUrl());
            String key = account.apiKey();
            obj.addProperty("keyTail", key != null && key.length() > 4
                    ? "…" + key.substring(key.length() - 4) : "…");
            obj.addProperty("kind", account.kind().name().toLowerCase());
            array.add(obj);
        }

        result.add("accounts", array);
        resp.getWriter().write(result.toString());
    }
}
