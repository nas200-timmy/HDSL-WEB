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
 * /api/boards — 板（normal：手工多对多；smart：保存的搜索规则，§5 关键点 5）。
 */
public final class BoardsServlet extends HttpServlet {

    private final Db db;

    public BoardsServlet(Db db) {
        this.db = db;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        try {
            JsonArray out = new JsonArray();
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "SELECT b.id, b.name, b.kind, b.rule_json, b.created_at FROM board b"
                            + " ORDER BY b.created_at DESC");
                    ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    JsonObject o = new JsonObject();
                    o.addProperty("id", rs.getString(1));
                    o.addProperty("name", rs.getString(2));
                    String kind = rs.getString(3);
                    String rule = rs.getString(4);
                    o.addProperty("kind", kind);
                    o.addProperty("rule", rule);
                    o.addProperty("createdAt", rs.getLong(5));
                    o.addProperty("count", countFor(rs.getString(1), kind, rule));
                    out.add(o);
                }
            }
            Json.ok(res, out);
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "查询失败");
        }
    }

    /** smart 板的数量按规则现算；normal 板数成员（§5 关键点 5）。 */
    private int countFor(String boardId, String kind, String rule) throws SQLException {
        if ("smart".equals(kind) && rule != null) {
            StringBuilder sql = new StringBuilder(
                    "SELECT COUNT(*) FROM asset WHERE deleted_at IS NULL");
            java.util.List<Object> args = new java.util.ArrayList<>();
            org.hdsl.studio.asset.SmartBoard.appendRule(rule, sql, args);
            try (PreparedStatement ps = db.conn().prepareStatement(sql.toString())) {
                for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            }
        }
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT COUNT(*) FROM board_asset WHERE board_id = ?")) {
            ps.setString(1, boardId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        JsonObject body = Json.body(req);
        try {
            if (path.isEmpty() || path.equals("/")) {
                create(res, body);
                return;
            }
            String[] parts = path.split("/");
            String id = parts[1];
            if (parts.length == 3 && parts[2].equals("assets")) {
                membership(res, id, body);
            } else if (parts.length == 3 && parts[2].equals("delete")) {
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "DELETE FROM board WHERE id = ?")) {
                    ps.setString(1, id);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "DELETE FROM board_asset WHERE board_id = ?")) {
                    ps.setString(1, id);
                    ps.executeUpdate();
                }
                Json.ok(res, new JsonObject());
            } else {
                Json.error(res, 404, "invalid_params", "未知操作");
            }
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "操作失败");
        }
    }

    private void create(HttpServletResponse res, JsonObject body)
            throws SQLException, IOException {
        String name = body.has("name") ? body.get("name").getAsString().strip() : "";
        if (name.isEmpty() || name.length() > 64) {
            Json.error(res, 400, "invalid_params", "板名必填且 ≤64 字");
            return;
        }
        String kind = body.has("kind") ? body.get("kind").getAsString() : "normal";
        if (!kind.equals("normal") && !kind.equals("smart")) {
            Json.error(res, 400, "invalid_params", "kind 只能是 normal | smart");
            return;
        }
        String rule = body.has("rule") ? body.getAsJsonObject("rule").toString() : null;
        String id = UUID.randomUUID().toString();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO board(id, project_id, name, kind, rule_json, created_at)"
                        + " VALUES(?,?,?,?,?,?)")) {
            ps.setString(1, id);
            ps.setString(2, body.has("projectId") && !body.get("projectId").isJsonNull()
                    ? body.get("projectId").getAsString() : null);
            ps.setString(3, name);
            ps.setString(4, kind);
            ps.setString(5, rule);
            ps.setLong(6, System.currentTimeMillis());
            ps.executeUpdate();
        }
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        Json.created(res, o);
    }

    /** {assetIds: [...], remove?: true} — normal 板的成员增删；smart 板不落成员表。 */
    private void membership(HttpServletResponse res, String boardId, JsonObject body)
            throws SQLException, IOException {
        if (!body.has("assetIds") || !body.getAsJsonArray("assetIds").isJsonArray()) {
            Json.error(res, 400, "invalid_params", "缺少 assetIds");
            return;
        }
        boolean remove = body.has("remove") && body.get("remove").getAsBoolean();
        db.writeLock().lock();
        try {
            for (var el : body.getAsJsonArray("assetIds")) {
                String assetId = el.getAsString();
                if (remove) {
                    try (PreparedStatement ps = db.conn().prepareStatement(
                            "DELETE FROM board_asset WHERE board_id = ? AND asset_id = ?")) {
                        ps.setString(1, boardId);
                        ps.setString(2, assetId);
                        ps.executeUpdate();
                    }
                } else {
                    try (PreparedStatement ps = db.conn().prepareStatement(
                            "INSERT INTO board_asset(board_id, asset_id) VALUES(?,?)")) {
                        ps.setString(1, boardId);
                        ps.setString(2, assetId);
                        ps.executeUpdate();
                    } catch (java.sql.SQLIntegrityConstraintViolationException ignored) {
                        // 已在画板中：忽略重复添加
                    }
                }
            }
        } finally {
            db.writeLock().unlock();
        }
        Json.ok(res, new JsonObject());
    }
}
