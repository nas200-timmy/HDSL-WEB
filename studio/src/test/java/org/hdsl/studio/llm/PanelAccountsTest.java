package org.hdsl.studio.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** 面板交接里的协议/端点：有就照用，没有才保守推断。 */
class PanelAccountsTest {

    @Test
    void handoffProtocolAndPathsAreUsedVerbatim() throws Exception {
        // 面板已明确给出 Anthropic 协议：base 已带 /v1，路径不再重复 /v1。
        var accounts = PanelAccounts.parseAccounts("""
                {"accounts":[{
                  "id":"minimax-cn-coding-plan","vendor":"minimax-cn-coding-plan",
                  "baseUrl":"https://api.minimax.cn/anthropic/v1","model":"MiniMax-M4",
                  "apiKey":"sk-test-1234","protocol":"anthropic-messages",
                  "authStyle":"x-api-key","modelsPath":"/models","chatPath":"/messages",
                  "models":[{"id":"MiniMax-M4","capabilities":{"tools":true}}]
                }]}
                """);
        assertEquals(1, accounts.size());
        var account = accounts.get(0);
        assertEquals(PanelAccounts.ANTHROPIC_MESSAGES, account.protocol());
        assertEquals("x-api-key", account.authStyle());
        assertEquals("https://api.minimax.cn/anthropic/v1", account.baseUrl());
        assertEquals("/messages", account.chatPath());
        assertEquals("/models", account.modelsPath());
    }

    @Test
    void oldPanelWithoutProtocolInfersAnthropicForMiniMaxEndpoint() throws Exception {
        var accounts = PanelAccounts.parseAccounts("""
                {"accounts":[{
                  "id":"minimax-cn-coding-plan","vendor":"minimax-cn-coding-plan",
                  "baseUrl":"https://api.minimax.cn/anthropic/v1","model":"MiniMax-M4",
                  "apiKey":"sk-test-1234"
                }]}
                """);
        var account = accounts.get(0);
        assertEquals(PanelAccounts.ANTHROPIC_MESSAGES, account.protocol());
        assertEquals("x-api-key", account.authStyle());
        assertEquals("/messages", account.chatPath());
    }

    @Test
    void oldPanelInfersClaudeAnthropicWithoutRepeatingV1() throws Exception {
        var accounts = PanelAccounts.parseAccounts("""
                {"accounts":[{
                  "id":"anthropic|claude","vendor":"anthropic",
                  "baseUrl":"https://api.anthropic.com","model":"claude-sonnet-4-5",
                  "apiKey":"sk-ant-test"
                }]}
                """);
        var account = accounts.get(0);
        assertEquals(PanelAccounts.ANTHROPIC_MESSAGES, account.protocol());
        assertEquals("/v1/messages", account.chatPath());
        assertEquals("/v1/models?limit=1000", account.modelsPath());
    }

    @Test
    void openAiAccountsStayOpenAiCompatible() throws Exception {
        var accounts = PanelAccounts.parseAccounts("""
                {"accounts":[
                  {"id":"deepseek","vendor":"deepseek","baseUrl":"https://api.deepseek.com/v1",
                   "model":"deepseek-chat","apiKey":"sk-test"},
                  {"id":"custom","vendor":"custom","baseUrl":"https://example.invalid",
                   "model":"m","apiKey":"sk-test2","protocol":"openai-responses"}
                ]}
                """);
        for (var account : accounts) {
            assertEquals(PanelAccounts.OPENAI_COMPLETIONS, account.protocol());
            assertEquals("bearer", account.authStyle());
            assertEquals("/chat/completions", account.chatPath());
        }
        assertEquals(List.of("deepseek", "custom"),
                accounts.stream().map(a -> a.id().substring("panel:".length())).toList());
    }

    @Test
    void probeVisionPostsTheStudioCredentialsAndReadsTheVerdict() throws Exception {
        AtomicReference<String> method = new AtomicReference<>();
        AtomicReference<String> instance = new AtomicReference<>();
        AtomicReference<String> token = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/studio/vision-probe", exchange -> {
            method.set(exchange.getRequestMethod());
            instance.set(exchange.getRequestHeaders().getFirst("X-Studio-Instance"));
            token.set(exchange.getRequestHeaders().getFirst("X-Studio-Token"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"supported\":true,\"verdict\":\"supported\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (var out = exchange.getResponseBody()) {
                out.write(response);
            }
        });
        server.start();
        try {
            boolean supported = PanelAccounts.probeVision(
                    "http://127.0.0.1:" + server.getAddress().getPort(),
                    "inst", "tok", "panel:alibaba", "qwen3.8-flash");
            assertTrue(supported);
            assertEquals("POST", method.get());
            assertEquals("inst", instance.get());
            assertEquals("tok", token.get());
            assertTrue(body.get().contains("\"account\":\"panel:alibaba\""), body.get());
            assertTrue(body.get().contains("\"model\":\"qwen3.8-flash\""), body.get());
        } finally {
            server.stop(0);
        }
    }
}
