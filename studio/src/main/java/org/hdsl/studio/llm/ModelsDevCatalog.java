package org.hdsl.studio.llm;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.hdsl.studio.server.Log;

/**
 * models.dev 供应商目录（docs/studio.md §4.2「模型服务」）：和面板同一份数据源，
 * 让「添加模型服务」不是四选一，而是整个目录可选。12 小时 TTL，落盘一份兜底，
 * 网络失败时用缓存目录继续服务。
 */
public final class ModelsDevCatalog {

    private static final String URL = "https://models.dev/api.json";
    private static final long TTL_MS = 12L * 3600 * 1000;

    public interface Fetch {
        String get(String url) throws Exception;
    }

    public static final Fetch HTTP = (url) -> {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(3))
                .GET()
                .build();
        HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) {
            throw new IllegalStateException("models.dev HTTP " + res.statusCode());
        }
        return res.body();
    };

    private final Path cacheFile;
    private final Fetch fetch;
    private volatile JsonObject data;
    private volatile long fetchedAt;

    public ModelsDevCatalog(Path dataRoot) {
        this(dataRoot, HTTP);
    }

    public ModelsDevCatalog(Path dataRoot, Fetch fetch) {
        this.cacheFile = dataRoot.resolve("catalog").resolve("models-dev.json");
        this.fetch = fetch;
    }

    private JsonObject data() {
        long now = System.currentTimeMillis();
        if (data != null && now - fetchedAt < TTL_MS) return data;
        synchronized (this) {
            if (data != null && System.currentTimeMillis() - fetchedAt < TTL_MS) return data;
            try {
                String body = fetch.get(URL);
                JsonObject parsed = JsonParser.parseString(body).getAsJsonObject();
                data = parsed;
                fetchedAt = System.currentTimeMillis();
                try {
                    Files.createDirectories(cacheFile.getParent());
                    Files.writeString(cacheFile, body, StandardCharsets.UTF_8);
                } catch (Exception ignored) {
                }
            } catch (Exception e) {
                Log.warn("[studio] models.dev fetch failed, using cache: " + e.getMessage());
                if (data == null) {
                    try {
                        if (Files.isRegularFile(cacheFile)) {
                            data = JsonParser.parseString(Files.readString(cacheFile))
                                    .getAsJsonObject();
                            fetchedAt = System.currentTimeMillis() - TTL_MS / 2;
                        }
                    } catch (Exception ignored) {
                    }
                }
                if (data == null) data = new JsonObject();
                // 失败也要退避：否则每个请求都去连一次，设置页会一直转圈。
                long backoff = Math.max(0, TTL_MS - 5 * 60_000L);
                fetchedAt = System.currentTimeMillis() - backoff;
            }
            return data;
        }
    }

    /** [{id, name, api, doc, modelCount}] sorted by name; empty when the catalog is unavailable. */
    public JsonArray providers() {
        JsonArray out = new JsonArray();
        JsonObject root = data();
        for (String id : root.keySet()) {
            JsonElement el = root.get(id);
            if (el == null || !el.isJsonObject()) continue;
            JsonObject p = el.getAsJsonObject();
            JsonObject entry = new JsonObject();
            entry.addProperty("id", id);
            entry.addProperty("name", text(p, "name", id));
            entry.addProperty("api", text(p, "api", ""));
            entry.addProperty("doc", text(p, "doc", ""));
            entry.addProperty("modelCount",
                    p.has("models") && p.get("models").isJsonObject()
                            ? p.getAsJsonObject("models").size() : 0);
            out.add(entry);
        }
        var list = new java.util.ArrayList<JsonObject>();
        for (JsonElement el : out) list.add(el.getAsJsonObject());
        list.sort((a, b) -> a.get("name").getAsString()
                .compareToIgnoreCase(b.get("name").getAsString()));
        JsonArray sorted = new JsonArray();
        list.forEach(sorted::add);
        return sorted;
    }

    /** {id, name, api, models: [{id, name, reasoning, tool_call, attachment, context}]}. */
    public JsonObject provider(String id) {
        JsonObject root = data();
        JsonObject out = new JsonObject();
        if (!root.has(id) || !root.get(id).isJsonObject()) {
            out.add("models", new JsonArray());
            return out;
        }
        JsonObject p = root.getAsJsonObject(id);
        out.addProperty("id", id);
        out.addProperty("name", text(p, "name", id));
        out.addProperty("api", text(p, "api", ""));
        out.addProperty("doc", text(p, "doc", ""));
        JsonArray models = new JsonArray();
        if (p.has("models") && p.get("models").isJsonObject()) {
            JsonObject ms = p.getAsJsonObject("models");
            for (String mid : ms.keySet()) {
                JsonElement mel = ms.get(mid);
                JsonObject m = mel != null && mel.isJsonObject() ? mel.getAsJsonObject()
                        : new JsonObject();
                JsonObject entry = new JsonObject();
                entry.addProperty("id", mid);
                entry.addProperty("name", text(m, "name", mid));
                entry.addProperty("reasoning", bool(m, "reasoning"));
                entry.addProperty("toolCall", bool(m, "tool_call"));
                entry.addProperty("attachment", bool(m, "attachment"));
                if (m.has("limit") && m.get("limit").isJsonObject()) {
                    JsonObject limit = m.getAsJsonObject("limit");
                    if (limit.has("context") && limit.get("context").isJsonPrimitive()) {
                        entry.addProperty("context", limit.get("context").getAsLong());
                    }
                    if (limit.has("output") && limit.get("output").isJsonPrimitive()) {
                        entry.addProperty("output", limit.get("output").getAsLong());
                    }
                }
                models.add(entry);
            }
        }
        out.add("models", models);
        return out;
    }

    private static String text(JsonObject o, String key, String def) {
        if (o == null || !o.has(key) || !o.get(key).isJsonPrimitive()) return def;
        return o.get(key).getAsString();
    }

    private static boolean bool(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive()
                && o.get(key).getAsBoolean();
    }

    /**
     * 语言模型是否声明支持图片输入（models.dev 的 {@code attachment}）。
     * 内置服务的 id 与 models.dev 的供应商 id 不一致（qwen→alibaba、glm→zhipuai），
     * 先按别名找，再按模型 id 全目录兜底；查不到就按「没有视觉能力」处理。
     */
    public boolean supportsImageInput(String serviceId, String modelId) {
        if (modelId == null || modelId.isBlank()) return false;
        JsonObject root = data();
        if (root.size() == 0) return false;
        String pid = providerAlias(serviceId);
        if (pid != null && root.has(pid) && root.get(pid).isJsonObject()) {
            Boolean direct = attachment(root.getAsJsonObject(pid), modelId);
            if (direct != null) return direct;
        }
        // 自定义服务的模型 id 通常也能在目录里找到：按 id 兜底。
        for (String key : root.keySet()) {
            if (key.equals(pid)) continue;
            JsonObject p = root.get(key).isJsonObject() ? root.getAsJsonObject(key) : null;
            if (p != null) {
                Boolean hit = attachment(p, modelId);
                if (hit != null) return hit;
            }
        }
        return false;
    }

    /**
     * 给模型选择器用的能力标签：vision / files / reasoning / tools / 上下文 / 来源。
     * 只返回目录里查得到的模型；查不到的不编造。
     */
    public JsonObject modelFlags(String serviceId, java.util.List<String> modelIds) {
        JsonObject out = new JsonObject();
        JsonObject root = data();
        if (root.size() == 0) return out;
        String pid = providerAlias(serviceId);
        JsonObject direct = pid != null && root.has(pid) && root.get(pid).isJsonObject()
                ? root.getAsJsonObject(pid) : null;
        for (String id : modelIds) {
            JsonObject model = findModel(root, direct, id);
            if (model == null) continue;
            out.add(id, capabilitiesOf(model));
        }
        return out;
    }

    /**
     * 某个服务默认模型的能力（`/api/llm/services` 的 capabilities）。
     * 目录查不到时返回保守值：能力全 false、上下文 0、source=unknown。
     */
    public JsonObject capabilities(String serviceId, String modelId) {
        JsonObject unknown = new JsonObject();
        unknown.addProperty("vision", false);
        unknown.addProperty("files", false);
        unknown.addProperty("reasoning", false);
        unknown.addProperty("tools", false);
        unknown.addProperty("maxContext", 0);
        unknown.addProperty("maxOutput", 0);
        unknown.addProperty("source", "unknown");
        if (modelId == null || modelId.isBlank()) return unknown;
        JsonObject root = data();
        if (root.size() == 0) return unknown;
        String pid = providerAlias(serviceId);
        JsonObject direct = pid != null && root.has(pid) && root.get(pid).isJsonObject()
                ? root.getAsJsonObject(pid) : null;
        JsonObject model = findModel(root, direct, modelId);
        return model == null ? unknown : capabilitiesOf(model);
    }

    private static JsonObject capabilitiesOf(JsonObject model) {
        JsonObject caps = new JsonObject();
        caps.addProperty("vision", bool(model, "attachment"));
        // models.dev 没有「原生文档块」这一维，和面板目录一样保守为 false。
        caps.addProperty("files", false);
        caps.addProperty("reasoning", bool(model, "reasoning"));
        caps.addProperty("tools", bool(model, "tool_call"));
        caps.addProperty("maxContext", limit(model, "context"));
        caps.addProperty("maxOutput", limit(model, "output"));
        caps.addProperty("source", "catalog");
        return caps;
    }

    private static long limit(JsonObject model, String key) {
        if (!model.has("limit") || !model.get("limit").isJsonObject()) return 0;
        JsonObject limit = model.getAsJsonObject("limit");
        return limit.has(key) && limit.get(key).isJsonPrimitive()
                ? limit.get(key).getAsLong() : 0;
    }

    private static String providerAlias(String serviceId) {
        if (serviceId == null) return null;
        // 面板继承的 id 是 `panel:<account>`，账户组和 models.dev 的供应商 id
        // 不是一套命名；交给 findModel 按模型 id 全目录兜底。
        if (serviceId.startsWith("panel:")) return null;
        return switch (serviceId) {
            case "qwen" -> "alibaba";
            case "glm" -> "zhipuai";
            default -> serviceId;
        };
    }

    private static JsonObject findModel(JsonObject root, JsonObject direct, String modelId) {
        if (direct != null && direct.has("models") && direct.get("models").isJsonObject()) {
            JsonObject models = direct.getAsJsonObject("models");
            if (models.has(modelId) && models.get(modelId).isJsonObject()) {
                return models.getAsJsonObject(modelId);
            }
        }
        for (String key : root.keySet()) {
            JsonObject p = root.get(key).isJsonObject() ? root.getAsJsonObject(key) : null;
            if (p == null || !p.has("models") || !p.get("models").isJsonObject()) continue;
            JsonObject models = p.getAsJsonObject("models");
            if (models.has(modelId) && models.get(modelId).isJsonObject()) {
                return models.getAsJsonObject(modelId);
            }
        }
        return null;
    }

    private static Boolean attachment(JsonObject provider, String modelId) {
        if (!provider.has("models") || !provider.get("models").isJsonObject()) return null;
        JsonObject models = provider.getAsJsonObject("models");
        if (!models.has(modelId) || !models.get(modelId).isJsonObject()) return null;
        return bool(models.getAsJsonObject(modelId), "attachment");
    }
}
