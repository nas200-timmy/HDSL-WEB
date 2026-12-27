package org.hdsl.studio.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.hdsl.studio.db.Db;

/**
 * asset_search：素材检索进工具循环（docs/studio.md §4.3）。不花钱。
 */
public final class AssetSearchTool implements Tool {

    private final Db db;

    public AssetSearchTool(Db db) {
        this.db = db;
    }

    @Override public String name() { return "asset_search"; }
    @Override public boolean costsMoney() { return false; }

    @Override
    public String description() {
        return "在素材库检索：按提示词关键词、类型、收藏过滤，返回 id 与配方摘要。"
                + "不填条件时按创建时间倒序返回最新 10 个——刚生成完不知道 assetId 时"
                + "用它找最新产物，再用 asset_view 看画面。";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject schema = Tool.objectSchema();
        var props = schema.getAsJsonObject("properties");
        props.add("q", Tool.stringProp("关键词（匹配提示词与标签）"));
        props.add("kind", Tool.stringProp("image | video | audio"));
        props.add("favorite", Tool.intProp("1 只看收藏", 0, 1, 0));
        return schema;
    }

    @Override
    public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
        StringBuilder sql = new StringBuilder(
                "SELECT id, kind, prompt, model, seed, favorite, rating, job_id FROM asset"
                        + " WHERE deleted_at IS NULL");
        java.util.List<Object> params = new java.util.ArrayList<>();
        if (args.has("q") && !args.get("q").getAsString().isBlank()) {
            sql.append(" AND LOWER(prompt) LIKE LOWER(?)");
            params.add("%" + args.get("q").getAsString() + "%");
        }
        if (args.has("kind") && !args.get("kind").getAsString().isBlank()) {
            sql.append(" AND kind = ?");
            params.add(args.get("kind").getAsString());
        }
        if (args.has("favorite") && args.get("favorite").getAsInt() == 1) {
            sql.append(" AND favorite = 1");
        }
        sql.append(" ORDER BY created_at DESC LIMIT 10");

        JsonArray items = new JsonArray();
        try (PreparedStatement ps = db.conn().prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) ps.setObject(i + 1, params.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    JsonObject o = new JsonObject();
                    o.addProperty("id", rs.getString("id"));
                    o.addProperty("kind", rs.getString("kind"));
                    o.addProperty("prompt", rs.getString("prompt"));
                    o.addProperty("model", rs.getString("model"));
                    o.addProperty("seed", rs.getObject("seed") != null
                            ? rs.getLong("seed") : null);
                    o.addProperty("favorite", rs.getInt("favorite") == 1);
                    o.addProperty("rating", rs.getInt("rating"));
                    if (rs.getString("job_id") != null) {
                        o.addProperty("jobId", rs.getString("job_id"));
                    }
                    items.add(o);
                }
            }
        }
        JsonObject out = new JsonObject();
        out.add("assets", items);
        out.addProperty("count", items.size());
        return out;
    }
}
