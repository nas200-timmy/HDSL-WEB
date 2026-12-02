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
                + "用户点名要换模型时才写这两项。";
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
        props.add("model", Tool.stringProp("模型 id（不填用会话选中的）"));
        JsonObject quality = Tool.stringProp("档位：draft 草稿（快而廉，探索用）/ final 正式");
        com.google.gson.JsonArray qEnum = new com.google.gson.JsonArray();
        qEnum.add("final");
        qEnum.add("draft");
        quality.add("enum", qEnum);
        props.add("quality", quality);
        JsonObject refs = new JsonObject();
        refs.addProperty("type", "array");
        refs.addProperty("description",
                "带角色的参考输入（§2.3）：[{assetId, role: subject|style|motion|first|last}]");
        JsonObject item = new JsonObject();
        item.addProperty("type", "object");
        var itemProps = new JsonObject();
        itemProps.add("assetId", Tool.stringProp("素材 id"));
        itemProps.add("role", Tool.stringProp("subject|style|motion|camera|audio|first|last"));
        item.add("properties", itemProps);
        refs.add("items", item);
        props.add("references", refs);
        return schema;
    }

    @Override
    public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
        JsonObject params = new JsonObject();
        params.addProperty("prompt", args.get("prompt").getAsString());
        params.addProperty("size", args.has("size") ? args.get("size").getAsString() : "1024x1024");
        params.addProperty("n", args.has("n") ? args.get("n").getAsInt() : 4);
        if (args.has("quality")) {
            params.addProperty("quality", args.get("quality").getAsString());
        }
        if (args.has("seed") && args.get("seed").getAsInt() >= 0) {
            params.addProperty("seed", args.get("seed").getAsInt());
        }
        List<MediaProvider.Reference> references = new java.util.ArrayList<>();
        if (args.has("references")) {
            int sort = 0;
            for (var el : args.getAsJsonArray("references")) {
                JsonObject r = el.getAsJsonObject();
                references.add(new MediaProvider.Reference(
                        r.get("assetId").getAsString(),
                        r.has("role") ? r.get("role").getAsString() : "subject",
                        r.has("weight") ? r.get("weight").getAsDouble() : 1.0,
                        sort++));
            }
        }
        // 调用里显式写了 provider/model 就用它；否则用会话里选中的媒体模型。
        // 没选就报错——静默回退到内置演示会让人以为真模型出了噪点图。
        String provider = args.has("provider") && !args.get("provider").getAsString().isBlank()
                ? args.get("provider").getAsString() : ctx.mediaProvider();
        String model = args.has("model") && !args.get("model").getAsString().isBlank()
                ? args.get("model").getAsString() : ctx.mediaModel();
        if (provider == null || provider.isBlank() || model == null || model.isBlank()) {
            JsonObject err = new JsonObject();
            err.addProperty("error", "media_model_required");
            err.addProperty("message",
                    "还没有选择媒体模型。请在输入条的「媒体模型」下拉里选一个（"
                            + "「内置演示」只画本地占位图），或在设置 → 模型管理里配置默认模型。");
            return err;
        }
        JobView job = engine.submit(ctx.projectId(), ctx.identity().id(), "agent", "T2I",
                provider, model, params, references,
                "agent-" + java.util.UUID.randomUUID());
        JsonObject out = new JsonObject();
        out.addProperty("jobId", job.id());
        out.addProperty("prompt", params.get("prompt").getAsString());
        out.addProperty("n", params.get("n").getAsInt());
        out.addProperty("size", params.get("size").getAsString());
        out.addProperty("quality", params.has("quality") ? params.get("quality").getAsString() : "final");
        out.addProperty("provider", provider);
        out.addProperty("model", model);
        out.addProperty("state", job.state().name());
        out.addProperty("costCents", job.costEstimate());
        out.addProperty("note", job.state() == org.hdsl.studio.job.JobState.AWAITING_APPROVAL
                ? "已挂起等待人工审批（审批门 §4.4），批准后开始生成" : "已入队");
        out.addProperty("howToView", "任务完成后可用 asset_view(jobId=\"" + job.id()
                + "\") 查看产物，或 asset_search 找最新素材。");
        return out;
    }
}
