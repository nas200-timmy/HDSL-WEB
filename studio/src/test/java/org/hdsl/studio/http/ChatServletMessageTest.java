package org.hdsl.studio.http;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.hdsl.studio.Identity;
import org.hdsl.studio.agent.AgentLoop;
import org.hdsl.studio.agent.Tool;
import org.hdsl.studio.agent.ToolRegistry;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.crypto.KeyVault;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.llm.LlmService;
import org.hdsl.studio.db.SettingsStore;
import org.hdsl.studio.job.JobEngine;
import org.hdsl.studio.job.JobEvents;
import org.hdsl.studio.job.JobState;
import org.hdsl.studio.provider.ProviderRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 会话读回：jobId 对账出产物，直出消息按设置过滤。 */
class ChatServletMessageTest {

    @TempDir
    Path dir;

    Db db;
    JobEngine engine;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        engine = new JobEngine(db, new ProviderRegistry(), new ArtifactStore(dir),
                new JobEvents(), 1, 0, 10_000,
                new org.hdsl.studio.moderation.ModerationService(dir));
        engine.reconcile();
    }

    @AfterEach
    void tearDown() throws Exception {
        engine.stop();
        db.close();
    }

    private JsonObject params() {
        JsonObject p = new JsonObject();
        p.addProperty("prompt", "一只在雪地里跑的柴犬");
        p.addProperty("size", "1024x1024");
        p.addProperty("n", 1);
        p.addProperty("seed", 42);
        return p;
    }

    private JobEngine.JobView awaitDone(String id) throws Exception {
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline) {
            JobEngine.JobView job = engine.get(id);
            if (job.state() == JobState.DONE) return job;
            if (job.state().terminal()) fail("job ended as " + job.state() + ": " + job.errorMessage());
            Thread.sleep(100);
        }
        fail("timeout waiting for DONE");
        return null;
    }

    private void insertConversation(String id) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO conversation(id, project_id, title, created_at, updated_at)"
                        + " VALUES(?,NULL,'测试',?,?)")) {
            ps.setString(1, id);
            ps.setLong(2, System.currentTimeMillis());
            ps.setLong(3, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    private String insertMessage(String conversationId, String role, String content,
            String toolCalls) throws Exception {
        return insertMessage(conversationId, role, content, toolCalls, null);
    }

    private String insertMessage(String conversationId, String role, String content,
            String toolCalls, String attachmentsJson) throws Exception {
        String id = java.util.UUID.randomUUID().toString();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO message(id, conversation_id, role, content, reasoning,"
                        + " tool_calls_json, attachments_json, created_at)"
                        + " VALUES(?,?,?,?,NULL,?,?,?)")) {
            ps.setString(1, id);
            ps.setString(2, conversationId);
            ps.setString(3, role);
            ps.setString(4, content);
            ps.setString(5, toolCalls);
            ps.setString(6, attachmentsJson);
            ps.setLong(7, System.currentTimeMillis());
            ps.executeUpdate();
        }
        return id;
    }

    private int messageCount(String conversationId) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT COUNT(*) FROM message WHERE conversation_id = ?")) {
            ps.setString(1, conversationId);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getInt(1);
            }
        }
    }

    @Test
    void conversationReadBackAttachesDoneJobAssets() throws Exception {
        JobEngine.JobView job = engine.submit(null, "u1", "user", "T2I", "placeholder",
                "placeholder-1", params(), List.of(), "req-readback-1");
        awaitDone(job.id());

        insertConversation("c1");
        insertMessage("c1", "user", "画一只柴犬", "{\"direct\":false}");
        insertMessage("c1", "assistant", "生成完成",
                "{\"direct\":false,\"jobId\":\"" + job.id() + "\"}");

        ChatServlet servlet = new ChatServlet(db, null);
        JsonObject session = getJson(servlet, "/conversations/c1");
        JsonArray messages = session.getAsJsonArray("messages");
        assertEquals(2, messages.size());
        JsonObject assistant = messages.get(1).getAsJsonObject();
        assertEquals(job.id(), assistant.get("jobId").getAsString());
        assertEquals("DONE", assistant.get("jobState").getAsString());
        JsonArray assets = assistant.getAsJsonArray("assets");
        assertNotNull(assets, "DONE job must expose its assets on reload");
        assertEquals(1, assets.size());
        assertEquals("image", assets.get(0).getAsJsonObject().get("kind").getAsString());
    }

    @Test
    void conversationReadBackGroupsAssetsByJob() throws Exception {
        JobEngine.JobView first = engine.submit(null, "u1", "user", "T2I", "placeholder",
                "placeholder-1", params(), List.of(), "req-group-1");
        awaitDone(first.id());
        JobEngine.JobView second = engine.submit(null, "u1", "user", "T2I", "placeholder",
                "placeholder-1", params(), List.of(), "req-group-2");
        awaitDone(second.id());

        insertConversation("c-group");
        insertMessage("c-group", "assistant", "两次生成",
                "{\"direct\":false,\"tools\":[{\"jobId\":\"" + first.id()
                        + "\"},{\"jobId\":\"" + second.id() + "\"}]}");

        JsonObject session = getJson(new ChatServlet(db, null), "/conversations/c-group");
        JsonObject assistant = session.getAsJsonArray("messages").get(0).getAsJsonObject();
        JsonArray jobIds = assistant.getAsJsonArray("jobIds");
        assertEquals(2, jobIds.size());
        JsonObject jobAssets = assistant.getAsJsonObject("jobAssets");
        assertNotNull(jobAssets, "按 job 分组的产物必须回读");
        assertEquals(1, jobAssets.getAsJsonArray(first.id()).size());
        assertEquals(1, jobAssets.getAsJsonArray(second.id()).size());
        // 旧字段仍只保留第一个任务的产物，兼容旧前端。
        assertEquals(1, assistant.getAsJsonArray("assets").size());
    }

    @Test
    void conversationReadBackExposesEveryJobIdForPolling() throws Exception {
        // 批量/分镜一条消息里可能有多个 job；前端 DONE 后按 jobId 认领消息，
        // 服务端只回第一个 jobId 会让第二个起的产物丢失。
        insertConversation("c-jobids");
        insertMessage("c-jobids", "assistant", "已提交任务",
                "{\"direct\":false,\"tools\":[{\"name\":\"storyboard_generate\","
                        + "\"result\":{\"jobIds\":[\"job-a\",\"job-b\"]}}]}");

        JsonObject session = getJson(new ChatServlet(db, null), "/conversations/c-jobids");
        JsonObject assistant = session.getAsJsonArray("messages").get(0).getAsJsonObject();
        JsonArray jobIds = assistant.getAsJsonArray("jobIds");
        assertNotNull(jobIds, "刷新后仍要能拿到全部任务 id");
        assertEquals(2, jobIds.size());
        assertEquals("job-a", jobIds.get(0).getAsString());
        assertEquals("job-b", jobIds.get(1).getAsString());
    }

    @Test
    void conversationMediaUpdateEndpointWritesSessionFields() throws Exception {
        insertConversation("c-media");
        ChatServlet servlet = new ChatServlet(db, null);

        JsonObject updated = postJson(servlet, "/conversations/c-media/media",
                "{\"provider\":\"placeholder\",\"model\":\"placeholder-video\"}");
        assertEquals("placeholder", updated.get("mediaProvider").getAsString());
        assertEquals("placeholder-video", updated.get("mediaModel").getAsString());
        assertEquals("video", updated.get("mediaKind").getAsString());

        // GET 会话详情回读同一组字段（输入条据此恢复）
        JsonObject session = getJson(servlet, "/conversations/c-media");
        assertEquals("placeholder", session.get("mediaProvider").getAsString());
        assertEquals("placeholder-video", session.get("mediaModel").getAsString());
        assertEquals("video", session.get("mediaKind").getAsString());
    }

    @Test
    void failedJobReadBackCarriesError() throws Exception {
        insertConversation("c2");
        // 不存在的 job：reconcile 至少不能把消息弄坏。
        insertMessage("c2", "assistant", "生成中",
                "{\"direct\":false,\"jobId\":\"missing-job\"}");
        JsonObject session = getJson(new ChatServlet(db, null), "/conversations/c2");
        JsonObject assistant = session.getAsJsonArray("messages").get(0).getAsJsonObject();
        assertFalse(assistant.has("jobState"));
        assertFalse(assistant.has("assets"));
    }

    @Test
    void directMessagesEnterHistoryOnlyWhenSettingIsOn() throws Exception {
        insertConversation("c3");
        insertMessage("c3", "user", "直出提示词", "{\"direct\":true}");
        insertMessage("c3", "assistant", "直出结果", "{\"direct\":true}");
        insertMessage("c3", "user", "agent 提示词", null);
        insertMessage("c3", "assistant", "agent 回复", null);
        ChatServlet servlet = new ChatServlet(db, null);

        assertEquals(2, history(servlet, "c3").size(),
                "直出默认不进上下文");
        new SettingsStore(db).put(ChatServlet.DIRECT_IN_CONTEXT, "1");
        assertEquals(4, history(servlet, "c3").size(),
                "打开设置后直出也进上下文");
    }


    @Test
    void pendingToolResultEmitsApprovalSseEvent() throws Exception {
        JsonObject result = new JsonObject();
        result.addProperty("jobId", "job-approve-1");
        result.addProperty("state", "AWAITING_APPROVAL");
        result.addProperty("prompt", "一只柴犬");
        result.addProperty("model", "placeholder-1");
        result.addProperty("costCents", 12);
        List<JsonObject> approvals = approvalEvents(runApprovalEvents(result));
        assertEquals(1, approvals.size());
        JsonObject approval = approvals.get(0);
        assertEquals("job-approve-1", approval.get("jobId").getAsString());
        assertEquals("一只柴犬", approval.get("prompt").getAsString());
        assertEquals(12, approval.get("costEstimate").getAsLong());
        assertEquals(1, approval.get("index").getAsInt());
        assertEquals(1, approval.get("total").getAsInt());
    }

    @Test
    void storyboardScenesEmitOneApprovalPerPendingScene() throws Exception {
        JsonObject result = new JsonObject();
        JsonArray scenes = new JsonArray();
        scenes.add(scene("job-scene-1", 1, "AWAITING_APPROVAL", "第一镜", 10));
        scenes.add(scene("job-scene-2", 2, "AWAITING_APPROVAL", "第二镜", 20));
        scenes.add(scene("job-scene-3", 3, "DONE", "第三镜", 30));
        result.add("scenes", scenes);

        List<JsonObject> approvals = approvalEvents(runApprovalEvents(result));
        assertEquals(2, approvals.size(), "DONE 的镜头不应出审批卡");
        assertEquals("job-scene-1", approvals.get(0).get("jobId").getAsString());
        assertEquals(1, approvals.get(0).get("index").getAsInt());
        assertEquals(2, approvals.get(0).get("total").getAsInt());
        assertEquals(1, approvals.get(0).get("shot").getAsInt());
        assertEquals("第一镜", approvals.get(0).get("prompt").getAsString());
        assertEquals("job-scene-2", approvals.get(1).get("jobId").getAsString());
        assertEquals(2, approvals.get(1).get("index").getAsInt());
        assertEquals(2, approvals.get(1).get("shot").getAsInt());
        assertEquals(20, approvals.get(1).get("costEstimate").getAsLong());
    }

    @Test
    void jobIdsOnlyResultsLookUpJobStateAndDedupe() throws Exception {
        JobEngine.JobView a = engine.submit(null, "u1", "agent", "T2I", "placeholder",
                "placeholder-1", params(), List.of(), "batch-approval-a");
        JobEngine.JobView b = engine.submit(null, "u1", "agent", "T2I", "placeholder",
                "placeholder-1", params(), List.of(), "batch-approval-b");
        assertEquals(JobState.AWAITING_APPROVAL, engine.get(a.id()).state());
        assertEquals(JobState.AWAITING_APPROVAL, engine.get(b.id()).state());

        JsonObject result = new JsonObject();
        JsonArray ids = new JsonArray();
        ids.add(a.id());
        ids.add(b.id());
        ids.add(a.id());
        result.add("jobIds", ids);

        List<JsonObject> approvals = approvalEvents(runApprovalEvents(result));
        assertEquals(2, approvals.size(), "同一 jobId 只发一次");
        assertEquals(2, approvals.get(0).get("total").getAsInt());
        assertEquals("一只在雪地里跑的柴犬", approvals.get(0).get("prompt").getAsString());
        assertEquals("placeholder-1", approvals.get(0).get("model").getAsString());
        assertEquals(a.id(), approvals.get(0).get("jobId").getAsString());
        assertEquals(b.id(), approvals.get(1).get("jobId").getAsString());
    }

    @Test
    void staleAwaitingStateIsIgnoredWhenDatabaseMovedOn() throws Exception {
        JobEngine.JobView job = engine.submit(null, "u1", "agent", "T2I", "placeholder",
                "placeholder-1", params(), List.of(), "stale-approval-a");
        assertEquals(JobState.AWAITING_APPROVAL, engine.get(job.id()).state());
        engine.approve(job.id(), "u1");

        JsonObject result = new JsonObject();
        result.addProperty("jobId", job.id());
        result.addProperty("state", "AWAITING_APPROVAL");
        result.addProperty("prompt", "旧快照");
        assertTrue(approvalEvents(runApprovalEvents(result)).isEmpty(),
                "数据库里已不是 AWAITING_APPROVAL 时不应再出卡");
    }

    @Test
    void entriesOnlyEmitForAwaitingAndIgnoreRunningAndDone() throws Exception {
        JsonObject result = new JsonObject();
        JsonArray entries = new JsonArray();
        entries.add(scene("job-entry-1", 1, "RUNNING", "跑着", 1));
        entries.add(scene("job-entry-2", 2, "AWAITING_APPROVAL", "等着", 2));
        entries.add(scene("job-entry-3", 3, "DONE", "好了", 3));
        result.add("entries", entries);

        List<JsonObject> approvals = approvalEvents(runApprovalEvents(result));
        assertEquals(1, approvals.size());
        assertEquals("job-entry-2", approvals.get(0).get("jobId").getAsString());
        assertEquals(1, approvals.get(0).get("index").getAsInt());
        assertEquals(1, approvals.get(0).get("total").getAsInt());
    }

    @Test
    void reloadedConversationCarriesPendingApprovals() throws Exception {
        JobEngine.JobView a = engine.submit(null, "u1", "agent", "T2I", "placeholder",
                "placeholder-1", params(), List.of(), "reload-approval-a");
        JobEngine.JobView b = engine.submit(null, "u1", "agent", "T2I", "placeholder",
                "placeholder-1", params(), List.of(), "reload-approval-b");
        assertEquals(JobState.AWAITING_APPROVAL, engine.get(a.id()).state());
        assertEquals(JobState.AWAITING_APPROVAL, engine.get(b.id()).state());

        insertConversation("c-reload-approvals");
        insertMessage("c-reload-approvals", "user", "画两张", null);
        JsonObject marker = new JsonObject();
        marker.addProperty("direct", false);
        JsonArray tools = new JsonArray();
        JsonObject tool = new JsonObject();
        tool.addProperty("name", "image_generate");
        JsonObject result = new JsonObject();
        JsonArray jobIds = new JsonArray();
        jobIds.add(a.id());
        jobIds.add(b.id());
        result.add("jobIds", jobIds);
        tool.add("result", result);
        tools.add(tool);
        marker.add("tools", tools);
        insertMessage("c-reload-approvals", "assistant", "已提交审批", marker.toString());

        ChatServlet servlet = new ChatServlet(db, null);
        JsonObject session = getJson(servlet, "/conversations/c-reload-approvals");
        JsonObject assistant = session.getAsJsonArray("messages").get(1).getAsJsonObject();
        JsonArray pending = assistant.getAsJsonArray("pendingApprovals");
        assertNotNull(pending, "回读会话时必须带回待审批任务，审批卡才能重建");
        assertEquals(2, pending.size());
        assertEquals(a.id(), pending.get(0).getAsJsonObject().get("jobId").getAsString());
        assertEquals("一只在雪地里跑的柴犬",
                pending.get(0).getAsJsonObject().get("prompt").getAsString());
        assertEquals("placeholder-1",
                pending.get(0).getAsJsonObject().get("model").getAsString());
        assertEquals(2, pending.get(0).getAsJsonObject().get("total").getAsInt());
        assertEquals(1, pending.get(0).getAsJsonObject().get("index").getAsInt());

        // 批准一个后重读：只剩另一个，已批准的不再出卡。
        engine.approve(a.id(), "u1");
        JsonObject after = getJson(servlet, "/conversations/c-reload-approvals");
        JsonArray remaining = after.getAsJsonArray("messages").get(1).getAsJsonObject()
                .getAsJsonArray("pendingApprovals");
        assertEquals(1, remaining.size());
        assertEquals(b.id(), remaining.get(0).getAsJsonObject().get("jobId").getAsString());
    }

    private static JsonObject scene(String jobId, int shot, String state, String prompt, long cents) {
        JsonObject scene = new JsonObject();
        scene.addProperty("jobId", jobId);
        scene.addProperty("shot", shot);
        scene.addProperty("state", state);
        scene.addProperty("prompt", prompt);
        scene.addProperty("model", "placeholder-1");
        scene.addProperty("costCents", cents);
        return scene;
    }

    private String runApprovalEvents(JsonObject result) throws Exception {
        StringWriter out = new StringWriter();
        var method = ChatServlet.class.getDeclaredMethod(
                "sendApprovalEvents", PrintWriter.class, JsonObject.class);
        method.setAccessible(true);
        method.invoke(new ChatServlet(db, null), new PrintWriter(out), result);
        return out.toString();
    }

    private static List<JsonObject> approvalEvents(String sse) {
        List<JsonObject> out = new ArrayList<>();
        for (String block : sse.split("\n\n")) {
            if (!block.contains("event: approval")) continue;
            String data = null;
            for (String line : block.split("\n")) {
                if (line.startsWith("data:")) data = line.substring(5).trim();
            }
            if (data != null) out.add(JsonParser.parseString(data).getAsJsonObject());
        }
        return out;
    }

    private JsonArray history(ChatServlet servlet, String conversationId) throws Exception {
        var method = ChatServlet.class.getDeclaredMethod("loadHistory", String.class);
        method.setAccessible(true);
        return (JsonArray) method.invoke(servlet, conversationId);
    }

    private JsonObject postJson(ChatServlet servlet, String path, String body)
            throws Exception {
        StringWriter text = new StringWriter();
        PrintWriter writer = new PrintWriter(text);
        AtomicInteger status = new AtomicInteger(200);
        HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{HttpServletRequest.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getPathInfo" -> path;
                    case "getReader" -> new java.io.BufferedReader(
                            new java.io.StringReader(body));
                    case "getAttribute" -> null;
                    case "toString" -> "request";
                    default -> defaultValue(method.getReturnType());
                });
        HttpServletResponse res = (HttpServletResponse) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{HttpServletResponse.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getWriter" -> writer;
                    case "setStatus" -> {
                        status.set((Integer) args[0]);
                        yield null;
                    }
                    case "sendError" -> {
                        status.set((Integer) args[0]);
                        yield null;
                    }
                    case "toString" -> "response";
                    default -> defaultValue(method.getReturnType());
                });
        servlet.doPost(req, res);
        assertEquals(200, status.get(), "POST " + path + " failed: " + text);
        return JsonParser.parseString(text.toString()).getAsJsonObject();
    }

    private JsonArray getArray(ChatServlet servlet, String path) throws Exception {
        StringWriter text = new StringWriter();
        PrintWriter writer = new PrintWriter(text);
        AtomicInteger status = new AtomicInteger(200);
        HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{HttpServletRequest.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getPathInfo" -> path;
                    case "getAttribute" -> null;
                    case "toString" -> "request";
                    default -> defaultValue(method.getReturnType());
                });
        HttpServletResponse res = (HttpServletResponse) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{HttpServletResponse.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getWriter" -> writer;
                    case "setStatus" -> {
                        status.set((Integer) args[0]);
                        yield null;
                    }
                    case "sendError" -> {
                        status.set((Integer) args[0]);
                        yield null;
                    }
                    case "toString" -> "response";
                    default -> defaultValue(method.getReturnType());
                });
        servlet.doGet(req, res);
        assertEquals(200, status.get(), "GET " + path + " failed: " + text);
        return JsonParser.parseString(text.toString()).getAsJsonArray();
    }

    private JsonObject getJson(ChatServlet servlet, String path) throws Exception {
        StringWriter text = new StringWriter();
        PrintWriter writer = new PrintWriter(text);
        AtomicInteger status = new AtomicInteger(200);
        HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{HttpServletRequest.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getPathInfo" -> path;
                    case "getAttribute" -> null;
                    case "toString" -> "request";
                    default -> defaultValue(method.getReturnType());
                });
        HttpServletResponse res = (HttpServletResponse) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{HttpServletResponse.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getWriter" -> writer;
                    case "setStatus" -> {
                        status.set((Integer) args[0]);
                        yield null;
                    }
                    case "sendError" -> {
                        status.set((Integer) args[0]);
                        yield null;
                    }
                    case "toString" -> "response";
                    default -> defaultValue(method.getReturnType());
                });
        servlet.doGet(req, res);
        assertEquals(200, status.get(), "GET " + path + " failed: " + text);
        return JsonParser.parseString(text.toString()).getAsJsonObject();
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == double.class) return 0d;
        if (type == float.class) return 0f;
        if (type == short.class) return (short) 0;
        if (type == byte.class) return (byte) 0;
        if (type == char.class) return (char) 0;
        return null;
    }

    @Test
    void conversationWebSearchTogglePersists() throws Exception {
        insertConversation("c-websearch");
        ChatServlet servlet = new ChatServlet(db, null);

        JsonObject on = postJson(servlet, "/conversations/c-websearch/search",
                "{\"enabled\":true}");
        assertTrue(on.get("webSearch").getAsBoolean());
        assertEquals(true, getJson(servlet, "/conversations/c-websearch")
                .get("webSearch").getAsBoolean());

        postJson(servlet, "/conversations/c-websearch/search", "{\"enabled\":false}");
        assertFalse(getJson(servlet, "/conversations/c-websearch")
                .get("webSearch").getAsBoolean());
        assertFalse(getArray(servlet, "/conversations")
                .get(0).getAsJsonObject().get("webSearch").getAsBoolean(),
                "会话列表也要带上 webSearch，切会话时输入条不必等详情");
    }

    @Test
    void renameEndpointUpdatesTitle() throws Exception {
        insertConversation("c-rename");
        ChatServlet servlet = new ChatServlet(db, null);

        JsonObject renamed = postJson(servlet, "/conversations/c-rename/rename",
                "{\"title\":\"新标题\"}");
        assertEquals("新标题", renamed.get("title").getAsString());

        JsonObject session = getJson(servlet, "/conversations/c-rename");
        assertEquals("新标题", session.get("title").getAsString());
    }

    @Test
    void truncateDeletesMessagesAndTouchesUpdatedAt() throws Exception {
        insertConversation("c-truncate");
        insertMessage("c-truncate", "user", "第一轮提问", null);
        insertMessage("c-truncate", "assistant", "第一轮回答", null);
        insertMessage("c-truncate", "user", "第二轮提问", null);
        insertMessage("c-truncate", "assistant", "第二轮回答", null);
        long old = System.currentTimeMillis() - 60_000;
        try (PreparedStatement ps = db.conn().prepareStatement(
                "UPDATE conversation SET updated_at = ? WHERE id = 'c-truncate'")) {
            ps.setLong(1, old);
            ps.executeUpdate();
        }

        ChatServlet servlet = new ChatServlet(db, null);
        JsonObject result = postJson(servlet, "/conversations/c-truncate/truncate",
                "{\"keepMessages\":2}");
        assertEquals(2, result.get("deleted").getAsInt());
        assertEquals(2, result.get("remaining").getAsInt());
        long updatedAt = result.get("updatedAt").getAsLong();
        assertTrue(updatedAt > old, "截断后必须更新会话 updated_at");
        assertEquals(2, messageCount("c-truncate"));

        JsonObject session = getJson(servlet, "/conversations/c-truncate");
        assertEquals(updatedAt, session.get("updatedAt").getAsLong());
        assertEquals(2, session.getAsJsonArray("messages").size());
    }

    @Test
    void truncateByMessageIdDropsThatMessageAndAfter() throws Exception {
        insertConversation("c-truncate-id");
        insertMessage("c-truncate-id", "user", "第一轮提问", null);
        String target = insertMessage("c-truncate-id", "assistant", "第一轮回答", null);
        insertMessage("c-truncate-id", "user", "第二轮提问", null);

        JsonObject result = postJson(new ChatServlet(db, null),
                "/conversations/c-truncate-id/truncate",
                "{\"messageId\":\"" + target + "\"}");
        assertEquals(2, result.get("deleted").getAsInt());
        assertEquals(1, messageCount("c-truncate-id"));
    }

    @Test
    void forkCopiesMessagesUpToTargetAndRenamesTitle() throws Exception {
        insertConversation("c-fork");
        insertMessage("c-fork", "user", "第一轮提问", null);
        String target = insertMessage("c-fork", "assistant", "第一轮回答", null,
                "[{\"assetId\":\"a1\",\"name\":\"cat.png\"}]");
        insertMessage("c-fork", "user", "第二轮提问", null);

        ChatServlet servlet = new ChatServlet(db, null);
        JsonObject forked = postJson(servlet, "/conversations/c-fork/fork",
                "{\"messageId\":\"" + target + "\"}");
        String newId = forked.get("id").getAsString();
        assertEquals("测试 · 分叉", forked.get("title").getAsString());
        assertEquals(2, forked.get("copiedMessages").getAsInt());
        assertEquals(2, messageCount(newId));
        assertEquals(3, messageCount("c-fork"), "原会话不能被分叉改坏");

        JsonObject copied = getJson(servlet, "/conversations/" + newId);
        JsonArray messages = copied.getAsJsonArray("messages");
        assertEquals(2, messages.size());
        assertEquals("第一轮回答", messages.get(1).getAsJsonObject().get("content").getAsString());
        JsonArray attachments = messages.get(1).getAsJsonObject().getAsJsonArray("attachments");
        assertNotNull(attachments, "分叉必须复制 v9 的 attachments_json");
        assertEquals("a1", attachments.get(0).getAsJsonObject().get("assetId").getAsString());
    }

    @Test
    void userMessageAttachmentsArePersistedAndReadBack() throws Exception {
        insertConversation("c-attach");
        insertAsset("a1", "image/png", "image");

        ChatServlet servlet = new ChatServlet(db, null);
        postJson(servlet, "/conversations/c-attach/messages", """
                {"role":"user","content":"看看这张图","attachments":[
                  {"assetId":"a1","name":"cat.png","mime":"image/png","kind":"image","size":123}
                ]}""");

        JsonObject session = getJson(servlet, "/conversations/c-attach");
        JsonObject message = session.getAsJsonArray("messages").get(0).getAsJsonObject();
        JsonArray attachments = message.getAsJsonArray("attachments");
        assertNotNull(attachments, "附件必须跟着消息落库并在回读时返回");
        assertEquals(1, attachments.size());
        assertEquals("a1", attachments.get(0).getAsJsonObject().get("assetId").getAsString());
        assertEquals("cat.png", attachments.get(0).getAsJsonObject().get("name").getAsString());
    }

    @Test
    void chatWithReferencesPersistsAttachmentAndSendsImageToVisionModel() throws Exception {
        insertAsset("a1", "image/png", "image");

        List<JsonObject> requests = new ArrayList<>();
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) -> {
            requests.add(body);
            sink.accept("""
                    {"choices":[{"delta":{"content":"我看到了"}}]}
                    """);
        };
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, "vision-model");
        var catalog = org.hdsl.studio.llm.PanelCatalog.fromHandoff("""
                {"accounts":[{"id":"test","vendor":"test","label":"T",
                  "baseUrl":"https://example.invalid","model":"vision-model",
                  "apiKey":"sk-test","models":[
                    {"id":"vision-model","capabilities":{"vision":true,"source":"catalog"}}
                  ]}]}
                """);
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(), db, null, null, catalog,
                (assetId, thumb) -> new AgentLoop.ImagePart("x".getBytes(), "image/png"));
        ChatServlet servlet = new ChatServlet(db, loop);

        JsonObject body = new JsonObject();
        body.addProperty("content", "看看这张图");
        body.addProperty("llm", "deepseek");
        body.addProperty("model", "vision-model");
        JsonArray references = new JsonArray();
        JsonObject reference = new JsonObject();
        reference.addProperty("assetId", "a1");
        reference.addProperty("role", "subject");
        reference.addProperty("name", "cat.png");
        reference.addProperty("mime", "image/png");
        reference.addProperty("kind", "image");
        references.add(reference);
        body.add("references", references);
        String sse = postChat(servlet, body.toString());
        assertTrue(sse.contains("event: done"), sse);

        assertFalse(requests.isEmpty(), "the LLM transport must be called");
        String sent = requests.get(0).toString();
        assertTrue(sent.contains("\"type\":\"image_url\""), sent);
        assertTrue(sent.contains("data:image/png;base64,eA=="), sent);

        String conversationId = firstConversationId();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT attachments_json FROM message WHERE conversation_id=? AND role='user'")) {
            ps.setString(1, conversationId);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                String stored = rs.getString(1);
                assertTrue(stored != null && stored.contains("a1"), String.valueOf(stored));
                assertTrue(stored.contains("cat.png"), stored);
            }
        }
    }

    @Test
    void regenerateReusesUserMessageWithoutDuplicatingIt() throws Exception {
        insertConversation("c-regen");
        insertMessage("c-regen", "user", "再画一次这只柴犬", null);
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) ->
                sink.accept("""
                        {"choices":[{"delta":{"content":"重画好了"}}]}
                        """);
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, "vision-model");
        var catalog = org.hdsl.studio.llm.PanelCatalog.fromHandoff("""
                {"accounts":[{"id":"test","vendor":"test","label":"T",
                  "baseUrl":"https://example.invalid","model":"vision-model",
                  "apiKey":"sk-test","models":[
                    {"id":"vision-model","capabilities":{"vision":true,"source":"catalog"}}
                  ]}]}
                """);
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(), db, null, null, catalog,
                (assetId, thumb) -> new AgentLoop.ImagePart("x".getBytes(), "image/png"));
        ChatServlet servlet = new ChatServlet(db, loop);

        String sse = postChat(servlet, """
                {"conversationId":"c-regen","content":"再画一次这只柴犬",
                 "llm":"deepseek","model":"vision-model","regenerate":true}
                """);
        assertTrue(sse.contains("event: done"), sse);
        assertEquals(1, roleCount("c-regen", "user"),
                "重新生成不能重复写一条 user 消息");
        assertEquals(1, roleCount("c-regen", "assistant"));
        assertEquals("重画好了", lastAssistantContent("c-regen"));
    }

    @Test
    void toolRoundSurvivesHistoryReloadAndReachesTheNextTurn() throws Exception {
        // 第一轮：模型调用 get_weather，工具返回 3C，模型再答一句。
        // 第二轮：历史里必须仍带着 assistant(tool_calls) + tool 结果，否则模型
        // 跨轮失忆；严格网关还会因为「结果没有对应的调用」直接 400。
        List<JsonObject> requests = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        LlmService.Transport fake = (baseUrl, apiKey, body, sink) -> {
            requests.add(body);
            if (calls.getAndIncrement() == 0) {
                sink.accept("""
                        {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1",
                        "function":{"name":"get_weather",
                        "arguments":"{\\"city\\":\\"北京\\"}"}}]}}]}
                        """);
            } else if (calls.get() == 2) {
                sink.accept("""
                        {"choices":[{"delta":{"content":"北京晴 3°C"}}]}
                        """);
            } else {
                sink.accept("""
                        {"choices":[{"delta":{"content":"继续完成"}}]}
                        """);
            }
        };
        LlmService llm = new LlmService(db, new KeyVault(dir), fake);
        llm.addKey("deepseek", "sk-test-1234567890", null, "deepseek-chat");
        ToolRegistry tools = new ToolRegistry();
        tools.register(new WeatherTool());
        AgentLoop loop = new AgentLoop(llm, tools);
        ChatServlet servlet = new ChatServlet(db, loop);

        String first = postChat(servlet, """
                {"content":"北京天气","llm":"deepseek","model":"deepseek-chat"}
                """);
        assertTrue(first.contains("event: done"), first);
        String conversationId = firstConversationId();

        // 回读历史：user → assistant(tool_calls) → tool → assistant(正文)
        JsonArray history = history(servlet, conversationId);
        assertEquals(4, history.size(), history.toString());
        assertEquals("assistant", history.get(1).getAsJsonObject().get("role").getAsString());
        assertTrue(history.get(1).getAsJsonObject().has("tool_calls"),
                "assistant tool_calls 必须留在上下文里");
        assertEquals("tool", history.get(2).getAsJsonObject().get("role").getAsString());
        assertEquals("call_1", history.get(2).getAsJsonObject()
                .get("tool_call_id").getAsString());
        assertTrue(history.get(2).getAsJsonObject().get("content").getAsString()
                .contains("3C"), history.get(2).toString());

        assertNotNull(toolHistoryOf(conversationId),
                "工具轮次必须落库，刷新/重启后还能回放");

        String second = postChat(servlet, """
                {"conversationId":"%s","content":"继续","llm":"deepseek",
                 "model":"deepseek-chat"}
                """.formatted(conversationId));
        assertTrue(second.contains("event: done"), second);
        assertEquals(3, requests.size(), "第二轮只应再调一次模型");

        JsonObject next = requests.get(2);
        boolean sawToolResult = false;
        for (var element : next.getAsJsonArray("messages")) {
            JsonObject message = element.getAsJsonObject();
            if ("tool".equals(message.get("role").getAsString())) {
                sawToolResult = true;
                assertEquals("call_1", message.get("tool_call_id").getAsString());
                assertTrue(message.get("content").getAsString().contains("3C"));
            }
        }
        assertTrue(sawToolResult, "下一轮请求必须带上上一轮的工具结果：" + next);
    }

    private String toolHistoryOf(String conversationId) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT tool_history_json FROM message WHERE conversation_id=?"
                        + " AND role='assistant' ORDER BY created_at, row_seq LIMIT 1")) {
            ps.setString(1, conversationId);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getString(1);
            }
        }
    }

    private static final class WeatherTool implements Tool {
        @Override public String name() { return "get_weather"; }
        @Override public String description() { return "查天气"; }
        @Override public JsonObject parametersSchema() { return Tool.objectSchema("city"); }
        @Override public boolean costsMoney() { return false; }
        @Override public JsonObject execute(Tool.ToolContext ctx, JsonObject args) {
            JsonObject out = new JsonObject();
            out.addProperty("city", args.get("city").getAsString());
            out.addProperty("temp", "3C");
            return out;
        }
    }

    private int roleCount(String conversationId, String role) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT COUNT(*) FROM message WHERE conversation_id=? AND role=?")) {
            ps.setString(1, conversationId);
            ps.setString(2, role);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getInt(1);
            }
        }
    }

    private String lastAssistantContent(String conversationId) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT content FROM message WHERE conversation_id=? AND role='assistant'"
                        + " ORDER BY created_at DESC, row_seq DESC LIMIT 1")) {
            ps.setString(1, conversationId);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getString(1);
            }
        }
    }

    private void insertAsset(String id, String mime, String kind) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement("""
                INSERT INTO asset(id, project_id, job_id, owner_id, kind, sha256, path,
                    thumb_path, mime, width, height, dominant_color, phash, source, created_at)
                VALUES(?,NULL,NULL,'u1',?,?,?,?,?,NULL,NULL,NULL,NULL,'uploaded',?)""")) {
            ps.setString(1, id);
            ps.setString(2, kind);
            ps.setString(3, "sha-" + id);
            ps.setString(4, "files/" + id + ".png");
            ps.setString(5, "files/" + id + "-thumb.png");
            ps.setString(6, mime);
            ps.setLong(7, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    private String firstConversationId() throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT id FROM conversation ORDER BY created_at DESC LIMIT 1");
                java.sql.ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next());
            return rs.getString(1);
        }
    }

    private String postChat(ChatServlet servlet, String body) throws Exception {
        StringWriter text = new StringWriter();
        PrintWriter writer = new PrintWriter(text);
        Identity identity = new Identity("u1", "admin");
        HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{HttpServletRequest.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getPathInfo" -> "";
                    case "getReader" -> new java.io.BufferedReader(
                            new java.io.StringReader(body));
                    case "getAttribute" -> "identity".equals(args[0]) ? identity : null;
                    case "toString" -> "request";
                    default -> defaultValue(method.getReturnType());
                });
        HttpServletResponse res = (HttpServletResponse) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{HttpServletResponse.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getWriter" -> writer;
                    case "setStatus" -> null;
                    case "setContentType" -> null;
                    case "setHeader" -> null;
                    case "sendError" -> null;
                    case "toString" -> "response";
                    default -> defaultValue(method.getReturnType());
                });
        servlet.doPost(req, res);
        return text.toString();
    }
}
