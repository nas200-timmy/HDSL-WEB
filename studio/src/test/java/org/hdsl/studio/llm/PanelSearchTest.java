package org.hdsl.studio.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** PanelSearch：带启动令牌 POST 面板内部搜索端点，不碰任何搜索 key。 */
class PanelSearchTest {

    @Test
    void postsQueryWithLaunchCredentials() throws Exception {
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> instance = new AtomicReference<>();
        AtomicReference<String> token = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>("");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/studio/search", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            instance.set(exchange.getRequestHeaders().getFirst("X-Studio-Instance"));
            token.set(exchange.getRequestHeaders().getFirst("X-Studio-Token"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String json = """
                    {"query":"q","provider":"bocha","hits":[
                      {"id":"abc123","title":"T","url":"https://example.com","snippet":"S"}
                    ]}""";
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            PanelSearch search = new PanelSearch("http://127.0.0.1:" + port, "inst-1", "token-1");
            JsonObject result = search.search("DeepSeek V4", 3, "week", "deepseek");

            assertEquals("/internal/studio/search", path.get());
            assertEquals("inst-1", instance.get());
            assertEquals("token-1", token.get());
            assertTrue(body.get().contains("\"query\":\"DeepSeek V4\""), body.get());
            assertTrue(body.get().contains("\"count\":3"), body.get());
            assertTrue(body.get().contains("\"recency\":\"week\""), body.get());
            assertTrue(body.get().contains("\"provider\":\"deepseek\""), body.get());
            assertEquals("bocha", result.get("provider").getAsString());
            assertEquals(1, result.getAsJsonArray("hits").size());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void panelErrorBecomesReadableException() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/studio/search", exchange -> {
            String json = """
                    {"error":"search_not_configured",
                     "message":"还没有配置搜索 key：到「聊天设置 → 联网搜索」填一个"}""";
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            PanelSearch search = new PanelSearch("http://127.0.0.1:" + port, "inst-1", "token-1");
            Exception error = assertThrows(Exception.class, () -> search.search("q", 0, null, null));
            assertTrue(error.getMessage().contains("还没有配置搜索 key"), error.getMessage());
        } finally {
            server.stop(0);
        }
    }
}
