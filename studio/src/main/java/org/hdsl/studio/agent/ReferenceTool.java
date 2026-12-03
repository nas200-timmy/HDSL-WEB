package org.hdsl.studio.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.hdsl.studio.db.Db;

/**
 * style_apply / character_apply（docs/studio.md §4.3）：按名字取回风格档案/
 * 角色卡，agent 拿到后再进 image_generate 的 prompt 与 references。不花钱。
 */
public final class ReferenceTool implements Tool {

    private final Db db;
    private final boolean style;

    private ReferenceTool(Db db, boolean style) {
        this.db = db;
        this.style = style;
    }

    public static ReferenceTool style(Db db) {
        return new ReferenceTool(db, true);
    }

    public static ReferenceTool character(Db db) {
        return new ReferenceTool(db, false);
    }

    @Override public String name() { return style ? "style_apply" : "character_apply"; }
    @Override public boolean costsMoney() { return false; }

    @Override
    public String description() {
        return style
                ? "按名字取回风格档案（提示词片段/负向词/参考图组），用户提到某风格时调用"
                : "按名字取回角色卡（参考图组/描述），用户提到某角色时调用";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject schema = Tool.objectSchema("name");
        schema.getAsJsonObject("properties").add("name",
                Tool.stringProp(style ? "风格档案名" : "角色卡名"));
        return schema;
    }

    @Override
    public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
        String name = args.get("name").getAsString();
        String sql = style
                ? "SELECT prompt_fragment, negative_fragment, refs_json, params_override_json"
                + " FROM style_profile WHERE name = ?"
                : "SELECT refs_json, description FROM character WHERE name = ?";
        try (PreparedStatement ps = db.conn().prepareStatement(sql)) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                JsonObject out = new JsonObject();
                if (!rs.next()) {
                    out.addProperty("error", "not_found");
                    out.addProperty("message",
                            (style ? "没有叫「" : "没有角色「") + name + "」，先用素材页建好");
                    return out;
                }
                if (style) {
                    out.addProperty("promptFragment", rs.getString(1));
                    out.addProperty("negativeFragment", rs.getString(2));
                    out.add("refs", JsonParser.parseString(rs.getString(3)));
                    out.add("paramsOverride", JsonParser.parseString(rs.getString(4)));
                    out.addProperty("usage",
                            "把 promptFragment 并进 image_generate 的 prompt；refs 里的"
                                    + " assetId 作为 references（role=style）传入");
                } else {
                    out.add("refs", JsonParser.parseString(rs.getString(1)));
                    out.addProperty("description", rs.getString(2));
                    out.addProperty("usage",
                            "refs 里的 assetId 作为 references（role=subject）传入"
                                    + " image_generate，保持角色一致");
                }
                return out;
            }
        }
    }
}
