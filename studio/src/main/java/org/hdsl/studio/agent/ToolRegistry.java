package org.hdsl.studio.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.Map;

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
        JsonArray arr = new JsonArray();
        for (Tool t : tools.values()) arr.add(t.toOpenAi());
        return arr;
    }
}
