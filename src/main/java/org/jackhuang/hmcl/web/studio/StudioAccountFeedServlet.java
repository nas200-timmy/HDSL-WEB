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
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jackhuang.hmcl.web.brand.Brand;
import org.jackhuang.hmcl.web.brand.BrandInstance;
import org.jackhuang.hmcl.web.brand.BrandInstanceManager;
import org.jackhuang.hmcl.web.brand.BrandPaths;
import org.jackhuang.hmcl.web.brand.BrandRuntime;
import org.jackhuang.hmcl.web.brand.StudioSource;

import java.io.IOException;

/**
 * 面板 → Studio 的账户交接端点，**只给 Studio 进程自己用**。
 *
 * <p>与 `/api/studio/accounts`（给浏览器，只回尾号）不同，这里返回完整 key：
 * Studio 要用它真的调语言模型。因此不挂在 `/api` 下，不经过登录门，改用两道
 * 只有 Studio 进程知道的凭据：
 *
 * <ol>
 *   <li>请求来自 loopback；</li>
 *   <li>`X-Studio-Instance` + `X-Studio-Token` 与这个运行中实例的启动令牌一致
 *       （令牌由面板在启动时通过命令行交给它，落盘不存）。</li>
 * </ol>
 *
 * <p>只返回非 offline 且带 key 的账户。Studio 只在内存里持有，不落盘。
 */
public final class StudioAccountFeedServlet extends HttpServlet {

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if (!loopback(req)) {
            resp.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        String instanceId = req.getHeader("X-Studio-Instance");
        String token = req.getHeader("X-Studio-Token");
        BrandRuntime.State state = instanceId == null ? null : BrandRuntime.status(instanceId).state();
        // Studio 是在启动过程中取账户的，此时面板侧还是 STARTING；只拒绝明确
        // 没在跑的实例（CREATED / STOPPED / ERROR）。
        if (instanceId == null || token == null
                || !token.equals(StudioSource.token(instanceId))
                || (state != BrandRuntime.State.RUNNING && state != BrandRuntime.State.STARTING)) {
            resp.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }

        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        if ("/peers".equals(path)) {
            writePeers(resp);
            return;
        }
        if (!"/accounts".equals(path)) {
            resp.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }

        JsonArray accounts = new JsonArray();
        for (DshAccount account : SettingsManager.settings().getAccounts()) {
            if (account.kind() == DshAccount.AccountKind.OFFLINE) {
                continue;
            }
            String key = account.apiKey();
            if (key == null || key.isBlank()) {
                continue;
            }
            // 账户可以只填 key，端点走供应商默认值；Studio 没有供应商目录，
            // 所以在这里补全，避免它拿到 null baseUrl。
            String baseUrl = account.baseUrl();
            if (baseUrl == null || baseUrl.isBlank()) {
                org.jackhuang.hmcl.dsh.DshVendor vendor =
                        org.jackhuang.hmcl.dsh.DshVendor.byId(account.vendorId());
                if (vendor != null) baseUrl = vendor.baseUrl();
            }
            JsonObject item = new JsonObject();
            item.addProperty("id", account.vendorId()
                    + (account.label() == null ? "" : "|" + account.label()));
            item.addProperty("vendor", account.vendorId());
            item.addProperty("label", account.label());
            item.addProperty("baseUrl", baseUrl);
            item.addProperty("model", account.model());
            item.addProperty("apiKey", key);
            accounts.add(item);
        }

        JsonObject body = new JsonObject();
        body.add("accounts", accounts);
        resp.setContentType("application/json");
        resp.setCharacterEncoding("UTF-8");
        resp.setHeader("Cache-Control", "no-store");
        resp.getWriter().write(body.toString());
    }

    /// 面板上正在跑的同伴实例（带 loopback 端口）。Studio 用 ComfyUI 的端口
    /// 直接连它的 API，不走浏览器代理——这样重活（工作流、批量）都落在 ComfyUI。
    private static void writePeers(HttpServletResponse resp) throws IOException {
        JsonArray peers = new JsonArray();
        addPeers(peers, Brand.COMFY);
        addPeers(peers, Brand.KIMI);
        addPeers(peers, Brand.OPENCODE);
        addPeers(peers, Brand.CLAUDE_WEB);
        JsonObject body = new JsonObject();
        body.add("peers", peers);
        resp.setContentType("application/json");
        resp.setCharacterEncoding("UTF-8");
        resp.setHeader("Cache-Control", "no-store");
        resp.getWriter().write(body.toString());
    }

    private static void addPeers(JsonArray peers, Brand brand) {
        java.nio.file.Path root = BrandPaths.root(brand);
        if (root == null) return;
        for (BrandInstance instance : new BrandInstanceManager(brand, root.resolve("instances")).list()) {
            if (BrandRuntime.status(instance.id()).state() != BrandRuntime.State.RUNNING) continue;
            int port = instance.lastPort();
            if (port <= 0) continue;
            JsonObject item = new JsonObject();
            item.addProperty("kind", brand == Brand.COMFY ? "comfyui" : "agent");
            item.addProperty("brand", brand.id());
            item.addProperty("instanceId", instance.id());
            item.addProperty("name", instance.name());
            item.addProperty("port", port);
            peers.add(item);
        }
    }

    private static boolean loopback(HttpServletRequest req) {
        String remote = req.getRemoteAddr();
        return "127.0.0.1".equals(remote) || "::1".equals(remote)
                || "0:0:0:0:0:0:0:1".equals(remote);
    }
}
