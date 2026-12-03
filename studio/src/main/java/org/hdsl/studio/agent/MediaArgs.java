package org.hdsl.studio.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.hdsl.studio.job.JobEngine;
import org.hdsl.studio.provider.Capability;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.provider.ModelKinds;
import org.hdsl.studio.provider.ModelSpec;

/**
 * 生成类工具共用的参数解析/校验：provider/model、时长、参考素材。
 *
 * <p>规则（docs/studio.md §4.3）：
 * <ul>
 *   <li>provider 与 model 必须成对出现；都不填才沿用会话默认媒体模型；</li>
 *   <li>模型类型（图片/视频）必须和任务类型一致，且供应商真的支持该能力；</li>
 *   <li>校验必须发生在创建任务之前——参数错时一个任务都不能建。</li>
 * </ul>
 */
final class MediaArgs {

    static final String IMAGE = "image";
    static final String VIDEO = "video";
    static final String DRAFT = "draft";
    static final String FINAL = "final";

    /** 供工具返回的规范错误：code 与可读 message。 */
    static final class Invalid extends Exception {
        final String code;

        Invalid(String code, String message) {
            super(message);
            this.code = code;
        }

        static Invalid params(String message) {
            return new Invalid("invalid_params", message);
        }

        /** 没选媒体模型（沿用会话默认也拿不到）时的既有错误码。 */
        static Invalid modelRequired() {
            return new Invalid("media_model_required",
                    "还没有选择媒体模型。请在输入条的「媒体模型」下拉里选一个（"
                            + "「内置演示」只画本地占位图），或用 media_model 显式切换。");
        }

        JsonObject toJson() {
            JsonObject err = new JsonObject();
            err.addProperty("error", code);
            err.addProperty("message", getMessage());
            return err;
        }
    }

    /** 一次生成使用的供应商/模型及其类型。 */
    record Choice(String provider, String model, String kind) {
        boolean video() {
            return VIDEO.equals(kind);
        }
    }

    private MediaArgs() {
    }

    static String text(JsonObject args, String key) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()
                || !args.get(key).isJsonPrimitive()) return null;
        String value = args.get(key).getAsString();
        return value == null || value.isBlank() ? null : value.strip();
    }

    static Integer intValue(JsonObject args, String key) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()
                || !args.get(key).isJsonPrimitive()) return null;
        try {
            return args.get(key).getAsInt();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 解析并校验 provider/model：显式参数优先，否则会话默认；模型类型必须与
     * {@code requiredKind} 一致（null 表示图片/视频均可）。
     */
    static Choice resolve(JobEngine engine, Tool.ToolContext ctx, JsonObject args,
                          String requiredKind) throws Invalid {
        String provider = text(args, "provider");
        String model = text(args, "model");
        if ((provider == null) != (model == null)) {
            throw Invalid.params("provider 与 model 必须成对提供；两个都不填才沿用会话默认媒体模型。");
        }
        if (provider == null) {
            provider = ctx.mediaProvider();
            model = ctx.mediaModel();
        }
        if (provider == null || provider.isBlank() || model == null || model.isBlank()) {
            throw Invalid.modelRequired();
        }
        MediaProvider media = engine.provider(provider);
        if (media == null) {
            throw Invalid.params("未知供应商：" + provider + "（可选 " + engine.providerIds() + "）");
        }
        String kind = kindOf(media, model);
        if (!IMAGE.equals(kind) && !VIDEO.equals(kind)) {
            throw Invalid.params("模型 " + provider + "/" + model
                    + " 不是图片或视频模型，不能用于生成任务。");
        }
        if (requiredKind != null && !requiredKind.equals(kind)) {
            throw Invalid.params("模型类型不匹配：" + provider + "/" + model + " 是"
                    + (IMAGE.equals(kind) ? "图片" : "视频") + "模型，但当前任务需要"
                    + (IMAGE.equals(requiredKind) ? "图片" : "视频") + "模型。");
        }
        if (!supports(media, kind)) {
            throw Invalid.params("供应商 " + provider + " 不支持"
                    + (IMAGE.equals(kind) ? "图片" : "视频") + "生成，不能使用模型 " + model + "。");
        }
        return new Choice(provider, model, kind);
    }

    /** 模型类型：优先按 id 分类，分类不出时用供应商的 ModelSpec 定价单位兜底。 */
    static String kindOf(MediaProvider provider, String model) {
        String kind = ModelKinds.classify(model);
        if (!ModelKinds.UNKNOWN.equals(kind)) return kind;
        ModelSpec spec = provider.model(model);
        if (spec == null || spec.pricing() == null) return ModelKinds.UNKNOWN;
        String unit = spec.pricing().unit() == null ? "" : spec.pricing().unit();
        if ("second".equals(unit)) return VIDEO;
        if ("image".equals(unit)) return IMAGE;
        JsonObject props = spec.inputSchema() != null && spec.inputSchema().has("properties")
                && spec.inputSchema().get("properties").isJsonObject()
                ? spec.inputSchema().getAsJsonObject("properties") : new JsonObject();
        if (props.has("duration") || props.has("seconds") || props.has("resolution")) {
            return VIDEO;
        }
        return ModelKinds.UNKNOWN;
    }

    private static boolean supports(MediaProvider provider, String kind) {
        Set<Capability> caps = provider.capabilities();
        if (caps == null) return false;
        if (IMAGE.equals(kind)) {
            return caps.contains(Capability.T2I) || caps.contains(Capability.I2I)
                    || caps.contains(Capability.INPAINT) || caps.contains(Capability.OUTPAINT)
                    || caps.contains(Capability.MATTING) || caps.contains(Capability.ERASE)
                    || caps.contains(Capability.RELIGHT) || caps.contains(Capability.UPSCALE);
        }
        return caps.contains(Capability.T2V) || caps.contains(Capability.I2V)
                || caps.contains(Capability.FLF2V) || caps.contains(Capability.V2V);
    }

    /** 时长（秒）：duration 优先，兼容 durationSeconds（以及供应商常见的 seconds）。 */
    static Integer duration(JsonObject args) throws Invalid {
        Integer value = intValue(args, "duration");
        if (value == null) value = intValue(args, "durationSeconds");
        if (value == null) value = intValue(args, "seconds");
        if (value == null) return null;
        if (value < 1 || value > 60) {
            throw Invalid.params("duration 必须在 1–60 秒之间，收到 " + value + "。");
        }
        return value;
    }

    /** 质量档位：只认 draft/final，缺省 final。 */
    static String quality(JsonObject args) throws Invalid {
        String quality = text(args, "quality");
        if (quality == null) return FINAL;
        if (!DRAFT.equals(quality) && !FINAL.equals(quality)) {
            throw Invalid.params("quality 只能是 draft 或 final，收到 " + quality + "。");
        }
        return quality;
    }

    /** 负面提示词：negativePrompt 优先，兼容 negative_prompt / negative。 */
    static String negative(JsonObject args) {
        String value = text(args, "negativePrompt");
        if (value == null) value = text(args, "negative_prompt");
        if (value == null) value = text(args, "negative");
        return value;
    }

    /**
     * 供应商没有统一键名：千问/百炼/ComfyUI 读 negative，其余常见写法是
     * negative_prompt；两个都写，request_json 里也能看到明确的 negative_prompt。
     */
    static void putNegative(JsonObject params, String negative) {
        if (negative == null || negative.isBlank()) return;
        params.addProperty("negative_prompt", negative);
        params.addProperty("negative", negative);
    }

    static long seed(JsonObject args) {
        Integer seed = intValue(args, "seed");
        return seed == null ? -1 : seed;
    }

    /**
     * 参考素材：既接受 [{assetId, role}]，也接受 ["assetId"]（role 默认 subject）。
     * role 保持调用方给的值，原样传给每条任务（first 首帧 / subject 参考）。
     */
    static List<MediaProvider.Reference> references(JsonObject args) throws Invalid {
        if (args == null || !args.has("references") || args.get("references").isJsonNull()) {
            return List.of();
        }
        JsonElement raw = args.get("references");
        if (!raw.isJsonArray()) {
            throw Invalid.params("references 必须是数组：[{assetId, role}] 或 [assetId]。");
        }
        List<MediaProvider.Reference> out = new ArrayList<>();
        int sort = 0;
        for (JsonElement el : raw.getAsJsonArray()) {
            String assetId = null;
            String role = "subject";
            double weight = 1.0;
            if (el.isJsonPrimitive()) {
                assetId = el.getAsString();
            } else if (el.isJsonObject()) {
                JsonObject item = el.getAsJsonObject();
                assetId = text(item, "assetId");
                if (assetId == null) assetId = text(item, "id");
                String given = text(item, "role");
                if (given != null) role = given;
                if (item.has("weight") && item.get("weight").isJsonPrimitive()) {
                    try {
                        weight = item.get("weight").getAsDouble();
                    } catch (Exception ignored) {
                    }
                }
            }
            if (assetId == null || assetId.isBlank()) {
                throw Invalid.params("references 第 " + (sort + 1) + " 项缺少 assetId。");
            }
            if (!Set.of("subject", "style", "motion", "camera", "audio", "first", "last")
                    .contains(role)) {
                throw Invalid.params("references[" + sort + "].role 不合法：" + role);
            }
            out.add(new MediaProvider.Reference(assetId.strip(), role, weight, sort++));
        }
        return out;
    }

    /** references 的 JSON Schema，供 image/video/storyboard 共用。 */
    static JsonObject referencesSchema() {
        JsonObject refs = new JsonObject();
        refs.addProperty("type", "array");
        refs.addProperty("description",
                "带角色的参考素材：[{assetId, role: first|subject}]；也接受 assetId 字符串数组"
                        + "（role 默认 subject）。role=first 会作为首帧传给供应商。");
        JsonObject item = new JsonObject();
        item.addProperty("type", "object");
        JsonObject itemProps = new JsonObject();
        itemProps.add("assetId", stringProp("素材 id"));
        itemProps.add("role", stringProp("first 首帧 / subject 主体参考（兼容 style/motion/camera/audio/last）"));
        item.add("properties", itemProps);
        refs.add("items", item);
        return refs;
    }

    static JsonObject stringProp(String description) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "string");
        o.addProperty("description", description);
        return o;
    }

    static JsonObject enumProp(String description, String... values) {
        JsonObject o = stringProp(description);
        JsonArray arr = new JsonArray();
        for (String v : values) arr.add(v);
        o.add("enum", arr);
        return o;
    }

    /** 给视频任务补上供应商各自认的时长键：duration 与 seconds 同时写。 */
    static void putDuration(JsonObject params, Integer duration) {
        if (duration == null) return;
        params.addProperty("duration", duration);
        params.addProperty("seconds", duration);
    }
}
