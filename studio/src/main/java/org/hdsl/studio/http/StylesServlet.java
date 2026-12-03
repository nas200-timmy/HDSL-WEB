package org.hdsl.studio.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.server.Json;

/**
 * /api/styles 与 /api/characters（docs/studio.md §5）：风格档案与角色卡——
 * 可复用、可 @引用的一致性实体，不是每次重填的参数（§2.4/§2.5）。
 */
public final class StylesServlet extends HttpServlet {

    private final Db db;
    private final String table;

    private StylesServlet(Db db, String table) {
        this.db = db;
        this.table = table;
    }

    public static StylesServlet styles(Db db) {
        return new StylesServlet(db, "style_profile");
    }

    public static StylesServlet characters(Db db) {
        return new StylesServlet(db, "character");
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT * FROM " + table + " ORDER BY created_at DESC");
                ResultSet rs = ps.executeQuery()) {
            JsonArray out = new JsonArray();
            while (rs.next()) {
                JsonObject o = new JsonObject();
                o.addProperty("id", rs.getString("id"));
                o.addProperty("name", rs.getString("name"));
                if (table.equals("style_profile")) {
                    o.addProperty("promptFragment", rs.getString("prompt_fragment"));
                    o.addProperty("negativeFragment", rs.getString("negative_fragment"));
                    o.addProperty("refs", rs.getString("refs_json"));
                    o.addProperty("paramsOverride", rs.getString("params_override_json"));
                } else {
                    o.addProperty("description", rs.getString("description"));
                    o.addProperty("refs", rs.getString("refs_json"));
                }
                o.addProperty("createdAt", rs.getLong("created_at"));
                out.add(o);
            }
            Json.ok(res, out);
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "查询失败");
        }
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        JsonObject body = Json.body(req);
        try {
            if (path.endsWith("/delete")) {
                String id = path.substring(1, path.length() - "/delete".length());
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "DELETE FROM " + table + " WHERE id = ?")) {
                    ps.setString(1, id);
                    ps.executeUpdate();
                }
                Json.ok(res, new JsonObject());
                return;
            }
            String name = body.has("name") ? body.get("name").getAsString().strip() : "";
            if (name.isEmpty() || name.length() > 64) {
                Json.error(res, 400, "invalid_params", "名字必填且 ≤64 字");
                return;
            }
            String id = UUID.randomUUID().toString();
            long now = System.currentTimeMillis();
            db.writeLock().lock();
            try {
                if (table.equals("style_profile")) {
                    try (PreparedStatement ps = db.conn().prepareStatement(
                            "INSERT INTO style_profile(id, project_id, name, prompt_fragment,"
                                    + " negative_fragment, refs_json, params_override_json,"
                                    + " created_at) VALUES(?,NULL,?,?,?,?,?,?)")) {
                        ps.setString(1, id);
                        ps.setString(2, name);
                        ps.setString(3, str(body, "promptFragment"));
                        ps.setString(4, str(body, "negativeFragment"));
                        ps.setString(5, body.has("refs") ? body.getAsJsonArray("refs").toString()
                                : "[]");
                        ps.setString(6, body.has("paramsOverride")
                                ? body.getAsJsonObject("paramsOverride").toString() : "{}");
                        ps.setLong(7, now);
                        ps.executeUpdate();
                    }
                } else {
                    try (PreparedStatement ps = db.conn().prepareStatement(
                            "INSERT INTO character(id, project_id, name, refs_json, description,"
                                    + " created_at) VALUES(?,NULL,?,?,?,?)")) {
                        ps.setString(1, id);
                        ps.setString(2, name);
                        ps.setString(3, body.has("refs") ? body.getAsJsonArray("refs").toString()
                                : "[]");
                        ps.setString(4, str(body, "description"));
                        ps.setLong(5, now);
                        ps.executeUpdate();
                    }
                }
            } finally {
                db.writeLock().unlock();
            }
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            Json.created(res, o);
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "保存失败");
        }
    }

    private static String str(JsonObject body, String key) {
        return body.has(key) ? body.get(key).getAsString() : "";
    }
}
