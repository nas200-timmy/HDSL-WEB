package org.hdsl.studio.agent;

import com.google.gson.JsonObject;
import org.hdsl.studio.Identity;
import org.jetbrains.annotations.Nullable;

/**
 * One agent tool (docs/studio.md §4.3). OpenAI function-calling format;
 * `costsMoney` decides whether the approval gate applies.
 */
public interface Tool {

    /** Underscore form — OpenAI tool names forbid dots. */
    String name();

    String description();

    JsonObject parametersSchema();

    boolean costsMoney();

    /**
     * 当前会话是否可用（默认可用）。联网搜索这类会话级开关的工具在这里
     * 决定是否出现在模型看到的工具清单里。
     */
    default boolean enabled(@Nullable ToolContext ctx) {
        return true;
    }

    JsonObject execute(ToolContext ctx, JsonObject args) throws Exception;

    /** 会话级联网搜索开关；输入条上的「联网搜索」按钮写入。 */
    interface WebSearchSession {
        boolean enabled();

        /**
         * 这一轮用哪个搜索服务商（bocha / deepseek / zhipu / tavily / brave / exa）。
         *
         * <p>null = 跟随面板「聊天设置 → 联网搜索」的默认服务商。Studio 不自己存
         * 搜索 key，只把选择透传给面板。
         */
        default @Nullable String provider() {
            return null;
        }
    }

    /**
     * 当前会话的媒体模型选择（会话字段 media_provider/media_model）。
     *
     * <p>工具（尤其 media_model）改的是会话默认值：既要落库，也要让同一轮
     * agent 循环里后续的工具调用读到新值。所以持有的是可变对象，而不是把
     * provider/model 作为不可变字符串抄一份。
     */
    interface MediaSession {
        @Nullable String conversationId();

        @Nullable String provider();

        @Nullable String model();

        /** 写会话字段；实现方负责更新 provider()/model() 的返回值。 */
        void updateMedia(String provider, String model) throws Exception;
    }

    record ToolContext(Identity identity, @Nullable String projectId,
                       @Nullable ApprovalGate.Gate approvals,
                       @Nullable String mediaProvider, @Nullable String mediaModel,
                       @Nullable MediaSession session,
                       @Nullable WebSearchSession webSearch) {
        public ToolContext(Identity identity, @Nullable String projectId) {
            this(identity, projectId, null, null, null, null, null);
        }

        public ToolContext(Identity identity, @Nullable String projectId,
                           @Nullable ApprovalGate.Gate approvals) {
            this(identity, projectId, approvals, null, null, null, null);
        }

        public ToolContext(Identity identity, @Nullable String projectId,
                           @Nullable ApprovalGate.Gate approvals,
                           @Nullable String mediaProvider, @Nullable String mediaModel) {
            this(identity, projectId, approvals, mediaProvider, mediaModel, null, null);
        }

        public ToolContext(Identity identity, @Nullable String projectId,
                           @Nullable ApprovalGate.Gate approvals,
                           @Nullable String mediaProvider, @Nullable String mediaModel,
                           @Nullable MediaSession session) {
            this(identity, projectId, approvals, mediaProvider, mediaModel, session, null);
        }

        /** 有会话时以会话里的实时选择为准（media_model 切换后立刻生效）。 */
        @Override
        public @Nullable String mediaProvider() {
            String live = session == null ? null : session.provider();
            return live != null && !live.isBlank() ? live : mediaProvider;
        }

        @Override
        public @Nullable String mediaModel() {
            String live = session == null ? null : session.model();
            return live != null && !live.isBlank() ? live : mediaModel;
        }

        public @Nullable String conversationId() {
            return session == null ? null : session.conversationId();
        }
    }

    /** Serialize for the OpenAI `tools` array. */
    default JsonObject toOpenAi() {
        JsonObject fn = new JsonObject();
        fn.addProperty("name", name());
        fn.addProperty("description", description());
        fn.add("parameters", parametersSchema());
        JsonObject o = new JsonObject();
        o.addProperty("type", "function");
        o.add("function", fn);
        return o;
    }

    static JsonObject objectSchema(String... required) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", new JsonObject());
        if (required.length > 0) {
            com.google.gson.JsonArray req = new com.google.gson.JsonArray();
            for (String r : required) req.add(r);
            schema.add("required", req);
        }
        return schema;
    }

    static JsonObject stringProp(String description) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "string");
        o.addProperty("description", description);
        return o;
    }

    static JsonObject intProp(String description, int min, int max, int def) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "integer");
        o.addProperty("description", description);
        o.addProperty("minimum", min);
        o.addProperty("maximum", max);
        o.addProperty("default", def);
        return o;
    }
}
