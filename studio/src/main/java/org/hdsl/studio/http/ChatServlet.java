package org.hdsl.studio.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hdsl.studio.Identity;
import org.hdsl.studio.agent.AgentLoop;
import org.hdsl.studio.agent.Tool;
import org.hdsl.studio.asset.AttachmentTypes;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.db.SettingsStore;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.provider.ModelKinds;
import org.hdsl.studio.provider.ModelSpec;
import org.hdsl.studio.provider.ProviderKeys;
import org.hdsl.studio.provider.ProviderRegistry;
import org.hdsl.studio.server.Json;
import org.hdsl.studio.server.Log;
import org.jetbrains.annotations.Nullable;

/**
 * 对话（移植面板 chat 的会话模型，docs/studio.md §6）。
 *
 * <p>会话 API：
 * <ul>
 *   <li>GET  /api/chat/conversations          会话列表（按 updated_at 倒序）</li>
 *   <li>POST /api/chat/conversations          新建空会话</li>
 *   <li>GET  /api/chat/conversations/{id}     会话详情 + 全部消息</li>
 *   <li>POST /api/chat/conversations/{id}/rename  重命名</li>
 *   <li>POST /api/chat/conversations/{id}/truncate 截断消息（撤回最后一轮）</li>
 *   <li>POST /api/chat/conversations/{id}/fork    从某条消息分叉出新会话</li>
 *   <li>POST /api/chat/conversations/{id}/messages 追加一条消息（直出结果落档）</li>
 *   <li>POST /api/chat/conversations/{id}/search   会话级联网搜索开关（落库）</li>
 *   <li>DELETE /api/chat/conversations/{id}   删除</li>
 *   <li>GET/POST /api/chat/settings           对话设置（直出结果是否进入上下文）</li>
 * </ul>
 *
 * <p>POST /api/chat 仍是 SSE 流：`meta`、`delta`、`reasoning`、`tool`、`approval`、
 * `done`、`error`。会话记住自己选择的语言模型（服务 + 模型 id）与媒体模型，
 * 下次打开会话沿用——agent 不会偷偷换回默认模型。
 *
 * <p>直出（直接生成）产生的消息也在 message 表里留档，tool_calls_json 里写
 * {@code {"direct":true,...}} 作为标记；组装模型历史时默认跳过这些消息，
 * 只有设置项 {@value #DIRECT_IN_CONTEXT} 打开才纳入。
 */
public final class ChatServlet extends HttpServlet {

    private static final int HISTORY_LIMIT = 60;

    /// 正在流式的会话：详情接口据此回 `streaming:true`，刷新页面的前端好继续跟着
    /// 读（这一轮的内容是边流边落库的，见下面的 flushPartial）。
    private static final java.util.Set<String> STREAMING =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    /// 给 agent 的媒体模型清单上限：太长会把系统提示撑爆，40 条足够覆盖。
    private static final int MAX_MEDIA_MODELS = 40;
    /// 直出结果是否进入模型上下文（默认关）：直出没有经过语言模型，回灌历史
    /// 容易让模型把「直接生成」误当成对话上下文，默认不进。
    public static final String DIRECT_IN_CONTEXT = "chat.directInContext";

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
            if ("/settings".equals(path)) {
                JsonObject o = new JsonObject();
                o.addProperty("directInContext", directInContext());
                Json.ok(res, o);
                return;
            }
            if (path.startsWith("/conversations/")) {
                String id = path.substring("/conversations/".length());
                JsonObject session = loadSession(id);
                if (session == null) {
                    Json.error(res, 404, "not_found", "会话不存在");
                    return;
                }
                JsonArray messages = loadMessages(id);
                attachJobDetails(messages);
                session.add("messages", messages);
                session.addProperty("streaming", STREAMING.contains(id));
                Json.ok(res, session);
                return;
            }
            JsonArray out = new JsonArray();
            try (PreparedStatement ps = db.conn().prepareStatement("""
                    SELECT c.id, c.title, c.created_at, COALESCE(c.updated_at, c.created_at),
                           c.llm_service, c.llm_model, c.media_provider, c.media_model,
                           c.reasoning_effort, COALESCE(c.web_search, 0),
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
                    o.addProperty("messageCount", rs.getInt(11));
                    o.addProperty("lastMessage", preview(rs.getString(12)));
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
            if ("/settings".equals(path)) {
                if (body.has("directInContext")) {
                    boolean on = body.get("directInContext").getAsBoolean();
                    new SettingsStore(db).put(DIRECT_IN_CONTEXT, on ? "1" : "0");
                }
                JsonObject o = new JsonObject();
                o.addProperty("directInContext", directInContext());
                Json.ok(res, o);
                return;
            }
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
            if (path.startsWith("/conversations/") && path.endsWith("/messages")) {
                String id = path.substring("/conversations/".length(),
                        path.length() - "/messages".length());
                if (loadSession(id) == null) {
                    Json.error(res, 404, "not_found", "会话不存在");
                    return;
                }
                String role = str(body, "role");
                if (!"user".equals(role) && !"assistant".equals(role)) {
                    Json.error(res, 400, "invalid_params", "role 只能是 user 或 assistant");
                    return;
                }
                String content = body.has("content") && !body.get("content").isJsonNull()
                        ? body.get("content").getAsString() : "";
                if (content.isBlank()) {
                    Json.error(res, 400, "invalid_params", "消息不能为空");
                    return;
                }
                // toolCallsJson 也承载直出标记 {"direct":true,...}：message 表没有
                // source 列，用这一列的 JSON 对象标记，读历史时按标记过滤。
                // attachments：直出/补录消息也把附件与消息关联起来。
                saveMessage(id, role, content, str(body, "reasoning"),
                        str(body, "toolCallsJson"), serializeAttachments(collectAttachments(body)),
                        null);
                JsonObject o = new JsonObject();
                o.addProperty("conversationId", id);
                o.addProperty("ok", true);
                Json.ok(res, o);
                return;
            }
            if (path.startsWith("/conversations/") && path.endsWith("/media")) {
                String id = path.substring("/conversations/".length(),
                        path.length() - "/media".length());
                if (loadSession(id) == null) {
                    Json.error(res, 404, "not_found", "会话不存在");
                    return;
                }
                String provider = str(body, "provider");
                if (provider == null) provider = str(body, "mediaProvider");
                String model = str(body, "model");
                if (model == null) model = str(body, "mediaModel");
                if (provider == null || provider.isBlank() || model == null || model.isBlank()) {
                    Json.error(res, 400, "invalid_params", "provider 与 model 必须同时提供");
                    return;
                }
                String invalid = validateMediaChoice(provider, model);
                if (invalid != null) {
                    Json.error(res, 400, "invalid_params", invalid);
                    return;
                }
                new ConversationMediaSession(db, id, provider, model)
                        .updateMedia(provider, model);
                JsonObject o = loadSession(id);
                o.add("messages", loadMessages(id));
                Json.ok(res, o);
                return;
            }
            // 会话级联网搜索开关：输入条上的按钮切换后立刻落库，刷新/切会话不丢。
            if (path.startsWith("/conversations/") && path.endsWith("/search")) {
                String id = path.substring("/conversations/".length(),
                        path.length() - "/search".length());
                if (loadSession(id) == null) {
                    Json.error(res, 404, "not_found", "会话不存在");
                    return;
                }
                boolean enabled = body.has("enabled") && body.get("enabled").isJsonPrimitive()
                        && body.get("enabled").getAsBoolean();
                setConversationWebSearch(id, enabled);
                JsonObject o = loadSession(id);
                o.add("messages", loadMessages(id));
                Json.ok(res, o);
                return;
            }
            if (path.startsWith("/conversations/") && path.endsWith("/truncate")) {
                String id = path.substring("/conversations/".length(),
                        path.length() - "/truncate".length());
                if (loadSession(id) == null) {
                    Json.error(res, 404, "not_found", "会话不存在");
                    return;
                }
                List<String> messageIds = messageIds(id);
                int keep;
                if (body.has("keepMessages") && body.get("keepMessages").isJsonPrimitive()) {
                    keep = body.get("keepMessages").getAsInt();
                    if (keep < 0) {
                        Json.error(res, 400, "invalid_params", "keepMessages 不能为负数");
                        return;
                    }
                } else if (body.has("messageId") && !body.get("messageId").isJsonNull()) {
                    String messageId = body.get("messageId").getAsString();
                    keep = messageIds.indexOf(messageId);
                    if (keep < 0) {
                        Json.error(res, 404, "message_not_found", "消息不存在");
                        return;
                    }
                } else {
                    Json.error(res, 400, "invalid_params", "需要 keepMessages 或 messageId");
                    return;
                }
                keep = Math.min(keep, messageIds.size());
                int deleted = 0;
                for (int i = keep; i < messageIds.size(); i++) {
                    try (PreparedStatement ps = db.conn().prepareStatement(
                            "DELETE FROM message WHERE id = ? AND conversation_id = ?")) {
                        ps.setString(1, messageIds.get(i));
                        ps.setString(2, id);
                        deleted += ps.executeUpdate();
                    }
                }
                long updatedAt = System.currentTimeMillis();
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "UPDATE conversation SET updated_at = ? WHERE id = ?")) {
                    ps.setLong(1, updatedAt);
                    ps.setString(2, id);
                    ps.executeUpdate();
                }
                JsonObject o = new JsonObject();
                o.addProperty("ok", true);
                o.addProperty("deleted", deleted);
                o.addProperty("remaining", messageIds.size() - deleted);
                o.addProperty("updatedAt", updatedAt);
                Json.ok(res, o);
                return;
            }
            if (path.startsWith("/conversations/") && path.endsWith("/fork")) {
                String id = path.substring("/conversations/".length(),
                        path.length() - "/fork".length());
                JsonObject source = loadSession(id);
                if (source == null) {
                    Json.error(res, 404, "not_found", "会话不存在");
                    return;
                }
                String messageId = str(body, "messageId");
                if (messageId == null || messageId.isBlank()) {
                    Json.error(res, 400, "invalid_params", "messageId 不能为空");
                    return;
                }
                List<MessageRow> rows = messageRows(id);
                int cut = -1;
                for (int i = 0; i < rows.size(); i++) {
                    if (rows.get(i).id().equals(messageId)) {
                        cut = i;
                        break;
                    }
                }
                if (cut < 0) {
                    Json.error(res, 404, "message_not_found", "消息不存在");
                    return;
                }
                String newId = UUID.randomUUID().toString();
                String sourceTitle = source.has("title") && !source.get("title").isJsonNull()
                        ? source.get("title").getAsString() : "新会话";
                String title = (sourceTitle.isBlank() ? "新会话" : sourceTitle) + " · 分叉";
                long now = System.currentTimeMillis();
                try (PreparedStatement ps = db.conn().prepareStatement("""
                        INSERT INTO conversation(id, project_id, title, created_at, updated_at,
                            llm_service, llm_model, media_provider, media_model, reasoning_effort)
                        SELECT ?, project_id, ?, ?, ?, llm_service, llm_model, media_provider,
                            media_model, reasoning_effort
                        FROM conversation WHERE id = ?""")) {
                    ps.setString(1, newId);
                    ps.setString(2, title);
                    ps.setLong(3, now);
                    ps.setLong(4, now);
                    ps.setString(5, id);
                    ps.executeUpdate();
                }
                for (int i = 0; i <= cut; i++) {
                    MessageRow row = rows.get(i);
                    try (PreparedStatement ps = db.conn().prepareStatement(
                            "INSERT INTO message(id, conversation_id, role, content, reasoning,"
                                    + " tool_calls_json, attachments_json, tool_history_json,"
                                    + " created_at) VALUES(?,?,?,?,?,?,?,?,?)")) {
                        ps.setString(1, UUID.randomUUID().toString());
                        ps.setString(2, newId);
                        ps.setString(3, row.role());
                        ps.setString(4, row.content());
                        ps.setString(5, row.reasoning());
                        ps.setString(6, row.toolCallsJson());
                        ps.setString(7, row.attachmentsJson());
                        ps.setString(8, row.toolHistoryJson());
                        ps.setLong(9, row.createdAt());
                        ps.executeUpdate();
                    }
                }
                JsonObject o = loadSession(newId);
                o.addProperty("copiedMessages", cut + 1);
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

    /**
     * 把请求里的 attachments（输入条上传的全部附件）与 references（直出/生成
     * 用的参考素材）合并成落库形状。id 就是 asset 表主键；名称/类型优先用前端
     * 给的，缺了再从 asset 表补。已删除或不存在的 asset 直接跳过。
     */
    private JsonArray collectAttachments(JsonObject body) throws SQLException {
        Map<String, JsonObject> merged = new LinkedHashMap<>();
        mergeAttachmentSources(merged, body.get("attachments"));
        mergeAttachmentSources(merged, body.get("references"));
        JsonArray out = new JsonArray();
        for (JsonObject raw : merged.values()) {
            String assetId = opt(raw, "assetId");
            if (assetId == null) assetId = opt(raw, "id");
            if (assetId == null || assetId.isBlank()) continue;
            AssetMeta meta = assetMeta(assetId);
            if (meta == null) continue;
            String mime = opt(raw, "mime");
            if (mime == null || mime.isBlank()) mime = meta.mime();
            String kind = opt(raw, "kind");
            if (kind == null || kind.isBlank()) kind = meta.kind();
            String name = opt(raw, "name");
            if (name == null || name.isBlank()) {
                name = AttachmentTypes.safeFileName(assetId, mime);
            }
            JsonObject o = new JsonObject();
            o.addProperty("assetId", assetId);
            o.addProperty("id", assetId);
            o.addProperty("name", name);
            o.addProperty("mime", mime);
            o.addProperty("kind", kind);
            String role = opt(raw, "role");
            if (role != null && !role.isBlank()) o.addProperty("role", role);
            if (raw.has("size") && raw.get("size").isJsonPrimitive()) {
                o.add("size", raw.get("size"));
            }
            out.add(o);
        }
        return out;
    }

    private static void mergeAttachmentSources(Map<String, JsonObject> out,
                                               com.google.gson.JsonElement source) {
        if (source == null || !source.isJsonArray()) return;
        for (var element : source.getAsJsonArray()) {
            if (!element.isJsonObject()) continue;
            JsonObject item = element.getAsJsonObject().deepCopy();
            String id = opt(item, "assetId");
            if (id == null) id = opt(item, "id");
            if (id == null || id.isBlank()) continue;
            out.merge(id, item, (existing, incoming) -> {
                // 先到的字段优先（先 attachments 后 references）；只补空缺。
                for (var entry : incoming.entrySet()) {
                    if (!existing.has(entry.getKey())) {
                        existing.add(entry.getKey(), entry.getValue());
                    }
                }
                return existing;
            });
        }
    }

    private @Nullable String serializeAttachments(JsonArray attachments) {
        return attachments == null || attachments.isEmpty() ? null : attachments.toString();
    }

    private record AssetMeta(String mime, String kind) {}

    private @Nullable AssetMeta assetMeta(String assetId) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT mime, kind FROM asset WHERE id = ? AND deleted_at IS NULL")) {
            ps.setString(1, assetId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new AssetMeta(rs.getString(1), rs.getString(2));
            }
        }
    }

    /**
     * 把输入条附件的 assetId 写进给 agent 的说明，保证 agent 调生成工具时带上
     * references——否则附件只是进了素材库，模型完全不知道要用它。
     */
    private static String referenceInstruction(JsonObject body) {
        if (!body.has("references") || !body.get("references").isJsonArray()) return null;
        JsonArray refs = body.getAsJsonArray("references");
        if (refs.isEmpty()) return null;
        List<String> items = new ArrayList<>();
        for (var el : refs) {
            if (!el.isJsonObject()) continue;
            JsonObject r = el.getAsJsonObject();
            String assetId = r.has("assetId") ? r.get("assetId").getAsString() : null;
            if (assetId == null || assetId.isBlank()) continue;
            String role = r.has("role") ? r.get("role").getAsString() : "subject";
            // role 可能是前端分组用的 first/subject；工具 schema 认这些词。
            items.add("{assetId=\"" + assetId + "\", role=\"" + role + "\"}");
        }
        if (items.isEmpty()) return null;
        return "用户附加了参考素材（必须原样放进生成工具的 references 参数，"
                + "不要编造别的 assetId）：" + String.join("，", items) + "。";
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
        // 重新生成：沿用最后一条 user 消息，不再写一条重复的 user；必须是已有会话。
        boolean regenerate = body.has("regenerate") && body.get("regenerate").isJsonPrimitive()
                && body.get("regenerate").getAsBoolean();
        if (regenerate && conversationId == null) {
            Json.error(res, 400, "invalid_params", "重新生成需要 conversationId");
            return;
        }
        String projectId = str(body, "projectId");
        String llmService = str(body, "llm");
        String llmModel = str(body, "model");
        String reasoningEffort = str(body, "reasoningEffort");
        String mediaProvider = str(body, "mediaProvider");
        String mediaModel = str(body, "mediaModel");

        // 请求没带的选择，沿用会话上次的选择；再退回「模型管理」的默认文生图。
        boolean webSearch = body.has("webSearch") && body.get("webSearch").isJsonPrimitive()
                && body.get("webSearch").getAsBoolean();
        // 输入条选的搜索源（bocha/deepseek/...）；不落库，每轮随请求带，
        // 与面板聊天的行为一致。null = 跟随面板「聊天设置 → 联网搜索」的默认。
        String searchProvider = str(body, "searchProvider");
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
                if (!body.has("webSearch")) {
                    webSearch = existing.has("webSearch")
                            && existing.get("webSearch").getAsBoolean();
                }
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
        // 输入条上挂的附件：把 assetId 告诉 agent，生成时作为 references 原样传入
        // （image_generate / video_generate 的 schema 里已经有 references）。
        String referenceHint = referenceInstruction(body);
        if (referenceHint != null) {
            extraInstruction = extraInstruction == null
                    ? referenceHint : extraInstruction + " " + referenceHint;
        }
        // 已配置 key 的供应商才有可调用模型；把图片/视频清单直接给 agent，
        // 选模型时不用猜 id（猜错会直接 4xx 或落到不存在的模型）。
        String mediaModels = mediaModelsInstruction();
        if (mediaModels != null) {
            extraInstruction = extraInstruction == null
                    ? mediaModels : extraInstruction + " " + mediaModels;
        }
        if (webSearch) {
            String searchHint = "本会话已开启联网搜索：需要最新消息/实时事实/核实时先用 web_search；"
                    + "正文引用来源写 [citation,域名](id)，id 用结果里的 id 字段。";
            extraInstruction = extraInstruction == null
                    ? searchHint : extraInstruction + " " + searchHint;
        }

        res.setStatus(200);
        res.setContentType("text/event-stream; charset=utf-8");
        res.setHeader("Cache-Control", "no-cache");
        res.setHeader("X-Accel-Buffering", "no");
        var out = res.getWriter();

        StringBuilder full = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        JsonArray toolLines = new JsonArray();
        // 时间线：文本、思考、工具按发生顺序排。前端据此把正文和工具组交错渲染
        // （像 Kimi Code 网页端那样），而不是「一大段正文 + 末尾一整块步骤」。
        JsonArray timeline = new JsonArray();
        // 本轮所有工具轮次（assistant tool_calls + tool 结果），落库后下一轮
        // 请求能带回模型；只存 OpenAI 形状，两条协议都由 LlmService 转换。
        JsonArray toolHistory = new JsonArray();
        // 这一轮落库的那条 assistant 行；catch/finally 也要用，所以是数组holder。
        final String[] assistantRow = {null};
        // webSearch 在读取会话默认值时被重新赋值过，这里固化成这一轮的工具开关。
        final boolean searchEnabled = webSearch;
        try {
            if (conversationId == null) {
                conversationId = createConversation(projectId, text, llmService, llmModel,
                        mediaProvider, mediaModel, reasoningEffort, searchEnabled);
            } else {
                rememberChoices(conversationId, llmService, llmModel, mediaProvider, mediaModel,
                        reasoningEffort);
                if (body.has("webSearch")) {
                    setConversationWebSearch(conversationId, searchEnabled);
                }
                if (!regenerate) retitleIfPlaceholder(conversationId, text);
            }
            JsonObject meta = new JsonObject();
            meta.addProperty("conversationId", conversationId);
            String title = titleOf(conversationId);
            if (title != null) meta.addProperty("title", title);
            send(out, "meta", meta);
            // 输入条附件与这条 user 消息一起落库：刷新会话能看到缩略图，
            // AgentLoop 读历史时也能按 assetId 把图片附给视觉模型。
            if (!regenerate) {
                JsonArray attachments = collectAttachments(body);
                saveMessage(conversationId, "user", text, null, null,
                        serializeAttachments(attachments), null);
            }

            JsonArray history = loadHistory(conversationId);
            // 先落一条空的 assistant 行，这一轮的内容边流边更新到它上面：刷新页面
            // 能看到已经流出的部分，而不是等整轮结束才一次性出现。
            assistantRow[0] = insertMessage(conversationId, "assistant", "",
                    null, null, null, null);
            STREAMING.add(conversationId);
            final long[] lastFlushAt = {0L};
            final Runnable flushPartial = () -> {
                long now = System.currentTimeMillis();
                if (now - lastFlushAt[0] < 800L) return;
                lastFlushAt[0] = now;
                try {
                    updateMessage(assistantRow[0], full.toString(),
                            reasoning.isEmpty() ? null : reasoning.toString(),
                            toolMarker(toolLines, timeline), toolHistoryJson(toolHistory));
                } catch (SQLException ignored) {
                    // 落库失败不影响这一轮继续流
                }
            };
            final Runnable flushNow = () -> {
                lastFlushAt[0] = 0L;
                flushPartial.run();
            };
            AgentLoop.Sink sink = new AgentLoop.Sink() {
                @Override public void onText(String delta) {
                    full.append(delta);
                    JsonObject o = new JsonObject();
                    o.addProperty("text", delta);
                    appendTimelineText(timeline, "text", delta);
                    send(out, "delta", o);
                    flushPartial.run();
                }

                @Override public void onReasoning(String delta) {
                    reasoning.append(delta);
                    JsonObject o = new JsonObject();
                    o.addProperty("text", delta);
                    appendTimelineText(timeline, "thinking", delta);
                    send(out, "reasoning", o);
                    flushPartial.run();
                }

                @Override public void onApproval(JsonObject info) {
                    send(out, "approval", info);
                }

                @Override public void onToolApproval(JsonObject info) {
                    // 工具在等人工审批：前端在输入框上方弹卡，选择经 /api/approvals 回来。
                    send(out, "tool_approval", info);
                }

                @Override public void onToolPrepare(String name, int index) {
                    JsonObject o = new JsonObject();
                    o.addProperty("name", name);
                    o.addProperty("index", index);
                    send(out, "tool_prepare", o);
                }

                @Override public void onToolStart(String name, JsonObject args) {
                    JsonObject o = new JsonObject();
                    o.addProperty("name", name);
                    o.add("args", args);
                    send(out, "tool_start", o);
                }

                @Override public void onToolCall(String name, JsonObject result) {
                    onToolCall(name, result, 0);
                }

                @Override public void onToolCall(String name, JsonObject result, long elapsedMs) {
                    JsonObject line = new JsonObject();
                    line.addProperty("name", name);
                    line.add("result", result);
                    if (elapsedMs > 0) line.addProperty("ms", elapsedMs);
                    toolLines.add(line);
                    JsonObject entry = new JsonObject();
                    entry.addProperty("kind", "tool");
                    entry.addProperty("name", name);
                    entry.add("result", result);
                    if (elapsedMs > 0) entry.addProperty("ms", elapsedMs);
                    timeline.add(entry);
                    send(out, "tool", line);
                    // 审批已统一到 JobEngine：工具一创建任务就可能已经是
                    // AWAITING_APPROVAL，紧跟 tool 事件补一条 approval，前端据此
                    // 立即出审批卡（不用等下一轮轮询/刷新）。
                    sendApprovalEvents(out, result);
                    // 工具结果值得立刻落库：它往往要等很久（生成任务），这期间
                    // 刷新页面至少能看到这一步。
                    flushNow.run();
                }

                @Override public void onError(String code, String message) {
                    JsonObject o = new JsonObject();
                    o.addProperty("code", code);
                    o.addProperty("message", message);
                    send(out, "error", o);
                }

                @Override public void onToolRound(JsonArray round) {
                    for (var element : round) toolHistory.add(element.deepCopy());
                    flushNow.run();
                }

                @Override public void onRound(int round, int max) {
                    JsonObject o = new JsonObject();
                    o.addProperty("round", round);
                    o.addProperty("max", max);
                    send(out, "round", o);
                }
            };
            // 媒体模型选择做成可变会话句柄：media_model 工具切换后，同一轮
            // agent 循环里的后续工具立即读到新值，DB 里也同步更新。
            Tool.MediaSession mediaSession = new ConversationMediaSession(
                    db, conversationId, mediaProvider, mediaModel);
            final String searchPick = searchProvider;
            Tool.WebSearchSession searchSession = new Tool.WebSearchSession() {
                @Override public boolean enabled() { return searchEnabled; }

                @Override public String provider() { return searchPick; }
            };
            agent.run(llmService, history,
                    new Tool.ToolContext(identity, projectId, null, mediaProvider, mediaModel,
                            mediaSession, searchSession),
                    sink, extraInstruction, reasoningEffort, llmModel);
            updateMessage(assistantRow[0], full.toString(),
                    reasoning.isEmpty() ? null : reasoning.toString(),
                    toolMarker(toolLines, timeline), toolHistoryJson(toolHistory));
            if (full.isEmpty() && reasoning.isEmpty() && toolLines.isEmpty()) {
                // 一个字都没产出（比如一上来就报错）：别留一条空消息在会话里。
                deleteMessage(assistantRow[0]);
            }
            touch(conversationId);
            send(out, "done", new JsonObject());
        } catch (Exception e) {
            // 半截回复也要落库：错误可能发生在流式输出之后，重新打开会话时
            // 用户应该还能看到已经生成的部分，而不是一片空白。
            if (assistantRow[0] != null) {
                if (!full.isEmpty() || !reasoning.isEmpty() || !toolLines.isEmpty()) {
                    try {
                        updateMessage(assistantRow[0], full.toString(),
                                reasoning.isEmpty() ? null : reasoning.toString(),
                                toolMarker(toolLines, timeline), toolHistoryJson(toolHistory));
                    } catch (SQLException ignored) {
                    }
                } else {
                    deleteMessage(assistantRow[0]);
                }
            }
            String code = e instanceof org.hdsl.studio.llm.LlmService.LlmException le
                    ? le.code : "internal";
            String msg = String.valueOf(e.getMessage());
            // 把失败原因写进服务端日志与数据库，避免用户刷新后只剩一条「退回了、没回复」的空洞：
            // 之前空回复会被 deleteMessage 删掉、错误只存在于瞬时 SSE 里，前端 reloadSession 一拉就彻底消失。
            Log.warn("[studio] chat failed conv=" + conversationId + " model=" + llmModel
                    + " code=" + code + ": " + msg);
            if (full.isEmpty() && reasoning.isEmpty() && toolLines.isEmpty() && assistantRow[0] != null) {
                try {
                    String failText = "生成失败（" + code + "）：" + msg
                            + "\n\n提示：本次输入已保留在会话记录中，可直接重发；若刚切换了新的模型来源，"
                            + "可先点「重试」或检查该模型的档位/上下文上限。";
                    updateMessage(assistantRow[0], failText, null, null, toolHistoryJson(toolHistory));
                    JsonObject errEvent = new JsonObject();
                    errEvent.addProperty("code", code);
                    errEvent.addProperty("message", failText);
                    errEvent.addProperty("persisted", true);
                    send(out, "error", errEvent);
                } catch (SQLException persistErr) {
                    Log.warn("[studio] failed to persist error message: " + persistErr.getMessage());
                    JsonObject errEvent = new JsonObject();
                    errEvent.addProperty("code", code);
                    errEvent.addProperty("message", msg);
                    send(out, "error", errEvent);
                }
            } else {
                JsonObject errEvent = new JsonObject();
                errEvent.addProperty("code", code);
                errEvent.addProperty("message", msg);
                send(out, "error", errEvent);
            }
        } finally {
            if (conversationId != null) STREAMING.remove(conversationId);
            out.flush();
        }
    }

    /** 会话媒体模型更新的共用校验：供应商存在、模型是图片/视频。 */
    private String validateMediaChoice(String provider, String model) {
        if (providers != null) {
            MediaProvider media = providers.get(provider);
            if (media == null) return "未知供应商：" + provider;
            if (keys != null && !providers.isConfigured(provider, keys)) {
                return "供应商 " + provider + " 还没有配置 API Key";
            }
        }
        String kind = ModelKinds.classify(model);
        if (!ModelKinds.IMAGE.equals(kind) && !ModelKinds.VIDEO.equals(kind)) {
            return "模型 " + model + " 不是图片或视频模型";
        }
        return null;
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
                       c.reasoning_effort, COALESCE(c.web_search, 0)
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
        o.addProperty("mediaKind", rs.getString(8) == null
                ? null : ModelKinds.classify(rs.getString(8)));
        o.addProperty("reasoningEffort", rs.getString(9));
        o.addProperty("webSearch", rs.getInt(10) != 0);
        return o;
    }

    /** 会话内按落库顺序（created_at, row_seq）排列的消息 id。 */
    private List<String> messageIds(String conversationId) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT id FROM message WHERE conversation_id = ? ORDER BY created_at, row_seq")) {
            ps.setString(1, conversationId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        }
        return out;
    }

    /** 分叉复制用的完整消息行（含 v9 的 attachments_json，不能丢）。 */
    private record MessageRow(String id, String role, String content, String reasoning,
                              String toolCallsJson, String attachmentsJson,
                              String toolHistoryJson, long createdAt) {}

    private List<MessageRow> messageRows(String conversationId) throws SQLException {
        List<MessageRow> out = new ArrayList<>();
        try (PreparedStatement ps = db.conn().prepareStatement("""
                SELECT id, role, content, reasoning, tool_calls_json, attachments_json,
                       tool_history_json, created_at
                FROM message WHERE conversation_id = ? ORDER BY created_at, row_seq""")) {
            ps.setString(1, conversationId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new MessageRow(rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7),
                            rs.getLong(8)));
                }
            }
        }
        return out;
    }

    private JsonArray loadMessages(String conversationId) throws SQLException {
        JsonArray out = new JsonArray();
        try (PreparedStatement ps = db.conn().prepareStatement("""
                SELECT id, role, content, reasoning, tool_calls_json, created_at,
                       attachments_json
                FROM message WHERE conversation_id = ? ORDER BY created_at, row_seq""")) {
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
                    JsonArray attachments = parseAttachments(rs.getString(7));
                    if (!attachments.isEmpty()) o.add("attachments", attachments);
                    out.add(o);
                }
            }
        }
        return out;
    }

    /** 消息行里的附件 JSON：损坏/空值按无附件处理，不能拖垮整个会话读取。 */
    private static JsonArray parseAttachments(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return new JsonArray();
        try {
            var parsed = JsonParser.parseString(raw);
            return parsed.isJsonArray() ? parsed.getAsJsonArray() : new JsonArray();
        } catch (Exception ignored) {
            return new JsonArray();
        }
    }

    /** 工具轮次 JSON（OpenAI 形状）；老会话没有该列时为 null，按空处理。 */
    private static JsonArray parseToolHistory(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return new JsonArray();
        try {
            var parsed = JsonParser.parseString(raw);
            if (!parsed.isJsonArray()) return new JsonArray();
            JsonArray out = new JsonArray();
            for (var element : parsed.getAsJsonArray()) {
                if (element.isJsonObject()) out.add(element);
            }
            return out;
        } catch (Exception ignored) {
            return new JsonArray();
        }
    }

    /**
     * 会话消息里的任务信息在读取时对账（reconcile）：消息只存 jobId，任务状态和
     * 产物在 job/asset 表里。DONE 的补 assets，失败态补 jobError，AWAITING/RUNNING
     * 保留 jobState——刷新后图/视频仍挂在同一条消息里，不依赖当次轮询。
     *
     * <p>等待审批的任务额外补 {@code pendingApprovals}：审批卡是前端瞬时状态，
     * 流结束后前端会用服务端消息覆盖本地消息；只靠 SSE 的 approval 事件，卡会
     * 在落库回读时消失。把待审批任务写进消息详情，刷新/重载后卡还在。
     */
    private void attachJobDetails(JsonArray messages) throws SQLException {
        for (var el : messages) {
            if (!el.isJsonObject()) continue;
            JsonObject message = el.getAsJsonObject();
            String raw = message.has("toolCalls") && !message.get("toolCalls").isJsonNull()
                    ? message.get("toolCalls").getAsString() : null;
            List<String> jobIds = jobIdsOf(raw);
            if (jobIds.isEmpty()) continue;
            message.addProperty("jobId", jobIds.get(0));
            // 前端流式轮询用 jobId 认领消息：reloadSession 后消息 id 会变，
            // 只给第一个 jobId 会让批量/分镜任务（第 2 个起）的产物丢失。
            JsonArray allJobIds = new JsonArray();
            jobIds.forEach(allJobIds::add);
            message.add("jobIds", allJobIds);
            JsonObject jobAssets = new JsonObject();
            JsonArray pending = new JsonArray();
            for (int index = 0; index < jobIds.size(); index++) {
                String jobId = jobIds.get(index);
                String state = null;
                String error = null;
                String model = null;
                String requestJson = null;
                long cost = 0;
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "SELECT state, error_message, model, cost_estimate, request_json"
                                + " FROM job WHERE id = ?")) {
                    ps.setString(1, jobId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            state = rs.getString(1);
                            error = rs.getString(2);
                            model = rs.getString(3);
                            cost = rs.getLong(4);
                            requestJson = rs.getString(5);
                        }
                    }
                }
                if (state == null) continue;
                // 保持旧行为：jobState/assets/jobError 以消息里的第一个任务为准。
                if (index == 0) message.addProperty("jobState", state);
                if ("DONE".equals(state)) {
                    JsonArray artifacts = assetsForJob(jobId);
                    // 按 job 分组的产物：前端据此把每次生成分段展示，不能把
                    // 多次任务的图混成一排。
                    jobAssets.add(jobId, artifacts);
                    if (index == 0) message.add("assets", artifacts);
                } else if (index == 0 && isJobFailure(state) && error != null) {
                    message.addProperty("jobError", error);
                }
                if ("AWAITING_APPROVAL".equals(state)) {
                    JsonObject approval = new JsonObject();
                    approval.addProperty("jobId", jobId);
                    String prompt = promptOfRequest(requestJson);
                    approval.addProperty("prompt", prompt == null ? "" : prompt);
                    approval.addProperty("model", model == null ? "" : model);
                    approval.addProperty("costEstimate", cost);
                    pending.add(approval);
                }
            }
            if (!jobAssets.isEmpty()) message.add("jobAssets", jobAssets);
            if (!pending.isEmpty()) {
                int total = pending.size();
                for (int i = 0; i < total; i++) {
                    JsonObject approval = pending.get(i).getAsJsonObject();
                    approval.addProperty("index", i + 1);
                    approval.addProperty("total", total);
                }
                message.add("pendingApprovals", pending);
            }
        }
    }

    private static boolean isJobFailure(String state) {
        return "FAILED".equals(state) || "BLOCKED".equals(state)
                || "REJECTED".equals(state) || "CANCELLED".equals(state);
    }

    private JsonArray assetsForJob(String jobId) throws SQLException {
        JsonArray out = new JsonArray();
        try (PreparedStatement ps = db.conn().prepareStatement("""
                SELECT id, kind, mime, width, height, prompt, created_at FROM asset
                WHERE job_id = ? AND source != 'uploaded' AND deleted_at IS NULL
                ORDER BY created_at, row_seq""")) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    JsonObject o = new JsonObject();
                    o.addProperty("id", rs.getString(1));
                    o.addProperty("kind", rs.getString(2));
                    o.addProperty("mime", rs.getString(3));
                    o.addProperty("width", rs.getObject(4) != null ? rs.getInt(4) : null);
                    o.addProperty("height", rs.getObject(5) != null ? rs.getInt(5) : null);
                    o.addProperty("prompt", rs.getString(6));
                    o.addProperty("createdAt", rs.getLong(7));
                    out.add(o);
                }
            }
        }
        return out;
    }

    /**
     * 消息标记里的全部 jobId：新版 direct 标记只有一个 jobId；工具结果是工具数组，
     * 分镜/批量把 jobId 放在 scenes[]/entries[]/jobIds[]，旧数据还可能嵌在 result
     * 里。审批卡需要全部任务（不能只取第一个），这里统一递归收集并去重。
     */
    private static List<String> jobIdsOf(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
        try {
            collectJobIds(JsonParser.parseString(raw), ids);
        } catch (Exception ignored) {
        }
        return new ArrayList<>(ids);
    }

    private static void collectJobIds(com.google.gson.JsonElement el,
                                      java.util.Set<String> out) {
        if (el == null || el.isJsonNull()) return;
        if (el.isJsonArray()) {
            for (var item : el.getAsJsonArray()) collectJobIds(item, out);
            return;
        }
        if (!el.isJsonObject()) return;
        JsonObject o = el.getAsJsonObject();
        if (o.has("jobId") && o.get("jobId").isJsonPrimitive()) {
            String id = o.get("jobId").getAsString();
            if (!id.isBlank()) out.add(id);
        }
        if (o.has("jobIds") && o.get("jobIds").isJsonArray()) {
            for (var item : o.getAsJsonArray("jobIds")) {
                if (item.isJsonPrimitive()) {
                    String id = item.getAsString();
                    if (!id.isBlank()) out.add(id);
                } else {
                    collectJobIds(item, out);
                }
            }
        }
        for (String key : new String[]{"scenes", "entries", "tools", "result"}) {
            if (o.has(key)) collectJobIds(o.get(key), out);
        }
    }

    private static String jobIdInArray(JsonArray array) {
        for (var item : array) {
            if (!item.isJsonObject()) continue;
            JsonObject o = item.getAsJsonObject();
            if (o.has("jobId") && o.get("jobId").isJsonPrimitive()) {
                return o.get("jobId").getAsString();
            }
            if (o.has("result") && o.get("result").isJsonObject()) {
                JsonObject result = o.getAsJsonObject("result");
                if (result.has("jobId") && result.get("jobId").isJsonPrimitive()) {
                    return result.get("jobId").getAsString();
                }
            }
        }
        return null;
    }

    /** 工具轮次 JSON 为空时不落库，老会话保持 NULL。 */
    private static @Nullable String toolHistoryJson(JsonArray toolHistory) {
        return toolHistory == null || toolHistory.isEmpty() ? null : toolHistory.toString();
    }

    /** 工具调用结果里带 jobId 的落库标记；工具步骤（tools）也一起保留给前端展示。 */
    private static String toolMarker(JsonArray toolLines) {
        return toolMarker(toolLines, null);
    }

    /**
     * @param timeline 文本/思考/工具按发生顺序的排列；刷新后前端据此还原交错渲染。
     *                 老消息没有这个字段，前端退回「正文 + 步骤块」的排法。
     */
    private static String toolMarker(JsonArray toolLines, JsonArray timeline) {
        boolean hasTools = toolLines != null && !toolLines.isEmpty();
        boolean hasTimeline = timeline != null && !timeline.isEmpty();
        if (!hasTools && !hasTimeline) return null;
        JsonObject marker = new JsonObject();
        marker.addProperty("direct", false);
        String jobId = hasTools ? jobIdInArray(toolLines) : null;
        if (jobId != null) marker.addProperty("jobId", jobId);
        if (hasTools) marker.add("tools", toolLines);
        if (hasTimeline) marker.add("timeline", timeline);
        return marker.toString();
    }

    /// 往时间线追加一段文本/思考；同类相邻就合并，避免一个 delta 一条记录。
    private static void appendTimelineText(JsonArray timeline, String kind, String delta) {
        if (delta == null || delta.isEmpty()) return;
        if (!timeline.isEmpty()) {
            JsonObject last = timeline.get(timeline.size() - 1).getAsJsonObject();
            if (kind.equals(last.has("kind") ? last.get("kind").getAsString() : null)) {
                last.addProperty("text",
                        (last.has("text") ? last.get("text").getAsString() : "") + delta);
                return;
            }
        }
        JsonObject entry = new JsonObject();
        entry.addProperty("kind", kind);
        entry.addProperty("text", delta);
        timeline.add(entry);
    }

    private JsonArray loadHistory(String conversationId) throws SQLException {
        boolean includeDirect = directInContext();
        // 直出不进上下文时要先读再过滤：多读一些，保证过滤后仍能凑满上限。
        int scanLimit = includeDirect ? HISTORY_LIMIT : HISTORY_LIMIT * 4;
        JsonArray recent = new JsonArray();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT role, content, tool_calls_json, attachments_json, tool_history_json"
                        + " FROM message WHERE conversation_id = ?"
                        + " AND role IN ('user','assistant') ORDER BY created_at DESC, row_seq DESC LIMIT ?")) {
            ps.setString(1, conversationId);
            ps.setInt(2, scanLimit);
            try (ResultSet rs = ps.executeQuery()) {
                while (recent.size() < HISTORY_LIMIT && rs.next()) {
                    String toolCalls = rs.getString(3);
                    if (!includeDirect && isDirectMessage(toolCalls)) continue;
                    JsonObject o = new JsonObject();
                    o.addProperty("role", rs.getString(1));
                    o.addProperty("content", rs.getString(2));
                    // 附件也进发给模型的历史；AgentLoop 组装请求时会把它读成
                    // image_url（视觉模型）或说明（无视觉能力），并在发请求前移除该字段。
                    JsonArray attachments = parseAttachments(rs.getString(4));
                    if (!attachments.isEmpty()) o.add("attachments", attachments);
                    recent.add(o);
                    // 这轮 assistant 之前的工具轮次要一起回放，否则模型看不到
                    // 「我调了什么、结果是什么」，跨轮就失忆。recent 是倒序构建的，
                    // 所以历史消息也倒着塞，最后整体反转即按时间顺序。
                    JsonArray rounds = parseToolHistory(rs.getString(5));
                    for (int i = rounds.size() - 1; i >= 0; i--) {
                        if (rounds.get(i).isJsonObject()) recent.add(rounds.get(i));
                    }
                }
            }
        }
        JsonArray chronological = new JsonArray();
        for (int i = recent.size() - 1; i >= 0; i--) chronological.add(recent.get(i));
        // 截断边界对齐：上限切在工具轮中间会让历史以 assistant(tool_calls) 或孤儿 tool
        // 开头（Anthropic 订阅网关会报 tool_call_id is not found）。从第一条 user 消息
        // 起保留，保证工具轮成对完整；没有 user 时退到首条非 tool 消息。
        int start = -1;
        for (int i = 0; i < chronological.size(); i++) {
            JsonObject m = chronological.get(i).getAsJsonObject();
            if ("user".equals(m.has("role") ? m.get("role").getAsString() : "")) {
                start = i;
                break;
            }
        }
        if (start < 0) {
            for (int i = 0; i < chronological.size(); i++) {
                JsonObject m = chronological.get(i).getAsJsonObject();
                if (m.has("role") && !"tool".equals(m.get("role").getAsString())) {
                    start = i;
                    break;
                }
            }
        }
        JsonArray aligned = new JsonArray();
        if (start >= 0) {
            for (int i = start; i < chronological.size(); i++) aligned.add(chronological.get(i));
        }
        return aligned;
    }

    /** 设置项 {@value #DIRECT_IN_CONTEXT} 是否打开（默认关）。 */
    private boolean directInContext() {
        try {
            String v = new SettingsStore(db).get(DIRECT_IN_CONTEXT);
            return "1".equals(v) || "true".equalsIgnoreCase(v);
        } catch (SQLException e) {
            return false;
        }
    }

    /**
     * 直出消息的标记写在 tool_calls_json 里：JSON 对象且 direct=true。
     * agent 消息这里是工具调用数组，不会误判；历史库里脏数据也按非直出处理。
     */
    static boolean isDirectMessage(String toolCallsJson) {
        if (toolCallsJson == null || toolCallsJson.isBlank()) return false;
        try {
            var el = JsonParser.parseString(toolCallsJson);
            if (!el.isJsonObject()) return false;
            JsonObject o = el.getAsJsonObject();
            return o.has("direct") && o.get("direct").isJsonPrimitive()
                    && o.get("direct").getAsBoolean();
        } catch (Exception e) {
            return false;
        }
    }

    private String createConversation(String projectId, String firstMessage, String llmService,
                                      String llmModel, String mediaProvider, String mediaModel,
                                      String reasoningEffort, boolean webSearch)
            throws SQLException {
        String id = UUID.randomUUID().toString();
        String title = firstMessage.length() <= 24
                ? firstMessage : firstMessage.substring(0, 24) + "…";
        long now = System.currentTimeMillis();
        try (PreparedStatement ps = db.conn().prepareStatement("""
                INSERT INTO conversation(id, project_id, title, created_at, updated_at,
                    llm_service, llm_model, media_provider, media_model, reasoning_effort,
                    web_search)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)""")) {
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
            ps.setInt(11, webSearch ? 1 : 0);
            ps.executeUpdate();
        }
        return id;
    }

    private void setConversationWebSearch(String id, boolean enabled) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "UPDATE conversation SET web_search = ? WHERE id = ?")) {
            ps.setInt(1, enabled ? 1 : 0);
            ps.setString(2, id);
            ps.executeUpdate();
        }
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
                             @Nullable String reasoning, @Nullable String toolCallsJson,
                             @Nullable String attachmentsJson,
                             @Nullable String toolHistoryJson) throws SQLException {
        insertMessage(conversationId, role, content, reasoning, toolCallsJson,
                attachmentsJson, toolHistoryJson);
    }

    /// 落一条消息并返回它的 id：流式轮次先落一条空的 assistant 行，之后按 id 更新。
    private String insertMessage(String conversationId, String role, String content,
                                 @Nullable String reasoning, @Nullable String toolCallsJson,
                                 @Nullable String attachmentsJson,
                                 @Nullable String toolHistoryJson) throws SQLException {
        String id = UUID.randomUUID().toString();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO message(id, conversation_id, role, content, reasoning,"
                        + " tool_calls_json, attachments_json, tool_history_json, created_at)"
                        + " VALUES(?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, id);
            ps.setString(2, conversationId);
            ps.setString(3, role);
            ps.setString(4, content);
            ps.setString(5, reasoning);
            ps.setString(6, toolCallsJson);
            ps.setString(7, attachmentsJson);
            ps.setString(8, toolHistoryJson);
            ps.setLong(9, System.currentTimeMillis());
            ps.executeUpdate();
        }
        touch(conversationId);
        return id;
    }

    /// 流式中途更新同一条 assistant 行：刷新页面能看到已经流出的部分，
    /// 而不是等整轮结束才一次性出现。
    private void updateMessage(String id, String content, @Nullable String reasoning,
                               @Nullable String toolCallsJson,
                               @Nullable String toolHistoryJson) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "UPDATE message SET content = ?, reasoning = ?, tool_calls_json = ?,"
                        + " tool_history_json = ? WHERE id = ?")) {
            ps.setString(1, content);
            ps.setString(2, reasoning);
            ps.setString(3, toolCallsJson);
            ps.setString(4, toolHistoryJson);
            ps.setString(5, id);
            ps.executeUpdate();
        }
    }

    private void deleteMessage(String id) {
        try (PreparedStatement ps = db.conn().prepareStatement("DELETE FROM message WHERE id = ?")) {
            ps.setString(1, id);
            ps.executeUpdate();
        } catch (SQLException ignored) {
        }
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

    /**
     * 工具结果里处于 AWAITING_APPROVAL 的任务：紧跟 tool 事件逐个补 approval 事件。
     *
     * <p>分镜/批量工具一次会建多个任务，结果里可能是 {@code scenes[]}、
     * {@code entries[].jobId}，也可能只回 {@code jobIds[]}。凡是能认出任务的都
     * 逐个发；只回 id 的从 job 表补状态、提示词、模型和估价。批量时 index/total
     * 让前端合成一张批量审批卡，同一 jobId 在一条工具结果里只发一次。
     */
    private void sendApprovalEvents(java.io.PrintWriter out, JsonObject result) {
        if (result == null) return;
        List<ApprovalCandidate> found = new ArrayList<>();
        collectApprovalCandidates(found, result);
        if (found.isEmpty()) return;

        // 同一 jobId 只留一条（jobIds 与 entries 可能重复列同一个任务）。
        Map<String, ApprovalCandidate> unique = new LinkedHashMap<>();
        for (ApprovalCandidate candidate : found) {
            if (candidate.jobId() != null && !candidate.jobId().isBlank()) {
                unique.putIfAbsent(candidate.jobId(), candidate);
            }
        }
        List<ApprovalCandidate> pending = new ArrayList<>();
        for (ApprovalCandidate candidate : unique.values()) {
            ApprovalCandidate resolved = resolvePending(candidate);
            if (resolved != null) pending.add(resolved);
        }
        // 只有真在等审批的任务计入 total：已 DONE/RUNNING 的不出卡，也不占进度。
        int total = pending.size();
        for (int i = 0; i < total; i++) {
            ApprovalCandidate c = pending.get(i);
            JsonObject data = new JsonObject();
            data.addProperty("jobId", c.jobId());
            data.addProperty("prompt", c.prompt() == null ? "" : c.prompt());
            data.addProperty("model", c.model() == null ? "" : c.model());
            data.addProperty("costEstimate", c.costEstimate() == null ? 0 : c.costEstimate());
            data.addProperty("index", i + 1);
            data.addProperty("total", total);
            if (c.shot() != null) data.addProperty("shot", c.shot());
            send(out, "approval", data);
        }
    }

    /** 一次审批事件的原始信息；用 record 保持收集/过滤两段逻辑简单。 */
    private record ApprovalCandidate(String jobId, String prompt, String model,
                                     Long costEstimate, String state, Integer shot) {}

    private static void collectApprovalCandidates(List<ApprovalCandidate> out, JsonObject result) {
        if (result == null) return;
        if (result.has("scenes") && result.get("scenes").isJsonArray()) {
            for (var el : result.getAsJsonArray("scenes")) {
                if (el.isJsonObject()) addCandidate(out, el.getAsJsonObject(), result);
            }
        }
        if (result.has("entries") && result.get("entries").isJsonArray()) {
            for (var el : result.getAsJsonArray("entries")) {
                if (el.isJsonObject()) addCandidate(out, el.getAsJsonObject(), result);
            }
        }
        if (result.has("jobIds") && result.get("jobIds").isJsonArray()) {
            for (var el : result.getAsJsonArray("jobIds")) {
                if (el.isJsonPrimitive()) {
                    out.add(new ApprovalCandidate(el.getAsString(), null, null, null, null, null));
                } else if (el.isJsonObject()) {
                    JsonObject item = el.getAsJsonObject();
                    if (!item.has("jobId") && item.has("id") && item.get("id").isJsonPrimitive()) {
                        item = item.deepCopy();
                        item.addProperty("jobId", item.get("id").getAsString());
                    }
                    addCandidate(out, item, result);
                }
            }
        }
        if (result.has("jobId") && !result.get("jobId").isJsonNull()) {
            addCandidate(out, result, result);
        }
        // 少数工具把真正的结果再包一层 {"result":{...}}。
        if (result.has("result") && result.get("result").isJsonObject()) {
            collectApprovalCandidates(out, result.getAsJsonObject("result"));
        }
    }

    private static void addCandidate(List<ApprovalCandidate> out, JsonObject item, JsonObject parent) {
        if (item == null) return;
        JsonObject state = item.has("result") && item.get("result").isJsonObject()
                ? item.getAsJsonObject("result") : item;
        String jobId = opt(state, "jobId");
        if (jobId == null) jobId = opt(item, "jobId");
        if (jobId == null || jobId.isBlank()) return;
        String prompt = opt(state, "prompt");
        if (prompt == null) prompt = opt(item, "prompt");
        if (prompt == null && parent != item) prompt = opt(parent, "prompt");
        String model = opt(state, "model");
        if (model == null) model = opt(item, "model");
        if (model == null && parent != item) model = opt(parent, "model");
        Long cost = costOf(state);
        if (cost == null) cost = costOf(item);
        if (cost == null && parent != item) cost = costOf(parent);
        String stateName = opt(state, "state");
        if (stateName == null) stateName = opt(item, "state");
        out.add(new ApprovalCandidate(jobId, prompt, model, cost, stateName, intOf(item, "shot")));
    }

    private static Long costOf(JsonObject o) {
        if (o == null) return null;
        for (String key : new String[]{"costCents", "costEstimate"}) {
            if (o.has(key) && !o.get(key).isJsonNull() && o.get(key).isJsonPrimitive()) {
                try {
                    return o.get(key).getAsLong();
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    private static Integer intOf(JsonObject o, String key) {
        if (o == null || !o.has(key) || o.get(key).isJsonNull()
                || !o.get(key).isJsonPrimitive()) return null;
        try {
            return o.get(key).getAsInt();
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 结果自带 state 且明确不是 AWAITING 时直接忽略；能查到任务行时以数据库里的
     * 真实状态为准（结果里的 state 可能来自批量调用开始时的快照），DONE/RUNNING
     * 一律不出卡。查不到任务行（单测的假 jobId）才回退到结果里的 state。
     */
    private ApprovalCandidate resolvePending(ApprovalCandidate candidate) {
        boolean explicitlyPending = "AWAITING_APPROVAL".equals(candidate.state());
        if (candidate.state() != null && !explicitlyPending) return null;
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT state, model, request_json, cost_estimate FROM job WHERE id=?")) {
            ps.setString(1, candidate.jobId());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return explicitlyPending ? candidate : null;
                if (!"AWAITING_APPROVAL".equals(rs.getString(1))) return null;
                String model = candidate.model() == null ? rs.getString(2) : candidate.model();
                Long cost = candidate.costEstimate() == null
                        ? rs.getLong(4) : candidate.costEstimate();
                String prompt = candidate.prompt() == null
                        ? promptOfRequest(rs.getString(3)) : candidate.prompt();
                return new ApprovalCandidate(candidate.jobId(), prompt, model, cost,
                        "AWAITING_APPROVAL", candidate.shot());
            }
        } catch (SQLException e) {
            return explicitlyPending ? candidate : null;
        }
    }

    private static String promptOfRequest(String requestJson) {
        if (requestJson == null || requestJson.isBlank()) return null;
        try {
            return opt(JsonParser.parseString(requestJson).getAsJsonObject(), "prompt");
        } catch (Exception e) {
            return null;
        }
    }

}
