package org.hdsl.studio.agent;

import com.google.gson.JsonObject;
import org.hdsl.studio.job.JobEngine;

/**
 * estimate：提交前 dry-run 估价。复用供应商 estimateCents 与 JobEngine 的
 * agent 审批阈值/日预算，不建任务、不扣费。
 */
public final class EstimateTool implements Tool {

    private final JobEngine engine;

    public EstimateTool(JobEngine engine) {
        this.engine = engine;
    }

    @Override public String name() { return "estimate"; }
    @Override public boolean costsMoney() { return false; }

    @Override
    public String description() {
        return "提交前估价（dry-run）：不建任务、不扣费，返回单条与总价（分）。"
                + "provider/model 不填沿用会话默认；图片模型按 n/quality 计价，视频模型按"
                + "duration 秒计价。count 是任务条数（分镜整批估价时填镜头数）。"
                + "还会返回 agent 审批阈值与是否需要人工审批。"
                + "用户问「大概多少钱 / 先别花钱算一下」时先调用它。";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject schema = Tool.objectSchema();
        var props = schema.getAsJsonObject("properties");
        props.add("provider", MediaArgs.stringProp("媒体供应商 id（不填用会话选中的）"));
        props.add("model", MediaArgs.stringProp("媒体模型 id（图片/视频均可，按类型估价）"));
        props.add("prompt", MediaArgs.stringProp("提示词（可选，估价通常不影响价格）"));
        props.add("size", MediaArgs.stringProp("尺寸，如 1024x1024 / 1280x720"));
        props.add("quality", MediaArgs.enumProp("档位：draft / final", "final", "draft"));
        props.add("n", Tool.intProp("每条任务的张数（图片）", 1, 4, 1));
        props.add("duration", Tool.intProp("单条视频秒数", 1, 60, 5));
        props.add("durationSeconds", Tool.intProp("duration 的别名（秒）", 1, 60, 5));
        props.add("count", Tool.intProp("任务条数（分镜整批估价时填镜头数）", 1, 32, 1));
        props.add("seed", Tool.intProp("种子（估价忽略，保持与生成参数一致）",
                -1, Integer.MAX_VALUE, -1));
        return schema;
    }

    @Override
    public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
        MediaArgs.Choice choice;
        String quality;
        Integer duration;
        try {
            choice = MediaArgs.resolve(engine, ctx, args, null);
            quality = MediaArgs.quality(args);
            duration = MediaArgs.duration(args);
            if (duration == null) duration = 5;
        } catch (MediaArgs.Invalid e) {
            return e.toJson();
        }
        int count = MediaArgs.intValue(args, "count") == null
                ? 1 : Math.max(1, Math.min(32, MediaArgs.intValue(args, "count")));
        int n = MediaArgs.intValue(args, "n") == null
                ? 1 : Math.max(1, Math.min(4, MediaArgs.intValue(args, "n")));
        String size = MediaArgs.text(args, "size") == null
                ? (choice.video() ? "1280x720" : "1024x1024") : MediaArgs.text(args, "size");

        JsonObject params = new JsonObject();
        String prompt = MediaArgs.text(args, "prompt");
        if (prompt != null) params.addProperty("prompt", prompt);
        params.addProperty("size", size);
        params.addProperty("quality", quality);
        if (choice.video()) {
            MediaArgs.putDuration(params, duration);
        } else {
            params.addProperty("n", n);
        }
        String kind = choice.video() ? "T2V" : "T2I";
        long perTask;
        try {
            perTask = engine.estimateCents(kind, choice.provider(), choice.model(), params);
        } catch (JobEngine.JobException e) {
            JsonObject err = new JsonObject();
            err.addProperty("error", e.code());
            err.addProperty("message", e.getMessage());
            return err;
        }
        long total = perTask * count;
        JsonObject out = new JsonObject();
        out.addProperty("dryRun", true);
        out.addProperty("noTaskCreated", true);
        out.addProperty("kind", kind);
        out.addProperty("provider", choice.provider());
        out.addProperty("model", choice.model());
        out.addProperty("resolvedProvider", choice.provider());
        out.addProperty("resolvedModel", choice.model());
        out.addProperty("size", size);
        out.addProperty("quality", quality);
        out.addProperty("count", count);
        if (choice.video()) {
            out.addProperty("durationSeconds", duration);
            out.addProperty("totalDuration", (long) duration * count);
        } else {
            out.addProperty("n", n);
        }
        out.addProperty("perTaskCents", perTask);
        out.addProperty("totalCents", total);
        out.addProperty("totalYuan", String.format(java.util.Locale.ROOT, "%.2f", total / 100.0));
        long approveAbove = engine.agentApproveAboveCents();
        long dailyCap = engine.agentDailyCapCents();
        out.addProperty("agentApproveAboveCents", approveAbove);
        out.addProperty("agentDailyCapCents", dailyCap);
        out.addProperty("approvalRequired", perTask > approveAbove);
        out.addProperty("overDailyCap", total > dailyCap);
        out.addProperty("note", "只是估价，没有创建任务、没有扣费。实际以提交后的 costEstimate 为准；"
                + "审批门按单条任务估价判断（" + approveAbove + " 分）。");
        return out;
    }
}
