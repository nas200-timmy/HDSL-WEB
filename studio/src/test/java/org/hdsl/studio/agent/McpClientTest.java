package org.hdsl.studio.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.List;
import org.hdsl.studio.db.Db;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** MCP 进向：远端工具注册成本地代理，调用转发 tools/call。 */
class McpClientTest {

    @TempDir
    Path dir;

    Db db;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
    }

    @AfterEach
    void tearDown() throws Exception {
        db.close();
    }

    @Test
    void registerAndCallThrough() throws Exception {
        // 脚本化远端：tools/list 报一个 search 工具；tools/call 回文本
        McpClient.Transport fake = (url, token, rpc) -> {
            JsonObject result = new JsonObject();
            if (rpc.get("method").getAsString().equals("tools/list")) {
                com.google.gson.JsonArray tools = new com.google.gson.JsonArray();
                JsonObject t = new JsonObject();
                t.addProperty("name", "search");
                t.addProperty("description", "联网搜索");
                t.add("inputSchema", new JsonObject());
                tools.add(t);
                result.add("tools", tools);
            } else {
                com.google.gson.JsonArray content = new com.google.gson.JsonArray();
                JsonObject text = new JsonObject();
                text.addProperty("type", "text");
                text.addProperty("text", "搜索结果若干");
                content.add(text);
                result.add("content", content);
            }
            JsonObject envelope = new JsonObject();
            envelope.addProperty("jsonrpc", "2.0");
            envelope.addProperty("id", rpc.get("id").getAsInt());
            envelope.add("result", result);
            return envelope;
        };
        McpClient mcp = new McpClient(db, fake);
        mcp.addServer("web", "http://127.0.0.1:9/mcp");
        ToolRegistry registry = new ToolRegistry();
        assertEquals(1, mcp.registerAll(registry));

        Tool proxy = registry.get("mcp__web__search");
        assertNotNull(proxy, "远端工具以 mcp__web__search 注册");
        assertTrue(proxy.description().contains("联网搜索"));

        JsonObject out = proxy.execute(new Tool.ToolContext(
                new org.hdsl.studio.Identity("u1", "a"), null), new JsonObject());
        assertEquals("搜索结果若干", out.get("text").getAsString());
        assertFalse(out.get("isError").getAsBoolean());
    }

    @Test
    void deadServerDoesNotBreakStartup() throws Exception {
        McpClient mcp = new McpClient(db, (url, token, rpc) -> {
            throw new java.net.ConnectException("refused");
        });
        mcp.addServer("dead", "http://127.0.0.1:9/mcp");
        assertEquals(0, mcp.registerAll(new ToolRegistry()),
                "挂掉的 server 不拖垮启动，只是没有工具");
    }
}
