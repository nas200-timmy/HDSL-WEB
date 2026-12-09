package org.hdsl.studio.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.hdsl.studio.Identity;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.crypto.KeyVault;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.job.JobEngine;
import org.hdsl.studio.job.JobEvents;
import org.hdsl.studio.job.JobState;
import org.hdsl.studio.llm.LlmService;
import org.hdsl.studio.provider.ProviderRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** AgentLoop with a scripted LLM transport — no real endpoint involved. */
class AgentLoopTest {

    @TempDir
    Path dir;

    Db db;
    JobEngine engine;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        engine = new JobEngine(db, new ProviderRegistry(), new ArtifactStore(dir),
                new JobEvents(), 2, 0, 10_000,
                new org.hdsl.studio.moderation.ModerationService(dir));
        engine.reconcile();
    }

    @AfterEach
    void tearDown() throws Exception {
        engine.stop();
        db.close();
    }

    @Test
    void toolCallLoopExecutesAndApprovalGateHoldsAgentSpend() throws Exception {
        // Scripted LLM: round 1 demands image_generate; round 2 answers in text.
        List<JsonObject> requests = new ArrayList<>();
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) -> {
            requests.add(body);
            if (requests.size() == 1) {
                sink.accept("""
                        {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1",
                        "function":{"name":"image_generate",
                        "arguments":"{\\"prompt\\":\\"柴犬\\",\\"n\\":1}"}}]}}]}
                        """);
            } else {
                sink.accept("""
                        {"choices":[{"delta":{"content":"已经提交生成"}}]}
                        """);
            }
        };
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, null);

        ToolRegistry tools = new ToolRegistry();
        tools.register(new ImageGenerateTool(engine));
        AgentLoop loop = new AgentLoop(llm, tools);

        JsonArray history = new JsonArray();
        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.addProperty("content", "给我画一只柴犬");
        history.add(user);

        List<String> toolEvents = new ArrayList<>();
        String answer = loop.run(null, history,
                new Tool.ToolContext(new Identity("u1", "admin"), null, null,
                        "placeholder", "placeholder-1"),
                new AgentLoop.Sink() {
                    @Override public void onText(String delta) {}
                    @Override public void onToolCall(String name, JsonObject result) {
                        toolEvents.add(name + ":" + result.get("state").getAsString());
                    }
                });

        assertEquals("已经提交生成", answer);
        assertEquals(List.of("image_generate:AWAITING_APPROVAL"), toolEvents,
                "agent spend must stop at the approval gate (§4.4)");
        // the round-2 request must contain the tool result message
        JsonObject round2 = requests.get(1);
        String roles = round2.getAsJsonArray("messages").toString();
        assertTrue(roles.contains("\"role\":\"tool\""), "tool result must re-enter the loop");
        // and the job really is parked
        JobEngine.JobView job = engine.list("AWAITING_APPROVAL", 10).get(0);
        assertEquals("agent", job.actor());
    }

    @Test
    void imageGenerateToolAcceptsExplicitProviderAndModel() throws Exception {
        // 模型在 tool call 里点名 provider/model 时必须覆盖会话默认值。
        List<JsonObject> requests = new ArrayList<>();
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) -> {
            requests.add(body);
            if (requests.size() == 1) {
                sink.accept("""
                        {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1",
                        "function":{"name":"image_generate",
                        "arguments":"{\\"prompt\\":\\"猫\\",\\"n\\":1,\\"provider\\":\\"placeholder\\",\\"model\\":\\"placeholder-1\\"}"}}]}}]}
                        """);
            } else {
                sink.accept("""
                        {"choices":[{"delta":{"content":"好"}}]}
                        """);
            }
        };
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, null);
        ToolRegistry tools = new ToolRegistry();
        tools.register(new ImageGenerateTool(engine));
        AgentLoop loop = new AgentLoop(llm, tools);

        List<String> started = new ArrayList<>();
        List<String> jobIds = new ArrayList<>();
        loop.run(null, new JsonArray(),
                new Tool.ToolContext(new Identity("u1", "admin"), null),
                new AgentLoop.Sink() {
                    @Override public void onText(String delta) {}
                    @Override public void onToolCall(String name, JsonObject result) {
                        jobIds.add(result.get("jobId").getAsString());
                    }
                    @Override public void onToolStart(String name, JsonObject args) {
                        started.add(name + ":" + args.get("model").getAsString());
                    }
                });

        assertEquals(List.of("image_generate:placeholder-1"), started);
        assertFalse(jobIds.isEmpty(), "tool must submit a job");
        JobEngine.JobView job = engine.get(jobIds.get(0));
        assertNotNull(job, "job must be persisted");
        assertEquals("placeholder", job.provider());
        assertEquals("placeholder-1", job.model());
    }

    @Test
    void agentLoopPassesSessionMediaModelIntoTools() throws Exception {
        // 会话里选的媒体模型必须传进工具；之前 runCtx 只带 identity/project，
        // tool 里 mediaProvider 永远 null，于是每次都静默用内置演示。
        List<String> results = new ArrayList<>();
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) -> {
            if (results.isEmpty()) {
                sink.accept("""
                        {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1",
                        "function":{"name":"image_generate",
                        "arguments":"{\\"prompt\\":\\"猫\\",\\"n\\":1}"}}]}}]}
                        """);
            } else {
                sink.accept("""
                        {"choices":[{"delta":{"content":"好"}}]}
                        """);
            }
        };
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, null);
        ToolRegistry tools = new ToolRegistry();
        tools.register(new ImageGenerateTool(engine));
        AgentLoop loop = new AgentLoop(llm, tools);

        List<String> states = new ArrayList<>();
        loop.run(null, new JsonArray(),
                new Tool.ToolContext(new Identity("u1", "admin"), null, null,
                        "placeholder", "placeholder-1"),
                new AgentLoop.Sink() {
                    @Override public void onText(String delta) {}
                    @Override public void onToolCall(String name, JsonObject result) {
                        states.add(result.has("provider")
                                ? result.get("provider").getAsString() + "/"
                                        + result.get("model").getAsString()
                                : result.get("error").getAsString());
                        results.add(name);
                    }
                });

        assertEquals(List.of("placeholder/placeholder-1"), states);
    }

    @Test
    void assetViewAttachesThumbnailOnlyWhenModelDeclaresVision() throws Exception {
        var catalog = org.hdsl.studio.llm.PanelCatalog.fromHandoff("""
                {"accounts":[{"id":"test","vendor":"test","label":"T",
                  "baseUrl":"https://example.invalid","model":"vision-model",
                  "apiKey":"sk-test","models":[
                    {"id":"vision-model","capabilities":{"vision":true,"source":"catalog"}},
                    {"id":"text-model","capabilities":{"vision":false,"source":"catalog"}}
                  ]}]}
                """);
        List<JsonObject> requests = new ArrayList<>();
        LlmService.Transport fake = (u, k, body, sink) -> {
            requests.add(body);
            if (requests.size() == 1) {
                sink.accept("""
                        {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1",
                        "function":{"name":"look","arguments":"{}"}}]}}]}
                        """);
            } else {
                sink.accept("""
                        {"choices":[{"delta":{"content":"我看到了"}}]}
                        """);
            }
        };
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, null);

        Tool look = new Tool() {
            @Override public String name() { return "look"; }
            @Override public String description() { return "look at an asset"; }
            @Override public JsonObject parametersSchema() { return Tool.objectSchema(); }
            @Override public boolean costsMoney() { return false; }
            @Override public JsonObject execute(ToolContext ctx, JsonObject args) {
                JsonObject out = new JsonObject();
                out.addProperty("assetId", "a1");
                out.addProperty("attachAssetId", "a1");
                out.addProperty("detail", "thumb");
                return out;
            }
        };
        ToolRegistry tools = new ToolRegistry();
        tools.register(look);
        AgentLoop loop = new AgentLoop(llm, tools, db, null, null, catalog,
                (assetId, thumb) ->
                        new AgentLoop.ImagePart("x".getBytes(), "image/png"));

        List<JsonObject> results = new ArrayList<>();
        loop.run("deepseek", new JsonArray(),
                new Tool.ToolContext(new Identity("u1", "admin"), null),
                new AgentLoop.Sink() {
                    @Override public void onText(String delta) {}
                    @Override public void onToolCall(String name, JsonObject result) {
                        results.add(result);
                    }
                }, null, null, "vision-model");

        assertEquals(true, results.get(0).get("visionAttached").getAsBoolean());
        String secondRound = requests.get(1).toString();
        assertTrue(secondRound.contains("\"type\":\"image_url\""), secondRound);
        assertTrue(secondRound.contains("data:image/png;base64,eA=="), secondRound);
    }

    @Test
    void assetViewDeclaresNoVisionWhenModelDoesNotSupportImages() throws Exception {
        var catalog = org.hdsl.studio.llm.PanelCatalog.fromHandoff("""
                {"accounts":[{"id":"test","vendor":"test","label":"T",
                  "baseUrl":"https://example.invalid","model":"text-model",
                  "apiKey":"sk-test","models":[
                    {"id":"text-model","capabilities":{"vision":false,"source":"catalog"}}
                  ]}]}
                """);
        List<JsonObject> requests = new ArrayList<>();
        LlmService.Transport fake = (u, k, body, sink) -> {
            requests.add(body);
            if (requests.size() == 1) {
                sink.accept("""
                        {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1",
                        "function":{"name":"look","arguments":"{}"}}]}}]}
                        """);
            } else {
                sink.accept("""
                        {"choices":[{"delta":{"content":"看不到"}}]}
                        """);
            }
        };
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, null);
        Tool look = new Tool() {
            @Override public String name() { return "look"; }
            @Override public String description() { return "look"; }
            @Override public JsonObject parametersSchema() { return Tool.objectSchema(); }
            @Override public boolean costsMoney() { return false; }
            @Override public JsonObject execute(ToolContext ctx, JsonObject args) {
                JsonObject out = new JsonObject();
                out.addProperty("attachAssetId", "a1");
                return out;
            }
        };
        ToolRegistry tools = new ToolRegistry();
        tools.register(look);
        AgentLoop loop = new AgentLoop(llm, tools, db, null, null, catalog,
                (assetId, thumb) -> new AgentLoop.ImagePart("x".getBytes(), "image/png"));

        List<JsonObject> results = new ArrayList<>();
        loop.run("deepseek", new JsonArray(),
                new Tool.ToolContext(new Identity("u1", "admin"), null),
                new AgentLoop.Sink() {
                    @Override public void onText(String delta) {}
                    @Override public void onToolCall(String name, JsonObject result) {
                        results.add(result);
                    }
                }, null, null, "text-model");

        assertEquals(false, results.get(0).get("visionAttached").getAsBoolean());
        assertTrue(results.get(0).get("note").getAsString().contains("没有声明图片输入能力"));
        assertFalse(requests.get(1).toString().contains("image_url"),
                "no image may be attached for a text-only model");
    }

    @Test
    void imageGenerateWithoutChosenModelFailsLoudlyInsteadOfPlaceholder() throws Exception {
        // 没选媒体模型时绝不能静默回退到内置演示——用户会以为真模型出了噪点图。
        List<JsonObject> results = new ArrayList<>();
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) -> {
            if (results.isEmpty()) {
                sink.accept("""
                        {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1",
                        "function":{"name":"image_generate",
                        "arguments":"{\\"prompt\\":\\"猫\\",\\"n\\":1}"}}]}}]}
                        """);
            } else {
                sink.accept("""
                        {"choices":[{"delta":{"content":"请先选模型"}}]}
                        """);
            }
        };
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, null);
        ToolRegistry tools = new ToolRegistry();
        tools.register(new ImageGenerateTool(engine));
        AgentLoop loop = new AgentLoop(llm, tools);

        loop.run(null, new JsonArray(),
                new Tool.ToolContext(new Identity("u1", "admin"), null),
                new AgentLoop.Sink() {
                    @Override public void onText(String delta) {}
                    @Override public void onToolCall(String name, JsonObject result) {
                        results.add(result);
                    }
                });

        assertEquals("media_model_required", results.get(0).get("error").getAsString());
        assertTrue(engine.list(null, 10).isEmpty(), "no job may be submitted");
    }

    @Test
    void plainTextReplySkipsTools() throws Exception {
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) ->
                sink.accept("{\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}");
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, null);
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry());

        JsonArray history = new JsonArray();
        StringBuilder text = new StringBuilder();
        String answer = loop.run(null, history,
                new Tool.ToolContext(new Identity("u1", "admin"), null),
                new AgentLoop.Sink() {
                    @Override public void onText(String delta) {
                        text.append(delta);
                    }
                    @Override public void onToolCall(String name, JsonObject result) {
                        fail("no tools registered → no tool call expected");
                    }
                });
        assertEquals("你好", answer);
        assertEquals("你好", text.toString());
    }

    @Test
    void modelOverrideIsSentOnEveryRound() throws Exception {
        // 用户在下拉里选了模型：请求体的 model 必须是它，而不是服务的默认模型。
        List<String> models = new ArrayList<>();
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) -> {
            models.add(body.get("model").getAsString());
            sink.accept("{\"choices\":[{\"delta\":{\"content\":\"好\"}}]}");
        };
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, "deepseek-chat");
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry());

        loop.run(null, new JsonArray(),
                new Tool.ToolContext(new Identity("u1", "admin"), null),
                new AgentLoop.Sink() {
                    @Override public void onText(String delta) {}
                    @Override public void onToolCall(String name, JsonObject result) {}
                },
                null, null, "deepseek-reasoner");
        assertEquals(List.of("deepseek-reasoner"), models);
    }

    @Test
    void unconfiguredLlmFailsWithReadableError() throws Exception {
        LlmService llm = new LlmService(db, new KeyVault(dir), (u, k, b, s) -> {});
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry());
        LlmService.LlmException e = assertThrows(LlmService.LlmException.class, () ->
                loop.run(null, new JsonArray(),
                        new Tool.ToolContext(new Identity("u1", "a"), null),
                        new AgentLoop.Sink() {
                            @Override public void onText(String d) {}
                            @Override public void onToolCall(String n, JsonObject r) {}
                        }));
        assertTrue(e.getMessage().contains("语言模型"), e.getMessage());
        assertEquals(JobState.AWAITING_APPROVAL.name(),
                JobState.AWAITING_APPROVAL.name()); // sanity: enum intact
    }

    @Test
    void historyWithMissingToolResultIsRepairedBeforeTheRequest() throws Exception {
        // assistant 带 2 个 tool_calls，历史里只有 1 条 tool 消息：发请求前必须补
        // 第 2 条，且顺序紧跟 assistant，否则严格网关会 400。
        List<JsonObject> requests = new ArrayList<>();
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) -> {
            requests.add(body);
            sink.accept("""
                    {"choices":[{"delta":{"content":"好了"}}]}
                    """);
        };
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, null);

        JsonArray history = new JsonArray();
        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.addProperty("content", "查两件事");
        history.add(user);
        JsonObject assistant = new JsonObject();
        assistant.addProperty("role", "assistant");
        assistant.addProperty("content", "");
        JsonArray calls = new JsonArray();
        for (String id : new String[]{"call_1", "call_2"}) {
            JsonObject call = new JsonObject();
            call.addProperty("id", id);
            call.addProperty("type", "function");
            JsonObject fn = new JsonObject();
            fn.addProperty("name", "search");
            fn.addProperty("arguments", "{}");
            call.add("function", fn);
            calls.add(call);
        }
        assistant.add("tool_calls", calls);
        history.add(assistant);
        JsonObject partial = new JsonObject();
        partial.addProperty("role", "tool");
        partial.addProperty("tool_call_id", "call_1");
        partial.addProperty("content", "{\"hits\":[]}");
        history.add(partial);

        AgentLoop loop = new AgentLoop(llm, new ToolRegistry());
        loop.run(null, history,
                new Tool.ToolContext(new Identity("u1", "admin"), null),
                new AgentLoop.Sink() {
                    @Override public void onText(String delta) {}
                    @Override public void onToolCall(String name, JsonObject result) {}
                });

        JsonArray sent = requests.get(0).getAsJsonArray("messages");
        int assistantIndex = -1;
        for (int i = 0; i < sent.size(); i++) {
            JsonObject message = sent.get(i).getAsJsonObject();
            if (message.has("tool_calls")) {
                assistantIndex = i;
                break;
            }
        }
        assertTrue(assistantIndex >= 0, "the assistant tool_calls message must be sent");
        JsonObject first = sent.get(assistantIndex + 1).getAsJsonObject();
        JsonObject second = sent.get(assistantIndex + 2).getAsJsonObject();
        assertEquals("tool", first.get("role").getAsString());
        assertEquals("call_1", first.get("tool_call_id").getAsString());
        assertEquals("tool", second.get("role").getAsString());
        assertEquals("call_2", second.get("tool_call_id").getAsString());
        assertTrue(second.get("content").getAsString().contains("tool result missing"),
                second.toString());
    }

    @Test
    void blankToolCallIdsArePairedByPositionInsteadOfReportedMissing() throws Exception {
        // deepseek-flash 这类网关把 tool_call 的 id 流成空串。历史里 assistant 的
        // tool_calls 和 tool 消息的 id 都是 ""，只按 id 配对会把每一次调用都补成
        // tool result missing——模型于是坚信工具从来没成功过（实测复现）。
        List<JsonObject> requests = new ArrayList<>();
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) -> {
            requests.add(body);
            sink.accept("""
                    {"choices":[{"delta":{"content":"好了"}}]}
                    """);
        };
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, null);

        JsonArray history = new JsonArray();
        JsonObject assistant = new JsonObject();
        assistant.addProperty("role", "assistant");
        assistant.addProperty("content", "");
        JsonArray calls = new JsonArray();
        for (String name : new String[]{"shell_exec", "shell_exec"}) {
            JsonObject call = new JsonObject();
            call.addProperty("id", "");
            call.addProperty("type", "function");
            JsonObject fn = new JsonObject();
            fn.addProperty("name", name);
            fn.addProperty("arguments", "{\"command\":\"echo hi\"}");
            call.add("function", fn);
            calls.add(call);
        }
        assistant.add("tool_calls", calls);
        history.add(assistant);
        for (String output : new String[]{"first", "second"}) {
            JsonObject tool = new JsonObject();
            tool.addProperty("role", "tool");
            tool.addProperty("tool_call_id", "");
            JsonObject result = new JsonObject();
            result.addProperty("exitCode", 0);
            result.addProperty("output", output);
            tool.addProperty("content", result.toString());
            history.add(tool);
        }

        AgentLoop loop = new AgentLoop(llm, new ToolRegistry());
        loop.run(null, history,
                new Tool.ToolContext(new Identity("u1", "admin"), null),
                new AgentLoop.Sink() {
                    @Override public void onText(String delta) {}
                    @Override public void onToolCall(String name, JsonObject result) {}
                });

        JsonArray sent = requests.get(0).getAsJsonArray("messages");
        int assistantIndex = -1;
        for (int i = 0; i < sent.size(); i++) {
            if (sent.get(i).getAsJsonObject().has("tool_calls")) {
                assistantIndex = i;
                break;
            }
        }
        assertTrue(assistantIndex >= 0, "the assistant tool_calls message must be sent");
        String first = sent.get(assistantIndex + 1).getAsJsonObject().get("content").getAsString();
        String second = sent.get(assistantIndex + 2).getAsJsonObject().get("content").getAsString();
        assertTrue(first.contains("first"), first);
        assertTrue(second.contains("second"), second);
        assertFalse(first.contains("tool result missing"), first);
        assertFalse(second.contains("tool result missing"), second);
    }

    @Test
    void blankStreamedToolCallIdIsReplacedWithAGeneratedOne() throws Exception {
        // 网关把 id 流成空串时，LlmService 必须自己生成一个：空 id 落库后，
        // 下一轮历史里的 tool 消息对不上调用（见上面那条按位置配对的兜底）。
        List<JsonObject> requests = new ArrayList<>();
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) -> {
            requests.add(body);
            if (requests.size() == 1) {
                sink.accept("""
                        {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"",
                        "function":{"name":"shell_exec",
                        "arguments":"{\\"command\\":\\"echo hi\\"}"}}]}}]}
                        """);
            } else {
                sink.accept("""
                        {"choices":[{"delta":{"content":"好了"}}]}
                        """);
            }
        };
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, null);

        JsonArray history = new JsonArray();
        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.addProperty("content", "跑个命令");
        history.add(user);

        AgentLoop loop = new AgentLoop(llm, new ToolRegistry());
        loop.run(null, history,
                new Tool.ToolContext(new Identity("u1", "admin"), null),
                new AgentLoop.Sink() {
                    @Override public void onText(String delta) {}
                    @Override public void onToolCall(String name, JsonObject result) {}
                });

        assertEquals(2, requests.size(), "the tool round must be followed by a second request");
        JsonArray sent = requests.get(1).getAsJsonArray("messages");
        String callId = null;
        String toolId = null;
        for (int i = 0; i < sent.size(); i++) {
            JsonObject message = sent.get(i).getAsJsonObject();
            if (message.has("tool_calls")) {
                callId = message.getAsJsonArray("tool_calls").get(0).getAsJsonObject()
                        .get("id").getAsString();
            } else if ("tool".equals(message.has("role")
                    ? message.get("role").getAsString() : null)) {
                toolId = message.get("tool_call_id").getAsString();
            }
        }
        assertNotNull(callId);
        assertFalse(callId.isBlank(), "an empty streamed id must be replaced");
        assertEquals(callId, toolId, "the tool message must carry the same id");
    }

    @Test
    void toolExceptionStillWritesAToolMessageForTheNextRound() throws Exception {
        // 工具抛异常也要把错误作为 tool 结果回给模型，不能留下半截轮次。
        List<JsonObject> requests = new ArrayList<>();
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) -> {
            requests.add(body);
            if (requests.size() == 1) {
                sink.accept("""
                        {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_boom",
                        "function":{"name":"boom","arguments":"{}"}}]}}]}
                        """);
            } else {
                sink.accept("""
                        {"choices":[{"delta":{"content":"工具失败了"}}]}
                        """);
            }
        };
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, null);
        Tool boom = new Tool() {
            @Override public String name() { return "boom"; }
            @Override public String description() { return "always fails"; }
            @Override public JsonObject parametersSchema() { return Tool.objectSchema(); }
            @Override public boolean costsMoney() { return false; }
            @Override public JsonObject execute(ToolContext ctx, JsonObject args) {
                throw new IllegalStateException("模拟工具崩溃");
            }
        };
        ToolRegistry tools = new ToolRegistry();
        tools.register(boom);
        AgentLoop loop = new AgentLoop(llm, tools);

        String answer = loop.run(null, new JsonArray(),
                new Tool.ToolContext(new Identity("u1", "admin"), null),
                new AgentLoop.Sink() {
                    @Override public void onText(String delta) {}
                    @Override public void onToolCall(String name, JsonObject result) {}
                });

        assertEquals("工具失败了", answer);
        String secondRound = requests.get(1).toString();
        assertTrue(secondRound.contains("\"role\":\"tool\""), secondRound);
        assertTrue(secondRound.contains("call_boom"), secondRound);
        assertTrue(secondRound.contains("tool_failed"), secondRound);
    }

    @Test
    void userReferencesAttachImageWhenModelHasVision() throws Exception {
        var catalog = visionCatalog(true);
        List<JsonObject> requests = new ArrayList<>();
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) -> {
            requests.add(body);
            sink.accept("""
                    {"choices":[{"delta":{"content":"我看到了"}}]}
                    """);
        };
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, "vision-model");
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(), db, null, null, catalog,
                (assetId, thumb) -> new AgentLoop.ImagePart("x".getBytes(), "image/png"));

        JsonArray history = new JsonArray();
        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.addProperty("content", "看看这张图");
        JsonArray attachments = new JsonArray();
        JsonObject attachment = new JsonObject();
        attachment.addProperty("assetId", "a1");
        attachment.addProperty("name", "cat.png");
        attachment.addProperty("mime", "image/png");
        attachment.addProperty("kind", "image");
        attachments.add(attachment);
        user.add("attachments", attachments);
        history.add(user);

        loop.run(null, history,
                new Tool.ToolContext(new Identity("u1", "admin"), null),
                new AgentLoop.Sink() {
                    @Override public void onText(String delta) {}
                    @Override public void onToolCall(String name, JsonObject result) {}
                }, null, null, "vision-model");

        String firstRequest = requests.get(0).toString();
        assertTrue(firstRequest.contains("\"type\":\"image_url\""), firstRequest);
        assertTrue(firstRequest.contains("data:image/png;base64,eA=="), firstRequest);
        assertFalse(firstRequest.contains("\"attachments\""),
                "attachments 是内部字段，不能原样发给供应商");
    }

    @Test
    void userReferencesWithoutVisionAreExplainedInsteadOfAttached() throws Exception {
        var catalog = visionCatalog(false);
        List<JsonObject> requests = new ArrayList<>();
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) -> {
            requests.add(body);
            sink.accept("""
                    {"choices":[{"delta":{"content":"看不到图片"}}]}
                    """);
        };
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, "text-model");
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(), db, null, null, catalog,
                (assetId, thumb) -> new AgentLoop.ImagePart("x".getBytes(), "image/png"));

        JsonArray history = new JsonArray();
        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.addProperty("content", "看看这张图");
        JsonArray attachments = new JsonArray();
        JsonObject attachment = new JsonObject();
        attachment.addProperty("assetId", "a1");
        attachment.addProperty("kind", "image");
        attachments.add(attachment);
        user.add("attachments", attachments);
        history.add(user);

        loop.run(null, history,
                new Tool.ToolContext(new Identity("u1", "admin"), null),
                new AgentLoop.Sink() {
                    @Override public void onText(String delta) {}
                    @Override public void onToolCall(String name, JsonObject result) {}
                }, null, null, "text-model");

        String firstRequest = requests.get(0).toString();
        assertFalse(firstRequest.contains("\"image_url\""), firstRequest);
        assertTrue(firstRequest.contains("没有声明图片输入能力"), firstRequest);
    }

    @Test
    void systemPromptFollowsDeclaredVisionCapability() throws Exception {
        String visionPrompt = systemPromptFor("vision-model", true);
        assertTrue(visionPrompt.contains("你可以看图/视频首帧"), visionPrompt);
        assertFalse(visionPrompt.contains("当前模型没有声明图片输入能力"), visionPrompt);

        String textPrompt = systemPromptFor("text-model", false);
        assertTrue(textPrompt.contains("当前模型没有声明图片输入能力"), textPrompt);
        assertFalse(textPrompt.contains("你可以看图/视频首帧"), textPrompt);
    }

    @Test
    void assetViewWithoutImageReaderExplainsTheReaderInsteadOfBlamingTheModel() throws Exception {
        var catalog = visionCatalog(true);
        List<JsonObject> requests = new ArrayList<>();
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) -> {
            requests.add(body);
            if (requests.size() == 1) {
                sink.accept("""
                        {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1",
                        "function":{"name":"look","arguments":"{}"}}]}}]}
                        """);
            } else {
                sink.accept("""
                        {"choices":[{"delta":{"content":"只能读元数据"}}]}
                        """);
            }
        };
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, null);

        Tool look = new Tool() {
            @Override public String name() { return "look"; }
            @Override public String description() { return "look"; }
            @Override public JsonObject parametersSchema() { return Tool.objectSchema(); }
            @Override public boolean costsMoney() { return false; }
            @Override public JsonObject execute(ToolContext ctx, JsonObject args) {
                JsonObject out = new JsonObject();
                out.addProperty("attachAssetId", "a1");
                return out;
            }
        };
        ToolRegistry tools = new ToolRegistry();
        tools.register(look);
        // vision=true but the panel did not hand over an ImageReader.
        AgentLoop loop = new AgentLoop(llm, tools, db, null, null, catalog, null);

        List<JsonObject> results = new ArrayList<>();
        loop.run("deepseek", new JsonArray(),
                new Tool.ToolContext(new Identity("u1", "admin"), null),
                new AgentLoop.Sink() {
                    @Override public void onText(String delta) {}
                    @Override public void onToolCall(String name, JsonObject result) {
                        results.add(result);
                    }
                }, null, null, "vision-model");

        assertEquals(false, results.get(0).get("visionAttached").getAsBoolean());
        String note = results.get(0).get("note").getAsString();
        assertTrue(note.contains("面板没有提供图片读取器"), note);
        assertFalse(note.contains("没有声明图片输入能力"), note);
    }

    private String systemPromptFor(String model, boolean vision) throws Exception {
        var catalog = visionCatalog(vision);
        List<JsonObject> requests = new ArrayList<>();
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) -> {
            requests.add(body);
            sink.accept("""
                    {"choices":[{"delta":{"content":"ok"}}]}
                    """);
        };
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, null);
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(), db, null, null, catalog,
                (assetId, thumb) -> new AgentLoop.ImagePart("x".getBytes(), "image/png"));
        loop.run("deepseek", new JsonArray(),
                new Tool.ToolContext(new Identity("u1", "admin"), null),
                new AgentLoop.Sink() {
                    @Override public void onText(String delta) {}
                    @Override public void onToolCall(String name, JsonObject result) {}
                }, null, null, model);
        return requests.get(0).getAsJsonArray("messages").get(0)
                .getAsJsonObject().get("content").getAsString();
    }

    private static org.hdsl.studio.llm.PanelCatalog visionCatalog(boolean vision) throws Exception {
        return org.hdsl.studio.llm.PanelCatalog.fromHandoff("""
                {"accounts":[{"id":"test","vendor":"test","label":"T",
                  "baseUrl":"https://example.invalid","model":"%s",
                  "apiKey":"sk-test","models":[
                    {"id":"vision-model","capabilities":{"vision":%s,"source":"catalog"}},
                    {"id":"text-model","capabilities":{"vision":%s,"source":"catalog"}}
                  ]}]}
                """.formatted(vision ? "vision-model" : "text-model", vision, vision));
    }
}
