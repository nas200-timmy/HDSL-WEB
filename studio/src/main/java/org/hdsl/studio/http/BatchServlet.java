package org.hdsl.studio.http;

import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.ArrayList;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.server.Json;

/** POST /api/assets/batch — 批量收藏/打标/删除/恢复（Eagle 及格线，§2.12）。 */
public final class BatchServlet extends HttpServlet {

    private final Db db;

    public BatchServlet(Db db) {
        this.db = db;
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
        JsonObject body = Json.body(req);
        if (!body.has("assetIds") || !body.getAsJsonArray("assetIds").isJsonArray()) {
            Json.error(res, 400, "invalid_params", "缺少 assetIds");
            return;
        }
        String action = body.has("action") ? body.get("action").getAsString() : "";
        List<String> ids = new ArrayList<>();
        for (var el : body.getAsJsonArray("assetIds")) ids.add(el.getAsString());

        String setClause;
        List<Object> args = new ArrayList<>();
        switch (action) {
            case "favorite" -> setClause = "favorite = 1";
            case "unfavorite" -> setClause = "favorite = 0";
            case "delete" -> {
                setClause = "deleted_at = ?";
                args.add(System.currentTimeMillis());
            }
            case "restore" -> setClause = "deleted_at = NULL";
            case "tag" -> {
                if (!body.has("tags")) {
                    Json.error(res, 400, "invalid_params", "tag 操作缺少 tags");
                    return;
                }
                setClause = "tags_json = ?";
                args.add(body.getAsJsonArray("tags").toString());
            }
            default -> {
                Json.error(res, 400, "invalid_params", "未知批量操作: " + action);
                return;
            }
        }

        db.writeLock().lock();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "UPDATE asset SET " + setClause + " WHERE id = ?")) {
            for (String id : ids) {
                for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
                ps.setString(args.size() + 1, id);
                ps.addBatch();
            }
            ps.executeBatch();
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "批量操作失败");
            return;
        } finally {
            db.writeLock().unlock();
        }
        JsonObject o = new JsonObject();
        o.addProperty("affected", ids.size());
        Json.ok(res, o);
    }
}
