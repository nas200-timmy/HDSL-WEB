package org.hdsl.studio.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.db.StyleStore;
import org.jetbrains.annotations.Nullable;

/**
 * character_create（docs/studio.md §4.3）：从素材库图片建角色卡。
 *
 * <p>角色卡的参考图固定 role=subject——生成时作为主体锚点，用来保持发型/
 * 瞳色/服装一致。没有素材图也能先建文字卡（名称/外观锚点/别名），之后再补
 * subject 参考；素材 id 不存在时仍然建卡并返回 {@code missingAssetIds}，让
 * agent 转告用户。
 */
public final class CharacterCreateTool implements Tool {

    private final StyleStore store;
    private final Db db;

    public CharacterCreateTool(Db db) {
        this.db = db;
        this.store = new StyleStore(db);
    }

    @Override public String name() { return "character_create"; }

    @Override public boolean costsMoney() { return false; }

    @Override
    public String description() {
        return "创建角色卡：给角色名与可选素材图 assetId（1 张以上，作 subject 参考），"
                + "以及别名、外观锚点、描述与默认尺寸/档位；没有图也能先建文字卡。"
                + "建好后可用角色名/别名点名复用。";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject schema = Tool.objectSchema("name");
        JsonObject props = schema.getAsJsonObject("properties");
        props.add("name", Tool.stringProp("角色名，≤64 字"));
        props.add("assetIds", stringArrayProp(
                "素材库图片 assetId 列表（可选，作 subject 参考；没有图也能先建文字卡）"));
        props.add("aliases", stringArrayProp("角色别名/外号，可用中文逗号分隔的字符串"));
        props.add("description", Tool.stringProp("角色描述"));
        props.add("appearance", Tool.stringProp("外观锚点：发型、瞳色、服装、配饰等不变特征"));
        props.add("positive", Tool.stringProp("角色卡正向片段（可选）"));
        props.add("negative", Tool.stringProp("角色卡负向词（可选）"));
        props.add("defaultSize", Tool.stringProp("建议尺寸，如 1024x1536"));
        props.add("defaultQuality", Tool.stringProp("建议档位：draft 或 final"));
        return schema;
    }

    @Override
    public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
        String name = text(args, "name");
        if (name == null) return error("invalid_params", "角色名必填");
        List<String> assetIds = assetIds(args);

        JsonObject body = new JsonObject();
        body.addProperty("name", name);
        copy(args, body, "description");
        copy(args, body, "appearance");
        copy(args, body, "positive");
        copy(args, body, "negative");
        copy(args, body, "defaultSize");
        copy(args, body, "defaultQuality");
        if (args.has("aliases")) body.add("aliases", args.get("aliases"));
        JsonArray refs = new JsonArray();
        for (String assetId : assetIds) {
            JsonObject ref = new JsonObject();
            ref.addProperty("assetId", assetId);
            ref.addProperty("role", StyleStore.ROLE_SUBJECT);
            refs.add(ref);
        }
        body.add("references", refs);

        StyleStore.Profile saved;
        try {
            saved = store.create(StyleStore.CHARACTER, body);
        } catch (IllegalArgumentException e) {
            return error("invalid_params", e.getMessage());
        } catch (SQLException e) {
            return error("internal", "角色卡落库失败");
        }

        JsonObject out = saved.toJson();
        if (assetIds.isEmpty()) {
            out.addProperty("warning", "没有参考图：已先建文字角色卡，生成一致性无法保证；"
                    + "之后到素材库补一张 subject 参考图即可");
        } else {
            List<String> missing = missingAssets(assetIds);
            if (!missing.isEmpty()) {
                JsonArray arr = new JsonArray();
                for (String id : missing) arr.add(id);
                out.add("missingAssetIds", arr);
                out.addProperty("warning", "这些素材不在素材库（或已删除），角色卡已建，"
                        + "但生成前请换成有效参考图");
            }
        }
        out.addProperty("usage", "角色卡已保存；之后用 character_apply(name=\"" + saved.name()
                + "\") 取回 references（role=subject）与外观片段，再传给 image_generate。");
        return out;
    }

    private List<String> missingAssets(List<String> assetIds) {
        List<String> missing = new ArrayList<>();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT 1 FROM asset WHERE id = ? AND deleted_at IS NULL")) {
            for (String assetId : assetIds) {
                ps.setString(1, assetId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) missing.add(assetId);
                }
            }
        } catch (SQLException e) {
            return List.of();
        }
        return missing;
    }

    private static List<String> assetIds(JsonObject args) {
        JsonElement el = args.has("assetIds") ? args.get("assetIds")
                : args.has("referenceAssetIds") ? args.get("referenceAssetIds")
                : args.has("references") ? args.get("references") : null;
        List<String> out = new ArrayList<>();
        if (el == null || !el.isJsonArray()) return out;
        for (JsonElement item : el.getAsJsonArray()) {
            String id = null;
            if (item.isJsonPrimitive()) {
                id = item.getAsString();
            } else if (item.isJsonObject() && item.getAsJsonObject().has("assetId")) {
                JsonElement v = item.getAsJsonObject().get("assetId");
                if (v.isJsonPrimitive()) id = v.getAsString();
            }
            if (id != null && !id.isBlank() && !out.contains(id.strip())) out.add(id.strip());
        }
        return out;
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

    private static JsonObject stringArrayProp(String description) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "array");
        o.addProperty("description", description);
        JsonObject items = new JsonObject();
        items.addProperty("type", "string");
        o.add("items", items);
        return o;
    }

    private static JsonObject error(String code, String message) {
        JsonObject out = new JsonObject();
        out.addProperty("error", code);
        out.addProperty("message", message);
        return out;
    }
}
