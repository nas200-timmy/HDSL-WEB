package org.hdsl.studio.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.hdsl.studio.provider.Capability;
import org.hdsl.studio.provider.GenerateRequest;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.provider.ModelSpec;
import org.hdsl.studio.provider.ProviderException;
import org.hdsl.studio.provider.ProviderKeys;
import org.hdsl.studio.provider.ProviderRegistry;
import org.hdsl.studio.server.Json;
import java.util.List;

/** /api/providers — catalogue with capabilities, models, pricing; /api/estimate. */
public final class ProvidersServlet extends HttpServlet {

    private final ProviderRegistry providers;
    private final ProviderKeys keys;
    private final java.nio.file.Path dataDir;

    public ProvidersServlet(ProviderRegistry providers, ProviderKeys keys,
                            java.nio.file.Path dataDir) {
        this.providers = providers;
        this.keys = keys;
        this.dataDir = dataDir;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String path = req.getPathInfo() == null ? "" : req.getPathInfo();
        if (path.endsWith("/models")) {
            listModels(path.substring(1, path.length() - "/models".length()), res);
            return;
        }
        JsonArray out = new JsonArray();
        for (MediaProvider p : providers.all()) {
            JsonObject o = new JsonObject();
            o.addProperty("id", p.id());
            JsonArray caps = new JsonArray();
            for (Capability c : p.capabilities()) caps.add(c.name());
            o.add("capabilities", caps);
            o.addProperty("configured", providers.isConfigured(p.id(), keys));
            JsonArray keyList = new JsonArray();
            try {
                for (ProviderKeys.Entry e : keys.list(p.id())) {
                    JsonObject ko = new JsonObject();
                    ko.addProperty("id", e.id());
                    ko.addProperty("label", e.label());
                    ko.addProperty("keyTail", e.keyTail());
                    ko.addProperty("baseUrl", e.baseUrl());
                    keyList.add(ko);
                }
            } catch (Exception ignored) {
            }
            o.add("keys", keyList);
            JsonArray models = new JsonArray();
            for (ModelSpec m : p.models()) {
                JsonObject mo = new JsonObject();
                mo.addProperty("id", m.id());
                mo.addProperty("version", m.version());
                mo.add("inputSchema", m.inputSchema());
                JsonObject pricing = new JsonObject();
                pricing.addProperty("unitCents", m.pricing().unitCents());
                pricing.addProperty("unit", m.pricing().unitCents() >= 0 ? m.pricing().unit() : "");
                mo.add("pricing", pricing);
                mo.addProperty("supportsChinesePrompt", m.supportsChinesePrompt());
                mo.addProperty("chineseTextRender", m.chineseTextRender());
                mo.addProperty("deprecatedAt", m.deprecatedAt());
                models.add(mo);
            }
            o.add("models", models);
            out.add(o);
        }
        Json.ok(res, out);
    }


    /** GET /api/providers/<id>/models —— 让实例自己去供应商拉实时模型列表。 */
    private void listModels(String providerId, HttpServletResponse res) throws IOException {
        MediaProvider p = providers.get(providerId);
        if (p == null) {
            Json.error(res, 404, "invalid_params", "未知供应商");
            return;
        }
        java.util.List<String> ids = new java.util.ArrayList<>();
        String source = "static";
        try {
            ProviderKeys.Resolved k = keys.resolve(providerId);
            String key = k == null ? null : k.apiKey();
            String base = k == null || k.baseUrl() == null || k.baseUrl().isBlank()
                    ? null : k.baseUrl().replaceAll("/+$", "");
            if ("bailian".equals(providerId)) {
                String url = org.hdsl.studio.provider.bailian.BailianProvider.MODELS_URL;
                ids = fetchOpenAiModels(url, key);
                source = "cloud";
            } else if ("siliconflow".equals(providerId)) {
                ids = fetchOpenAiModels((base == null ? "https://api.siliconflow.cn/v1" : base)
                        + "/models", key);
                source = "cloud";
            } else if ("comfyui".equals(providerId)) {
                ids = fetchComfyCheckpoints(base, key);
                source = "local";
            }
        } catch (Exception e) {
            // 拉不到就退回静态清单，UI 会标明 source=static。
            source = "static";
        }
        if (ids.isEmpty()) {
            for (ModelSpec m : p.models()) ids.add(m.id());
            source = "static";
        }
        JsonObject out = new JsonObject();
        out.addProperty("provider", providerId);
        out.addProperty("source", source);
        out.addProperty("fetchedAt", System.currentTimeMillis());
        JsonArray models = new JsonArray();
        for (String id : ids) {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            models.add(o);
        }
        out.add("models", models);
        Json.ok(res, out);
    }

    private static java.util.List<String> fetchOpenAiModels(String url, String key)
            throws Exception {
        java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient();
        var builder = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).GET();
        if (key != null && !key.isBlank()) builder.header("Authorization", "Bearer " + key);
        var res = client.send(builder.build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) throw new IllegalStateException("HTTP " + res.statusCode());
        JsonObject root = com.google.gson.JsonParser.parseString(res.body()).getAsJsonObject();
        java.util.List<String> ids = new java.util.ArrayList<>();
        com.google.gson.JsonArray data = root.has("data")
                ? root.getAsJsonArray("data") : new com.google.gson.JsonArray();
        for (var el : data) {
            if (el.isJsonObject() && el.getAsJsonObject().has("id")) {
                ids.add(el.getAsJsonObject().get("id").getAsString());
            }
        }
        return ids;
    }

    private static java.util.List<String> fetchComfyCheckpoints(String base, String key)
            throws Exception {
        if (base == null) throw new IllegalStateException("no base");
        java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient();
        var res = client.send(java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create(base + "/object_info")).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) throw new IllegalStateException("HTTP " + res.statusCode());
        JsonObject root = com.google.gson.JsonParser.parseString(res.body()).getAsJsonObject();
        java.util.List<String> ids = new java.util.ArrayList<>();
        if (root.has("CheckpointLoaderSimple")) {
            var required = root.getAsJsonObject("CheckpointLoaderSimple")
                    .getAsJsonObject("input").getAsJsonObject("required");
            if (required.has("ckpt_name")) {
                var list = required.getAsJsonArray("ckpt_name").get(0).getAsJsonArray();
                for (var v : list) ids.add(v.getAsString());
            }
        }
        return ids;
    }

    /** POST /api/providers/estimate · /keys · /keys/delete · /test */
    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String action = req.getPathInfo() == null ? "" : req.getPathInfo();
        try {
            switch (action) {
                case "/estimate" -> estimate(req, res);
                case "/keys" -> {
                    JsonObject body = Json.body(req);
                    keys.add(body.get("provider").getAsString(),
                            body.get("key").getAsString(),
                            body.has("baseUrl") ? body.get("baseUrl").getAsString() : null,
                            body.has("label") ? body.get("label").getAsString() : null);
                    Json.ok(res, new JsonObject());
                }
                case "/install-cli" -> {
                    var out = org.hdsl.studio.provider.wan.WanCliProvider.install(
                            dataDir.resolve("tools"));
                    Json.ok(res, out);
                }
                case "/keys/delete" -> {
                    keys.remove(Json.body(req).get("id").getAsString());
                    Json.ok(res, new JsonObject());
                }
                case "/test" -> {
                    String pid = Json.body(req).get("provider").getAsString();
                    MediaProvider p = providers.get(pid);
                    if ("wan-cli".equals(pid)) {
                        String bin = org.hdsl.studio.provider.wan.WanCliProvider
                                .resolveBin(dataDir.resolve("tools"));
                        var probe = org.hdsl.studio.provider.wan.WanCliProvider.probe(bin);
                        var resolved = keys.resolve("wan-cli");
                        var auth = org.hdsl.studio.provider.wan.WanCliProvider.authStatus(bin,
                                resolved == null ? null : resolved.apiKey(),
                                org.hdsl.studio.provider.wan.WanCliProvider.site(resolved));
                        JsonObject o = new JsonObject();
                        o.addProperty("ok", probe.get("available").getAsBoolean()
                                && auth.get("ok").getAsBoolean());
                        o.add("probe", probe);
                        o.add("auth", auth);
                        o.addProperty("latencyMs", 0);
                        String authMsg = "";
                        try {
                            if (auth.has("status") && auth.get("status").isJsonObject()) {
                                var st = auth.getAsJsonObject("status");
                                if (st.has("details") && st.get("details").isJsonObject()) {
                                    var d = st.getAsJsonObject("details");
                                    authMsg = d.has("errorMsg") ? d.get("errorMsg").getAsString()
                                            : (d.has("errorCode") ? d.get("errorCode").getAsString() : "");
                                } else if (st.has("errorMsg")) {
                                    authMsg = st.get("errorMsg").getAsString();
                                }
                            }
                        } catch (Exception ignored) {
                        }
                        o.addProperty("hint", probe.get("available").getAsBoolean()
                                ? (auth.get("ok").getAsBoolean()
                                        ? "CLI 与 AccessKey 都正常"
                                        : "CLI 在，AccessKey 验证失败：" + authMsg
                                          + "（去 设置 → 模型管理 填 Wan AccessKey；站点默认 cn）")
                                : "容器里没有 wan 命令：点「安装 CLI」或重建镜像（镜像内置 @wan-ai/cli）");
                        Json.ok(res, o);
                    } else if (p instanceof org.hdsl.studio.provider.siliconflow.SiliconFlowProvider sf) {
                        long start = System.currentTimeMillis();
                        sf.test();
                        JsonObject o = new JsonObject();
                        o.addProperty("ok", true);
                        o.addProperty("latencyMs", System.currentTimeMillis() - start);
                        Json.ok(res, o);
                    } else if (p != null) {
                        Json.ok(res, okPlaceholder());
                    } else {
                        Json.error(res, 400, "invalid_params", "未知供应商");
                    }
                }
                default -> Json.error(res, 404, "invalid_params", "未知接口");
            }
        } catch (ProviderException e) {
            Json.error(res, 400, e.code(), e.getMessage());
        } catch (Exception e) {
            org.hdsl.studio.server.Log.warn("[studio] providers request failed: " + e);
            Json.error(res, 500, "internal", "操作失败：" + e.getMessage());
        }
    }

    private static JsonObject okPlaceholder() {
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        o.addProperty("latencyMs", 0);
        return o;
    }

    private void estimate(HttpServletRequest req, HttpServletResponse res) throws IOException {
        JsonObject body = Json.body(req);
        MediaProvider provider = providers.get(
                body.has("provider") ? body.get("provider").getAsString() : "");
        if (provider == null) {
            Json.error(res, 400, "invalid_params", "未知供应商");
            return;
        }
        GenerateRequest r = new GenerateRequest(
                Capability.valueOf(body.get("kind").getAsString()),
                body.get("model").getAsString(),
                body.has("params") ? body.getAsJsonObject("params") : new JsonObject(),
                List.of());
        JsonObject o = new JsonObject();
        o.addProperty("cents", provider.estimateCents(r));
        Json.ok(res, o);
    }
}
