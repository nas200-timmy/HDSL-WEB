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
                mo.addProperty("kind", org.hdsl.studio.provider.ModelKinds.classify(m.id()));
                models.add(mo);
            }
            o.add("models", models);
            o.add("pulled", loadPulled(p.id()));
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
            } else if ("qianwen".equals(providerId)) {
                // Token Plan / 千问 MaaS：模型目录在 compatible-mode 下，和聊天同源。
                String host = base == null || base.isBlank()
                        ? "https://token-plan.cn-beijing.maas.aliyuncs.com" : base;
                host = host.replaceAll("/compatible-mode/.*$", "").replaceAll("/+$", "");
                ids = fetchOpenAiModels(host + "/compatible-mode/v1/models", key);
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
        long fetchedAt = System.currentTimeMillis();
        JsonArray models = new JsonArray();
        for (String id : ids) {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("kind", org.hdsl.studio.provider.ModelKinds.classify(id));
            models.add(o);
        }
        JsonObject out = new JsonObject();
        out.addProperty("provider", providerId);
        out.addProperty("source", source);
        out.addProperty("fetchedAt", fetchedAt);
        out.add("models", models);
        savePulled(providerId, source, fetchedAt, models);
        Json.ok(res, out);
    }

    /// 拉取结果落盘：刷新页面后媒体选择器仍然能看到真实模型（含分类）。
    private void savePulled(String providerId, String source, long fetchedAt, JsonArray models) {
        try {
            java.nio.file.Path dir = dataDir.resolve("provider-models");
            java.nio.file.Files.createDirectories(dir);
            JsonObject cache = new JsonObject();
            cache.addProperty("source", source);
            cache.addProperty("fetchedAt", fetchedAt);
            cache.add("models", models);
            java.nio.file.Files.writeString(dir.resolve(providerId + ".json"), cache.toString());
        } catch (Exception e) {
            org.hdsl.studio.server.Log.warn("[studio] cannot cache models for " + providerId + ": " + e.getMessage());
        }
    }

    private JsonArray loadPulled(String providerId) {
        try {
            java.nio.file.Path file = dataDir.resolve("provider-models").resolve(providerId + ".json");
            if (!java.nio.file.Files.isRegularFile(file)) return new JsonArray();
            JsonObject cache = com.google.gson.JsonParser.parseString(
                    java.nio.file.Files.readString(file)).getAsJsonObject();
            return cache.has("models") ? cache.getAsJsonArray("models") : new JsonArray();
        } catch (Exception e) {
            return new JsonArray();
        }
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
                case "/keys/delete" -> {
                    keys.remove(Json.body(req).get("id").getAsString());
                    Json.ok(res, new JsonObject());
                }
                case "/test" -> {
                    String pid = Json.body(req).get("provider").getAsString();
                    MediaProvider p = providers.get(pid);
                    if ("qianwen".equals(pid) || "qianwen-paid".equals(pid) || "wan".equals(pid)) {
                        var resolved = keys.resolve(pid);
                        if (resolved == null || resolved.apiKey() == null || resolved.apiKey().isBlank()) {
                            JsonObject o = new JsonObject();
                            o.addProperty("ok", false);
                            o.addProperty("hint", "先填 API Key");
                            Json.ok(res, o);
                        } else if ("wan".equals(pid) && resolved.baseUrl() == null) {
                            Json.ok(res, org.hdsl.studio.provider.qianwen.QianwenVideoProvider
                                    .probe(resolved.apiKey(), "https://dashscope.aliyuncs.com"));
                        } else {
                            Json.ok(res, org.hdsl.studio.provider.qianwen.QianwenVideoProvider
                                    .probe(resolved.apiKey(), resolved.baseUrl()));
                        }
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
