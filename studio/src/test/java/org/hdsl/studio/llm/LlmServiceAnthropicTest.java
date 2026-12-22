package org.hdsl.studio.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.hdsl.studio.agent.AgentLoop;
import org.hdsl.studio.agent.Tool;
import org.hdsl.studio.agent.ToolRegistry;
import org.hdsl.studio.crypto.KeyVault;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.Identity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Anthropic Messages 适配：请求转换、SSE 解析、tool_use/tool_result 配对。 */
class LlmServiceAnthropicTest {

    private static final String ACCOUNT_ID = "panel:minimax-cn-coding-plan";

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

    private LlmService service(LlmService.AnthropicTransport anthropic) throws Exception {
        LlmService llm = new LlmService(db, new KeyVault(dir),
                (baseUrl, apiKey, body, sink) -> {
                    fail("OpenAI transport must not be used for an Anthropic account");
                }, anthropic);
        llm.setInherited(List.of(new LlmService.Inherited(
                ACCOUNT_ID, "MiniMax", "https://api.minimax.cn/anthropic/v1",
                "MiniMax-M4", "sk-test-key", List.of(
                        new PanelAccounts.ModelInfo("MiniMax-M4", PanelCatalog.unknown())),
                PanelAccounts.ANTHROPIC_MESSAGES, "x-api-key", "/models", "/messages")));
        return llm;
    }

    @Test
    void convertsOpenAiHistoryToAnthropicAndParsesToolUse() throws Exception {
        List<String> urls = new ArrayList<>();
        List<String> authStyles = new ArrayList<>();
        List<JsonObject> bodies = new ArrayList<>();
        LlmService.AnthropicTransport fake = (url, key, authStyle, body, sink) -> {
            urls.add(url);
            authStyles.add(authStyle);
            bodies.add(body.deepCopy());
            sink.accept("{\"type\":\"content_block_start\",\"index\":0,"
                    + "\"content_block\":{\"type\":\"tool_use\",\"id\":\"call_2\","
                    + "\"name\":\"get_weather\",\"input\":{}}}");
            sink.accept("{\"type\":\"content_block_delta\",\"index\":0,"
                    + "\"delta\":{\"type\":\"input_json_delta\","
                    + "\"partial_json\":\"{\\\"city\\\": \\\"上海\\\"}\"}}");
            sink.accept("{\"type\":\"content_block_delta\",\"index\":1,"
                    + "\"delta\":{\"type\":\"text_delta\",\"text\":\"好的\"}}");
            sink.accept("{\"type\":\"message_stop\"}");
        };
        LlmService llm = service(fake);

        JsonArray messages = new JsonArray();
        messages.add(system("系统提示"));
        messages.add(user("查天气"));
        JsonObject assistant = new JsonObject();
        assistant.addProperty("role", "assistant");
        assistant.addProperty("content", "");
        JsonArray calls = new JsonArray();
        JsonObject call = new JsonObject();
        call.addProperty("id", "call_1");
        call.addProperty("type", "function");
        JsonObject function = new JsonObject();
        function.addProperty("name", "get_weather");
        function.addProperty("arguments", "{\"city\":\"北京\"}");
        call.add("function", function);
        calls.add(call);
        assistant.add("tool_calls", calls);
        messages.add(assistant);
        messages.add(toolResult("call_1", "{\"temp\":\"3C\"}"));

        JsonArray tools = new JsonArray();
        JsonObject tool = new JsonObject();
        tool.addProperty("type", "function");
        JsonObject toolFunction = new JsonObject();
        toolFunction.addProperty("name", "get_weather");
        toolFunction.addProperty("description", "查天气");
        toolFunction.add("parameters", JsonParser.parseString(
                "{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}"));
        tool.add("function", toolFunction);
        tools.add(tool);

        List<String> text = new ArrayList<>();
        List<String> reasoning = new ArrayList<>();
        LlmService.LlmReply reply = llm.chat(ACCOUNT_ID, messages, tools, text::add,
                "low", reasoning::add, null);

        assertEquals(List.of("https://api.minimax.cn/anthropic/v1/messages"), urls);
        assertEquals(List.of("x-api-key"), authStyles);
        JsonObject body = bodies.get(0);
        assertEquals("MiniMax-M4", body.get("model").getAsString());
        assertEquals(4096, body.get("max_tokens").getAsInt());
        assertEquals("系统提示", body.get("system").getAsString());
        JsonArray converted = body.getAsJsonArray("messages");
        assertEquals("user", converted.get(0).getAsJsonObject().get("role").getAsString());
        assertEquals("assistant",
                converted.get(1).getAsJsonObject().get("role").getAsString());
        JsonArray assistantBlocks = converted.get(1).getAsJsonObject()
                .getAsJsonArray("content");
        assertEquals("tool_use", assistantBlocks.get(0).getAsJsonObject()
                .get("type").getAsString());
        assertEquals("北京", assistantBlocks.get(0).getAsJsonObject()
                .getAsJsonObject("input").get("city").getAsString());
        JsonObject toolResultMessage = converted.get(2).getAsJsonObject();
        assertEquals("user", toolResultMessage.get("role").getAsString());
        assertEquals("tool_result", toolResultMessage.getAsJsonArray("content").get(0)
                .getAsJsonObject().get("type").getAsString());
        assertEquals("call_1", toolResultMessage.getAsJsonArray("content").get(0)
                .getAsJsonObject().get("tool_use_id").getAsString());
        assertEquals("object", body.getAsJsonArray("tools").get(0)
                .getAsJsonObject().getAsJsonObject("input_schema").get("type").getAsString());

        assertEquals("好的", reply.content());
        assertEquals(1, reply.toolCalls().size());
        assertEquals("call_2", reply.toolCalls().get(0).id());
        assertEquals("get_weather", reply.toolCalls().get(0).name());
        assertEquals("上海", JsonParser.parseString(reply.toolCalls().get(0).argumentsJson())
                .getAsJsonObject().get("city").getAsString());
        assertEquals(List.of("好的"), text);
        assertTrue(reasoning.isEmpty());
    }

    @Test
    void agentLoopRoundTripsToolUseAndToolResult() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<JsonObject> bodies = new ArrayList<>();
        LlmService.AnthropicTransport fake = (url, key, authStyle, body, sink) -> {
            bodies.add(body.deepCopy());
            if (calls.getAndIncrement() == 0) {
                sink.accept("{\"type\":\"content_block_start\",\"index\":0,"
                        + "\"content_block\":{\"type\":\"tool_use\",\"id\":\"call_1\","
                        + "\"name\":\"get_weather\",\"input\":{}}}");
                sink.accept("{\"type\":\"content_block_delta\",\"index\":0,"
                        + "\"delta\":{\"type\":\"input_json_delta\","
                        + "\"partial_json\":\"{\\\"city\\\":\\\"北京\\\"}\"}}");
                sink.accept("{\"type\":\"message_stop\"}");
            } else {
                sink.accept("{\"type\":\"content_block_delta\",\"index\":0,"
                        + "\"delta\":{\"type\":\"text_delta\",\"text\":\"北京晴 3°C\"}}");
                sink.accept("{\"type\":\"message_stop\"}");
            }
        };
        LlmService llm = service(fake);
        ToolRegistry tools = new ToolRegistry();
        tools.register(new WeatherTool());
        AgentLoop loop = new AgentLoop(llm, tools);

        JsonArray history = new JsonArray();
        history.add(user("北京天气如何？"));
        String answer = loop.run(ACCOUNT_ID, history,
                new Tool.ToolContext(new Identity("u1", "admin"), null),
                new AgentLoop.Sink() {
                    @Override public void onText(String delta) {}
                    @Override public void onToolCall(String name, JsonObject result) {
                        assertEquals("get_weather", name);
                        assertEquals("3C", result.get("temp").getAsString());
                    }
                });

        assertEquals("北京晴 3°C", answer);
        assertEquals(2, bodies.size(), "one tool round + one final answer");
        JsonArray second = bodies.get(1).getAsJsonArray("messages");
        boolean hasToolUse = false;
        boolean hasToolResult = false;
        for (var element : second) {
            JsonObject message = element.getAsJsonObject();
            for (var block : message.getAsJsonArray("content")) {
                String type = block.getAsJsonObject().get("type").getAsString();
                if ("tool_use".equals(type)) hasToolUse = true;
                if ("tool_result".equals(type)) {
                    hasToolResult = true;
                    assertEquals("call_1", block.getAsJsonObject()
                            .get("tool_use_id").getAsString());
                    assertTrue(block.getAsJsonObject().get("content").getAsString()
                            .contains("3C"), block.toString());
                }
            }
        }
        assertTrue(hasToolUse, "assistant tool_use must be sent to Anthropic");
        assertTrue(hasToolResult, "tool result must come back as tool_result");
    }

    private static JsonObject system(String text) {
        JsonObject message = new JsonObject();
        message.addProperty("role", "system");
        message.addProperty("content", text);
        return message;
    }

    private static JsonObject user(String text) {
        JsonObject message = new JsonObject();
        message.addProperty("role", "user");
        message.addProperty("content", text);
        return message;
    }

    private static JsonObject toolResult(String id, String content) {
        JsonObject message = new JsonObject();
        message.addProperty("role", "tool");
        message.addProperty("tool_call_id", id);
        message.addProperty("content", content);
        return message;
    }

    private static final class WeatherTool implements Tool {
        @Override public String name() { return "get_weather"; }
        @Override public String description() { return "查天气"; }
        @Override public JsonObject parametersSchema() { return Tool.objectSchema("city"); }
        @Override public boolean costsMoney() { return false; }
        @Override public JsonObject execute(ToolContext ctx, JsonObject args) {
            JsonObject out = new JsonObject();
            out.addProperty("city", args.get("city").getAsString());
            out.addProperty("temp", "3C");
            return out;
        }
    }

    @Test
    void anthropicErrorCodesAndRetryableStatusAreClassified() throws Exception {
        var m = LlmService.class.getDeclaredMethod("toHttpException", int.class, String.class);
        m.setAccessible(true);
        for (int code : new int[]{400, 422}) {
            LlmService.LlmException ex = (LlmService.LlmException) m.invoke(null, code, "{\"error\":\"bad\"}");
            org.junit.jupiter.api.Assertions.assertEquals("invalid_params", ex.code);
        }
        org.junit.jupiter.api.Assertions.assertEquals("rate_limited",
                ((LlmService.LlmException) m.invoke(null, 429, "limit")).code);
        org.junit.jupiter.api.Assertions.assertEquals("unauthorized",
                ((LlmService.LlmException) m.invoke(null, 401, "bad key")).code);

        var r = LlmService.class.getDeclaredMethod("isRetryableStatus", int.class);
        r.setAccessible(true);
        org.junit.jupiter.api.Assertions.assertEquals(true, r.invoke(null, 429));
        org.junit.jupiter.api.Assertions.assertEquals(true, r.invoke(null, 503));
        org.junit.jupiter.api.Assertions.assertEquals(false, r.invoke(null, 400));
    }

    @Test
    void kimiAndMinimaxAnthropicReasoningParamsAreApplied() {
        com.google.gson.JsonObject k = new com.google.gson.JsonObject();
        LlmService.applyAnthropicReasoning(k, "k3.2-flash", "low");
        org.junit.jupiter.api.Assertions.assertEquals("low", k.get("reasoning_effort").getAsString());
        org.junit.jupiter.api.Assertions.assertFalse(k.has("thinking"));

        com.google.gson.JsonObject kOff = new com.google.gson.JsonObject();
        LlmService.applyAnthropicReasoning(kOff, "k3.2-flash", "off");
        org.junit.jupiter.api.Assertions.assertFalse(kOff.has("reasoning_effort"),
                "K3.2 Flash 强制思考 off 不发 none");

        com.google.gson.JsonObject m4 = new com.google.gson.JsonObject();
        LlmService.applyAnthropicReasoning(m4, "MiniMax-M4", "high");
        org.junit.jupiter.api.Assertions.assertEquals("high",
                m4.getAsJsonObject("output_config").get("effort").getAsString());
    }

    @Test
    void orphanToolResultFromTruncatedHistoryIsStrippedBeforeAnthropicRequest() {
        // 模拟 loadHistory 在工具轮中间截断：开头 assistant(tool_calls) 被剥离后，
        // 下一条 user 里合并的 tool_result 会变成孤儿（同时带有 user 的 text 块）。
        String json = """
                [
                  {"role":"assistant","content":"","tool_calls":[
                    {"id":"call_00_aaa","type":"function","function":{"name":"shell_exec","arguments":"{}"}}
                  ]},
                  {"role":"tool","tool_call_id":"call_00_aaa","content":"result-a"},
                  {"role":"user","content":"继续分析"}
                ]
                """;
        JsonArray out = LlmService.anthropicMessages(JsonParser.parseString(json).getAsJsonArray());
        assertEquals(1, out.size(), "剥离半截 assistant 后孤儿 user(tool_result) 不应残留或只留 text");
        JsonArray content = out.get(0).getAsJsonObject().getAsJsonArray("content");
        for (var b : content) {
            assertNotEquals("tool_result", b.getAsJsonObject().get("type").getAsString(),
                    "首条 user 消息里不得携带孤儿 tool_result");
        }
    }

    @Test
    void orphanToolResultAfterCompleteRoundIsRemovedButTextKept() {
        String json = """
                [
                  {"role":"user","content":"q1"},
                  {"role":"assistant","content":"","tool_calls":[
                    {"id":"call_ok_1","type":"function","function":{"name":"shell_exec","arguments":"{}"}}
                  ]},
                  {"role":"tool","tool_call_id":"call_ok_1","content":"ok-result"},
                  {"role":"tool","tool_call_id":"call_orphan","content":"orphan"},
                  {"role":"user","content":"q2"}
                ]
                """;
        JsonArray out = LlmService.anthropicMessages(JsonParser.parseString(json).getAsJsonArray());
        java.util.Set<String> uses = new java.util.HashSet<>();
        java.util.List<String> results = new ArrayList<>();
        for (var el : out) {
            for (var b : el.getAsJsonObject().getAsJsonArray("content")) {
                JsonObject block = b.getAsJsonObject();
                if ("tool_use".equals(block.get("type").getAsString())) uses.add(block.get("id").getAsString());
                if ("tool_result".equals(block.get("type").getAsString())) results.add(block.get("tool_use_id").getAsString());
            }
        }
        assertEquals(List.of("call_ok_1"), results, "孤儿 tool_result 应被剔除，正常配对保留");
        assertEquals(java.util.Set.of("call_ok_1"), uses);
    }
}
