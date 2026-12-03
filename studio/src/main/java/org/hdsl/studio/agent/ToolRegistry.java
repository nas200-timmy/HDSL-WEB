package org.hdsl.studio.agent;

import com.google.gson.JsonArray;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jetbrains.annotations.Nullable;

/** All tools the agent can call (docs/studio.md §4.3). */
public final class ToolRegistry {

    private final Map<String, Tool> tools = new LinkedHashMap<>();

    public void register(Tool tool) {
        tools.put(tool.name(), tool);
    }

    public Tool get(String name) {
        return tools.get(name);
    }

    public java.util.Collection<Tool> all() {
        return tools.values();
    }

    public JsonArray toOpenAi() {
        return toOpenAi(null);
    }

    /** 会话级开关生效后的工具清单：关掉联网搜索时模型看不到 web_search。 */
    public JsonArray toOpenAi(@Nullable Tool.ToolContext ctx) {
        JsonArray arr = new JsonArray();
        for (Tool t : tools.values()) {
            if (t.enabled(ctx)) arr.add(t.toOpenAi());
        }
        return arr;
    }
}
