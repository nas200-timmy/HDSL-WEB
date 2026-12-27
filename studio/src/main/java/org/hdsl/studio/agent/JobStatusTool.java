package org.hdsl.studio.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.job.JobEngine;
import org.hdsl.studio.job.JobEngine.JobView;

/**
 * job_status：按 jobId 或批次 id 查任务状态、进度、费用与错误原因。
 *
 * <p>agent 不能编造 jobId/状态/费用（系统提示），所以每次汇报前应当调用它拿真实值。
 */
public final class JobStatusTool implements Tool {

    private final JobEngine engine;
    private final Db db;

    public JobStatusTool(JobEngine engine, Db db) {
        this.engine = engine;
        this.db = db;
    }

    @Override public String name() { return "job_status"; }
    @Override public boolean costsMoney() { return false; }

    @Override
    public String description() {
        return "按 jobId 或批次 id 查任务真实状态、进度、费用（估价/实付）、错误原因与产物。"
                + "分镜批次用 batchId（storyboard_plan 返回的那个）查，会逐条返回；"
                + "单条任务用 jobId。不要凭记忆编造任务状态。";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject schema = Tool.objectSchema();
        var props = schema.getAsJsonObject("properties");
        props.add("jobId", MediaArgs.stringProp("单条任务 id"));
        props.add("batchId", MediaArgs.stringProp("批次 id（storyboard_plan 返回的 batchId）"));
        props.add("limit", Tool.intProp("批次最多返回多少条", 1, 200, 50));
        return schema;
    }

    @Override
    public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
        String jobId = MediaArgs.text(args, "jobId");
        String batchId = MediaArgs.text(args, "batchId");
        if (jobId == null && batchId == null) {
            return MediaArgs.Invalid.params("需要 jobId 或 batchId").toJson();
        }
        try {
            if (jobId != null) {
                JobView job = engine.get(jobId);
                if (job == null) {
                    JsonObject err = new JsonObject();
                    err.addProperty("error", "not_found");
                    err.addProperty("message", "任务不存在：" + jobId);
                    return err;
                }
                JsonObject out = jobJson(job);
                out.add("assets", assets(jobId));
                out.addProperty("howToView", "asset_view(jobId=\"" + jobId
                        + "\") 可直接看产物；asset_search 可查同批素材。");
                return out;
            }
            int limit = MediaArgs.intValue(args, "limit") == null
                    ? 50 : Math.max(1, Math.min(200, MediaArgs.intValue(args, "limit")));
            List<JobView> jobs = engine.findByClientRequestIdPrefix(batchId, limit);
            JsonArray items = new JsonArray();
            long estimate = 0;
            long actual = 0;
            for (JobView job : jobs) {
                JsonObject item = jobJson(job);
                item.add("assets", assets(job.id()));
                items.add(item);
                estimate += job.costEstimate();
                if (job.costActual() != null) actual += job.costActual();
            }
            JsonObject out = new JsonObject();
            out.addProperty("batchId", batchId);
            out.addProperty("count", items.size());
            out.add("jobs", items);
            out.addProperty("totalCostEstimateCents", estimate);
            out.addProperty("totalCostActualCents", actual);
            if (items.isEmpty()) {
                out.addProperty("message", "没有找到该批次的任务；确认 batchId 是否来自 storyboard_plan。");
            }
            out.addProperty("howToView", "每条任务的产物可用 asset_view(jobId=...) 查看。");
            return out;
        } catch (SQLException e) {
            JsonObject err = new JsonObject();
            err.addProperty("error", "internal");
            err.addProperty("message", "查询任务失败：" + e.getMessage());
            return err;
        }
    }

    private static JsonObject jobJson(JobView job) {
        JsonObject o = new JsonObject();
        o.addProperty("jobId", job.id());
        o.addProperty("id", job.id());
        o.addProperty("kind", job.kind());
        o.addProperty("state", job.state().name());
        o.addProperty("progress", job.progress());
        o.addProperty("provider", job.provider());
        o.addProperty("model", job.model());
        o.addProperty("resolvedProvider", job.provider());
        o.addProperty("resolvedModel", job.model());
        o.addProperty("costEstimate", job.costEstimate());
        o.addProperty("costActual", job.costActual());
        if (job.errorCode() != null) o.addProperty("errorCode", job.errorCode());
        if (job.errorMessage() != null) o.addProperty("errorMessage", job.errorMessage());
        if (job.queuePosition() != null) o.addProperty("queuePosition", job.queuePosition());
        o.addProperty("clientRequestId", job.clientRequestId());
        o.addProperty("createdAt", job.createdAt());
        if (job.startedAt() != null) o.addProperty("startedAt", job.startedAt());
        if (job.finishedAt() != null) o.addProperty("finishedAt", job.finishedAt());
        String prompt = promptOf(job.requestJson());
        if (prompt != null) o.addProperty("prompt", prompt);
        return o;
    }

    private JsonArray assets(String jobId) throws SQLException {
        JsonArray out = new JsonArray();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT id, kind, mime, width, height, created_at FROM asset"
                        + " WHERE job_id = ? AND deleted_at IS NULL ORDER BY created_at, row_seq")) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    JsonObject o = new JsonObject();
                    o.addProperty("assetId", rs.getString(1));
                    o.addProperty("kind", rs.getString(2));
                    o.addProperty("mime", rs.getString(3));
                    o.addProperty("width", rs.getObject(4) != null ? rs.getInt(4) : null);
                    o.addProperty("height", rs.getObject(5) != null ? rs.getInt(5) : null);
                    o.addProperty("createdAt", rs.getLong(6));
                    out.add(o);
                }
            }
        }
        return out;
    }

    private static String promptOf(String requestJson) {
        if (requestJson == null || requestJson.isBlank()) return null;
        try {
            JsonObject o = JsonParser.parseString(requestJson).getAsJsonObject();
            return o.has("prompt") && !o.get("prompt").isJsonNull()
                    ? o.get("prompt").getAsString() : null;
        } catch (Exception e) {
            return null;
        }
    }
}
