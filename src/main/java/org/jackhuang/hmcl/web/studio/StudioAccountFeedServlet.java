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
import com.google.gson.JsonParser;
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
import org.jackhuang.hmcl.web.chat.ChatException;
import org.jackhuang.hmcl.web.chat.ChatService;
import org.jetbrains.annotations.Nullable;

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
 *
 * <p>同一个 servlet 还代跑两件只有 Studio 进程需要的事：`POST /search` 复用面板
 * 搜索设置；`POST /vision-probe` 复用聊天的「发图读数字」探针，让 Studio 在能力
 * 未知时先实测再决定要不要把图片交给模型。
 */
public final class StudioAccountFeedServlet extends HttpServlet {

    /// Studio 的 web_search 走面板同一搜索服务（provider/key 都在面板设置里）；
    /// 没有聊天模块时为 null，端点在运行时回 503。
    private final @Nullable ChatService chat;

    public StudioAccountFeedServlet() {
        this(null);
    }

    public StudioAccountFeedServlet(@Nullable ChatService chat) {
        this.chat = chat;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if (!authorized(req)) {
            resp.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }

        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        if ("/peers".equals(path)) {
            writePeers(resp);
            return;
        }
        if ("/media-providers".equals(path)) {
            JsonObject body = new JsonObject();
            body.add("providers", org.jackhuang.hmcl.web.media.MediaProviderService.handoffJson());
            resp.setContentType("application/json");
            resp.setCharacterEncoding("UTF-8");
            resp.setHeader("Cache-Control", "no-store");
            resp.getWriter().write(body.toString());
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
            // 与启动交接完全同源：账户 + 模型 + 能力。老面板若没有 stdin
            // 交接，Studio 也从这里一次拿到，不会回头拉 models.dev。
            accounts.add(StudioModelFeed.accountJson(account, true));
        }

        JsonObject body = new JsonObject();
        body.add("accounts", accounts);
        resp.setContentType("application/json");
        resp.setCharacterEncoding("UTF-8");
        resp.setHeader("Cache-Control", "no-store");
        resp.getWriter().write(body.toString());
    }

    /// Studio 的 web_search：面板代搜，key 与 provider 全部沿用聊天设置。
    /// 请求体 `{query, count?, recency?}`；返回 `{query, provider, hits:[...]}`。
    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if (!authorized(req)) {
            resp.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        if ("/vision-probe".equals(path)) {
            handleVisionProbe(req, resp);
            return;
        }
        if ("/media-providers/migrate".equals(path)) {
            handleMediaMigrate(req, resp);
            return;
        }
        if (!"/search".equals(path)) {
            resp.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        if (chat == null) {
            writeError(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "chat_unavailable", "面板聊天模块未启用，联网搜索不可用");
            return;
        }
        JsonObject body;
        try {
            StringBuilder raw = new StringBuilder();
            String line;
            try (var reader = req.getReader()) {
                while ((line = reader.readLine()) != null) raw.append(line);
            }
            body = raw.isEmpty() ? new JsonObject()
                    : JsonParser.parseString(raw.toString()).getAsJsonObject();
        } catch (RuntimeException e) {
            writeError(resp, 400, "invalid_request", "请求体不是合法 JSON");
            return;
        }
        String query = body.has("query") && body.get("query").isJsonPrimitive()
                ? body.get("query").getAsString().strip() : "";
        if (query.isEmpty()) {
            writeError(resp, 400, "empty_query", "搜索词不能为空");
            return;
        }
        int count = body.has("count") && body.get("count").isJsonPrimitive()
                ? Math.max(1, Math.min(10, body.get("count").getAsInt())) : 0;
        String recency = body.has("recency") && body.get("recency").isJsonPrimitive()
                ? body.get("recency").getAsString() : null;
        // Studio 输入条选的搜索源；空 = 用面板默认。key 仍在面板设置里，这里只透传选择。
        String provider = body.has("provider") && body.get("provider").isJsonPrimitive()
                ? body.get("provider").getAsString() : null;
        try {
            JsonObject result = chat.searchForStudio(query, count, recency, provider);
            resp.setContentType("application/json");
            resp.setCharacterEncoding("UTF-8");
            resp.setHeader("Cache-Control", "no-store");
            resp.getWriter().write(result.toString());
        } catch (ChatException e) {
            writeError(resp, e.status(), e.code(), e.getMessage());
        }
    }

    /// Studio 使用模型前的识图实测：直接复用聊天设置里的「发图读数字」探针。
    ///
    /// <p>请求体 `{account, model}`，`account` 是 Studio 收到的账户 id（`panel:` 前缀
    /// 可有可无）。探针会真的发一次内置图片；确定支持/不支持时写进聊天能力库，
    /// 之后 Studio 的启动交接和本进程都会拿到 `source=probe` 的结果。
    private void handleVisionProbe(HttpServletRequest req, HttpServletResponse resp)
            throws IOException {
        if (chat == null) {
            writeError(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "chat_unavailable", "面板聊天模块未启用，无法做识图实测");
            return;
        }
        JsonObject body;
        try {
            StringBuilder raw = new StringBuilder();
            String line;
            try (var reader = req.getReader()) {
                while ((line = reader.readLine()) != null) raw.append(line);
            }
            body = raw.isEmpty() ? new JsonObject()
                    : JsonParser.parseString(raw.toString()).getAsJsonObject();
        } catch (RuntimeException e) {
            writeError(resp, 400, "invalid_request", "请求体不是合法 JSON");
            return;
        }
        String account = body.has("account") && body.get("account").isJsonPrimitive()
                ? body.get("account").getAsString().strip() : "";
        String model = body.has("model") && body.get("model").isJsonPrimitive()
                ? body.get("model").getAsString().strip() : "";
        if (account.isEmpty() || model.isEmpty()) {
            writeError(resp, 400, "invalid_request", "account 和 model 都不能为空");
            return;
        }
        String accountName = account.startsWith("panel:")
                ? account.substring("panel:".length()) : account;
        try {
            JsonObject result = chat.visionTest(accountName, model);
            resp.setContentType("application/json");
            resp.setCharacterEncoding("UTF-8");
            resp.setHeader("Cache-Control", "no-store");
            resp.getWriter().write(result.toString());
        } catch (ChatException e) {
            writeError(resp, e.status(), e.code(), e.getMessage());
        } catch (Exception e) {
            writeError(resp, 502, "probe_failed", String.valueOf(e.getMessage()));
        }
    }

    /// Moves a Studio instance's pre-panel key table into the panel once. Same
    /// keys are ignored, so a restart does not duplicate rows.
    private void handleMediaMigrate(HttpServletRequest req, HttpServletResponse resp)
            throws IOException {
        JsonObject body;
        try {
            StringBuilder raw = new StringBuilder();
            String line;
            try (var reader = req.getReader()) {
                while ((line = reader.readLine()) != null) raw.append(line);
            }
            body = raw.isEmpty() ? new JsonObject()
                    : JsonParser.parseString(raw.toString()).getAsJsonObject();
        } catch (RuntimeException e) {
            writeError(resp, 400, "invalid_request", "请求体不是合法 JSON");
            return;
        }
        java.util.List<org.jackhuang.hmcl.setting.MediaProviderKey> keys = new java.util.ArrayList<>();
        if (body.has("keys") && body.get("keys").isJsonArray()) {
            for (var element : body.getAsJsonArray("keys")) {
                if (!element.isJsonObject()) continue;
                JsonObject item = element.getAsJsonObject();
                String provider = item.has("provider") ? item.get("provider").getAsString() : null;
                String apiKey = item.has("apiKey") ? item.get("apiKey").getAsString() : null;
                if (provider == null || apiKey == null || apiKey.isBlank()) continue;
                String baseUrl = item.has("baseUrl") && !item.get("baseUrl").isJsonNull()
                        ? item.get("baseUrl").getAsString() : null;
                String label = item.has("label") && !item.get("label").isJsonNull()
                        ? item.get("label").getAsString() : null;
                long createdAt = item.has("createdAt") ? item.get("createdAt").getAsLong()
                        : System.currentTimeMillis();
                keys.add(new org.jackhuang.hmcl.setting.MediaProviderKey(
                        provider, apiKey, baseUrl, label, createdAt));
            }
        }
        int imported = org.jackhuang.hmcl.web.media.MediaProviderService.importKeys(keys);
        JsonObject result = new JsonObject();
        result.addProperty("imported", imported);
        resp.setContentType("application/json");
        resp.setCharacterEncoding("UTF-8");
        resp.getWriter().write(result.toString());
    }

    private static void writeError(HttpServletResponse resp, int status, String code, String message)
            throws IOException {
        resp.setStatus(status);
        resp.setContentType("application/json");
        resp.setCharacterEncoding("UTF-8");
        JsonObject body = new JsonObject();
        body.addProperty("error", code);
        body.addProperty("message", message);
        resp.getWriter().write(body.toString());
    }

    private static boolean authorized(HttpServletRequest req) {
        if (!loopback(req)) return false;
        String instanceId = req.getHeader("X-Studio-Instance");
        String token = req.getHeader("X-Studio-Token");
        if (instanceId == null || token == null) return false;
        BrandRuntime.State state = BrandRuntime.status(instanceId).state();
        // Studio 是在启动过程中取账户的，此时面板侧还是 STARTING；只拒绝明确
        // 没在跑的实例（CREATED / STOPPED / ERROR）。
        return token.equals(StudioSource.token(instanceId))
                && (state == BrandRuntime.State.RUNNING
                    || state == BrandRuntime.State.STARTING);
    }

    /// 面板上正在跑的 ComfyUI 实例（带 loopback 端口）。Studio 用它直接连
    /// ComfyUI 的 API，不走浏览器代理——这样重活（工作流、批量）都落在 ComfyUI。
    ///
    /// 只交接 ComfyUI：CLI 代打（Kimi Code / OpenCode / Claude Web）已移除，
    /// 不再下发 agent 类同伴。
    private static void writePeers(HttpServletResponse resp) throws IOException {
        JsonArray peers = new JsonArray();
        java.nio.file.Path root = BrandPaths.root(Brand.COMFY);
        if (root != null) {
            for (BrandInstance instance : new BrandInstanceManager(
                    Brand.COMFY, root.resolve("instances")).list()) {
                if (BrandRuntime.status(instance.id()).state() != BrandRuntime.State.RUNNING) continue;
                int port = instance.lastPort();
                if (port <= 0) continue;
                JsonObject item = new JsonObject();
                item.addProperty("kind", "comfyui");
                item.addProperty("brand", Brand.COMFY.id());
                item.addProperty("instanceId", instance.id());
                item.addProperty("name", instance.name());
                item.addProperty("port", port);
                peers.add(item);
            }
        }
        JsonObject body = new JsonObject();
        body.add("peers", peers);
        resp.setContentType("application/json");
        resp.setCharacterEncoding("UTF-8");
        resp.setHeader("Cache-Control", "no-store");
        resp.getWriter().write(body.toString());
    }

    private static boolean loopback(HttpServletRequest req) {
        String remote = req.getRemoteAddr();
        return "127.0.0.1".equals(remote) || "::1".equals(remote)
                || "0:0:0:0:0:0:0:1".equals(remote);
    }
}
