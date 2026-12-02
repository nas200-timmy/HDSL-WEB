package org.hdsl.studio.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.hdsl.studio.llm.LlmProfile;
import org.hdsl.studio.llm.LlmService;
import org.hdsl.studio.server.Json;

/** /api/llm — 语言模型 key 管理（落盘加密、只回显尾号）与连通性测试。 */
public final class LlmServlet extends HttpServlet {

    private final LlmService llm;
    private final org.hdsl.studio.db.SettingsStore settings;
    private final org.hdsl.studio.llm.ModelsDevCatalog catalog;

    public LlmServlet(LlmService llm, org.hdsl.studio.db.SettingsStore settings,
                      org.hdsl.studio.llm.ModelsDevCatalog catalog) {
        this.llm = llm;
        this.settings = settings;
        this.catalog = catalog;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        if ("/catalog".equals(path)) {
            JsonObject o = new JsonObject();
            o.add("providers", catalog.providers());
            Json.ok(res, o);
            return;
        }
        if (path.startsWith("/catalog/")) {
            String id = java.net.URLDecoder.decode(path.substring("/catalog/".length()),
                    java.nio.charset.StandardCharsets.UTF_8);
            Json.ok(res, catalog.provider(id));
            return;
        }
        if ("/models".equals(path)) {
            String service = req.getParameter("service");
            JsonObject o = new JsonObject();
            JsonArray models = new JsonArray();
            for (String m : llm.cachedModels(service)) models.add(m);
            o.add("models", models);
            o.addProperty("fetchedAt", llm.modelsFetchedAt(service));
            Json.ok(res, o);
            return;
        }
        if ("/models/caps".equals(path)) {
            String service = req.getParameter("service");
            Json.ok(res, catalog.modelFlags(service, llm.cachedModels(service)));
            return;
        }
        if ("/services".equals(path)) {
            try {
                JsonArray out = new JsonArray();
                for (LlmService.ServiceInfo svc : llm.listServices()) {
                    JsonObject o = new JsonObject();
                    o.addProperty("id", svc.id());
                    o.addProperty("label", svc.label());
                    o.addProperty("builtin", svc.builtin());
                    o.addProperty("baseUrl", svc.baseUrl());
                    o.addProperty("protocol", svc.protocol());
                    o.addProperty("modelsPath", svc.modelsPath());
                    o.addProperty("chatPath", svc.chatPath());
                    o.addProperty("configured", svc.configured());
                    o.addProperty("model", svc.model());
                    o.addProperty("keyTail", svc.keyTail());
                    // 能力继承：默认模型在 models.dev 目录里查表；查不到保守 false。
                    // 列表接口不查目录（查不到时会阻塞首个请求），能力由
                    // /api/llm/models/caps 异步拉；这里给保守值。
                    com.google.gson.JsonObject caps = new com.google.gson.JsonObject();
                    caps.addProperty("vision", false);
                    caps.addProperty("files", false);
                    caps.addProperty("reasoning", false);
                    caps.addProperty("tools", false);
                    caps.addProperty("maxContext", 0);
                    caps.addProperty("maxOutput", 0);
                    caps.addProperty("source", "unknown");
                    o.add("capabilities", caps);
                    out.add(o);
                }
                Json.ok(res, out);
            } catch (Exception e) {
                Json.error(res, 500, "internal", "查询模型服务失败");
            }
            return;
        }
        try {
            JsonArray profiles = new JsonArray();
            var configured = new java.util.HashMap<String, LlmService.ConfiguredKey>();
            for (var k : llm.listKeys()) configured.put(k.profile(), k);
            for (LlmProfile p : LlmProfile.BUILTIN.values()) {
                JsonObject o = new JsonObject();
                o.addProperty("id", p.id());
                o.addProperty("label", p.label());
                o.addProperty("defaultModel", p.defaultModel());
                LlmService.ConfiguredKey k = configured.get(p.id());
                o.addProperty("configured", k != null);
                if (k != null) {
                    o.addProperty("baseUrl", k.baseUrl());
                    o.addProperty("model", k.model());
                    o.addProperty("keyTail", k.keyTail()); // 只回显尾号（§1.2）
                }
                profiles.add(o);
            }
            Json.ok(res, profiles);
        } catch (Exception e) {
            Json.error(res, 500, "internal", "查询失败");
        }
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String action = req.getPathInfo() == null ? "" : req.getPathInfo();
        try {
            switch (action) {
                case "/services" -> {
                    JsonObject body = Json.body(req);
                    String id = body.has("id") && !body.get("id").isJsonNull()
                            ? body.get("id").getAsString() : null;
                    String label = body.has("label") ? body.get("label").getAsString().strip() : "";
                    String baseUrl = body.has("baseUrl") ? body.get("baseUrl").getAsString().strip() : "";
                    String key = body.has("key") ? body.get("key").getAsString() : "";
                    String model = body.has("model") ? body.get("model").getAsString().strip() : "";
                    String modelsPath = body.has("modelsPath") ? body.get("modelsPath").getAsString().strip() : "/models";
                    String chatPath = body.has("chatPath") ? body.get("chatPath").getAsString().strip() : "/chat/completions";
                    if (label.isEmpty() || baseUrl.isEmpty() || model.isEmpty()) {
                        Json.error(res, 400, "invalid_params", "显示名称、API 地址、默认模型必填");
                        return;
                    }
                    // 内置三家不是自定义服务：保存/换 key 走它们自己的通道。
                    if (id != null && LlmProfile.BUILTIN.containsKey(id)) {
                        if (key != null && !key.isBlank()) {
                            llm.addKey(id, key, baseUrl, model);
                        } else {
                            llm.updateModel(id, model, baseUrl);
                        }
                        JsonObject o = new JsonObject();
                        o.addProperty("id", id);
                        Json.ok(res, o);
                        return;
                    }
                    LlmService.ServiceInfo saved = llm.upsertService(id, label, baseUrl, key,
                            model, modelsPath, chatPath);
                    JsonObject o = new JsonObject();
                    o.addProperty("id", saved.id());
                    Json.created(res, o);
                }
                case "/services/delete" -> {
                    llm.deleteService(Json.body(req).get("id").getAsString());
                    Json.ok(res, new JsonObject());
                }
                case "/services/models" -> {
                    JsonObject body = Json.body(req);
                    String serviceId = body.get("id").getAsString();
                    boolean refresh = body.has("refresh") && body.get("refresh").getAsBoolean();
                    List<String> models = refresh ? List.of() : llm.cachedModels(serviceId);
                    long fetchedAt = refresh ? 0 : llm.modelsFetchedAt(serviceId);
                    if (models.isEmpty()) {
                        models = llm.pullModels(serviceId);
                        fetchedAt = llm.modelsFetchedAt(serviceId);
                    }
                    JsonArray out = new JsonArray();
                    for (String m : models) out.add(m);
                    JsonObject o = new JsonObject();
                    o.add("models", out);
                    o.addProperty("fetchedAt", fetchedAt);
                    Json.ok(res, o);
                }
                case "/services/test" -> {
                    JsonObject body = Json.body(req);
                    JsonArray messages = new JsonArray();
                    JsonObject user = new JsonObject();
                    user.addProperty("role", "user");
                    user.addProperty("content", "回复「通」一个字");
                    messages.add(user);
                    long start = System.currentTimeMillis();
                    var reply = llm.chat(body.get("id").getAsString(), messages, null, t -> {});
                    JsonObject o = new JsonObject();
                    o.addProperty("ok", true);
                    o.addProperty("latencyMs", System.currentTimeMillis() - start);
                    o.addProperty("reply", reply.content().strip());
                    Json.ok(res, o);
                }
                case "/services/default" -> {
                    String id = Json.body(req).get("id").getAsString();
                    settings.put(ModelsServlet.LLM_DEFAULT, id);
                    Json.ok(res, new JsonObject());
                }
                case "/keys" -> {
                    JsonObject body = Json.body(req);
                    String profile = body.get("profile").getAsString();
                    String key = body.get("key").getAsString();
                    String baseUrl = body.has("baseUrl") ? body.get("baseUrl").getAsString() : null;
                    String model = body.has("model") ? body.get("model").getAsString() : null;
                    llm.addKey(profile, key, baseUrl, model);
                    Json.ok(res, new JsonObject());
                }
                case "/model" -> {
                    JsonObject body = Json.body(req);
                    String profile = body.get("profile").getAsString();
                    String model = body.get("model").getAsString();
                    String baseUrl = body.has("baseUrl") ? body.get("baseUrl").getAsString() : null;
                    if (model.isBlank()) {
                        Json.error(res, 400, "invalid_params", "模型 id 不能为空");
                        return;
                    }
                    llm.updateModel(profile, model, baseUrl);
                    Json.ok(res, new JsonObject());
                }
                case "/keys/delete" -> {
                    JsonObject body = Json.body(req);
                    llm.removeKey(body.get("profile").getAsString());
                    Json.ok(res, new JsonObject());
                }
                case "/test" -> {
                    JsonObject body = Json.body(req);
                    JsonArray messages = new JsonArray();
                    JsonObject user = new JsonObject();
                    user.addProperty("role", "user");
                    user.addProperty("content", "回复「通」一个字");
                    messages.add(user);
                    long start = System.currentTimeMillis();
                    var reply = llm.chat(body.get("profile").getAsString(), messages, null, t -> {});
                    JsonObject o = new JsonObject();
                    o.addProperty("ok", true);
                    o.addProperty("latencyMs", System.currentTimeMillis() - start);
                    o.addProperty("reply", reply.content().strip());
                    Json.ok(res, o);
                }
                default -> Json.error(res, 404, "invalid_params", "未知接口");
            }
        } catch (LlmService.LlmException e) {
            Json.error(res, 400, e.code, e.getMessage());
        } catch (Exception e) {
            Json.error(res, 500, "internal", "操作失败");
        }
    }
}
