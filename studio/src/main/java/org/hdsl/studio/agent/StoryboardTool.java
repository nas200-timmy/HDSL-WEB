package org.hdsl.studio.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
import org.hdsl.studio.job.JobEngine;
import org.hdsl.studio.job.JobEngine.JobView;
import org.hdsl.studio.llm.LlmService;
import org.hdsl.studio.provider.MediaProvider;

/**
 * storyboard_plan（docs/studio.md §4.3）：需求 → 分镜 → 逐镜生成。
 *
 * <p>LLM 只负责"没有逐镜脚本时"拆镜；调用方可以直接给 scenes（字符串数组或
 * [{prompt, durationSeconds, negativePrompt, seed}]），工具不再二次改写镜头。
 * 每个镜头的生成参数（provider/model/duration/size/quality/references/seed）由
 * 本次调用显式决定，缺省才回落到会话默认媒体模型。模型类型决定镜头是出图
 * （T2I）还是出视频（T2V）——校验与估价在任何任务创建之前完成。
 */
public final class StoryboardTool implements Tool {

    private static final int DEFAULT_VIDEO_SECONDS = 5;
    private static final int MAX_SCENES = 8;

    private final LlmService llm;
    private final JobEngine engine;

    public StoryboardTool(LlmService llm, JobEngine engine) {
        this.llm = llm;
        this.engine = engine;
    }

    @Override public String name() { return "storyboard_plan"; }
    @Override public boolean costsMoney() { return true; }

    @Override
    public String description() {
        return "把需求拆成分镜并逐镜生成。scenes 可以是镜头数（2–8，自动拆 concept），"
                + "也可以直接给逐镜脚本：字符串数组或 [{prompt, durationSeconds, negativePrompt, seed}]；"
                + "给了场景列表就不再自动拆。provider/model 决定逐镜模型（不填沿用会话默认）；"
                + "图片模型逐镜出图，视频模型逐镜出视频。duration/durationSeconds 是单镜秒数，"
                + "totalDuration 是整批总秒数（按镜头均分）；size/quality/negativePrompt/seed 逐镜固定；"
                + "references 里的素材按 role 原样传给每条任务（first 首帧 / subject 参考）。"
                + "返回会回显 resolvedProvider/resolvedModel 与实际采用的逐镜时长。";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject schema = Tool.objectSchema();
        var props = schema.getAsJsonObject("properties");
        props.add("concept", Tool.stringProp("一句话需求；给 scenes 数组时可省略"));
        props.add("scenes", scenesSchema());
        props.add("provider", Tool.stringProp("媒体供应商 id（与 model 一起给；都不填用会话默认）"));
        props.add("model", Tool.stringProp("媒体模型 id（图片/视频均可，按类型逐镜生成）"));
        props.add("duration", Tool.intProp("单镜时长（秒）", 1, 60, DEFAULT_VIDEO_SECONDS));
        props.add("durationSeconds", Tool.intProp("duration 的别名（单镜秒数）", 1, 60,
                DEFAULT_VIDEO_SECONDS));
        props.add("totalDuration", Tool.intProp("整批总时长（秒），按镜头均分", 1, 600,
                DEFAULT_VIDEO_SECONDS * 4));
        props.add("size", Tool.stringProp("尺寸，如 1024x1024 / 1280x720"));
        props.add("quality", MediaArgs.enumProp("档位：draft 草稿（快而廉）/ final 正式",
                "final", "draft"));
        props.add("negativePrompt", Tool.stringProp("负面提示词（逐镜透传 negative_prompt）"));
        props.add("references", MediaArgs.referencesSchema());
        props.add("seed", Tool.intProp("种子，-1 随机", -1, Integer.MAX_VALUE, -1));
        return schema;
    }

    private static JsonObject scenesSchema() {
        JsonObject scenes = new JsonObject();
        scenes.addProperty("description", "镜头数（2–8，自动拆 concept），或逐镜脚本数组。"
                + "字符串数组直接用；对象数组支持 prompt/durationSeconds/negativePrompt/seed。");
        JsonArray oneOf = new JsonArray();

        JsonObject integer = new JsonObject();
        integer.addProperty("type", "integer");
        integer.addProperty("minimum", 2);
        integer.addProperty("maximum", MAX_SCENES);
        oneOf.add(integer);

        JsonObject object = new JsonObject();
        object.addProperty("type", "object");
        JsonObject objectProps = new JsonObject();
        objectProps.add("prompt", Tool.stringProp("这一镜的提示词"));
        objectProps.add("durationSeconds", Tool.intProp("这一镜的秒数", 1, 60,
                DEFAULT_VIDEO_SECONDS));
        objectProps.add("negativePrompt", Tool.stringProp("这一镜的负面提示词"));
        objectProps.add("seed", Tool.intProp("这一镜的种子", -1, Integer.MAX_VALUE, -1));
        object.add("properties", objectProps);
        JsonArray objectRequired = new JsonArray();
        objectRequired.add("prompt");
        object.add("required", objectRequired);

        JsonObject array = new JsonObject();
        array.addProperty("type", "array");
        JsonObject items = new JsonObject();
        JsonArray itemAny = new JsonArray();
        JsonObject stringItem = new JsonObject();
        stringItem.addProperty("type", "string");
        itemAny.add(stringItem);
        itemAny.add(object);
        items.add("anyOf", itemAny);
        array.add("items", items);
        array.addProperty("minItems", 1);
        array.addProperty("maxItems", MAX_SCENES);
        oneOf.add(array);

        scenes.add("anyOf", oneOf);
        return scenes;
    }

    @Override
    public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
        // ---- 镜头来源：显式逐镜脚本优先，没有才让 LLM 拆 concept ----
        JsonArray given = null;
        int requested = 4;
        JsonElement scenesArg = args.get("scenes");
        if (scenesArg != null && !scenesArg.isJsonNull()) {
            if (scenesArg.isJsonArray()) {
                given = scenesArg.getAsJsonArray();
                if (given.isEmpty()) {
                    return MediaArgs.Invalid.params("scenes 不能是空数组").toJson();
                }
                if (given.size() > MAX_SCENES) {
                    return MediaArgs.Invalid.params("scenes 最多 " + MAX_SCENES + " 个镜头").toJson();
                }
                requested = given.size();
            } else if (scenesArg.isJsonPrimitive()
                    && scenesArg.getAsJsonPrimitive().isNumber()) {
                requested = Math.max(2, Math.min(MAX_SCENES, scenesArg.getAsInt()));
            } else {
                return MediaArgs.Invalid.params(
                        "scenes 只能是镜头数（2–8）或逐镜脚本数组").toJson();
            }
        }
        String concept = MediaArgs.text(args, "concept");
        if (given == null && concept == null) {
            return MediaArgs.Invalid.params(
                    "需要 concept（自动拆镜）或 scenes 数组（直接给逐镜脚本）。").toJson();
        }

        // ---- 参数校验必须先于 LLM 拆镜与任务创建 ----
        MediaArgs.Choice choice;
        String quality;
        Integer duration;
        Integer totalDuration;
        List<MediaProvider.Reference> references;
        long seed;
        String negative;
        try {
            choice = MediaArgs.resolve(engine, ctx, args, null);
            quality = MediaArgs.quality(args);
            duration = MediaArgs.duration(args);
            totalDuration = MediaArgs.intValue(args, "totalDuration");
            if (totalDuration != null && (totalDuration < 1 || totalDuration > 600)) {
                throw MediaArgs.Invalid.params(
                        "totalDuration 必须在 1–600 秒之间，收到 " + totalDuration + "。");
            }
            if (given != null && totalDuration != null && totalDuration < given.size()) {
                throw MediaArgs.Invalid.params("totalDuration（" + totalDuration
                        + " 秒）小于镜头数（" + given.size() + "），每个镜头至少 1 秒。");
            }
            references = MediaArgs.references(args);
            seed = MediaArgs.seed(args);
            negative = MediaArgs.negative(args);
        } catch (MediaArgs.Invalid e) {
            return e.toJson();
        }

        JsonArray shots;
        if (given != null) {
            shots = given;
        } else {
            shots = splitWithLlm(concept, requested);
            if (shots == null) {
                JsonObject err = new JsonObject();
                err.addProperty("error", "invalid_params");
                err.addProperty("message", "分镜解析失败：模型没有返回合法的 JSON 数组");
                return err;
            }
        }
        if (shots.isEmpty()) {
            return MediaArgs.Invalid.params("没有可生成的镜头").toJson();
        }
        if (totalDuration != null && totalDuration < shots.size()) {
            return MediaArgs.Invalid.params("totalDuration（" + totalDuration
                    + " 秒）小于镜头数（" + shots.size() + "），每个镜头至少 1 秒。").toJson();
        }

        List<JsonObject> prompts = new ArrayList<>();
        for (int index = 0; index < shots.size(); index++) {
            JsonObject normalized = normalizeShot(shots.get(index), index);
            if (normalized == null) {
                return MediaArgs.Invalid.params("scenes[" + index + "] 缺少非空 prompt").toJson();
            }
            prompts.add(normalized);
        }

        int shotCount = prompts.size();
        String size = MediaArgs.text(args, "size") == null
                ? (choice.video() ? "1280x720" : "1024x1024") : MediaArgs.text(args, "size");
        String batchId = "storyboard-" + java.util.UUID.randomUUID();
        String kind = choice.video() ? "T2V" : "T2I";
        JsonArray out = new JsonArray();
        long totalCents = 0;
        int actualTotalDuration = 0;
        for (int index = 0; index < shotCount; index++) {
            JsonObject shot = prompts.get(index);
            String shotPrompt = shot.get("prompt").getAsString();
            Integer shotDuration = null;
            String shotNegative = negative;
            long shotSeed = seed;
            if (shot.has("durationSeconds")) {
                shotDuration = shot.get("durationSeconds").getAsInt();
                if (shotDuration < 1 || shotDuration > 60) {
                    return MediaArgs.Invalid.params("scenes[" + index
                            + "].durationSeconds 必须在 1–60 秒之间").toJson();
                }
            }
            if (shot.has("negativePrompt")) {
                shotNegative = shot.get("negativePrompt").getAsString();
            }
            if (shot.has("seed")) shotSeed = shot.get("seed").getAsLong();
            if (choice.video()) {
                if (shotDuration == null && totalDuration != null) {
                    shotDuration = distributedDuration(totalDuration, shotCount, index);
                }
                if (shotDuration == null) {
                    shotDuration = duration == null ? DEFAULT_VIDEO_SECONDS : duration;
                }
                actualTotalDuration += shotDuration;
            }

            JsonObject params = new JsonObject();
            params.addProperty("prompt", shotPrompt);
            params.addProperty("size", size);
            params.addProperty("quality", quality);
            params.addProperty("n", 1);
            if (choice.video()) MediaArgs.putDuration(params, shotDuration);
            MediaArgs.putNegative(params, shotNegative);
            if (shotSeed >= 0) params.addProperty("seed", shotSeed);
            JobView job;
            try {
                job = engine.submit(ctx.projectId(), ctx.identity().id(), "agent", kind,
                        choice.provider(), choice.model(), params, references,
                        batchId + "-" + index);
            } catch (JobEngine.JobException e) {
                JsonObject err = new JsonObject();
                err.addProperty("error", e.code());
                err.addProperty("message", e.getMessage());
                // 失败前已创建的镜头保留（回执里带已建任务），避免"钱花了但看不见"。
                if (!out.isEmpty()) err.add("scenes", out);
                return err;
            }
            totalCents += job.costEstimate();
            JsonObject s = new JsonObject();
            s.addProperty("shot", shot.has("shot") ? shot.get("shot").getAsInt() : index + 1);
            s.addProperty("prompt", shotPrompt);
            s.addProperty("jobId", job.id());
            s.addProperty("state", job.state().name());
            s.addProperty("provider", choice.provider());
            s.addProperty("model", choice.model());
            s.addProperty("resolvedProvider", choice.provider());
            s.addProperty("resolvedModel", choice.model());
            s.addProperty("kind", kind);
            s.addProperty("size", size);
            s.addProperty("quality", quality);
            if (choice.video()) s.addProperty("durationSeconds", shotDuration);
            if (shotNegative != null && !shotNegative.isBlank()) {
                s.addProperty("negativePrompt", shotNegative);
            }
            if (shotSeed >= 0) s.addProperty("seed", shotSeed);
            s.addProperty("references", references.size());
            s.addProperty("costCents", job.costEstimate());
            out.add(s);
        }
        JsonObject result = new JsonObject();
        result.add("scenes", out);
        result.addProperty("batchId", batchId);
        result.addProperty("provider", choice.provider());
        result.addProperty("model", choice.model());
        result.addProperty("resolvedProvider", choice.provider());
        result.addProperty("resolvedModel", choice.model());
        result.addProperty("kind", kind);
        result.addProperty("size", size);
        result.addProperty("quality", quality);
        if (choice.video()) {
            // 回传实际采用值：首镜秒数 + 全部镜头求和；totalDuration 是请求值时另存。
            int firstDuration = out.isEmpty() ? DEFAULT_VIDEO_SECONDS
                    : out.get(0).getAsJsonObject().get("durationSeconds").getAsInt();
            result.addProperty("durationSeconds", firstDuration);
            result.addProperty("totalDuration", actualTotalDuration);
            if (totalDuration != null) result.addProperty("requestedTotalDuration", totalDuration);
        }
        if (negative != null && !negative.isBlank()) result.addProperty("negativePrompt", negative);
        if (seed >= 0) result.addProperty("seed", seed);
        result.addProperty("references", references.size());
        result.addProperty("totalCostCents", totalCents);
        result.addProperty("howToView", "每个镜头可用 asset_view(jobId=...) 查看产物，"
                + "或 asset_search 找本批次素材。");
        return result;
    }

    /** 统一逐镜脚本：字符串 → prompt；对象保留 durationSeconds/negativePrompt/seed/shot。 */
    private static JsonObject normalizeShot(JsonElement el, int index) {
        JsonObject shot = new JsonObject();
        if (el.isJsonPrimitive()) {
            String prompt = el.getAsString();
            if (prompt == null || prompt.isBlank()) return null;
            shot.addProperty("prompt", prompt.strip());
            return shot;
        }
        if (!el.isJsonObject()) return null;
        JsonObject given = el.getAsJsonObject();
        String prompt = MediaArgs.text(given, "prompt");
        if (prompt == null) return null;
        shot.addProperty("prompt", prompt);
        Integer seconds = MediaArgs.intValue(given, "durationSeconds");
        if (seconds == null) seconds = MediaArgs.intValue(given, "duration");
        if (seconds != null) shot.addProperty("durationSeconds", seconds);
        String negative = MediaArgs.negative(given);
        if (negative != null) shot.addProperty("negativePrompt", negative);
        Integer shotSeed = MediaArgs.intValue(given, "seed");
        if (shotSeed != null) shot.addProperty("seed", shotSeed);
        Integer shotNo = MediaArgs.intValue(given, "shot");
        shot.addProperty("shot", shotNo == null ? index + 1 : shotNo);
        return shot;
    }

    /** 把整批总秒数均分到每个镜头，余数优先给前面的镜头，保证总和不变。 */
    private static int distributedDuration(int total, int count, int index) {
        int base = total / count;
        int remainder = total % count;
        return Math.max(1, base + (index < remainder ? 1 : 0));
    }

    private JsonArray splitWithLlm(String concept, int scenes) {
        JsonArray messages = new JsonArray();
        JsonObject sys = new JsonObject();
        sys.addProperty("role", "system");
        sys.addProperty("content",
                "你是分镜导演。把需求拆成 N 个镜头，每个镜头一句生成提示词（中文，"
                        + "主体/场景/构图/光影齐全）。只输出 JSON 数组，每个元素"
                        + " {\"shot\": 镜号, \"prompt\": \"...\"}，不要别的字。");
        messages.add(sys);
        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.addProperty("content", "需求：" + concept + "\n镜头数：" + scenes);
        messages.add(user);
        try {
            LlmService.LlmReply reply = llm.chat(null, messages, null, t -> {});
            String text = reply.content().strip();
            if (text.startsWith("```")) {
                text = text.replaceAll("^```(json)?\\s*", "").replaceAll("\\s*```$", "");
            }
            return JsonParser.parseString(text).getAsJsonArray();
        } catch (Exception e) {
            return null;
        }
    }
}
