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
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.db.Db;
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

    private void insertMessage(String conversationId, String role, String content, String toolCalls)
            throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO message(id, conversation_id, role, content, reasoning,"
                        + " tool_calls_json, created_at) VALUES(?,?,?,?,NULL,?,?)")) {
            ps.setString(1, java.util.UUID.randomUUID().toString());
            ps.setString(2, conversationId);
            ps.setString(3, role);
            ps.setString(4, content);
            ps.setString(5, toolCalls);
            ps.setLong(6, System.currentTimeMillis());
            ps.executeUpdate();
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
        StringWriter out = new StringWriter();
        var method = ChatServlet.class.getDeclaredMethod(
                "sendApprovalEvents", PrintWriter.class, JsonObject.class);
        method.setAccessible(true);
        method.invoke(null, new PrintWriter(out), result);
        String sse = out.toString();
        assertTrue(sse.contains("event: approval"), sse);
        String data = sse.lines()
                .filter((line) -> line.startsWith("data:"))
                .findFirst().orElseThrow();
        JsonObject approval = JsonParser.parseString(data.substring(5).trim()).getAsJsonObject();
        assertEquals("job-approve-1", approval.get("jobId").getAsString());
        assertEquals("一只柴犬", approval.get("prompt").getAsString());
        assertEquals(12, approval.get("costEstimate").getAsLong());
    }

    private JsonArray history(ChatServlet servlet, String conversationId) throws Exception {
        var method = ChatServlet.class.getDeclaredMethod("loadHistory", String.class);
        method.setAccessible(true);
        return (JsonArray) method.invoke(servlet, conversationId);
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
}
