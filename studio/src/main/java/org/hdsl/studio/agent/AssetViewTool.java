package org.hdsl.studio.agent;

import com.google.gson.JsonObject;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.hdsl.studio.db.Db;

/**
 * asset_view：让语言模型「看」素材库里的图。
 *
 * <p>工具只返回元数据和 {@code attachAssetId}；真正的图像由 AgentLoop 在模型
 * 声明支持图片输入时，以缩略图（data URL）附到下一条消息里。模型没有视觉能力时
 * 结果会明确写 {@code visionAttached=false}，agent 必须直说看不到，而不是猜画面。
 */
public final class AssetViewTool implements Tool {

    private final Db db;

    public AssetViewTool(Db db) {
        this.db = db;
    }

    @Override public String name() { return "asset_view"; }
    @Override public boolean costsMoney() { return false; }

    @Override
    public String description() {
        return "查看素材库里的图片：返回尺寸、提示词、模型等元数据，并把缩略图附给你。"
                + "返回 visionAttached=false 表示当前语言模型没有视觉能力，你只能读元数据，"
                + "必须如实告诉用户你看不到画面，不要猜内容。assetId 从 asset_search 或"
                + " image_generate 的结果里拿。";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject schema = Tool.objectSchema("assetId");
        var props = schema.getAsJsonObject("properties");
        props.add("assetId", Tool.stringProp("素材 id"));
        JsonObject detail = Tool.stringProp("缩略图（thumb，默认）或原图（full）");
        var enums = new com.google.gson.JsonArray();
        enums.add("thumb");
        enums.add("full");
        detail.add("enum", enums);
        props.add("detail", detail);
        return schema;
    }

    @Override
    public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
        String assetId = args.has("assetId") ? args.get("assetId").getAsString() : "";
        if (assetId.isBlank()) {
            JsonObject err = new JsonObject();
            err.addProperty("error", "invalid_params");
            err.addProperty("message", "缺少 assetId");
            return err;
        }
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT id, kind, mime, width, height, prompt, model, provider, seed, created_at"
                        + " FROM asset WHERE id = ? AND deleted_at IS NULL")) {
            ps.setString(1, assetId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    JsonObject err = new JsonObject();
                    err.addProperty("error", "not_found");
                    err.addProperty("message", "素材不存在: " + assetId);
                    return err;
                }
                JsonObject out = new JsonObject();
                out.addProperty("assetId", rs.getString(1));
                out.addProperty("kind", rs.getString(2));
                out.addProperty("mime", rs.getString(3));
                out.addProperty("width", rs.getInt(4));
                out.addProperty("height", rs.getInt(5));
                out.addProperty("prompt", rs.getString(6));
                out.addProperty("model", rs.getString(7));
                out.addProperty("provider", rs.getString(8));
                out.addProperty("seed", rs.getLong(9));
                out.addProperty("createdAt", rs.getLong(10));
                out.addProperty("detail", args.has("detail") ? args.get("detail").getAsString() : "thumb");
                if (rs.getString(2) != null && rs.getString(2).startsWith("image")) {
                    out.addProperty("attachAssetId", assetId);
                } else {
                    out.addProperty("visionAttached", false);
                    out.addProperty("note", "这不是图片（" + rs.getString(2) + "），无法以图像方式查看。");
                }
                return out;
            }
        }
    }
}
