package org.hdsl.studio.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.hdsl.studio.llm.LlmService;
import org.hdsl.studio.server.Json;

/**
 * POST /api/prompts/enhance — 用配置的语言模型把中文口语改写成结构化提示词。
 * 这是「agent 先处理提示词」的显式入口：直接生成/外部调用都能在提交前过一遍。
 */
public final class EnhanceServlet extends HttpServlet {

    private final LlmService llm;

    public EnhanceServlet(LlmService llm) {
        this.llm = llm;
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
        JsonObject body = Json.body(req);
        String text = body.has("text") ? body.get("text").getAsString().strip() : "";
        String kind = body.has("kind") ? body.get("kind").getAsString() : "T2I";
        if (text.isEmpty()) {
            Json.error(res, 400, "invalid_params", "text 不能为空");
            return;
        }
        try {
            JsonArray messages = new JsonArray();
            JsonObject sys = new JsonObject();
            sys.addProperty("role", "system");
            sys.addProperty("content", systemFor(kind));
            messages.add(sys);
            JsonObject user = new JsonObject();
            user.addProperty("role", "user");
            user.addProperty("content", text);
            messages.add(user);

            LlmService.LlmReply reply = llm.chat(null, messages, null, t -> {});
            String prompt = reply.content().strip();
            if (prompt.isEmpty()) {
                Json.error(res, 502, "provider_unavailable", "模型没有返回内容");
                return;
            }
            JsonObject out = new JsonObject();
            out.addProperty("prompt", prompt);
            Json.ok(res, out);
        } catch (LlmService.LlmException e) {
            Json.error(res, 400, e.code, e.getMessage());
        } catch (Exception e) {
            Json.error(res, 500, "internal", "提示词优化失败：" + e.getMessage());
        }
    }

    private static String systemFor(String kind) {
        if ("T2V".equalsIgnoreCase(kind) || "I2V".equalsIgnoreCase(kind)
                || "FLF2V".equalsIgnoreCase(kind)) {
            return "你是视频提示词装配器。把用户的中文需求改写成视频生成提示词：主体、动作、"
                    + "镜头运动、场景、光影、风格、节奏，按顺序逗号连接；保留中文；只输出提示词本身。"
                    + "不要编造用户没说的具体人物或品牌。";
        }
        return "你是提示词装配器。把用户的中文口语改写成出图提示词：主体、场景、构图、"
                + "光影、风格、质感，按顺序逗号连接；保留中文；只输出提示词本身。"
                + "忠实于用户意图：用户说「小一点的角色立绘」就写清风格与构图，"
                + "不要擅自替换成别的题材。";
    }
}
