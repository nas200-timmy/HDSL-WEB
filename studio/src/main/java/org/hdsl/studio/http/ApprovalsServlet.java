package org.hdsl.studio.http;

import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.util.UUID;
import org.hdsl.studio.agent.ApprovalGate;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.server.Json;

/**
 * 工具审批：GET /api/approvals 列出挂起项；POST /api/approvals/{id}/approve|reject。
 * 等待方是 agent 的工具线程（ApprovalGate），这里只负责把决定交给它。
 */
public final class ApprovalsServlet extends HttpServlet {

    private final ApprovalGate.Registry registry;
    private final Db db;

    public ApprovalsServlet(ApprovalGate.Registry registry, Db db) {
        this.registry = registry;
        this.db = db;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        JsonObject o = new JsonObject();
        o.add("approvals", registry.list());
        Json.ok(res, o);
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        // /<id>/approve 或 /<id>/reject
        String[] parts = path.split("/");
        if (parts.length != 3 || !("approve".equals(parts[2]) || "reject".equals(parts[2]))) {
            Json.error(res, 404, "invalid_params", "未知接口");
            return;
        }
        String id = parts[1];
        boolean approved = "approve".equals(parts[2]);
        JsonObject body = Json.body(req);
        String feedback = body.has("feedback") ? body.get("feedback").getAsString() : "";
        // scope：""（只这一次）/ "turn"（本轮不再问同类）/ "session"（本会话不再问）。
        String scope = body.has("scope") && !body.get("scope").isJsonNull()
                ? body.get("scope").getAsString() : "";
        boolean resolved = registry.resolve(id, approved, feedback, scope);
        audit(id, approved);
        JsonObject o = new JsonObject();
        o.addProperty("ok", resolved);
        Json.ok(res, o);
    }

    private void audit(String id, boolean approved) {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO audit(id, owner_id, action, subject, detail_json, ip, created_at)"
                        + " VALUES(?,?,?,?,?,NULL,?)")) {
            ps.setString(1, UUID.randomUUID().toString());
            ps.setString(2, "panel");
            ps.setString(3, "agent.approval");
            ps.setString(4, id);
            ps.setString(5, "{\"approved\":" + approved + "}");
            ps.setLong(6, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (Exception ignored) {
        }
    }
}
