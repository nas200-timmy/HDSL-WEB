package org.hdsl.studio.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.server.Log;

/**
 * MCP 进向（docs/studio.md §4.5）：外部 MCP server（HTTP streamable）的工具
 * 注册进 ToolRegistry，名字带 `mcp__<server>__<tool>` 前缀，进 agent 的工具
 * 循环。远端工具统一标记 costsMoney=false（花钱与否由远端自己声明不了，
 * 但走 agent 通道就仍在日预算的注视下）。
 */
public final class McpClient {

    public interface Transport {
        JsonObject call(String url, String token, JsonObject rpc) throws Exception;
    }

    public static final Transport HTTP = (url, token, rpc) -> {
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(rpc.toString()));
        if (token != null && !token.isBlank()) {
            builder.header("Authorization", token.startsWith("Bearer ") ? token : "Bearer " + token);
        }
        HttpRequest request = builder.build();
        HttpResponse<String> res = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) {
            throw new IllegalStateException("MCP HTTP " + res.statusCode());
        }
        String body = res.body();
        // streamable HTTP 可能回 SSE：取最后一帧 data:
        if (body.contains("data:")) {
            String last = null;
            for (String line : body.split("\n")) {
                if (line.startsWith("data:")) last = line.substring(5).strip();
            }
            if (last != null) body = last;
        }
        return JsonParser.parseString(body).getAsJsonObject();
    };

    private final Db db;
    private final Transport transport;

    public McpClient(Db db, Transport transport) {
        this.db = db;
        this.transport = transport;
    }

    public void addServer(String name, String url) throws SQLException {
        addServer(name, url, null);
    }

    public void addServer(String name, String url, String token) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO mcp_server(id, name, url, token, created_at) VALUES(?,?,?,?,?)")) {
            ps.setString(1, UUID.randomUUID().toString());
            ps.setString(2, name);
            ps.setString(3, url);
            ps.setString(4, token == null || token.isBlank() ? null : token);
            ps.setLong(5, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    public void removeServer(String id) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "DELETE FROM mcp_server WHERE id = ?")) {
            ps.setString(1, id);
            ps.executeUpdate();
        }
    }

    /** 把每台 server 的工具代理注册进 registry。失败不拖垮启动——记日志即可。 */
    public int registerAll(ToolRegistry registry) {
        int count = 0;
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT name, url, token FROM mcp_server");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                count += registerServer(rs.getString(1), rs.getString(2), rs.getString(3), registry);
            }
        } catch (SQLException e) {
            Log.warn("[studio] mcp_server read failed: " + e.getMessage());
        }
        return count;
    }

    public int registerServer(String name, String url, ToolRegistry registry) {
        return registerServer(name, url, null, registry);
    }

    public int registerServer(String name, String url, String token,
                              ToolRegistry registry) {
        try {
            JsonObject result = transport.call(url, token, rpc(1, "tools/list", new JsonObject()))
                    .getAsJsonObject("result");
            if (result == null) return 0;
            int n = 0;
            for (var el : result.getAsJsonArray("tools")) {
                JsonObject t = el.getAsJsonObject();
                registry.register(new RemoteTool(name, url, token, t, transport));
                n++;
            }
            return n;
        } catch (Exception e) {
            Log.warn("[studio] MCP server " + name + " tools/list failed: " + e.getMessage());
            return 0;
        }
    }

    private static JsonObject rpc(int id, String method, JsonObject params) {
        JsonObject o = new JsonObject();
        o.addProperty("jsonrpc", "2.0");
        o.addProperty("id", id);
        o.addProperty("method", method);
        o.add("params", params);
        return o;
    }

    /** 远端工具的本地代理。 */
    static final class RemoteTool implements Tool {
        private final String serverName;
        private final String url;
        private final String token;
        private final String toolName;
        private final String description;
        private final JsonObject schema;
        private final Transport transport;

        RemoteTool(String serverName, String url, String token, JsonObject tool, Transport transport) {
            this.serverName = serverName;
            this.url = url;
            this.token = token;
            this.toolName = tool.get("name").getAsString();
            this.description = tool.has("description") ? tool.get("description").getAsString() : "";
            this.schema = tool.has("inputSchema") ? tool.getAsJsonObject("inputSchema")
                    : new JsonObject();
            this.transport = transport;
        }

        @Override public String name() { return "mcp__" + serverName + "__" + toolName; }
        @Override public String description() { return "[" + serverName + "] " + description; }
        @Override public JsonObject parametersSchema() { return schema; }
        @Override public boolean costsMoney() { return false; }

        @Override
        public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
            JsonObject params = new JsonObject();
            params.addProperty("name", toolName);
            params.add("arguments", args);
            JsonObject result = transport.call(url, token, rpc(2, "tools/call", params))
                    .getAsJsonObject("result");
            JsonObject out = new JsonObject();
            if (result == null) {
                out.addProperty("error", "tool_failed");
                return out;
            }
            JsonArray content = result.has("content") ? result.getAsJsonArray("content")
                    : new JsonArray();
            StringBuilder text = new StringBuilder();
            for (var c : content) {
                JsonObject item = c.getAsJsonObject();
                if ("text".equals(item.get("type").getAsString())) {
                    text.append(item.get("text").getAsString());
                }
            }
            out.addProperty("text", text.toString());
            out.addProperty("isError", result.has("isError") && result.get("isError").getAsBoolean());
            return out;
        }
    }
}
