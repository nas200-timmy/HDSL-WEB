package org.hdsl.studio.provider;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 从模型 id 判断它是干什么的。
 *
 * <p>供应商的 /models 往往把文本、图片、视频、语音混在一个列表里（百炼 191 个、
 * Token Plan 23 个都是这样）。Studio 的媒体选择器只该看到当前模式能用的，
 * 所以拉回来先分类，再按 kind 过滤。
 *
 * <p>规则是启发式的（各家命名不统一），顺序很重要：先语音、再视频、再图片、
 * 最后文本，避免 "qwen-image" 被当成文本、"wan2.7-image" 被当成视频。
 */
public final class ModelKinds {

    public static final String IMAGE = "image";
    public static final String VIDEO = "video";
    public static final String AUDIO = "audio";
    public static final String TEXT = "text";
    public static final String UNKNOWN = "unknown";

    private static final Pattern AUDIO_RE = Pattern.compile(
            "tts|asr|speech|audio|music|voice|whisper|cosyvoice|sambert|paraformer|sensevoice|omni.*audio");
    private static final Pattern VIDEO_RE = Pattern.compile(
            "video|t2v|i2v|v2v|flf|first.*last|kling|hailuo|seedance|sora|veo|pixverse|vidu|wan3(\\.0)?.*video");
    private static final Pattern IMAGE_RE = Pattern.compile(
            "image|t2i|wanx|flux|kolors|stable-diffusion|sd[0-9x]|dall-e|imagen|seedream|recraft|ideogram|midjourney|mj[-_]");
    private static final Pattern TEXT_RE = Pattern.compile(
            "qwen(?!.*(image|audio|video))|gpt|claude|deepseek|kimi|moonshot|glm|llama|mistral|gemini|"
            + "yi[-.]|ernie|hunyuan|doubao|step|minimax|mimo|longcat|chat|instruct|reasoner|coder|auto|decision|embedding");

    /// 内置表：models.dev 全量条目 + 主流图/视频/语音家族（431 条）。
    /// 表里没有的才走下面的模式规则——表是权威的，规则只兜底新模型。
    private static final Map<String, String> TABLE = loadTable();

    private ModelKinds() {
    }

    private static Map<String, String> loadTable() {
        try (InputStream in = ModelKinds.class.getResourceAsStream("/model-kinds.json")) {
            if (in == null) return Map.of();
            JsonObject root = JsonParser.parseString(
                    new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject kinds = root.getAsJsonObject("kinds");
            Map<String, String> map = new HashMap<>();
            for (var entry : kinds.entrySet()) {
                map.put(entry.getKey().toLowerCase(Locale.ROOT), entry.getValue().getAsString());
            }
            return Map.copyOf(map);
        } catch (Exception e) {
            return Map.of();
        }
    }

    /** 内置表里是否有这个 id（诊断用）。 */
    public static boolean inTable(String id) {
        return id != null && TABLE.containsKey(id.toLowerCase(Locale.ROOT));
    }

    public static String classify(String id) {
        if (id == null || id.isBlank()) return UNKNOWN;
        String lower = id.toLowerCase(Locale.ROOT);
        String exact = TABLE.get(lower);
        if (exact != null) return exact;

        String leaf = lower;
        int slash = leaf.lastIndexOf('/');
        if (slash >= 0) leaf = leaf.substring(slash + 1);
        // 表里也可能按叶子存（例如 fal 的多段路径）
        exact = TABLE.get(leaf);
        if (exact != null) return exact;

        if (AUDIO_RE.matcher(leaf).find()) return AUDIO;
        if (VIDEO_RE.matcher(leaf).find()) return VIDEO;
        if (IMAGE_RE.matcher(leaf).find()) return IMAGE;
        if (TEXT_RE.matcher(leaf).find()) return TEXT;
        return UNKNOWN;
    }
}
