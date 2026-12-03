package org.hdsl.studio.http;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.hdsl.studio.Identity;
import org.hdsl.studio.agent.Tool;
import org.hdsl.studio.agent.ToolRegistry;
import org.hdsl.studio.server.Json;

/**
 * /api/mcp（docs/studio.md §4.5 出向）：面板里的 agent 实例（Kimi Code、dsh…）
 * 经反代把 Studio 当工具用。JSON-RPC 2.0 over HTTP（MCP Streamable 的 POST 面）。
 * 走同一 AuthGate 与审批门——这里调 image_generate 一样要过 §4.4。
 */
public final class McpServlet extends HttpServlet {

    private final ToolRegistry tools;
    private final String version;

    public McpServlet(ToolRegistry tools, String version) {
        this.tools = tools;
        this.version = version;
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
        Identity identity = (Identity) req.getAttribute("identity");
        JsonObject rpc;
        try {
            rpc = JsonParser.parseString(new String(req.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (Exception e) {
            rpcError(res, null, -32700, "Parse error");
            return;
        }
        String id = rpc.has("id") && !rpc.get("id").isJsonNull()
                ? rpc.get("id").getAsString() : null;
        String method = rpc.has("method") ? rpc.get("method").getAsString() : "";
        JsonObject params = rpc.has("params") && rpc.get("params").isJsonObject()
                ? rpc.getAsJsonObject("params") : new JsonObject();

        // 通知没有 id，不应有响应体
        if (id == null || method.startsWith("notifications/")) {
            res.setStatus(202);
            return;
        }

        switch (method) {
            case "initialize" -> {
                JsonObject result = new JsonObject();
                result.addProperty("protocolVersion", "2025-03-26");
                JsonObject serverInfo = new JsonObject();
                serverInfo.addProperty("name", "hdsl-studio");
                serverInfo.addProperty("version", version);
                result.add("serverInfo", serverInfo);
                JsonObject caps = new JsonObject();
                caps.add("tools", new JsonObject());
                result.add("capabilities", caps);
                rpcResult(res, id, result);
            }
            case "ping" -> rpcResult(res, id, new JsonObject());
            case "tools/list" -> {
                JsonObject result = new JsonObject();
                com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
                for (var t : toolList()) arr.add(t);
                result.add("tools", arr);
                rpcResult(res, id, result);
            }
            case "tools/call" -> {
                String name = params.has("name") ? params.get("name").getAsString() : "";
                JsonObject arguments = params.has("arguments") && params.get("arguments").isJsonObject()
                        ? params.getAsJsonObject("arguments") : new JsonObject();
                Tool tool = tools.get(name);
                if (tool == null) {
                    rpcError(res, id, -32602, "未知工具: " + name);
                    return;
                }
                try {
                    JsonObject result = tool.execute(
                            new Tool.ToolContext(identity, null), arguments);
                    JsonObject content = new JsonObject();
                    com.google.gson.JsonArray contentArr = new com.google.gson.JsonArray();
                    JsonObject text = new JsonObject();
                    text.addProperty("type", "text");
                    text.addProperty("text", result.toString());
                    contentArr.add(text);
                    content.add("content", contentArr);
                    content.addProperty("isError", false);
                    rpcResult(res, id, content);
                } catch (Exception e) {
                    JsonObject content = new JsonObject();
                    com.google.gson.JsonArray contentArr = new com.google.gson.JsonArray();
                    JsonObject text = new JsonObject();
                    text.addProperty("type", "text");
                    text.addProperty("text", String.valueOf(e.getMessage()));
                    contentArr.add(text);
                    content.add("content", contentArr);
                    content.addProperty("isError", true);
                    rpcResult(res, id, content);
                }
            }
            default -> rpcError(res, id, -32601, "Method not found: " + method);
        }
    }

    private java.util.List<JsonObject> toolList() {
        java.util.List<JsonObject> out = new java.util.ArrayList<>();
        for (var el : tools.toOpenAi()) {
            JsonObject fn = el.getAsJsonObject().getAsJsonObject("function");
            JsonObject t = new JsonObject();
            t.addProperty("name", fn.get("name").getAsString());
            t.addProperty("description", fn.get("description").getAsString());
            t.add("inputSchema", fn.getAsJsonObject("parameters"));
            out.add(t);
        }
        return out;
    }

    private void rpcResult(HttpServletResponse res, String id, JsonObject result)
            throws IOException {
        JsonObject o = new JsonObject();
        o.addProperty("jsonrpc", "2.0");
        o.addProperty("id", id);
        o.add("result", result);
        Json.ok(res, o);
    }

    private void rpcError(HttpServletResponse res, String id, int code, String message)
            throws IOException {
        JsonObject err = new JsonObject();
        err.addProperty("code", code);
        err.addProperty("message", message);
        JsonObject o = new JsonObject();
        o.addProperty("jsonrpc", "2.0");
        o.addProperty("id", id);
        o.add("error", err);
        Json.ok(res, o);
    }
}
