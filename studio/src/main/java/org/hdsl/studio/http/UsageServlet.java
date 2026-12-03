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
import org.hdsl.studio.db.Db;
import org.hdsl.studio.server.Json;

/**
 * GET /api/usage?from=&to= — 花销汇总（docs/studio.md §6）：知道钱花在哪
 * 家、哪个模型。默认最近 30 天。
 */
public final class UsageServlet extends HttpServlet {

    private final Db db;

    public UsageServlet(Db db) {
        this.db = db;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        long now = System.currentTimeMillis();
        long from = longParam(req, "from", now - 30L * 86_400_000);
        long to = longParam(req, "to", now);
        try {
            JsonObject out = new JsonObject();

            long total = 0;
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "SELECT COALESCE(SUM(amount),0) FROM usage WHERE created_at BETWEEN ? AND ?")) {
                ps.setLong(1, from);
                ps.setLong(2, to);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) total = rs.getLong(1);
                }
            }
            out.addProperty("totalCents", total);

            JsonArray byProvider = new JsonArray();
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "SELECT provider, model, kind, SUM(units) u, SUM(amount) a FROM usage"
                            + " WHERE created_at BETWEEN ? AND ?"
                            + " GROUP BY provider, model, kind ORDER BY a DESC")) {
                ps.setLong(1, from);
                ps.setLong(2, to);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        JsonObject o = new JsonObject();
                        o.addProperty("provider", rs.getString(1));
                        o.addProperty("model", rs.getString(2));
                        o.addProperty("kind", rs.getString(3));
                        o.addProperty("units", rs.getLong(4));
                        o.addProperty("cents", rs.getLong(5));
                        byProvider.add(o);
                    }
                }
            }
            out.add("byProvider", byProvider);

            JsonArray byDay = new JsonArray();
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "SELECT created_at / 86400000 AS day, SUM(amount) a FROM usage"
                            + " WHERE created_at BETWEEN ? AND ? GROUP BY day ORDER BY day")) {
                ps.setLong(1, from);
                ps.setLong(2, to);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        JsonObject o = new JsonObject();
                        o.addProperty("day", rs.getLong(1) * 86_400_000);
                        o.addProperty("cents", rs.getLong(2));
                        byDay.add(o);
                    }
                }
            }
            out.add("byDay", byDay);

            // 顶栏「今日花费」（§9.3）：与 JobEngine.agentSpendToday 同一口径——
            // UTC 对齐的自然日起点起算。
            long dayStart = now / 86_400_000 * 86_400_000;
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "SELECT COALESCE(SUM(amount),0) FROM usage WHERE created_at >= ?")) {
                ps.setLong(1, dayStart);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) out.addProperty("todayCents", rs.getLong(1));
                }
            }
            Json.ok(res, out);
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "查询失败");
        }
    }

    private static long longParam(HttpServletRequest req, String name, long def) {
        String v = req.getParameter(name);
        return v == null ? def : Long.parseLong(v);
    }
}
