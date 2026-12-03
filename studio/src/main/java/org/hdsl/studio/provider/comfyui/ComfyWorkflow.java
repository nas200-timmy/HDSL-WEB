package org.hdsl.studio.provider.comfyui;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ComfyUI 工作流的格式转换与静态校验（tool `comfyui_workflow` 的实现核心）。
 *
 * <p>ComfyUI 的 `/prompt` 只收 **API 格式**：`{"节点id": {"class_type": "...",
 * "inputs": {...}}}`，连线是 `["源节点id", 输出槽位]`。前端导出的工作流是
 * **UI 格式**：`{"nodes": [...], "links": [...]}`。这里把 UI 格式按 `/object_info`
 * 的节点定义补上 widget 名字并转成 API 格式，然后在提交前检查：
 *
 * <ul>
 *   <li>节点类型存在（object_info 里有）；</li>
 *   <li>必填输入没有缺；</li>
 *   <li>每条连线都指向存在的节点与合法输出槽位（断链直接报错）；</li>
 *   <li>连线没有环。</li>
 * </ul>
 */
public final class ComfyWorkflow {

    /** 校验/转换失败；message 直接给 agent 看。 */
    public static final class Invalid extends Exception {
        public Invalid(String message) {
            super(message);
        }
    }

    /** object_info 里属于 widget 的标量类型；其余（MODEL/CLIP/...）都是连线。 */
    private static final Set<String> WIDGET_TYPES = Set.of(
            "INT", "FLOAT", "STRING", "BOOLEAN", "COMBO", "ENUM");

    /** UI 格式里不是可提交节点的辅助节点。 */
    private static final Set<String> AUX_TYPES = Set.of(
            "Note", "MarkdownNote", "Reroute", "PrimitiveNode");

    /** seed 后面的 UI 控制值（randomize/fixed/...），不属于工作流输入。 */
    private static final Set<String> SEED_CONTROL = Set.of(
            "fixed", "increment", "decrement", "randomize");

    private ComfyWorkflow() {
    }

    /**
     * 把 API 格式或 UI 格式的工作流规范化成 API 格式并校验。
     *
     * @param workflow   工作流 JSON（API 格式对象，或含 nodes/links 的 UI 格式）
     * @param objectInfo ComfyUI `/object_info` 的响应；空对象表示不做节点类型校验
     * @return 可直接放进 `/prompt` 的 `prompt` 对象
     */
    public static JsonObject toApiPrompt(JsonElement workflow, JsonObject objectInfo)
            throws Invalid {
        if (workflow == null || !workflow.isJsonObject()) {
            throw new Invalid("workflow 必须是 JSON 对象；API 格式示例："
                    + "{\"3\":{\"class_type\":\"KSampler\",\"inputs\":{...}}}");
        }
        JsonObject root = workflow.getAsJsonObject();
        JsonObject info = objectInfo == null ? new JsonObject() : objectInfo;
        JsonObject prompt;
        if (root.has("nodes") && root.get("nodes").isJsonArray()) {
            prompt = fromUi(root, info);
        } else {
            prompt = root.deepCopy();
        }
        validate(prompt, info);
        return prompt;
    }

    /**
     * 校验 API 格式工作流。
     *
     * @param prompt     API 格式工作流
     * @param objectInfo `/object_info`；空对象时跳过节点类型/必填输入检查
     */
    public static void validate(JsonObject prompt, JsonObject objectInfo) throws Invalid {
        if (prompt == null || prompt.isEmpty()) {
            throw new Invalid("工作流没有节点。API 格式应为 {\"节点id\":{\"class_type\":\"...\",\"inputs\":{...}}}");
        }
        JsonObject info = objectInfo == null ? new JsonObject() : objectInfo;
        boolean hasInfo = !info.isEmpty();
        Set<String> ids = prompt.keySet();

        for (Map.Entry<String, JsonElement> entry : prompt.entrySet()) {
            String id = entry.getKey();
            if (!entry.getValue().isJsonObject()) {
                throw new Invalid("节点 " + id + " 不是 JSON 对象");
            }
            JsonObject node = entry.getValue().getAsJsonObject();
            String classType = text(node, "class_type");
            if (classType == null) {
                throw new Invalid("节点 " + id + " 缺少 class_type");
            }
            if (hasInfo && !info.has(classType)) {
                throw new Invalid("缺少节点类型 " + classType + "（节点 " + id
                        + "）：ComfyUI 的 /object_info 里没有这个节点，先用 action=object_info 查询");
            }
            JsonObject inputs = node.has("inputs") && node.get("inputs").isJsonObject()
                    ? node.getAsJsonObject("inputs") : new JsonObject();

            for (Map.Entry<String, JsonElement> input : inputs.entrySet()) {
                JsonElement value = input.getValue();
                if (!value.isJsonArray()) continue;
                JsonArray link = value.getAsJsonArray();
                if (link.size() < 2 || !link.get(0).isJsonPrimitive()
                        || !link.get(1).isJsonPrimitive()) {
                    throw new Invalid("节点 " + id + " 的输入 " + input.getKey()
                            + " 连线格式应为 [\"源节点id\", 输出槽位]");
                }
                String sourceId = link.get(0).getAsString();
                if (!ids.contains(sourceId)) {
                    throw new Invalid("断链：节点 " + id + " 的输入 " + input.getKey()
                            + " 连到不存在的节点 " + sourceId);
                }
                int slot;
                try {
                    slot = link.get(1).getAsInt();
                } catch (Exception e) {
                    throw new Invalid("节点 " + id + " 的输入 " + input.getKey()
                            + " 的输出槽位不是整数");
                }
                if (slot < 0) {
                    throw new Invalid("节点 " + id + " 的输入 " + input.getKey()
                            + " 的输出槽位不能为负数");
                }
                if (hasInfo) {
                    JsonObject source = prompt.getAsJsonObject(sourceId);
                    String sourceType = text(source, "class_type");
                    JsonObject sourceInfo = info.has(sourceType)
                            ? info.getAsJsonObject(sourceType) : null;
                    if (sourceInfo != null && sourceInfo.has("output")
                            && sourceInfo.get("output").isJsonArray()
                            && slot >= sourceInfo.getAsJsonArray("output").size()) {
                        throw new Invalid("断链：节点 " + id + " 的输入 " + input.getKey()
                                + " 连到节点 " + sourceId + " 不存在的输出槽位 " + slot
                                + "（该节点只有 "
                                + sourceInfo.getAsJsonArray("output").size() + " 个输出）");
                    }
                }
            }

            if (hasInfo) {
                JsonObject required = requiredInputs(info.getAsJsonObject(classType));
                for (String name : required.keySet()) {
                    if (!inputs.has(name)) {
                        throw new Invalid("节点 " + id + "（" + classType + "）缺少必填输入 "
                                + name + "；可用 action=object_info 查看它的必填输入");
                    }
                }
            }
        }

        detectCycle(prompt);
    }

    // ---------------------------------------------------------------- UI → API --

    private static JsonObject fromUi(JsonObject ui, JsonObject objectInfo) throws Invalid {
        JsonArray nodes = ui.getAsJsonArray("nodes");
        JsonArray links = ui.has("links") && ui.get("links").isJsonArray()
                ? ui.getAsJsonArray("links") : new JsonArray();

        Map<String, JsonObject> byId = new LinkedHashMap<>();
        for (JsonElement element : nodes) {
            if (!element.isJsonObject()) {
                throw new Invalid("UI 工作流的 nodes 里存在非对象项");
            }
            JsonObject node = element.getAsJsonObject();
            String id = idOf(node);
            if (id == null) {
                throw new Invalid("UI 工作流里有节点缺少 id");
            }
            byId.put(id, node);
        }

        Map<String, JsonArray> linkById = new HashMap<>();
        for (JsonElement element : links) {
            if (!element.isJsonArray()) {
                throw new Invalid("UI 工作流的 links 里存在非数组项");
            }
            JsonArray link = element.getAsJsonArray();
            if (link.size() < 5) {
                throw new Invalid("links 项格式应为 [linkId, 源节点, 源槽位, 目标节点, 目标槽位, 类型]");
            }
            linkById.put(link.get(0).getAsString(), link);
        }

        JsonObject prompt = new JsonObject();
        for (Map.Entry<String, JsonObject> entry : byId.entrySet()) {
            String id = entry.getKey();
            JsonObject node = entry.getValue();
            String type = text(node, "type");
            if (type == null) {
                throw new Invalid("节点 " + id + " 缺少 type");
            }
            int mode = node.has("mode") ? node.get("mode").getAsInt() : 0;
            if (mode == 2 || AUX_TYPES.contains(type)) {
                continue; // muted / 备注 / 转接 / 原始值节点不提交
            }

            JsonObject apiNode = new JsonObject();
            apiNode.addProperty("class_type", type);
            JsonObject inputs = new JsonObject();

            List<String> linked = new ArrayList<>();
            List<String> widgetNames = widgetNames(node, type, objectInfo);
            JsonArray widgets = node.has("widgets_values")
                    && node.get("widgets_values").isJsonArray()
                    ? node.getAsJsonArray("widgets_values") : null;

            // 先把连线输入放进去；widget 输入不能重复。
            if (node.has("inputs") && node.get("inputs").isJsonArray()) {
                for (JsonElement inputElement : node.getAsJsonArray("inputs")) {
                    if (!inputElement.isJsonObject()) continue;
                    JsonObject input = inputElement.getAsJsonObject();
                    String name = text(input, "name");
                    if (name == null) continue;
                    if (input.has("link") && !input.get("link").isJsonNull()) {
                        String linkId = input.get("link").getAsString();
                        JsonArray link = linkById.get(linkId);
                        if (link == null) {
                            throw new Invalid("节点 " + id + " 的输入 " + name
                                    + " 指向不存在的连线 " + linkId);
                        }
                        inputs.add(name, resolveSource(link, byId, linkById, new HashSet<>()));
                        linked.add(name);
                    }
                }
            }

            int widgetIndex = 0;
            for (String name : widgetNames) {
                if (linked.contains(name) || inputs.has(name)) continue;
                if (widgets == null || widgetIndex >= widgets.size()) break;
                JsonElement value = widgets.get(widgetIndex++);
                // ComfyUI 在 seed 后面额外写一个控制值（randomize/fixed/...）。
                if (isSeedName(name) && widgetIndex < widgets.size()) {
                    JsonElement next = widgets.get(widgetIndex);
                    if (next.isJsonPrimitive() && next.getAsJsonPrimitive().isString()
                            && SEED_CONTROL.contains(next.getAsString())) {
                        widgetIndex++;
                    }
                }
                inputs.add(name, value.deepCopy());
            }

            apiNode.add("inputs", inputs);
            prompt.add(id, apiNode);
        }

        if (prompt.isEmpty()) {
            throw new Invalid("UI 工作流没有可提交的节点（全是备注/静音节点？）");
        }
        return prompt;
    }

    /**
     * widget 名字按 `widgets_values` 的顺序排列：优先用 `/object_info` 的
     * 输入定义（权威顺序，且能覆盖 SaveImage 这种 inputs 里没有 widget 的
     * 节点），没有定义时退回 UI 节点自带的 `inputs[].widget.name`。
     */
    private static List<String> widgetNames(JsonObject node, String type, JsonObject objectInfo) {
        List<String> out = new ArrayList<>();
        if (objectInfo.has(type) && objectInfo.get(type).isJsonObject()) {
            JsonObject input = objectInfo.getAsJsonObject(type).has("input")
                    && objectInfo.getAsJsonObject(type).get("input").isJsonObject()
                    ? objectInfo.getAsJsonObject(type).getAsJsonObject("input") : null;
            if (input != null) {
                for (String group : List.of("required", "optional")) {
                    if (!input.has(group) || !input.get(group).isJsonObject()) continue;
                    for (Map.Entry<String, JsonElement> entry
                            : input.getAsJsonObject(group).entrySet()) {
                        if (isWidgetSpec(entry.getValue())) {
                            out.add(entry.getKey());
                        }
                    }
                }
            }
        }
        if (!out.isEmpty()) return out;
        if (node.has("inputs") && node.get("inputs").isJsonArray()) {
            for (JsonElement element : node.getAsJsonArray("inputs")) {
                if (!element.isJsonObject()) continue;
                JsonObject input = element.getAsJsonObject();
                String name = text(input, "name");
                if (name != null && input.has("widget") && !isLinked(input)) {
                    out.add(name);
                }
            }
        }
        return out;
    }

    /** 沿 Reroute 找真正的源，PrimitiveNode 直接变成字面值。 */
    private static JsonElement resolveSource(JsonArray link, Map<String, JsonObject> byId,
                                            Map<String, JsonArray> linkById, Set<String> seen)
            throws Invalid {
        String sourceId = link.get(1).getAsString();
        JsonObject source = byId.get(sourceId);
        if (source == null) {
            throw new Invalid("断链：连线指向不存在的节点 " + sourceId);
        }
        if (!seen.add(sourceId)) {
            throw new Invalid("连线存在循环：节点 " + sourceId + " 被反复引用");
        }
        String type = text(source, "type");
        if ("Reroute".equals(type) || "PrimitiveNode".equals(type)) {
            if ("PrimitiveNode".equals(type)) {
                JsonArray values = source.has("widgets_values")
                        && source.get("widgets_values").isJsonArray()
                        ? source.getAsJsonArray("widgets_values") : null;
                if (values == null || values.isEmpty()) {
                    throw new Invalid("PrimitiveNode " + sourceId + " 没有值");
                }
                return values.get(0).deepCopy();
            }
            JsonArray inner = firstLink(source);
            if (inner == null) {
                throw new Invalid("Reroute " + sourceId + " 没有输入连线");
            }
            JsonArray innerLink = linkById.get(inner.get(0).getAsString());
            if (innerLink == null) {
                throw new Invalid("Reroute " + sourceId + " 指向不存在的连线 "
                        + inner.get(0).getAsString());
            }
            return resolveSource(innerLink, byId, linkById, seen);
        }
        JsonArray out = new JsonArray();
        out.add(sourceId);
        out.add(link.get(2).getAsInt());
        return out;
    }

    private static JsonArray firstLink(JsonObject node) {
        if (!node.has("inputs") || !node.get("inputs").isJsonArray()) return null;
        for (JsonElement element : node.getAsJsonArray("inputs")) {
            if (!element.isJsonObject()) continue;
            JsonObject input = element.getAsJsonObject();
            if (isLinked(input)) {
                JsonArray out = new JsonArray();
                out.add(input.get("link").getAsString());
                return out;
            }
        }
        return null;
    }

    private static boolean isLinked(JsonObject input) {
        return input.has("link") && !input.get("link").isJsonNull();
    }

    // --------------------------------------------------------------- validation --

    private static JsonObject requiredInputs(JsonObject nodeInfo) {
        if (nodeInfo == null || !nodeInfo.has("input") || !nodeInfo.get("input").isJsonObject()) {
            return new JsonObject();
        }
        JsonObject input = nodeInfo.getAsJsonObject("input");
        return input.has("required") && input.get("required").isJsonObject()
                ? input.getAsJsonObject("required") : new JsonObject();
    }

    private static boolean isWidgetSpec(JsonElement spec) {
        if (spec == null || !spec.isJsonArray() || spec.getAsJsonArray().isEmpty()) {
            return false;
        }
        JsonElement type = spec.getAsJsonArray().get(0);
        if (type.isJsonArray()) return true; // 旧版 COMBO：[[选项...], {...}]
        return type.isJsonPrimitive() && WIDGET_TYPES.contains(type.getAsString());
    }

    private static boolean isSeedName(String name) {
        return "seed".equals(name) || "noise_seed".equals(name);
    }

    private static String idOf(JsonObject node) {
        if (!node.has("id") || node.get("id").isJsonNull()) return null;
        return node.get("id").getAsString();
    }

    private static String text(JsonObject object, String field) {
        if (object == null || !object.has(field) || object.get(field).isJsonNull()
                || !object.get(field).isJsonPrimitive()) {
            return null;
        }
        String value = object.get(field).getAsString();
        return value == null || value.isBlank() ? null : value;
    }

    /** 连线无环：ComfyUI 的执行图不允许循环依赖。 */
    private static void detectCycle(JsonObject prompt) throws Invalid {
        Map<String, Integer> color = new HashMap<>(); // 0=未访问 1=栈上 2=完成
        for (String id : prompt.keySet()) {
            dfs(id, prompt, color, new ArrayDeque<>());
        }
    }

    private static void dfs(String id, JsonObject prompt, Map<String, Integer> color,
                            Deque<String> stack) throws Invalid {
        Integer state = color.get(id);
        if (state != null && state == 2) return;
        if (state != null && state == 1) {
            StringBuilder path = new StringBuilder();
            boolean started = false;
            for (String node : stack) {
                if (node.equals(id)) started = true;
                if (started) path.append(node).append(" → ");
            }
            path.append(id);
            throw new Invalid("工作流存在循环依赖：" + path);
        }
        color.put(id, 1);
        stack.addLast(id);
        JsonObject node = prompt.getAsJsonObject(id);
        if (node.has("inputs") && node.get("inputs").isJsonObject()) {
            for (Map.Entry<String, JsonElement> input : node.getAsJsonObject("inputs").entrySet()) {
                JsonElement value = input.getValue();
                if (!value.isJsonArray() || value.getAsJsonArray().isEmpty()) continue;
                JsonElement source = value.getAsJsonArray().get(0);
                if (!source.isJsonPrimitive()) continue;
                String sourceId = source.getAsString();
                if (prompt.has(sourceId)) {
                    dfs(sourceId, prompt, color, stack);
                }
            }
        }
        stack.removeLast();
        color.put(id, 2);
    }

    /** 返回工作流里所有节点 id（供工具/测试做紧凑输出）。 */
    static Set<String> nodeIds(JsonObject prompt) {
        return new LinkedHashSet<>(prompt.keySet());
    }
}
