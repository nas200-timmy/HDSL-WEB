package org.hdsl.studio.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.db.SettingsStore;
import org.hdsl.studio.llm.LlmProfile;
import org.hdsl.studio.llm.LlmService;
import org.hdsl.studio.provider.Capability;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.provider.ModelSpec;
import org.hdsl.studio.provider.ProviderKeys;
import org.hdsl.studio.provider.ProviderRegistry;
import org.hdsl.studio.server.Json;

/**
 * GET  /api/models        — 模型目录：语言模型 profile + 媒体供应商的全部模型 +
 *                          当前默认（docs/studio.md §4.1，模型管理成为一个体系）。
 * POST /api/models/defaults — 设默认语言模型 / 每能力的默认媒体模型。
 */
public final class ModelsServlet extends HttpServlet {

    public static final String LLM_DEFAULT = "models.defaults.llm";
    public static final String MEDIA_DEFAULT = "models.defaults.media";

    private final Db db;
    private final LlmService llm;
    private final ProviderRegistry providers;
    private final ProviderKeys keys;
    private final SettingsStore settings;

    public ModelsServlet(Db db, LlmService llm, ProviderRegistry providers,
                         ProviderKeys keys, SettingsStore settings) {
        this.db = db;
        this.llm = llm;
        this.providers = providers;
        this.keys = keys;
        this.settings = settings;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        try {
            JsonObject out = new JsonObject();

            JsonObject llmJson = new JsonObject();
            String defaultProfile = settings.get(LLM_DEFAULT);
            llmJson.addProperty("defaultProfile", defaultProfile == null ? "" : defaultProfile);
            JsonArray profiles = new JsonArray();
            for (LlmService.ServiceInfo svc : llm.listServices()) {
                JsonObject o = new JsonObject();
                o.addProperty("id", svc.id());
                o.addProperty("label", svc.label());
                LlmProfile builtin = LlmProfile.BUILTIN.get(svc.id());
                o.addProperty("defaultModel",
                        builtin != null ? builtin.defaultModel() : svc.model());
                o.addProperty("configured", svc.configured());
                o.addProperty("builtin", svc.builtin());
                if (svc.configured()) {
                    o.addProperty("baseUrl", svc.baseUrl());
                    o.addProperty("model", svc.model());
                    o.addProperty("keyTail", svc.keyTail());
                }
                profiles.add(o);
            }
            llmJson.add("profiles", profiles);
            out.add("llm", llmJson);

            JsonObject mediaJson = new JsonObject();
            String mediaDefault = settings.get(MEDIA_DEFAULT);
            mediaJson.add("defaults", mediaDefault == null ? new JsonObject()
                    : JsonParser.parseString(mediaDefault).getAsJsonObject());
            JsonArray providersJson = new JsonArray();
            for (MediaProvider p : providers.all()) {
                JsonObject o = new JsonObject();
                o.addProperty("id", p.id());
                o.addProperty("configured", providers.isConfigured(p.id(), keys));
                JsonArray caps = new JsonArray();
                for (Capability c : p.capabilities()) caps.add(c.name());
                o.add("capabilities", caps);
                JsonArray models = new JsonArray();
                for (ModelSpec m : p.models()) {
                    JsonObject mo = new JsonObject();
                    mo.addProperty("id", m.id());
                    mo.addProperty("version", m.version());
                    mo.addProperty("unitCents", m.pricing().unitCents());
                    mo.addProperty("unit", m.pricing().unit());
                    mo.addProperty("supportsChinesePrompt", m.supportsChinesePrompt());
                    mo.addProperty("chineseTextRender", m.chineseTextRender());
                    if (m.deprecatedAt() != null) {
                        mo.addProperty("deprecatedAt", m.deprecatedAt().toString());
                    }
                    models.add(mo);
                }
                o.add("models", models);
                providersJson.add(o);
            }
            mediaJson.add("providers", providersJson);
            out.add("media", mediaJson);

            Json.ok(res, out);
        } catch (Exception e) {
            Json.error(res, 500, "internal", "查询模型目录失败");
        }
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String action = req.getPathInfo() == null ? "" : req.getPathInfo();
        if (!"/defaults".equals(action)) {
            Json.error(res, 404, "invalid_params", "未知接口");
            return;
        }
        try {
            JsonObject body = Json.body(req);
            if (body.has("llm")) {
                String profile = body.get("llm").getAsString();
                if (!LlmProfile.BUILTIN.containsKey(profile)) {
                    Json.error(res, 400, "invalid_params", "未知语言模型： " + profile);
                    return;
                }
                settings.put(LLM_DEFAULT, profile);
            }
            if (body.has("media") && body.get("media").isJsonObject()) {
                JsonObject media = body.getAsJsonObject("media");
                JsonObject merged = new JsonObject();
                String existing = settings.get(MEDIA_DEFAULT);
                if (existing != null) {
                    merged = JsonParser.parseString(existing).getAsJsonObject();
                }
                for (String capName : media.keySet()) {
                    Capability cap;
                    try {
                        cap = Capability.valueOf(capName);
                    } catch (IllegalArgumentException e) {
                        Json.error(res, 400, "invalid_params", "未知能力： " + capName);
                        return;
                    }
                    JsonObject pick = media.getAsJsonObject(capName);
                    String providerId = pick.get("provider").getAsString();
                    String modelId = pick.get("model").getAsString();
                    MediaProvider provider = providers.get(providerId);
                    if (provider == null || !provider.capabilities().contains(cap)
                            || provider.model(modelId) == null) {
                        Json.error(res, 400, "invalid_params",
                                providerId + "/" + modelId + " 不支持 " + capName);
                        return;
                    }
                    merged.add(capName, pick);
                }
                settings.put(MEDIA_DEFAULT, merged.toString());
            }
            JsonObject out = new JsonObject();
            String stored = settings.get(LLM_DEFAULT);
            out.addProperty("defaultProfile", stored == null ? "" : stored);
            Json.ok(res, out);
        } catch (Exception e) {
            Json.error(res, 500, "internal", "保存默认模型失败");
        }
    }
}
