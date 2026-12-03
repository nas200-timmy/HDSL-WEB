package org.hdsl.studio.agent;

import com.google.gson.JsonObject;
import java.util.List;
import org.hdsl.studio.job.JobEngine;
import org.hdsl.studio.job.JobEngine.JobView;
import org.hdsl.studio.provider.MediaProvider;

/**
 * video_generate：单条视频任务（T2V / I2V / 首尾帧都走这一条）。
 *
 * <p>和 storyboard_plan 的区别：这里只建一个任务，不做分镜。provider/model 不填
 * 沿用会话默认；模型必须是视频模型，references 里 role=first 的素材作为首帧传给
 * 供应商。
 */
public final class VideoGenerateTool implements Tool {

    private static final int DEFAULT_SECONDS = 5;

    private final JobEngine engine;

    public VideoGenerateTool(JobEngine engine) {
        this.engine = engine;
    }

    @Override public String name() { return "video_generate"; }
    @Override public boolean costsMoney() { return true; }

    @Override
    public String description() {
        return "生成单条视频（文生视频 / 图生视频 / 首尾帧）。prompt 描述画面与动作；"
                + "provider/model 不填就用会话默认媒体模型，model 必须是视频模型；"
                + "duration/durationSeconds 是秒数（默认 5），size 如 1280x720；"
                + "references 传参考素材：role=first 作首帧，role=subject 作主体参考；"
                + "seed 不填随机。一次只建一个任务，返回 jobId 与查看方式。";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject schema = Tool.objectSchema("prompt");
        var props = schema.getAsJsonObject("properties");
        props.add("prompt", Tool.stringProp("视频提示词"));
        props.add("provider", Tool.stringProp("媒体供应商 id（与 model 一起给；都不填用会话默认）"));
        props.add("model", Tool.stringProp("视频模型 id（不填用会话选中的）"));
        props.add("duration", Tool.intProp("时长（秒）", 1, 60, DEFAULT_SECONDS));
        props.add("durationSeconds", Tool.intProp("duration 的别名（秒）", 1, 60, DEFAULT_SECONDS));
        props.add("totalDuration", Tool.intProp("时长别名（单条视频等同于 duration）", 1, 60,
                DEFAULT_SECONDS));
        props.add("size", Tool.stringProp("尺寸，如 1280x720 / 720x1280"));
        props.add("quality", MediaArgs.enumProp("档位：draft 草稿 / final 正式", "final", "draft"));
        props.add("negativePrompt", Tool.stringProp("负面提示词（透传 negative_prompt）"));
        props.add("references", MediaArgs.referencesSchema());
        props.add("seed", Tool.intProp("种子，-1 随机", -1, Integer.MAX_VALUE, -1));
        return schema;
    }

    @Override
    public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
        String prompt = MediaArgs.text(args, "prompt");
        if (prompt == null) {
            JsonObject err = new JsonObject();
            err.addProperty("error", "invalid_params");
            err.addProperty("message", "prompt 不能为空");
            return err;
        }
        MediaArgs.Choice choice;
        String quality;
        Integer duration;
        List<MediaProvider.Reference> references;
        long seed;
        try {
            // 视频工具只接受视频模型；图片模型在这里直接 invalid_params，不建任务。
            choice = MediaArgs.resolve(engine, ctx, args, MediaArgs.VIDEO);
            quality = MediaArgs.quality(args);
            duration = MediaArgs.duration(args);
            if (duration == null) duration = MediaArgs.intValue(args, "totalDuration");
            if (duration != null && (duration < 1 || duration > 60)) {
                throw MediaArgs.Invalid.params("duration 必须在 1–60 秒之间，收到 " + duration + "。");
            }
            references = MediaArgs.references(args);
            seed = MediaArgs.seed(args);
        } catch (MediaArgs.Invalid e) {
            return e.toJson();
        }
        if (duration == null) duration = DEFAULT_SECONDS;
        String size = MediaArgs.text(args, "size") == null
                ? "1280x720" : MediaArgs.text(args, "size");

        JsonObject params = new JsonObject();
        params.addProperty("prompt", prompt);
        params.addProperty("size", size);
        params.addProperty("quality", quality);
        params.addProperty("n", 1);
        MediaArgs.putDuration(params, duration);
        MediaArgs.putNegative(params, MediaArgs.negative(args));
        if (seed >= 0) params.addProperty("seed", seed);

        JobView job = engine.submit(ctx.projectId(), ctx.identity().id(), "agent", "T2V",
                choice.provider(), choice.model(), params, references,
                "video-" + java.util.UUID.randomUUID());

        JsonObject out = new JsonObject();
        out.addProperty("jobId", job.id());
        out.addProperty("prompt", prompt);
        out.addProperty("provider", choice.provider());
        out.addProperty("model", choice.model());
        out.addProperty("resolvedProvider", choice.provider());
        out.addProperty("resolvedModel", choice.model());
        out.addProperty("kind", "T2V");
        out.addProperty("size", size);
        out.addProperty("quality", quality);
        out.addProperty("duration", duration);
        out.addProperty("durationSeconds", duration);
        if (seed >= 0) out.addProperty("seed", seed);
        out.addProperty("references", references.size());
        out.addProperty("state", job.state().name());
        out.addProperty("costCents", job.costEstimate());
        out.addProperty("note", job.state() == org.hdsl.studio.job.JobState.AWAITING_APPROVAL
                ? "已挂起等待人工审批（审批门 §4.4），批准后开始生成" : "已入队");
        out.addProperty("howToView", "任务完成后可用 asset_view(jobId=\"" + job.id()
                + "\") 查看视频与首帧缩略图，或 asset_search 找最新素材。");
        return out;
    }
}
