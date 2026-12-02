package org.hdsl.studio.http;

import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.sql.SQLException;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.db.StyleStore;
import org.hdsl.studio.server.Json;

/**
 * /api/styles 与 /api/characters（docs/studio.md §5）：风格档案与角色卡——
 * 可复用、可 @引用的一致性实体，不是每次重填的参数（§2.4/§2.5）。
 *
 * <p>接口：
 * <ul>
 *   <li>{@code GET /api/styles} 列表，{@code POST /api/styles} 新建；</li>
 *   <li>{@code GET/PUT/DELETE /api/styles/{id}} 详情/更新/删除；</li>
 *   <li>{@code /api/characters} 同一套。</li>
 * </ul>
 * 内置预设（builtin=true）可停用、可改内容，删除返回 409。
 */
public final class StylesServlet extends HttpServlet {

    private final StyleStore store;
    private final String kind;

    private StylesServlet(Db db, String kind) {
        this.store = new StyleStore(db);
        this.kind = kind;
    }

    public static StylesServlet styles(Db db) {
        return new StylesServlet(db, StyleStore.STYLE);
    }

    public static StylesServlet characters(Db db) {
        return new StylesServlet(db, StyleStore.CHARACTER);
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String id = idFrom(req.getPathInfo());
        try {
            if (id == null) {
                Json.ok(res, toArray(store.list(kind)));
                return;
            }
            StyleStore.Profile profile = store.get(kind, id);
            if (profile == null) {
                notFound(res);
                return;
            }
            Json.ok(res, profile.toJson());
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "查询失败");
        }
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        JsonObject body = Json.body(req);
        try {
            // 兼容旧前端的 /{id}/delete；新接口用 DELETE /{id}。
            if (path.endsWith("/delete")) {
                String id = idFrom(path.substring(0, path.length() - "/delete".length()));
                if (id == null) {
                    Json.error(res, 400, "invalid_params", "缺少 id");
                    return;
                }
                delete(id, res);
                return;
            }
            if (!path.isEmpty() && !"/".equals(path)) {
                Json.error(res, 404, "not_found", "接口不存在");
                return;
            }
            if (body.has("kind") && !kind.equals(body.get("kind").getAsString())) {
                Json.error(res, 400, "invalid_params", "kind 与接口不匹配");
                return;
            }
            StyleStore.Profile saved = store.create(kind, body);
            Json.created(res, saved.toJson());
        } catch (IllegalArgumentException e) {
            Json.error(res, 400, "invalid_params", e.getMessage());
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "保存失败");
        }
    }

    @Override
    protected void doPut(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String id = idFrom(req.getPathInfo());
        if (id == null) {
            Json.error(res, 400, "invalid_params", "缺少 id");
            return;
        }
        JsonObject body = Json.body(req);
        try {
            StyleStore.Profile saved = store.update(kind, id, body);
            if (saved == null) {
                notFound(res);
                return;
            }
            Json.ok(res, saved.toJson());
        } catch (IllegalArgumentException e) {
            Json.error(res, 400, "invalid_params", e.getMessage());
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "保存失败");
        }
    }

    @Override
    protected void doDelete(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String id = idFrom(req.getPathInfo());
        if (id == null) {
            Json.error(res, 400, "invalid_params", "缺少 id");
            return;
        }
        try {
            delete(id, res);
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "删除失败");
        }
    }

    private void delete(String id, HttpServletResponse res) throws IOException, SQLException {
        switch (store.delete(kind, id)) {
            case DELETED -> Json.ok(res, new JsonObject());
            case NOT_FOUND -> notFound(res);
            case BUILTIN_LOCKED -> Json.error(res, 409, "builtin_locked",
                    "内置预设不可删除，只能停用");
        }
    }

    private static com.google.gson.JsonArray toArray(
            java.util.List<StyleStore.Profile> profiles) {
        com.google.gson.JsonArray out = new com.google.gson.JsonArray();
        for (StyleStore.Profile profile : profiles) out.add(profile.toJson());
        return out;
    }

    /** 取 /{id} 里的 id；集合路径返回 null。 */
    private static String idFrom(String path) {
        if (path == null) return null;
        String p = path.strip();
        if (p.isEmpty() || "/".equals(p)) return null;
        if (p.startsWith("/")) p = p.substring(1);
        if (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p.isEmpty() ? null : p;
    }

    private static void notFound(HttpServletResponse res) throws IOException {
        Json.error(res, 404, "not_found", "档案不存在");
    }
}
