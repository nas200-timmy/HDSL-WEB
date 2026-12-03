package org.hdsl.studio.http;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.hdsl.studio.Identity;
import org.hdsl.studio.agent.AssetSearchTool;
import org.hdsl.studio.agent.ToolRegistry;
import org.hdsl.studio.db.Db;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** MCP JSON-RPC roundtrips over hand-rolled proxy stubs (no servlet container). */
class McpServletTest {

    @TempDir
    Path dir;

    Db db;
    McpServlet servlet;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        ToolRegistry tools = new ToolRegistry();
        tools.register(new AssetSearchTool(db));
        servlet = new McpServlet(tools, "0.1.0-test");
    }

    @AfterEach
    void tearDown() throws Exception {
        db.close();
    }

    private JsonObject post(String body) throws Exception {
        HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{HttpServletRequest.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getMethod" -> {
                        yield "POST";
                    }
                    case "getInputStream" -> new jakarta.servlet.ServletInputStream() {
                        private final ByteArrayInputStream in =
                                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));

                        @Override public int read() {
                            return in.read();
                        }

                        @Override public boolean isFinished() {
                            return in.available() == 0;
                        }

                        @Override public boolean isReady() {
                            return true;
                        }

                        @Override public void setReadListener(
                                jakarta.servlet.ReadListener readListener) {}
                    };
                    case "getAttribute" -> "identity".equals(args[0]) ? Identity.PANEL : null;
                    case "getRemoteAddr" -> "127.0.0.1";
                    default -> defaultValue(method.getReturnType());
                });
        StringWriter sw = new StringWriter();
        HttpServletResponse res = (HttpServletResponse) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{HttpServletResponse.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getWriter" -> new PrintWriter(sw);
                    case "isCommitted" -> false;
                    default -> defaultValue(method.getReturnType());
                });
        servlet.service(req, res);
        return JsonParser.parseString(sw.toString()).getAsJsonObject();
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == void.class || type == Void.class) return null;
        return null;
    }

    @Test
    void initializeAndToolsList() throws Exception {
        JsonObject init = post("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}");
        assertEquals("hdsl-studio",
                init.getAsJsonObject("result").getAsJsonObject("serverInfo")
                        .get("name").getAsString());

        JsonObject list = post("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
        var toolsArr = list.getAsJsonObject("result").getAsJsonArray("tools");
        assertEquals(1, toolsArr.size());
        assertEquals("asset_search", toolsArr.get(0).getAsJsonObject().get("name").getAsString());
        assertTrue(toolsArr.get(0).getAsJsonObject().has("inputSchema"));
    }

    @Test
    void toolsCallExecutesAgainstRealDb() throws Exception {
        JsonObject res = post("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"asset_search\",\"arguments\":{\"q\":\"柴犬\"}}}");
        JsonObject result = res.getAsJsonObject("result");
        assertFalse(result.get("isError").getAsBoolean());
        String text = result.getAsJsonArray("content").get(0).getAsJsonObject()
                .get("text").getAsString();
        assertTrue(text.contains("\"count\":0"), text);
    }

    @Test
    void unknownToolIsAnRpcError() throws Exception {
        JsonObject res = post("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"nope\",\"arguments\":{}}}");
        assertTrue(res.has("error"));
        assertEquals(-32602, res.getAsJsonObject("error").get("code").getAsInt());
    }
}
