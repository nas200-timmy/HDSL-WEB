package org.hdsl.studio.agent;

import com.google.gson.JsonObject;
import java.util.List;
import org.hdsl.studio.job.JobEngine;
import org.hdsl.studio.job.JobEngine.JobView;
import org.hdsl.studio.provider.MediaProvider;

/** image_generate：花钱，走 JobEngine 的审批门（§4.4）。 */
public final class ImageGenerateTool implements Tool {

    private final JobEngine engine;

    public ImageGenerateTool(JobEngine engine) {
        this.engine = engine;
    }

    @Override public String name() { return "image_generate"; }
    @Override public boolean costsMoney() { return true; }

    @Override
    public String description() {
        return "生成图片。prompt 用中文即可；size 取 1024x1024/1280x720/720x1280/864x1152；"
                + "n 默认 4；seed 不填则随机。provider/model 不填就用会话里选中的媒体模型；"
                + "用户点名要换模型时才写这两项。model 必须是图片模型。";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject schema = Tool.objectSchema("prompt");
        var props = schema.getAsJsonObject("properties");
        props.add("prompt", Tool.stringProp("出图提示词"));
        props.add("size", Tool.stringProp("尺寸"));
        props.add("n", Tool.intProp("张数", 1, 4, 4));
        props.add("seed", Tool.intProp("种子，-1 随机", -1, Integer.MAX_VALUE, -1));
        props.add("provider", Tool.stringProp("媒体供应商 id（不填用会话选中的）"));
        props.add("model", Tool.stringProp("图片模型 id（不填用会话选中的）"));
        props.add("quality", MediaArgs.enumProp("档位：draft 草稿（快而廉，探索用）/ final 正式",
                "final", "draft"));
        props.add("negativePrompt", Tool.stringProp("负面提示词（透传 negative_prompt）"));
        props.add("references", MediaArgs.referencesSchema());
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
        List<MediaProvider.Reference> references;
        try {
            // 图片工具只接受图片模型；视频模型在这里就要报 invalid_params。
            choice = MediaArgs.resolve(engine, ctx, args, MediaArgs.IMAGE);
            quality = MediaArgs.quality(args);
            references = MediaArgs.references(args);
        } catch (MediaArgs.Invalid e) {
            return e.toJson();
        }
        JsonObject params = new JsonObject();
        params.addProperty("prompt", prompt);
        params.addProperty("size", MediaArgs.text(args, "size") == null
                ? "1024x1024" : MediaArgs.text(args, "size"));
        params.addProperty("n", MediaArgs.intValue(args, "n") == null
                ? 4 : Math.max(1, Math.min(4, MediaArgs.intValue(args, "n"))));
        params.addProperty("quality", quality);
        MediaArgs.putNegative(params, MediaArgs.negative(args));
        long seed = MediaArgs.seed(args);
        if (seed >= 0) params.addProperty("seed", seed);
        JobView job = engine.submit(ctx.projectId(), ctx.identity().id(), "agent", "T2I",
                choice.provider(), choice.model(), params, references,
                "agent-" + java.util.UUID.randomUUID());
        JsonObject out = new JsonObject();
        out.addProperty("jobId", job.id());
        out.addProperty("prompt", prompt);
        out.addProperty("n", params.get("n").getAsInt());
        out.addProperty("size", params.get("size").getAsString());
        out.addProperty("quality", quality);
        out.addProperty("provider", choice.provider());
        out.addProperty("model", choice.model());
        out.addProperty("resolvedProvider", choice.provider());
        out.addProperty("resolvedModel", choice.model());
        out.addProperty("state", job.state().name());
        out.addProperty("costCents", job.costEstimate());
        out.addProperty("note", job.state() == org.hdsl.studio.job.JobState.AWAITING_APPROVAL
                ? "已挂起等待人工审批（审批门 §4.4），批准后开始生成" : "已入队");
        out.addProperty("howToView", "任务完成后可用 asset_view(jobId=\"" + job.id()
                + "\") 查看产物，或 asset_search 找最新素材。");
        if (!references.isEmpty()) {
            out.addProperty("references", references.size());
        }
        return out;
    }
}
