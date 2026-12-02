package org.hdsl.studio.agent;

import com.google.gson.JsonObject;
import org.hdsl.studio.job.JobEngine;

/**
 * media_model：读/写当前会话的默认媒体模型（conversation.media_provider /
 * media_model）。写入后同一轮 agent 循环里后续工具立即沿用新值，前端输入条也会
 * 收到工具结果并切到新模型（会话字段 + 更新接口）。
 */
public final class MediaModelTool implements Tool {

    private final JobEngine engine;

    public MediaModelTool(JobEngine engine) {
        this.engine = engine;
    }

    @Override public String name() { return "media_model"; }
    @Override public boolean costsMoney() { return false; }

    @Override
    public String description() {
        return "读取或切换当前会话的默认媒体模型。action=get（默认）返回会话现在用的 "
                + "mediaProvider/mediaModel；action=set 需要同时给 provider 与 model，"
                + "写入会话字段后，后续 image_generate / video_generate / storyboard_plan "
                + "都沿用新模型，输入条也会立即切换。不要用它猜模型 id：只能从可用媒体模型清单里选。";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject schema = Tool.objectSchema();
        var props = schema.getAsJsonObject("properties");
        props.add("action", MediaArgs.enumProp("get 读取（默认）/ set 切换", "get", "set"));
        props.add("provider", MediaArgs.stringProp("媒体供应商 id（set 时必填）"));
        props.add("model", MediaArgs.stringProp("媒体模型 id（set 时必填）"));
        return schema;
    }

    @Override
    public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
        String action = MediaArgs.text(args, "action");
        String providerArg = MediaArgs.text(args, "provider");
        String modelArg = MediaArgs.text(args, "model");
        if (action == null) action = providerArg != null || modelArg != null ? "set" : "get";
        if (!"get".equals(action) && !"set".equals(action)) {
            return MediaArgs.Invalid.params("action 只能是 get 或 set，收到 " + action).toJson();
        }
        if ("get".equals(action)) return get(ctx);
        if (providerArg == null || modelArg == null) {
            return MediaArgs.Invalid.params("切换媒体模型需要同时提供 provider 与 model。").toJson();
        }
        try {
            MediaArgs.Choice choice = MediaArgs.resolve(engine, ctx, args, null);
            Tool.MediaSession session = ctx.session();
            if (session == null || session.conversationId() == null) {
                return MediaArgs.Invalid.params(
                        "当前不在会话里，无法写入会话默认媒体模型；请在创作页会话中切换。").toJson();
            }
            session.updateMedia(choice.provider(), choice.model());
            JsonObject out = new JsonObject();
            out.addProperty("updated", true);
            out.addProperty("action", "set");
            out.addProperty("conversationId", session.conversationId());
            out.addProperty("provider", choice.provider());
            out.addProperty("model", choice.model());
            out.addProperty("mediaProvider", choice.provider());
            out.addProperty("mediaModel", choice.model());
            out.addProperty("resolvedProvider", choice.provider());
            out.addProperty("resolvedModel", choice.model());
            out.addProperty("kind", choice.kind());
            out.addProperty("note", "已切换会话默认媒体模型；后续生成任务沿用，输入条已同步。"
                    + "若只是这一次要用别的模型，仍可在生成工具里显式传 provider/model。");
            return out;
        } catch (MediaArgs.Invalid e) {
            return e.toJson();
        }
    }

    private JsonObject get(ToolContext ctx) {
        JsonObject out = new JsonObject();
        out.addProperty("action", "get");
        String conversationId = ctx.conversationId();
        if (conversationId != null) out.addProperty("conversationId", conversationId);
        String provider = ctx.mediaProvider();
        String model = ctx.mediaModel();
        out.addProperty("provider", provider);
        out.addProperty("model", model);
        out.addProperty("mediaProvider", provider);
        out.addProperty("mediaModel", model);
        out.addProperty("resolvedProvider", provider);
        out.addProperty("resolvedModel", model);
        boolean configured = provider != null && !provider.isBlank()
                && model != null && !model.isBlank();
        out.addProperty("configured", configured);
        if (configured) {
            org.hdsl.studio.provider.MediaProvider media = engine.provider(provider);
            out.addProperty("kind", media == null
                    ? org.hdsl.studio.provider.ModelKinds.UNKNOWN
                    : MediaArgs.kindOf(media, model));
        } else {
            out.addProperty("note", "当前会话还没有选择媒体模型；用 media_model(action=\"set\", "
                    + "provider=..., model=...) 切换，或在输入条选一个。");
        }
        return out;
    }
}
