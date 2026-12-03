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
import org.hdsl.studio.agent.McpClient;
import org.hdsl.studio.agent.ToolRegistry;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.server.Json;

/** /api/mcp-servers — MCP 进向的 server 登记与刷新（§4.5）。 */
public final class McpServersServlet extends HttpServlet {

    private final Db db;
    private final McpClient mcp;
    private final ToolRegistry tools;

    public McpServersServlet(Db db, McpClient mcp, ToolRegistry tools) {
        this.db = db;
        this.mcp = mcp;
        this.tools = tools;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT id, name, url, token, created_at FROM mcp_server ORDER BY created_at");
                ResultSet rs = ps.executeQuery()) {
            JsonArray out = new JsonArray();
            while (rs.next()) {
                JsonObject o = new JsonObject();
                o.addProperty("id", rs.getString(1));
                o.addProperty("name", rs.getString(2));
                o.addProperty("url", rs.getString(3));
                String token = rs.getString(4);
                o.addProperty("hasToken", token != null && !token.isBlank());
                o.addProperty("tokenTail", token == null || token.isBlank() ? "" :
                        token.substring(Math.max(0, token.length() - 4)));
                o.addProperty("createdAt", rs.getLong(5));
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
            if (path.equals("/refresh")) {
                // 重新拉一遍所有 server 的工具（骨架：重复注册按名覆盖即可）
                JsonObject o = new JsonObject();
                o.addProperty("registered", mcp.registerAll(tools));
                Json.ok(res, o);
                return;
            }
            if (path.endsWith("/delete")) {
                mcp.removeServer(path.substring(1, path.length() - "/delete".length()));
                Json.ok(res, new JsonObject());
                return;
            }
            String name = body.has("name") ? body.get("name").getAsString().strip() : "";
            String url = body.has("url") ? body.get("url").getAsString().strip() : "";
            if (name.isEmpty() || url.isEmpty()) {
                Json.error(res, 400, "invalid_params", "名字与 url 必填");
                return;
            }
            String token = body.has("token") ? body.get("token").getAsString().strip() : null;
            mcp.addServer(name, url, token);
            JsonObject o = new JsonObject();
            o.addProperty("registered", mcp.registerServer(name, url, token, tools));
            Json.created(res, o);
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "操作失败");
        }
    }
}
