package org.hdsl.studio.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.hdsl.studio.llm.LlmService;

/**
 * prompt_enhance（docs/studio.md §4.3）：中文口语 → 结构化提示词。
 * 不花钱；用当前语言模型做一次非流式改写。
 */
public final class PromptEnhanceTool implements Tool {

    private final LlmService llm;

    public PromptEnhanceTool(LlmService llm) {
        this.llm = llm;
    }

    @Override public String name() { return "prompt_enhance"; }
    @Override public boolean costsMoney() { return false; }

    @Override
    public String description() {
        return "把中文口语需求改写成结构化出图提示词（主体/场景/构图/光影/风格），保留中文；"
                + "出图前先调它，除非用户给的已经是完整提示词。";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject schema = Tool.objectSchema("text");
        schema.getAsJsonObject("properties").add("text", Tool.stringProp("原始需求"));
        return schema;
    }

    @Override
    public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
        JsonArray messages = new JsonArray();
        JsonObject sys = new JsonObject();
        sys.addProperty("role", "system");
        sys.addProperty("content",
                "你是提示词装配器。把用户的中文口语改写成出图提示词：主体、场景、构图、"
                        + "光影、风格、质感，按这个顺序逗号连接；保留中文；只输出提示词本身。");
        messages.add(sys);
        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.addProperty("content", args.get("text").getAsString());
        messages.add(user);

        LlmService.LlmReply reply = llm.chat(null, messages, null, t -> {});
        JsonObject out = new JsonObject();
        out.addProperty("prompt", reply.content().strip());
        return out;
    }
}
