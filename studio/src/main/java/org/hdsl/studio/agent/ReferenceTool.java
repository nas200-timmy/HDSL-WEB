package org.hdsl.studio.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.sql.SQLException;
import java.util.List;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.db.StyleStore;
import org.jetbrains.annotations.Nullable;

/**
 * style_apply / character_apply（docs/studio.md §4.3）：按名字或 id 取回风格档案/
 * 角色卡，并把片段并进当前提示词。不花钱。
 *
 * <p>返回里的 {@code prompt}/{@code negativePrompt} 已经是合并后的值，
 * {@code references} 按 role（style/subject）标好，agent 直接传给
 * image_generate/video_generate 即可。
 */
public final class ReferenceTool implements Tool {

    private final StyleStore store;
    private final String kind;

    private ReferenceTool(Db db, String kind) {
        this.store = new StyleStore(db);
        this.kind = kind;
    }

    public static ReferenceTool style(Db db) {
        return new ReferenceTool(db, StyleStore.STYLE);
    }

    public static ReferenceTool character(Db db) {
        return new ReferenceTool(db, StyleStore.CHARACTER);
    }

    @Override public String name() {
        return StyleStore.STYLE.equals(kind) ? "style_apply" : "character_apply";
    }

    @Override public boolean costsMoney() { return false; }

    @Override
    public String description() {
        return StyleStore.STYLE.equals(kind)
                ? "套用风格档案：按名称或 id 取回正向/负向片段与参考图，合并进 prompt，"
                + "并把 references（role=style/subject）传给生成工具"
                : "套用角色卡：按名称/id/别名取回外观锚点与参考图，合并进 prompt，"
                + "references 固定 role=subject，保持角色一致";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject schema = Tool.objectSchema();
        JsonObject props = schema.getAsJsonObject("properties");
        props.add("name", Tool.stringProp(
                StyleStore.STYLE.equals(kind) ? "风格档案名" : "角色名或别名"));
        props.add("id", Tool.stringProp("档案 id；与 name 二选一"));
        props.add("prompt", Tool.stringProp("当前正向提示词；传入后返回合并结果"));
        props.add("negativePrompt", Tool.stringProp("当前负向词；传入后返回合并结果"));
        return schema;
    }

    @Override
    public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
        String name = text(args, "name");
        String id = text(args, "id");
        if (name == null && id == null) {
            return error("invalid_params", "name 与 id 至少给一个");
        }
        StyleStore.Profile profile;
        try {
            profile = id != null ? store.resolve(kind, id) : null;
            if (profile == null && name != null) profile = store.resolve(kind, name);
        } catch (SQLException e) {
            return error("internal", "读取" + label() + "失败");
        }
        if (profile == null) {
            JsonObject out = error("not_found",
                    "没有" + (StyleStore.STYLE.equals(kind) ? "风格档案「" : "角色「")
                            + (id != null ? id : name) + "」，先到风格页创建或启用");
            // 点名失败时带上可用清单：agent 不用再靠猜名字，也能把「没有」说具体。
            JsonArray available = new JsonArray();
            try {
                for (StyleStore.Profile item : store.list(kind)) {
                    if (!item.enabled()) continue;
                    JsonObject o = new JsonObject();
                    o.addProperty("id", item.id());
                    o.addProperty("name", item.name());
                    o.addProperty("description", item.description());
                    o.addProperty("builtin", item.builtin());
                    available.add(o);
                }
            } catch (SQLException ignored) {
            }
            out.add("available", available);
            return out;
        }
        if (!profile.enabled()) {
            JsonObject out = error("disabled",
                    "「" + profile.name() + "」已停用，先到风格页启用再使用");
            out.addProperty("id", profile.id());
            out.addProperty("name", profile.name());
            return out;
        }

        // 角色卡的外观锚点也是有效片段；风格档案只用 positive。
        String appliedPositive = StyleStore.CHARACTER.equals(kind)
                ? merge(profile.positive(), profile.appearance()) : profile.positive();
        String prompt = merge(text(args, "prompt"), appliedPositive);
        String negativePrompt = merge(text(args, "negativePrompt"), profile.negative());

        JsonObject out = new JsonObject();
        out.addProperty("id", profile.id());
        out.addProperty("name", profile.name());
        out.addProperty("kind", profile.kind());
        out.addProperty("description", profile.description());
        out.addProperty("positive", profile.positive());
        out.addProperty("negative", profile.negative());
        out.addProperty("appliedPositive", appliedPositive);
        out.addProperty("appliedNegative", profile.negative());
        out.addProperty("prompt", prompt);
        out.addProperty("negativePrompt", negativePrompt);
        if (StyleStore.CHARACTER.equals(kind)) {
            out.addProperty("appearance", profile.appearance());
            JsonArray aliases = new JsonArray();
            for (String alias : profile.aliases()) aliases.add(alias);
            out.add("aliases", aliases);
        }
        out.add("references", refsJson(profile.references()));
        JsonArray ids = new JsonArray();
        for (StyleStore.Ref ref : profile.references()) ids.add(ref.assetId());
        out.add("referenceAssetIds", ids);
        out.addProperty("defaultSize", profile.defaultSize());
        out.addProperty("defaultQuality", profile.defaultQuality());
        out.addProperty("enabled", profile.enabled());
        out.addProperty("builtin", profile.builtin());
        out.addProperty("usage", StyleStore.STYLE.equals(kind)
                ? "prompt/negativePrompt 已是合并结果，直接传给生成工具；references 原样传入"
                + "（role 已标好 style/subject）。片段是档案内容，不要凭空改写。"
                : "appearance 已并入 prompt；references 原样传给生成工具，role 固定 subject，"
                + "保持发型/瞳色/服装一致。");
        return out;
    }

    private String label() {
        return StyleStore.STYLE.equals(kind) ? "风格档案" : "角色卡";
    }

    private static JsonArray refsJson(List<StyleStore.Ref> refs) {
        JsonArray arr = new JsonArray();
        for (StyleStore.Ref ref : refs) arr.add(ref.toJson());
        return arr;
    }

    /** 拼接提示词：空片段直接返回；已包含则不重复；否则用中文逗号连接。 */
    static String merge(@Nullable String base, @Nullable String fragment) {
        String b = base == null ? "" : base.strip();
        String f = fragment == null ? "" : fragment.strip();
        if (f.isEmpty()) return b;
        if (b.isEmpty()) return f;
        if (b.contains(f)) return b;
        if (b.endsWith("，") || b.endsWith(",") || b.endsWith("；") || b.endsWith(";")) {
            return b + f;
        }
        return b + "，" + f;
    }

    private static @Nullable String text(JsonObject args, String key) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) return null;
        if (!args.get(key).isJsonPrimitive()) return null;
        String value = args.get(key).getAsString();
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static JsonObject error(String code, String message) {
        JsonObject out = new JsonObject();
        out.addProperty("error", code);
        out.addProperty("message", message);
        return out;
    }
}
