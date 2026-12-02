package org.hdsl.studio.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.hdsl.studio.Identity;
import org.hdsl.studio.agent.AgentLoop;
import org.hdsl.studio.agent.Tool;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.provider.ModelKinds;
import org.hdsl.studio.provider.ModelSpec;
import org.hdsl.studio.provider.ProviderKeys;
import org.hdsl.studio.provider.ProviderRegistry;
import org.hdsl.studio.server.Json;

/**
 * 对话（移植面板 chat 的会话模型，docs/studio.md §6）。
 *
 * <p>会话 API：
 * <ul>
 *   <li>GET  /api/chat/conversations          会话列表（按 updated_at 倒序）</li>
 *   <li>POST /api/chat/conversations          新建空会话</li>
 *   <li>GET  /api/chat/conversations/{id}     会话详情 + 全部消息</li>
 *   <li>POST /api/chat/conversations/{id}/rename  重命名</li>
 *   <li>DELETE /api/chat/conversations/{id}   删除</li>
 * </ul>
 *
 * <p>POST /api/chat 仍是 SSE 流：`meta`、`delta`、`reasoning`、`tool`、`approval`、
 * `done`、`error`。会话记住自己选择的语言模型（服务 + 模型 id）与媒体模型，
 * 下次打开会话沿用——agent 不会偷偷换回默认模型。
 */
public final class ChatServlet extends HttpServlet {

    private static final int HISTORY_LIMIT = 60;
    /// 给 agent 的媒体模型清单上限：太长会把系统提示撑爆，40 条足够覆盖。
    private static final int MAX_MEDIA_MODELS = 40;

    private final Db db;
    private final AgentLoop agent;
    private final ProviderRegistry providers;
    private final ProviderKeys keys;

    /** 兼容只有 db/agent 的旧装配（单测或嵌入式用法）：不带媒体模型清单。 */
    public ChatServlet(Db db, AgentLoop agent) {
        this(db, agent, null, null);
    }

    public ChatServlet(Db db, AgentLoop agent, ProviderRegistry providers, ProviderKeys keys) {
        this.db = db;
        this.agent = agent;
        this.providers = providers;
        this.keys = keys;
    }

    // ------------------------------------------------------------------ GET

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        try {
            if (path.startsWith("/conversations/")) {
                String id = path.substring("/conversations/".length());
                JsonObject session = loadSession(id);
                if (session == null) {
                    Json.error(res, 404, "not_found", "会话不存在");
                    return;
                }
                session.add("messages", loadMessages(id));
                Json.ok(res, session);
                return;
            }
            JsonArray out = new JsonArray();
            try (PreparedStatement ps = db.conn().prepareStatement("""
                    SELECT c.id, c.title, c.created_at, COALESCE(c.updated_at, c.created_at),
                           c.llm_service, c.llm_model, c.media_provider, c.media_model,
                           c.reasoning_effort,
                           (SELECT COUNT(*) FROM message m WHERE m.conversation_id = c.id),
                           (SELECT m2.content FROM message m2 WHERE m2.conversation_id = c.id
                              AND m2.role IN ('user','assistant')
                            ORDER BY m2.created_at DESC LIMIT 1)
                    FROM conversation c
                    ORDER BY COALESCE(c.updated_at, c.created_at) DESC
                    LIMIT 200""");
                    ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    JsonObject o = baseSession(rs);
                    o.addProperty("messageCount", rs.getInt(10));
                    o.addProperty("lastMessage", preview(rs.getString(11)));
                    out.add(o);
                }
            }
            Json.ok(res, out);
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "查询会话失败");
        }
    }

    // --------------------------------------------------------- POST / delete

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        if (!path.isEmpty() && !"/".equals(path)) {
            handleSessionPost(path, req, res);
            return;
        }
        streamChat(req, res);
    }

    private void handleSessionPost(String path, HttpServletRequest req, HttpServletResponse res)
            throws IOException {
        JsonObject body;
        try {
            body = Json.body(req);
        } catch (Exception e) {
            body = new JsonObject();
        }
        try {
            if ("/conversations".equals(path)) {
                String id = UUID.randomUUID().toString();
                String title = body.has("title") && !body.get("title").isJsonNull()
                        ? body.get("title").getAsString().strip() : "";
                long now = System.currentTimeMillis();
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "INSERT INTO conversation(id, project_id, title, created_at, updated_at)"
                                + " VALUES(?,?,?,?,?)")) {
                    ps.setString(1, id);
                    ps.setString(2, null);
                    ps.setString(3, title.isEmpty() ? "新会话" : title);
                    ps.setLong(4, now);
                    ps.setLong(5, now);
                    ps.executeUpdate();
                }
                JsonObject o = loadSession(id);
                o.add("messages", new JsonArray());
                Json.ok(res, o);
                return;
            }
            if (path.startsWith("/conversations/") && path.endsWith("/rename")) {
                String id = path.substring("/conversations/".length(),
                        path.length() - "/rename".length());
                String title = body.has("title") ? body.get("title").getAsString().strip() : "";
                if (title.isEmpty()) {
                    Json.error(res, 400, "invalid_params", "标题不能为空");
                    return;
                }
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "UPDATE conversation SET title = ?, updated_at = ? WHERE id = ?")) {
                    ps.setString(1, title);
                    ps.setLong(2, System.currentTimeMillis());
                    ps.setString(3, id);
                    ps.executeUpdate();
                }
                JsonObject o = loadSession(id);
                if (o == null) {
                    Json.error(res, 404, "not_found", "会话不存在");
                    return;
                }
                Json.ok(res, o);
                return;
            }
            Json.error(res, 404, "not_found", "未知操作");
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "会话操作失败");
        }
    }

    @Override
    protected void doDelete(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        if (!path.startsWith("/conversations/")) {
            Json.error(res, 404, "not_found", "未知操作");
            return;
        }
        String id = path.substring("/conversations/".length());
        try {
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "DELETE FROM message WHERE conversation_id = ?")) {
                ps.setString(1, id);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "DELETE FROM conversation WHERE id = ?")) {
                ps.setString(1, id);
                ps.executeUpdate();
            }
            Json.ok(res, new JsonObject());
        } catch (SQLException e) {
            Json.error(res, 500, "internal", "删除会话失败");
        }
    }

    // ------------------------------------------------------------ POST /chat

    /**
     * 「可用媒体模型（provider/model，类型）：…」——只列已配置 key 的供应商的
     * 图片/视频模型，最多 {@value #MAX_MEDIA_MODELS} 条。没有可用供应商时返回 null。
     */
    private String mediaModelsInstruction() {
        if (providers == null || keys == null) return null;
        List<String> items = new ArrayList<>();
        for (MediaProvider provider : providers.all()) {
            // 内置演示是本地占位图，不是正式模型，不进清单。
            if ("placeholder".equals(provider.id())
                    || !providers.isConfigured(provider.id(), keys)) {
                continue;
            }
            for (ModelSpec model : provider.models()) {
                String kind = ModelKinds.classify(model.id());
                if (!ModelKinds.IMAGE.equals(kind) && !ModelKinds.VIDEO.equals(kind)) continue;
                items.add(provider.id() + "/" + model.id()
                        + (ModelKinds.IMAGE.equals(kind) ? "（图片）" : "（视频）"));
                if (items.size() >= MAX_MEDIA_MODELS) break;
            }
            if (items.size() >= MAX_MEDIA_MODELS) break;
        }
        if (items.isEmpty()) return null;
        return "可用媒体模型（provider/model，类型）：" + String.join("；", items)
                + "。用户点名换模型时只能从这里选，不要编造不存在的模型。";
    }

    private void streamChat(HttpServletRequest req, HttpServletResponse res) throws IOException {
        Identity identity = (Identity) req.getAttribute("identity");
        JsonObject body = Json.body(req);
        // 前端历史上用 message，后来改成 content；两种都收，避免"消息不能为空"。
        String text = body.has("message") ? body.get("message").getAsString().strip()
                : body.has("content") ? body.get("content").getAsString().strip() : "";
        if (text.isEmpty()) {
            Json.error(res, 400, "invalid_params", "消息不能为空");
            return;
        }
        String conversationId = str(body, "conversationId");
        String projectId = str(body, "projectId");
        String llmService = str(body, "llm");
        String llmModel = str(body, "model");
        String reasoningEffort = str(body, "reasoningEffort");
        String mediaProvider = str(body, "mediaProvider");
        String mediaModel = str(body, "mediaModel");

        // 请求没带的选择，沿用会话上次的选择；再退回「模型管理」的默认文生图。
        if (conversationId != null) {
            JsonObject existing = null;
            try {
                existing = loadSession(conversationId);
            } catch (SQLException ignored) {
            }
            if (existing != null) {
                if (llmService == null) llmService = opt(existing, "llmService");
                if (llmModel == null) llmModel = opt(existing, "llmModel");
                if (reasoningEffort == null) reasoningEffort = opt(existing, "reasoningEffort");
                if (mediaProvider == null) mediaProvider = opt(existing, "mediaProvider");
                if (mediaModel == null) mediaModel = opt(existing, "mediaModel");
            }
        }
        if (mediaProvider == null || mediaModel == null) {
            String[] fallback = defaultMediaModel();
            if (mediaProvider == null) mediaProvider = fallback[0];
            if (mediaModel == null) mediaModel = fallback[1];
        }
        String extraInstruction = null;
        if (mediaProvider != null && mediaModel != null) {
            extraInstruction = "出图/视频默认使用 " + mediaProvider + "/" + mediaModel
                    + "；用户明确要求换模型时才改用别的。";
        }
        String promptEnhanceNote = null;
        if (body.has("imageModel") && body.get("imageModel").isJsonObject()) {
            var im = body.getAsJsonObject("imageModel");
            if (im.has("provider") && im.has("model")) {
                promptEnhanceNote = "出图/视频默认使用 " + im.get("provider").getAsString()
                        + "/" + im.get("model").getAsString()
                        + "；用户明确要求换模型时才改用别的。";
            }
        }
        if (promptEnhanceNote != null) extraInstruction = promptEnhanceNote;

        // 输入条上的画幅/张数/档位是明确的用户选择，带给 agent 固定使用，
        // 不让它自己猜（旧 Studio 的 chips 就是干这个的）。
        String size = str(body, "size");
        Integer count = body.has("n") && body.get("n").isJsonPrimitive()
                ? body.get("n").getAsInt() : null;
        String quality = str(body, "quality");
        if (size != null || count != null || quality != null) {
            StringBuilder hint = new StringBuilder("本次生成请固定使用：");
            if (size != null) hint.append("size=").append(size).append("；");
            if (count != null) hint.append("n=").append(count).append("；");
            if (quality != null) hint.append("quality=").append(quality).append("；");
            extraInstruction = extraInstruction == null
                    ? hint.toString() : extraInstruction + " " + hint;
        }
        // 已配置 key 的供应商才有可调用模型；把图片/视频清单直接给 agent，
        // 选模型时不用猜 id（猜错会直接 4xx 或落到不存在的模型）。
        String mediaModels = mediaModelsInstruction();
        if (mediaModels != null) {
            extraInstruction = extraInstruction == null
                    ? mediaModels : extraInstruction + " " + mediaModels;
        }

        res.setStatus(200);
        res.setContentType("text/event-stream; charset=utf-8");
        res.setHeader("Cache-Control", "no-cache");
        res.setHeader("X-Accel-Buffering", "no");
        var out = res.getWriter();

        StringBuilder full = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        JsonArray toolLines = new JsonArray();
        try {
            if (conversationId == null) {
                conversationId = createConversation(projectId, text, llmService, llmModel,
                        mediaProvider, mediaModel, reasoningEffort);
            } else {
                rememberChoices(conversationId, llmService, llmModel, mediaProvider, mediaModel,
                        reasoningEffort);
                retitleIfPlaceholder(conversationId, text);
            }
            JsonObject meta = new JsonObject();
            meta.addProperty("conversationId", conversationId);
            String title = titleOf(conversationId);
            if (title != null) meta.addProperty("title", title);
            send(out, "meta", meta);
            saveMessage(conversationId, "user", text, null, null);

            JsonArray history = loadHistory(conversationId);
            AgentLoop.Sink sink = new AgentLoop.Sink() {
                @Override public void onText(String delta) {
                    full.append(delta);
                    JsonObject o = new JsonObject();
                    o.addProperty("text", delta);
                    send(out, "delta", o);
                }

                @Override public void onReasoning(String delta) {
                    reasoning.append(delta);
                    JsonObject o = new JsonObject();
                    o.addProperty("text", delta);
                    send(out, "reasoning", o);
                }

                @Override public void onApproval(JsonObject info) {
                    send(out, "approval", info);
                }

                @Override public void onToolStart(String name, JsonObject args) {
                    JsonObject o = new JsonObject();
                    o.addProperty("name", name);
                    o.add("args", args);
                    send(out, "tool_start", o);
                }

                @Override public void onToolCall(String name, JsonObject result) {
                    JsonObject line = new JsonObject();
                    line.addProperty("name", name);
                    line.add("result", result);
                    toolLines.add(line);
                    send(out, "tool", line);
                }

                @Override public void onError(String code, String message) {
                    JsonObject o = new JsonObject();
                    o.addProperty("code", code);
                    o.addProperty("message", message);
                    send(out, "error", o);
                }
            };
            agent.run(llmService, history,
                    new Tool.ToolContext(identity, projectId, null, mediaProvider, mediaModel),
                    sink, extraInstruction, reasoningEffort, llmModel);
            saveMessage(conversationId, "assistant", full.toString(),
                    reasoning.isEmpty() ? null : reasoning.toString(),
                    toolLines.isEmpty() ? null : toolLines.toString());
            touch(conversationId);
            send(out, "done", new JsonObject());
        } catch (Exception e) {
            // 半截回复也要落库：错误可能发生在流式输出之后，重新打开会话时
            // 用户应该还能看到已经生成的部分，而不是一片空白。
            if (conversationId != null
                    && (!full.isEmpty() || !reasoning.isEmpty() || !toolLines.isEmpty())) {
                try {
                    saveMessage(conversationId, "assistant", full.toString(),
                            reasoning.isEmpty() ? null : reasoning.toString(),
                            toolLines.isEmpty() ? null : toolLines.toString());
                } catch (SQLException ignored) {
                }
            }
            JsonObject o = new JsonObject();
            o.addProperty("code", e instanceof org.hdsl.studio.llm.LlmService.LlmException le
                    ? le.code : "internal");
            o.addProperty("message", String.valueOf(e.getMessage()));
            send(out, "error", o);
        } finally {
            out.flush();
        }
    }

    private String[] defaultMediaModel() {
        try {
            String raw = new org.hdsl.studio.db.SettingsStore(db)
                    .get(org.hdsl.studio.http.ModelsServlet.MEDIA_DEFAULT);
            if (raw != null) {
                var media = com.google.gson.JsonParser.parseString(raw).getAsJsonObject();
                if (media.has("T2I")) {
                    var t2i = media.getAsJsonObject("T2I");
                    if (t2i.has("provider") && t2i.has("model")) {
                        return new String[]{t2i.get("provider").getAsString(),
                                t2i.get("model").getAsString()};
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return new String[]{null, null};
    }

    // ------------------------------------------------------------- storage

    private JsonObject loadSession(String id) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement("""
                SELECT c.id, c.title, c.created_at, COALESCE(c.updated_at, c.created_at),
                       c.llm_service, c.llm_model, c.media_provider, c.media_model,
                       c.reasoning_effort
                FROM conversation c WHERE c.id = ?""")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? baseSession(rs) : null;
            }
        }
    }

    private static JsonObject baseSession(ResultSet rs) throws SQLException {
        JsonObject o = new JsonObject();
        o.addProperty("id", rs.getString(1));
        o.addProperty("title", rs.getString(2));
        o.addProperty("createdAt", rs.getLong(3));
        o.addProperty("updatedAt", rs.getLong(4));
        o.addProperty("llmService", rs.getString(5));
        o.addProperty("llmModel", rs.getString(6));
        o.addProperty("mediaProvider", rs.getString(7));
        o.addProperty("mediaModel", rs.getString(8));
        o.addProperty("reasoningEffort", rs.getString(9));
        return o;
    }

    private JsonArray loadMessages(String conversationId) throws SQLException {
        JsonArray out = new JsonArray();
        try (PreparedStatement ps = db.conn().prepareStatement("""
                SELECT id, role, content, reasoning, tool_calls_json, created_at
                FROM message WHERE conversation_id = ? ORDER BY created_at, rowid""")) {
            ps.setString(1, conversationId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    JsonObject o = new JsonObject();
                    o.addProperty("id", rs.getString(1));
                    o.addProperty("role", rs.getString(2));
                    o.addProperty("content", rs.getString(3));
                    o.addProperty("reasoning", rs.getString(4));
                    o.addProperty("toolCalls", rs.getString(5));
                    o.addProperty("createdAt", rs.getLong(6));
                    out.add(o);
                }
            }
        }
        return out;
    }

    private JsonArray loadHistory(String conversationId) throws SQLException {
        JsonArray recent = new JsonArray();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT role, content FROM message WHERE conversation_id = ?"
                        + " AND role IN ('user','assistant') ORDER BY created_at DESC, rowid DESC LIMIT ?")) {
            ps.setString(1, conversationId);
            ps.setInt(2, HISTORY_LIMIT);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    JsonObject o = new JsonObject();
                    o.addProperty("role", rs.getString(1));
                    o.addProperty("content", rs.getString(2));
                    recent.add(o);
                }
            }
        }
        JsonArray chronological = new JsonArray();
        for (int i = recent.size() - 1; i >= 0; i--) chronological.add(recent.get(i));
        return chronological;
    }

    private String createConversation(String projectId, String firstMessage, String llmService,
                                      String llmModel, String mediaProvider, String mediaModel,
                                      String reasoningEffort) throws SQLException {
        String id = UUID.randomUUID().toString();
        String title = firstMessage.length() <= 24
                ? firstMessage : firstMessage.substring(0, 24) + "…";
        long now = System.currentTimeMillis();
        try (PreparedStatement ps = db.conn().prepareStatement("""
                INSERT INTO conversation(id, project_id, title, created_at, updated_at,
                    llm_service, llm_model, media_provider, media_model, reasoning_effort)
                VALUES(?,?,?,?,?,?,?,?,?,?)""")) {
            ps.setString(1, id);
            ps.setString(2, projectId);
            ps.setString(3, title);
            ps.setLong(4, now);
            ps.setLong(5, now);
            ps.setString(6, llmService);
            ps.setString(7, llmModel);
            ps.setString(8, mediaProvider);
            ps.setString(9, mediaModel);
            ps.setString(10, reasoningEffort);
            ps.executeUpdate();
        }
        return id;
    }

    private void rememberChoices(String id, String llmService, String llmModel,
                                 String mediaProvider, String mediaModel, String effort)
            throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement("""
                UPDATE conversation SET
                  llm_service = COALESCE(?, llm_service),
                  llm_model = COALESCE(?, llm_model),
                  media_provider = COALESCE(?, media_provider),
                  media_model = COALESCE(?, media_model),
                  reasoning_effort = COALESCE(?, reasoning_effort)
                WHERE id = ?""")) {
            ps.setString(1, llmService);
            ps.setString(2, llmModel);
            ps.setString(3, mediaProvider);
            ps.setString(4, mediaModel);
            ps.setString(5, effort);
            ps.setString(6, id);
            ps.executeUpdate();
        }
    }

    /** 空会话第一次发消息：标题从「新会话」换成首句。 */
    private void retitleIfPlaceholder(String id, String firstMessage) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT title FROM conversation WHERE id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return;
                String title = rs.getString(1);
                if (title != null && !title.isBlank() && !"新会话".equals(title)) return;
            }
        }
        String next = firstMessage.length() <= 24
                ? firstMessage : firstMessage.substring(0, 24) + "…";
        try (PreparedStatement ps = db.conn().prepareStatement(
                "UPDATE conversation SET title = ? WHERE id = ?")) {
            ps.setString(1, next);
            ps.setString(2, id);
            ps.executeUpdate();
        }
    }

    private String titleOf(String id) {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT title FROM conversation WHERE id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            return null;
        }
    }

    private void touch(String conversationId) {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "UPDATE conversation SET updated_at = ? WHERE id = ?")) {
            ps.setLong(1, System.currentTimeMillis());
            ps.setString(2, conversationId);
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
    }

    private void saveMessage(String conversationId, String role, String content,
                             String reasoning, String toolCallsJson) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO message(id, conversation_id, role, content, reasoning,"
                        + " tool_calls_json, created_at) VALUES(?,?,?,?,?,?,?)")) {
            ps.setString(1, UUID.randomUUID().toString());
            ps.setString(2, conversationId);
            ps.setString(3, role);
            ps.setString(4, content);
            ps.setString(5, reasoning);
            ps.setString(6, toolCallsJson);
            ps.setLong(7, System.currentTimeMillis());
            ps.executeUpdate();
        }
        touch(conversationId);
    }

    // -------------------------------------------------------------- helpers

    private static String str(JsonObject body, String key) {
        return body.has(key) && !body.get(key).isJsonNull()
                ? body.get(key).getAsString().strip() : null;
    }

    private static String opt(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : null;
    }

    private static String preview(String text) {
        if (text == null) return null;
        String flat = text.replaceAll("\\s+", " ").strip();
        return flat.length() <= 80 ? flat : flat.substring(0, 80) + "…";
    }

    private static void send(java.io.PrintWriter out, String event, JsonObject data) {
        out.write("event: " + event + "\n");
        out.write("data: " + data + "\n\n");
        out.flush();
    }
}
