package org.hdsl.studio.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hdsl.studio.provider.ProviderException;
import org.hdsl.studio.provider.ProviderKeys;
import org.hdsl.studio.provider.comfyui.ComfyUiProvider;
import org.hdsl.studio.provider.comfyui.ComfyWorkflow;

/**
 * comfyui_workflow：让 agent 亲自查 ComfyUI 节点、拼工作流并提交。
 *
 * <p>ComfyUI 不只是一张 txt2img 的固定模板：真正的能力在节点图里。这个工具
 * 暴露三步：
 * <ol>
 *   <li>{@code action=object_info}：读 `/object_info`，按节点名过滤，返回精简的
 *       必填/可选输入和模型枚举（checkpoint、lora 等）；</li>
 *   <li>{@code action=submit}：提交 API 格式或 UI 格式工作流，校验节点、必填
 *       输入与连线，POST `/prompt` 拿 `prompt_id`，再轮询 `/history/{id}`；</li>
 *   <li>{@code action=history}：继续查一个已提交的 `prompt_id`（轮询超时后）。</li>
 * </ol>
 *
 * <p>工具描述里带两套示例（文生图、图生视频），并要求 agent 先查 object_info，
 * 不要凭空猜节点类型或 checkpoint 文件名。
 */
public final class ComfyUiWorkflowTool implements Tool {

    private final ProviderKeys keys;
    private final ComfyUiProvider.Transport transport;
    private final long pollIntervalMillis;
    private final long defaultTimeoutMillis;

    public ComfyUiWorkflowTool(ProviderKeys keys, ComfyUiProvider.Transport transport) {
        this(keys, transport, 1000, 180_000);
    }

    ComfyUiWorkflowTool(ProviderKeys keys, ComfyUiProvider.Transport transport,
                        long pollIntervalMillis, long defaultTimeoutMillis) {
        this.keys = keys;
        this.transport = transport;
        this.pollIntervalMillis = Math.max(1, pollIntervalMillis);
        this.defaultTimeoutMillis = Math.max(1000, defaultTimeoutMillis);
    }

    @Override
    public String name() {
        return "comfyui_workflow";
    }

    @Override
    public boolean costsMoney() {
        return false; // 面板里的本地 ComfyUI 不计费
    }

    @Override
    public String description() {
        return """
                查询/提交 ComfyUI 工作流。做复杂生成（多节点、图生视频、换 checkpoint、加 LoRA、
                放大、批量）时优先用它，而不是只调固定模板的 image_generate。

                用法（先查再拼，不要凭空猜节点或模型名）：
                1) action=object_info：nodes 传节点名子串（逗号分隔，如 "KSampler,Checkpoint"），
                   返回精简的必填/可选输入、输出槽位和 COMBO 枚举（checkpoint/lora/vae 文件名）。
                   不传 nodes 时只返回全部节点名清单，适合先看看装了什么。
                2) action=submit：workflow 传工作流 JSON。支持两种格式：
                   - API 格式：{"节点id":{"class_type":"节点类型","inputs":{...}}}，
                     连线写 ["源节点id", 输出槽位]；
                   - UI 格式（ComfyUI 前端导出的 {"nodes":[...],"links":[...]}）：工具会按
                     object_info 补 widget 名并转成 API 格式。
                3) action=history：轮询超时后，用 promptId 继续查产物。

                submit 返回 prompt_id 后会轮询 /history/{prompt_id}（默认最多 180 秒），
                成功后返回 outputs：filename、subfolder、type 和可直接访问的 url。
                节点类型不存在、必填输入缺失、连线指向不存在的节点（断链）都会返回
                invalid_params，不会把坏图提交给 ComfyUI。

                文生图 API 格式示例（先 object_info 确认 checkpoint 文件名）：
                {"3":{"class_type":"KSampler","inputs":{"seed":1,"steps":20,"cfg":7,
                  "sampler_name":"euler","scheduler":"normal","denoise":1,
                  "model":["4",0],"positive":["6",0],"negative":["7",0],"latent_image":["5",0]}},
                 "4":{"class_type":"CheckpointLoaderSimple","inputs":{"ckpt_name":"v1-5-pruned-emaonly.safetensors"}},
                 "5":{"class_type":"EmptyLatentImage","inputs":{"width":1024,"height":1024,"batch_size":1}},
                 "6":{"class_type":"CLIPTextEncode","inputs":{"text":"深夜咖啡店，胶片质感","clip":["4",1]}},
                 "7":{"class_type":"CLIPTextEncode","inputs":{"text":"lowres, blurry","clip":["4",1]}},
                 "8":{"class_type":"VAEDecode","inputs":{"samples":["3",0],"vae":["4",2]}},
                 "9":{"class_type":"SaveImage","inputs":{"filename_prefix":"hdsl","images":["8",0]}}}

                图生视频 API 格式示例（SVD 核心节点；实际节点名/文件名以 object_info 为准，
                没有 VHS 时把最后输出换成 SaveAnimatedWEBP）：
                {"1":{"class_type":"ImageOnlyCheckpointLoader","inputs":{"ckpt_name":"svd_xt.safetensors"}},
                 "2":{"class_type":"LoadImage","inputs":{"image":"input.png","upload":"image"}},
                 "3":{"class_type":"SVD_img2vid_Conditioning","inputs":{"clip_vision":["1",1],
                   "init_image":["2",0],"vae":["1",2],"width":576,"height":1024,"video_frames":14,
                   "motion_bucket_id":127,"fps":6,"augmentation_level":0.0}},
                 "4":{"class_type":"VideoLinearCFGGuidance","inputs":{"model":["1",0],"min_cfg":1.0}},
                 "5":{"class_type":"KSampler","inputs":{"model":["4",0],"positive":["3",0],
                   "negative":["3",1],"latent_image":["3",2],"seed":1,"steps":20,"cfg":2.5,
                   "sampler_name":"euler","scheduler":"normal","denoise":1.0}},
                 "6":{"class_type":"VAEDecode","inputs":{"samples":["5",0],"vae":["1",2]}},
                 "7":{"class_type":"SaveAnimatedWEBP","inputs":{"images":["6",0],
                   "filename_prefix":"hdsl-i2v","fps":6,"lossless":false,"quality":80}}}

                提示：seed 用固定整数便于复现；连到 Reroute/PrimitiveNode 的 UI 连线会自动
                解析；静音（mode=2）和备注节点会被跳过。产物 URL 只在 ComfyUI 可达；
                要进 Studio 素材库时再用 image_generate/video_generate 走供应商任务。
                """;
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject schema = Tool.objectSchema("action");
        var props = schema.getAsJsonObject("properties");

        JsonObject action = new JsonObject();
        action.addProperty("type", "string");
        JsonArray values = new JsonArray();
        values.add("object_info");
        values.add("submit");
        values.add("history");
        action.add("enum", values);
        action.addProperty("description", "object_info 查节点；submit 提交工作流；history 查已提交的 promptId");
        props.add("action", action);

        props.add("nodes", Tool.stringProp(
                "object_info 的节点名过滤：子串，逗号/空格分隔，如 \"KSampler,Checkpoint,SaveImage\"；"
                        + "不传则返回节点名清单"));
        props.add("limit", Tool.intProp("object_info 最多返回多少个节点", 1, 500, 80));

        JsonObject workflow = new JsonObject();
        workflow.addProperty("type", "object");
        workflow.addProperty("description",
                "submit 的工作流对象：API 格式，或 ComfyUI 导出的 UI 格式（nodes/links）；"
                        + "也可以传 JSON 字符串");
        props.add("workflow", workflow);

        props.add("promptId", Tool.stringProp("history 要查的 prompt_id（submit 返回的那个）"));
        props.add("timeoutSeconds", Tool.intProp(
                "等 ComfyUI 完成的最长秒数；超时返回 pending 和 promptId，可再用 history 查",
                1, 600, 180));
        return schema;
    }

    @Override
    public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
        String action = MediaArgs.text(args, "action");
        if (action == null) {
            return error("invalid_params", "action 必须是 object_info、submit 或 history");
        }
        try {
            String baseUrl = ComfyUiProvider.resolveBaseUrl(keys);
            return switch (action) {
                case "object_info" -> objectInfo(baseUrl, args);
                case "submit" -> submit(baseUrl, args);
                case "history" -> history(baseUrl, args);
                default -> error("invalid_params",
                        "未知 action：" + action + "（可选 object_info / submit / history）");
            };
        } catch (ComfyWorkflow.Invalid e) {
            return error("invalid_params", e.getMessage());
        } catch (ProviderException e) {
            return error(e.code(), e.getMessage());
        } catch (Exception e) {
            return error("provider_unavailable", "ComfyUI 请求失败：" + rootMessage(e));
        }
    }

    // ------------------------------------------------------------- object_info --

    private JsonObject objectInfo(String baseUrl, JsonObject args) throws Exception {
        JsonObject all = transport.get(baseUrl + "/object_info");
        String filter = MediaArgs.text(args, "nodes");
        int limit = clamp(MediaArgs.intValue(args, "limit"), 80, 1, 500);

        List<String> filters = new ArrayList<>();
        if (filter != null) {
            for (String piece : filter.split("[,，\\s]+")) {
                if (!piece.isBlank()) filters.add(piece.toLowerCase());
            }
        }

        // /object_info 的 key 顺序不稳定，排序后输出，agent 和测试都更好读。
        List<String> names = new ArrayList<>(all.keySet());
        names.sort(Comparator.naturalOrder());
        List<String> matched = new ArrayList<>();
        for (String name : names) {
            if (filters.isEmpty() || matches(name, filters)) matched.add(name);
        }

        JsonObject out = new JsonObject();
        out.addProperty("action", "object_info");
        out.addProperty("baseUrl", baseUrl);
        out.addProperty("totalNodes", names.size());
        out.addProperty("count", Math.min(matched.size(), limit));
        out.addProperty("truncated", matched.size() > limit);

        JsonArray nodes = new JsonArray();
        JsonArray models = new JsonArray();
        for (int i = 0; i < matched.size() && i < limit; i++) {
            String name = matched.get(i);
            JsonElement element = all.get(name);
            if (!element.isJsonObject()) continue;
            JsonObject def = element.getAsJsonObject();
            if (filters.isEmpty()) {
                JsonObject slim = new JsonObject();
                slim.addProperty("name", name);
                addIfPresent(slim, "category", text(def, "category"));
                slim.addProperty("outputNode", isOutputNode(def));
                nodes.add(slim);
            } else {
                nodes.add(slimNode(name, def, models));
            }
        }
        out.add("nodes", nodes);
        out.add("models", models);
        if (matched.isEmpty()) {
            out.addProperty("message", "没有匹配的节点；换更短的子串，或不传 nodes 查看全部节点名");
        } else {
            out.addProperty("hint", filters.isEmpty()
                    ? "传 nodes 过滤具体节点，会返回必填输入、输出槽位和模型枚举"
                    : "按返回的 class_type/输入名拼工作流；模型文件名只能从 models/choices 里选");
        }
        return out;
    }

    private JsonObject slimNode(String name, JsonObject def, JsonArray models) {
        JsonObject out = new JsonObject();
        out.addProperty("name", name);
        addIfPresent(out, "displayName", text(def, "display_name"));
        addIfPresent(out, "category", text(def, "category"));
        addIfPresent(out, "description", truncate(text(def, "description"), 200));
        out.addProperty("outputNode", isOutputNode(def));

        if (def.has("input") && def.get("input").isJsonObject()) {
            JsonObject input = def.getAsJsonObject("input");
            JsonObject inputs = new JsonObject();
            for (String group : List.of("required", "optional")) {
                if (!input.has(group) || !input.get(group).isJsonObject()) continue;
                JsonObject slimGroup = new JsonObject();
                for (Map.Entry<String, JsonElement> entry
                        : input.getAsJsonObject(group).entrySet()) {
                    JsonObject spec = slimSpec(entry.getValue());
                    slimGroup.add(entry.getKey(), spec);
                    collectModel(name, entry.getKey(), spec, models);
                }
                inputs.add(group, slimGroup);
            }
            out.add("inputs", inputs);
        }
        if (def.has("output") && def.get("output").isJsonArray()) {
            out.add("output", def.getAsJsonArray("output").deepCopy());
        }
        if (def.has("output_name") && def.get("output_name").isJsonArray()) {
            out.add("outputName", def.getAsJsonArray("output_name").deepCopy());
        }
        return out;
    }

    private static void collectModel(String node, String input, JsonObject spec, JsonArray models) {
        if (!spec.has("choices") || !spec.get("choices").isJsonArray()) return;
        String lower = input.toLowerCase();
        if (!(lower.contains("ckpt") || lower.contains("checkpoint")
                || lower.contains("model") || lower.contains("lora")
                || lower.contains("vae") || lower.contains("unet")
                || lower.contains("clip") || lower.contains("control")
                || lower.contains("embedding") || lower.contains("style"))) {
            return;
        }
        JsonObject item = new JsonObject();
        item.addProperty("node", node);
        item.addProperty("input", input);
        item.add("choices", spec.getAsJsonArray("choices").deepCopy());
        if (spec.has("optionCount")) item.addProperty("optionCount", spec.get("optionCount").getAsInt());
        models.add(item);
    }

    /** 精简输入定义：类型、默认值、范围、COMBO 选项（最多 40 个）。 */
    private static JsonObject slimSpec(JsonElement element) {
        JsonObject out = new JsonObject();
        if (element == null || !element.isJsonArray() || element.getAsJsonArray().isEmpty()) {
            out.addProperty("type", "UNKNOWN");
            return out;
        }
        JsonArray spec = element.getAsJsonArray();
        JsonElement typeElement = spec.get(0);
        JsonObject options = spec.size() > 1 && spec.get(1).isJsonObject()
                ? spec.get(1).getAsJsonObject() : new JsonObject();
        JsonArray choices = null;
        String type;
        if (typeElement.isJsonArray()) {
            type = "COMBO";
            choices = typeElement.getAsJsonArray();
        } else if (typeElement.isJsonPrimitive()) {
            type = typeElement.getAsString();
            if (options.has("options") && options.get("options").isJsonArray()) {
                choices = options.getAsJsonArray("options");
            }
        } else {
            type = "UNKNOWN";
        }
        out.addProperty("type", type);
        for (String key : List.of("default", "min", "max", "step", "round",
                "multiline", "dynamic", "control_after_generate")) {
            if (options.has(key)) out.add(key, options.get(key).deepCopy());
        }
        if (choices != null) {
            out.addProperty("optionCount", choices.size());
            JsonArray slim = new JsonArray();
            for (int i = 0; i < choices.size() && i < 40; i++) {
                JsonElement choice = choices.get(i);
                if (choice.isJsonPrimitive()) slim.add(choice.getAsString());
            }
            out.add("choices", slim);
        }
        return out;
    }

    private static boolean matches(String name, List<String> filters) {
        String lower = name.toLowerCase();
        for (String filter : filters) {
            if (lower.contains(filter)) return true;
        }
        return false;
    }

    private static boolean isOutputNode(JsonObject def) {
        return def.has("output_node") && def.get("output_node").isJsonPrimitive()
                && def.get("output_node").getAsBoolean();
    }

    // ---------------------------------------------------------------- submit ----

    private JsonObject submit(String baseUrl, JsonObject args) throws Exception {
        JsonElement workflow = args.has("workflow") ? args.get("workflow") : null;
        if (workflow == null || workflow.isJsonNull()) {
            return error("invalid_params", "submit 需要 workflow（API 格式或含 nodes/links 的 UI 格式）");
        }
        if (workflow.isJsonPrimitive() && workflow.getAsJsonPrimitive().isString()) {
            try {
                workflow = JsonParser.parseString(workflow.getAsString());
            } catch (Exception e) {
                return error("invalid_params", "workflow 字符串不是合法 JSON：" + e.getMessage());
            }
        }
        JsonObject objectInfo = transport.get(baseUrl + "/object_info");
        JsonObject prompt = ComfyWorkflow.toApiPrompt(workflow, objectInfo);

        JsonObject body = new JsonObject();
        body.add("prompt", prompt);
        body.addProperty("client_id", UUID.randomUUID().toString());
        JsonObject response = transport.post(baseUrl + "/prompt", body);
        String promptId = text(response, "prompt_id");
        if (promptId == null) {
            String detail = response.has("error") ? response.get("error").toString()
                    : response.toString();
            return error("invalid_params", "ComfyUI 拒绝了工作流：" + truncate(detail, 800));
        }
        return poll(baseUrl, promptId, timeoutMillis(args), "submit");
    }

    private JsonObject history(String baseUrl, JsonObject args) throws Exception {
        String promptId = MediaArgs.text(args, "promptId");
        if (promptId == null) {
            return error("invalid_params", "history 需要 promptId（submit 返回的那个）");
        }
        return poll(baseUrl, promptId, timeoutMillis(args), "history");
    }

    private long timeoutMillis(JsonObject args) {
        Integer seconds = MediaArgs.intValue(args, "timeoutSeconds");
        if (seconds == null) return defaultTimeoutMillis;
        return Math.max(1, Math.min(600, seconds)) * 1000L;
    }

    private JsonObject poll(String baseUrl, String promptId, long timeoutMillis, String action)
            throws Exception {
        long start = System.currentTimeMillis();
        String url = baseUrl + "/history/" + encode(promptId);
        while (true) {
            JsonObject history = transport.get(url);
            if (history.has(promptId) && history.get(promptId).isJsonObject()) {
                JsonObject entry = history.getAsJsonObject(promptId);
                String failure = failureOf(entry);
                if (failure != null) {
                    return failed(baseUrl, promptId, failure);
                }
                JsonObject outputs = entry.has("outputs") && entry.get("outputs").isJsonObject()
                        ? entry.getAsJsonObject("outputs") : new JsonObject();
                if (!outputs.isEmpty()) {
                    JsonArray parsed = parseOutputs(outputs, baseUrl);
                    JsonObject out = done(baseUrl, promptId, start, parsed);
                    out.addProperty("action", action);
                    return out;
                }
                if (completed(entry)) {
                    JsonObject out = done(baseUrl, promptId, start, new JsonArray());
                    out.addProperty("action", action);
                    out.addProperty("message",
                            "ComfyUI 工作流已完成，但没有返回可识别的图片/视频输出；"
                                    + "确认工作流最后连到 SaveImage/SaveAnimatedWEBP 等输出节点");
                    return out;
                }
            }
            long remaining = timeoutMillis - (System.currentTimeMillis() - start);
            if (remaining <= 0) {
                JsonObject out = new JsonObject();
                out.addProperty("status", "pending");
                out.addProperty("action", action);
                out.addProperty("promptId", promptId);
                out.addProperty("baseUrl", baseUrl);
                out.addProperty("elapsedMs", System.currentTimeMillis() - start);
                out.addProperty("message",
                        "ComfyUI 仍在执行；用 action=history 与同一个 promptId 继续查，不要重复提交");
                return out;
            }
            Thread.sleep(Math.min(pollIntervalMillis, Math.max(1, remaining)));
        }
    }

    private static JsonObject done(String baseUrl, String promptId, long start,
                                   JsonArray outputs) {
        JsonObject out = new JsonObject();
        out.addProperty("status", "done");
        out.addProperty("promptId", promptId);
        out.addProperty("baseUrl", baseUrl);
        out.addProperty("elapsedMs", System.currentTimeMillis() - start);
        out.addProperty("count", outputs.size());
        out.add("outputs", outputs);
        if (outputs.isEmpty()) {
            out.addProperty("message", "工作流完成但没有文件产物");
        } else {
            out.addProperty("message", "产物 URL 由 ComfyUI 提供；需要进 Studio 素材库时再走生成工具");
        }
        return out;
    }

    private static JsonObject failed(String baseUrl, String promptId, String message) {
        JsonObject out = new JsonObject();
        out.addProperty("error", "provider_unavailable");
        out.addProperty("status", "failed");
        out.addProperty("promptId", promptId);
        out.addProperty("baseUrl", baseUrl);
        out.addProperty("message", message);
        return out;
    }

    private static JsonArray parseOutputs(JsonObject outputs, String baseUrl) {
        JsonArray out = new JsonArray();
        for (Map.Entry<String, JsonElement> nodeEntry : outputs.entrySet()) {
            if (!nodeEntry.getValue().isJsonObject()) continue;
            JsonObject node = nodeEntry.getValue().getAsJsonObject();
            for (Map.Entry<String, JsonElement> kindEntry : node.entrySet()) {
                if (!kindEntry.getValue().isJsonArray()) continue;
                for (JsonElement element : kindEntry.getValue().getAsJsonArray()) {
                    if (!element.isJsonObject()) continue;
                    JsonObject item = element.getAsJsonObject();
                    String filename = text(item, "filename");
                    if (filename == null) continue;
                    String subfolder = item.has("subfolder")
                            && !item.get("subfolder").isJsonNull()
                            ? item.get("subfolder").getAsString() : "";
                    String type = item.has("type") && !item.get("type").isJsonNull()
                            ? item.get("type").getAsString() : "output";
                    JsonObject file = new JsonObject();
                    file.addProperty("nodeId", nodeEntry.getKey());
                    file.addProperty("kind", kindEntry.getKey());
                    file.addProperty("filename", filename);
                    file.addProperty("subfolder", subfolder);
                    file.addProperty("type", type);
                    if (item.has("format")) {
                        file.add("format", item.get("format").deepCopy());
                    }
                    if (item.has("frame_rate")) file.add("frame_rate",
                            item.get("frame_rate").deepCopy());
                    file.addProperty("url", baseUrl + "/view?filename=" + encode(filename)
                            + "&subfolder=" + encode(subfolder) + "&type=" + encode(type));
                    out.add(file);
                }
            }
        }
        return out;
    }

    /** 从 /history 的 status.messages 里提取执行错误。 */
    private static String failureOf(JsonObject entry) {
        if (!entry.has("status") || !entry.get("status").isJsonObject()) return null;
        JsonObject status = entry.getAsJsonObject("status");
        String statusStr = text(status, "status_str");
        boolean failed = "error".equals(statusStr);
        if (status.has("completed") && status.get("completed").isJsonPrimitive()
                && status.get("completed").getAsBoolean()) {
            return null;
        }
        if (!failed) return null;

        String detail = null;
        if (status.has("messages") && status.get("messages").isJsonArray()) {
            for (JsonElement element : status.getAsJsonArray("messages")) {
                if (!element.isJsonArray() || element.getAsJsonArray().size() < 2) continue;
                JsonArray message = element.getAsJsonArray();
                String type = message.get(0).isJsonPrimitive()
                        ? message.get(0).getAsString() : "";
                JsonObject data = message.get(1).isJsonObject()
                        ? message.get(1).getAsJsonObject() : new JsonObject();
                for (String key : List.of("exception_message", "display_node",
                        "node_id", "message")) {
                    if (data.has(key) && !data.get(key).isJsonNull()) {
                        detail = data.get(key).getAsString();
                        break;
                    }
                }
                if (detail != null && !detail.isBlank()) {
                    return "ComfyUI 工作流执行失败（" + type + "）：" + truncate(detail, 600);
                }
            }
        }
        return "ComfyUI 工作流执行失败（status=error）";
    }

    private static boolean completed(JsonObject entry) {
        if (!entry.has("status") || !entry.get("status").isJsonObject()) return false;
        JsonObject status = entry.getAsJsonObject("status");
        if (status.has("completed") && status.get("completed").isJsonPrimitive()
                && status.get("completed").getAsBoolean()) {
            return true;
        }
        return "success".equals(text(status, "status_str"));
    }

    // ---------------------------------------------------------------- helpers ---

    private static JsonObject error(String code, String message) {
        JsonObject out = new JsonObject();
        out.addProperty("error", code);
        out.addProperty("message", message);
        return out;
    }

    private static int clamp(Integer value, int fallback, int min, int max) {
        if (value == null) return fallback;
        return Math.max(min, Math.min(max, value));
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }

    private static void addIfPresent(JsonObject object, String key, String value) {
        if (value != null && !value.isBlank()) object.addProperty(key, value);
    }

    private static String truncate(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }

    private static String text(JsonObject object, String field) {
        if (object == null || !object.has(field) || object.get(field).isJsonNull()
                || !object.get(field).isJsonPrimitive()) {
            return null;
        }
        String value = object.get(field).getAsString();
        return value == null || value.isBlank() ? null : value;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
