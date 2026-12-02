package org.hdsl.studio.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.db.StyleStore;
import org.jetbrains.annotations.Nullable;

/**
 * style_create（docs/studio.md §4.3）：把一套可复用的画风沉淀成风格档案。
 *
 * <p>把正向/负向片段、可选参考图（role=style/subject）、默认尺寸/档位存进
 * {@code style_profile}；之后用 style_apply 按名字点名。参考图不是必填——
 * 纯提示词风格也可以先建档案，之后再补图。
 */
public final class StyleCreateTool implements Tool {

    private final StyleStore store;

    public StyleCreateTool(Db db) {
        this.store = new StyleStore(db);
    }

    @Override public String name() { return "style_create"; }

    @Override public boolean costsMoney() { return false; }

    @Override
    public String description() {
        return "创建风格档案：给名称和正向片段，可选负向词、参考图与默认尺寸/档位；"
                + "之后用 style_apply 按档案名点名复用。";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject schema = Tool.objectSchema("name", "positive");
        JsonObject props = schema.getAsJsonObject("properties");
        props.add("name", Tool.stringProp("风格档案名，≤64 字"));
        props.add("positive", Tool.stringProp("正向片段/提示词：画风、光影、质感等"));
        props.add("negative", Tool.stringProp("负向词：不想要的效果"));
        props.add("description", Tool.stringProp("一句话说明适合什么场景"));
        props.add("references", referencesSchema());
        props.add("defaultSize", Tool.stringProp("建议尺寸，如 1536x1024"));
        props.add("defaultQuality", MediaArgs.enumProp("建议档位", "draft", "final"));
        return schema;
    }

    @Override
    public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
        String name = text(args, "name");
        String positive = text(args, "positive");
        if (name == null) return error("invalid_params", "风格名必填");
        if (positive == null) return error("invalid_params", "正向片段不能为空");

        JsonObject body = new JsonObject();
        body.addProperty("name", name);
        body.addProperty("positive", positive);
        copy(args, body, "negative");
        copy(args, body, "description");
        copy(args, body, "defaultSize");
        copy(args, body, "defaultQuality");
        List<StyleStore.Ref> refs = references(args);
        JsonArray arr = new JsonArray();
        for (StyleStore.Ref ref : refs) arr.add(ref.toJson());
        body.add("references", arr);

        StyleStore.Profile saved;
        try {
            saved = store.create(StyleStore.STYLE, body);
        } catch (IllegalArgumentException e) {
            return error("invalid_params", e.getMessage());
        } catch (SQLException e) {
            return error("internal", "风格档案落库失败");
        }

        JsonObject out = saved.toJson();
        if (saved.references().isEmpty()) {
            out.addProperty("warning", "没有参考图：纯提示词风格也能用，但想要稳定画风时"
                    + "建议之后补一张 role=style 的参考图");
        }
        out.addProperty("usage", "风格档案已保存；之后用 style_apply(name=\"" + saved.name()
                + "\") 取回合并后的 prompt/negativePrompt 与 references。");
        return out;
    }

    /** 参考图接受完整对象（role 默认 style）或纯 assetId 数组。 */
    private static List<StyleStore.Ref> references(JsonObject args) {
        JsonElement el = args.has("references") ? args.get("references")
                : args.has("assetIds") ? args.get("assetIds")
                : args.has("referenceAssetIds") ? args.get("referenceAssetIds") : null;
        List<StyleStore.Ref> out = new ArrayList<>();
        if (el == null || !el.isJsonArray()) return out;
        for (JsonElement item : el.getAsJsonArray()) {
            String assetId = null;
            String role = StyleStore.ROLE_STYLE;
            if (item.isJsonPrimitive()) {
                assetId = item.getAsString();
            } else if (item.isJsonObject()) {
                JsonObject o = item.getAsJsonObject();
                if (o.has("assetId") && o.get("assetId").isJsonPrimitive()) {
                    assetId = o.get("assetId").getAsString();
                }
                if (o.has("role") && o.get("role").isJsonPrimitive()) {
                    String raw = o.get("role").getAsString().strip().toLowerCase();
                    if (StyleStore.ROLE_STYLE.equals(raw) || StyleStore.ROLE_SUBJECT.equals(raw)) {
                        role = raw;
                    }
                }
            }
            if (assetId == null || assetId.isBlank()) continue;
            String clean = assetId.strip();
            boolean seen = out.stream().anyMatch(ref -> ref.assetId().equals(clean));
            if (!seen) out.add(new StyleStore.Ref(clean, role));
        }
        return out;
    }

    private static JsonObject referencesSchema() {
        JsonObject refs = new JsonObject();
        refs.addProperty("type", "array");
        refs.addProperty("description",
                "参考图（可选）：[{assetId, role: style|subject}]；纯 assetId 数组默认 role=style");
        JsonObject item = new JsonObject();
        item.addProperty("type", "object");
        JsonObject props = new JsonObject();
        props.add("assetId", Tool.stringProp("素材 id"));
        props.add("role", Tool.stringProp("style 画风参考 / subject 主体参考，默认 style"));
        item.add("properties", props);
        refs.add("items", item);
        return refs;
    }

    private static void copy(JsonObject from, JsonObject to, String key) {
        if (from.has(key) && !from.get(key).isJsonNull() && from.get(key).isJsonPrimitive()) {
            to.add(key, from.get(key));
        }
    }

    private static @Nullable String text(JsonObject args, String key) {
        if (!args.has(key) || args.get(key).isJsonNull() || !args.get(key).isJsonPrimitive()) {
            return null;
        }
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
