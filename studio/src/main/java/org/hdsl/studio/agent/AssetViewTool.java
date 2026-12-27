package org.hdsl.studio.agent;

import com.google.gson.JsonObject;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.hdsl.studio.db.Db;

/**
 * asset_view：让语言模型「看」素材库里的图片或视频。
 *
 * <p>工具只返回元数据和 {@code attachAssetId}；真正的图像由 AgentLoop 在模型
 * 声明支持图片输入时，以缩略图（data URL）附到下一条消息里。视频附首帧
 * 缩略图（由 AssetThumbs/ffmpeg 生成），模型看到的是那一帧，不是视频流。
 * 没有附图时结果会写 {@code visionAttached=false} 和原因，agent 必须按
 * {@code note} 如实说明，而不是猜画面。
 *
 * <p>既能按 assetId 看，也能按 jobId 看任务产物——刚生成完的结果通常只先拿到
 * jobId，这样 agent 不会「生成完自己都看不到」。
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
        return "查看素材库里的图片或视频：返回尺寸、提示词、模型等元数据；图片附缩略图，"
                + "视频附首帧缩略图。assetId 从 asset_search 或生成结果里拿；也可以直接传"
                + " jobId 看某个任务的最新产物。不知道刚生成的产物 id 时，先 asset_search"
                + "（不填条件按时间倒序）找最新素材。返回 visionAttached=true 表示缩略图已经"
                + "附给你，可以结合画面回答；false 表示这次没有附图（模型未声明图片输入、"
                + "素材不是图片/视频，或读取失败），按 note 如实说明，不要猜画面内容。";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject schema = Tool.objectSchema();
        var props = schema.getAsJsonObject("properties");
        props.add("assetId", Tool.stringProp("素材 id（与 jobId 二选一）"));
        props.add("jobId", Tool.stringProp("生成任务 id（与 assetId 二选一）；查该任务的最新产物"));
        JsonObject detail = Tool.stringProp("缩略图（thumb，默认）或原图（full）；视频固定用首帧");
        var enums = new com.google.gson.JsonArray();
        enums.add("thumb");
        enums.add("full");
        detail.add("enum", enums);
        props.add("detail", detail);
        return schema;
    }

    @Override
    public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
        String assetId = opt(args, "assetId");
        String jobId = opt(args, "jobId");
        String jobState = null;
        String jobError = null;
        if (assetId == null && jobId == null) {
            return error("invalid_params", "需要 assetId 或 jobId");
        }
        if (assetId == null) {
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "SELECT state, error_message FROM job WHERE id = ?")) {
                ps.setString(1, jobId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return error("not_found", "任务不存在: " + jobId);
                    jobState = rs.getString(1);
                    jobError = rs.getString(2);
                }
            }
            if (!"DONE".equals(jobState)) {
                JsonObject pending = new JsonObject();
                pending.addProperty("jobId", jobId);
                pending.addProperty("jobState", jobState);
                if (jobError != null) pending.addProperty("jobError", jobError);
                if ("AWAITING_APPROVAL".equals(jobState)) {
                    pending.addProperty("note", "任务还在等人工批准，批准并跑完后才能看产物。");
                } else if ("FAILED".equals(jobState) || "REJECTED".equals(jobState)
                        || "CANCELLED".equals(jobState) || "BLOCKED".equals(jobState)) {
                    pending.addProperty("note", "任务已失败，没有可查看的产物。");
                } else {
                    pending.addProperty("note", "任务还没跑完（" + jobState
                            + "），稍后再用 asset_view(jobId=...) 查看。");
                }
                return pending;
            }
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "SELECT id FROM asset WHERE job_id = ? AND deleted_at IS NULL"
                            + " ORDER BY created_at, row_seq LIMIT 1")) {
                ps.setString(1, jobId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        JsonObject empty = new JsonObject();
                        empty.addProperty("jobId", jobId);
                        empty.addProperty("jobState", jobState);
                        empty.addProperty("note", "任务完成了，但没有可读产物。");
                        return empty;
                    }
                    assetId = rs.getString(1);
                }
            }
        }
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT id, kind, mime, width, height, duration_ms, prompt, model, provider,"
                        + " seed, created_at, job_id FROM asset"
                        + " WHERE id = ? AND deleted_at IS NULL")) {
            ps.setString(1, assetId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return error("not_found", "素材不存在: " + assetId);
                String kind = rs.getString(2);
                String mime = rs.getString(3);
                JsonObject out = new JsonObject();
                out.addProperty("assetId", rs.getString(1));
                out.addProperty("kind", kind);
                out.addProperty("mime", mime);
                out.addProperty("width", rs.getInt(4));
                out.addProperty("height", rs.getInt(5));
                out.addProperty("durationMs", rs.getObject(6) != null ? rs.getInt(6) : null);
                out.addProperty("prompt", rs.getString(7));
                out.addProperty("model", rs.getString(8));
                out.addProperty("provider", rs.getString(9));
                out.addProperty("seed", rs.getLong(10));
                out.addProperty("createdAt", rs.getLong(11));
                if (rs.getString(12) != null) out.addProperty("jobId", rs.getString(12));
                if (jobState != null) out.addProperty("jobState", jobState);
                boolean video = kind != null && kind.startsWith("video");
                String detail = video ? "thumb"
                        : args.has("detail") ? args.get("detail").getAsString() : "thumb";
                out.addProperty("detail", detail);
                if (kind != null && (kind.startsWith("image") || video)) {
                    out.addProperty("attachAssetId", assetId);
                    if (video) {
                        out.addProperty("note", "视频不能直接送进模型，这里附的是首帧缩略图；"
                                + "时长/尺寸见元数据。");
                    }
                } else {
                    out.addProperty("visionAttached", false);
                    out.addProperty("note", "这不是图片或视频（" + kind + "），无法以图像方式查看。");
                }
                return out;
            }
        }
    }

    private static JsonObject error(String code, String message) {
        JsonObject err = new JsonObject();
        err.addProperty("error", code);
        err.addProperty("message", message);
        return err;
    }

    private static String opt(JsonObject args, String key) {
        if (!args.has(key) || args.get(key).isJsonNull()) return null;
        String value = args.get(key).getAsString().strip();
        return value.isEmpty() ? null : value;
    }
}
