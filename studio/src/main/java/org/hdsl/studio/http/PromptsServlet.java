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

/** /api/prompts — 提示词模板库：内置场景模板 + 用户自建（builtin=0 才可删）。 */
public final class PromptsServlet extends HttpServlet {

    private final Db db;

    public PromptsServlet(Db db) {
        this.db = db;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT id, scene, name, body, builtin, created_at FROM prompt_template"
                        + " ORDER BY builtin DESC, created_at");
                ResultSet rs = ps.executeQuery()) {
            JsonArray out = new JsonArray();
            while (rs.next()) {
                JsonObject o = new JsonObject();
                o.addProperty("id", rs.getString(1));
                o.addProperty("scene", rs.getString(2));
                o.addProperty("name", rs.getString(3));
                o.addProperty("body", rs.getString(4));
                o.addProperty("builtin", rs.getInt(5) == 1);
                o.addProperty("createdAt", rs.getLong(6));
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
                        "DELETE FROM prompt_template WHERE id = ? AND builtin = 0")) {
                    ps.setString(1, id);
                    ps.executeUpdate();
                }
                Json.ok(res, new JsonObject());
                return;
            }
            String name = body.has("name") ? body.get("name").getAsString().strip() : "";
            String bodyText = body.has("body") ? body.get("body").getAsString().strip() : "";
            if (name.isEmpty() || bodyText.isEmpty()) {
                Json.error(res, 400, "invalid_params", "模板名与内容必填");
                return;
            }
            String id = UUID.randomUUID().toString();
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "INSERT INTO prompt_template(id, scene, name, body, builtin, created_at)"
                            + " VALUES(?,?,?,?,0,?)")) {
                ps.setString(1, id);
                ps.setString(2, body.has("scene") ? body.get("scene").getAsString() : "自定义");
                ps.setString(3, name);
                ps.setString(4, bodyText);
                ps.setLong(5, System.currentTimeMillis());
                ps.executeUpdate();
            }
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            Json.created(res, o);
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "保存失败");
        }
    }
}
