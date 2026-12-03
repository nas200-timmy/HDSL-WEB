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

    JsonObject execute(ToolContext ctx, JsonObject args) throws Exception;

    record ToolContext(Identity identity, @Nullable String projectId,
                       @Nullable ApprovalGate.Gate approvals,
                       @Nullable String mediaProvider, @Nullable String mediaModel) {
        public ToolContext(Identity identity, @Nullable String projectId) {
            this(identity, projectId, null, null, null);
        }

        public ToolContext(Identity identity, @Nullable String projectId,
                           @Nullable ApprovalGate.Gate approvals) {
            this(identity, projectId, approvals, null, null);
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
