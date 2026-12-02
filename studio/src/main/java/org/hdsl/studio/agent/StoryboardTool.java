package org.hdsl.studio.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.List;
import org.hdsl.studio.job.JobEngine;
import org.hdsl.studio.job.JobEngine.JobView;
import org.hdsl.studio.llm.LlmService;
import org.hdsl.studio.provider.MediaProvider;

/**
 * storyboard_plan（docs/studio.md §4.3）：需求 → 分镜 → 逐镜生成。
 * LLM 拆镜（严格 JSON 数组），逐镜走 JobEngine——同一套审批门与预算。
 */
public final class StoryboardTool implements Tool {

    private final LlmService llm;
    private final JobEngine engine;

    public StoryboardTool(LlmService llm, JobEngine engine) {
        this.llm = llm;
        this.engine = engine;
    }

    @Override public String name() { return "storyboard_plan"; }
    @Override public boolean costsMoney() { return true; }

    @Override
    public String description() {
        return "把一个短片/套图需求拆成分镜，并逐镜生成。concept 是一句话需求；"
                + "scenes 是镜头数（2–8）。每个镜头一个生成任务，共享一个批次 id。";
    }

    @Override
    public JsonObject parametersSchema() {
        JsonObject schema = Tool.objectSchema("concept", "scenes");
        var props = schema.getAsJsonObject("properties");
        props.add("concept", Tool.stringProp("一句话需求"));
        props.add("scenes", Tool.intProp("镜头数", 2, 8, 4));
        return schema;
    }

    @Override
    public JsonObject execute(ToolContext ctx, JsonObject args) throws Exception {
        String concept = args.get("concept").getAsString();
        int scenes = Math.max(2, Math.min(8, args.get("scenes").getAsInt()));

        JsonArray messages = new JsonArray();
        JsonObject sys = new JsonObject();
        sys.addProperty("role", "system");
        sys.addProperty("content",
                "你是分镜导演。把需求拆成 N 个镜头，每个镜头一句出图提示词（中文，"
                        + "主体/场景/构图/光影齐全）。只输出 JSON 数组，每个元素"
                        + " {\"shot\": 镜号, \"prompt\": \"...\"}，不要别的字。");
        messages.add(sys);
        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.addProperty("content", "需求：" + concept + "\n镜头数：" + scenes);
        messages.add(user);

        LlmService.LlmReply reply = llm.chat(null, messages, null, t -> {});
        JsonArray shots;
        try {
            String text = reply.content().strip();
            if (text.startsWith("```")) {
                text = text.replaceAll("^```(json)?\\s*", "").replaceAll("\\s*```$", "");
            }
            shots = JsonParser.parseString(text).getAsJsonArray();
        } catch (Exception e) {
            JsonObject err = new JsonObject();
            err.addProperty("error", "invalid_params");
            err.addProperty("message", "分镜解析失败：" + reply.content());
            return err;
        }

        String batchId = "storyboard-" + java.util.UUID.randomUUID();
        JsonArray out = new JsonArray();
        long totalCents = 0;
        String provider = ctx.mediaProvider();
        String model = ctx.mediaModel();
        if (provider == null || provider.isBlank() || model == null || model.isBlank()) {
            JsonObject err = new JsonObject();
            err.addProperty("error", "media_model_required");
            err.addProperty("message", "还没有选择媒体模型，分镜无法逐镜生成；先选一个再试。");
            return err;
        }
        int i = 0;
        for (var el : shots) {
            JsonObject shot = el.getAsJsonObject();
            JsonObject params = new JsonObject();
            params.addProperty("prompt", shot.get("prompt").getAsString());
            params.addProperty("size", "1024x1024");
            params.addProperty("n", 1);
            JobView job = engine.submit(ctx.projectId(), ctx.identity().id(), "agent",
                    "T2I", provider, model, params,
                    List.<MediaProvider.Reference>of(), batchId + "-" + (i++));
            totalCents += job.costEstimate();
            JsonObject s = new JsonObject();
            s.addProperty("shot", shot.has("shot") ? shot.get("shot").getAsInt() : i);
            s.addProperty("prompt", shot.get("prompt").getAsString());
            s.addProperty("jobId", job.id());
            s.addProperty("state", job.state().name());
            s.addProperty("model", model);
            s.addProperty("costCents", job.costEstimate());
            out.add(s);
        }
        JsonObject result = new JsonObject();
        result.add("scenes", out);
        result.addProperty("batchId", batchId);
        result.addProperty("provider", provider);
        result.addProperty("model", model);
        result.addProperty("totalCostCents", totalCents);
        return result;
    }
}
