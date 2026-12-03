package org.hdsl.studio.provider.siliconflow;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Set;
import org.hdsl.studio.job.JobState;
import org.hdsl.studio.provider.Capability;
import org.hdsl.studio.provider.GenerateRequest;
import org.hdsl.studio.provider.JobHandle;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.provider.ModelSpec;
import org.hdsl.studio.provider.ProviderException;
import org.hdsl.studio.provider.ProviderKeys;

/**
 * SiliconFlow（docs/studio.md §4.1 首批：最便宜、国内直连）。它的
 * /v1/images/generations 是同步接口——按 SPI 约定包成异步（submit 即完成
 * 调用，poll 恒 DONE，collect 给已下载的字节）。
 */
public final class SiliconFlowProvider implements MediaProvider {

    /** So tests can replay recorded responses instead of calling the real API. */
    public interface Transport {
        String post(String url, String apiKey, JsonObject body) throws Exception;
        byte[] download(String url) throws Exception;
        String get(String url, String apiKey) throws Exception;
    }

    public static final Transport HTTP = new Transport() {
        private final HttpClient client = HttpClient.newHttpClient();

        @Override
        public String post(String url, String apiKey, JsonObject body) throws Exception {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();
            HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) throw classify(res.statusCode(), res.body());
            return res.body();
        }

        @Override
        public byte[] download(String url) throws Exception {
            HttpResponse<byte[]> res = client.send(HttpRequest.newBuilder(URI.create(url)).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() != 200) {
                throw new ProviderException("provider_unavailable",
                        "下载产物失败: HTTP " + res.statusCode());
            }
            return res.body();
        }

        @Override
        public String get(String url, String apiKey) throws Exception {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + apiKey).build();
            HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) throw classify(res.statusCode(), res.body());
            return res.body();
        }
    };

    static ProviderException classify(int status, String body) {
        String detail = body != null && body.length() > 160 ? body.substring(0, 160) : body;
        return switch (status) {
            case 401, 403 -> new ProviderException("unauthorized", "key 无效或权限不足");
            case 400 -> new ProviderException("invalid_params", "参数被拒绝: " + detail);
            case 429 -> new ProviderException("rate_limited", "触发限速，稍后重试");
            default -> new ProviderException(status >= 500 ? "provider_unavailable" : "internal",
                    "HTTP " + status + ": " + detail);
        };
    }

    private final ProviderKeys keys;
    private final Transport transport;

    public SiliconFlowProvider(ProviderKeys keys, Transport transport) {
        this.keys = keys;
        this.transport = transport;
    }

    @Override
    public String id() {
        return "siliconflow";
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of(Capability.T2I);
    }

    @Override
    public List<ModelSpec> models() {
        return List.of(
                model("Kwai-Kolors/Kolors", 10, true, true),
                model("black-forest-labs/FLUX.1-schnell", 20, false, false));
    }

    private static ModelSpec model(String id, long cents, boolean chinese, boolean textRender) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", new JsonObject());
        var props = schema.getAsJsonObject("properties");
        props.add("prompt", strProp("提示词"));
        props.add("size", enumProp(new String[]{"1024x1024", "1280x720", "720x1280", "864x1152"},
                "尺寸"));
        props.add("n", intProp("张数", 1, 4, 1));
        props.add("seed", intProp("种子（-1 随机）", -1, Integer.MAX_VALUE, -1));
        return new ModelSpec(id, "1", schema, new JsonObject(),
                new ModelSpec.Pricing(cents, "image"), chinese, textRender, null);
    }

    private static JsonObject strProp(String title) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "string");
        o.addProperty("title", title);
        return o;
    }

    private static JsonObject enumProp(String[] values, String title) {
        JsonObject o = strProp(title);
        JsonArray arr = new JsonArray();
        for (String v : values) arr.add(v);
        o.add("enum", arr);
        return o;
    }

    private static JsonObject intProp(String title, int min, int max, int def) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "integer");
        o.addProperty("title", title);
        o.addProperty("minimum", min);
        o.addProperty("maximum", max);
        o.addProperty("default", def);
        return o;
    }

    @Override
    public long estimateCents(GenerateRequest r) {
        ModelSpec m = model(r.model());
        int n = r.params().has("n") ? r.params().get("n").getAsInt() : 1;
        return (m != null ? m.pricing().unitCents() : 10) * n;
    }

    /** Connectivity check without spending: list models (GET /v1/models). */
    public void test() throws Exception {
        ProviderKeys.Resolved key = keys.resolve(id());
        if (key == null) throw new ProviderException("unauthorized", "未配置 siliconflow key");
        transport.get(baseUrl(key) + "/models?type=text", key.apiKey());
    }

    @Override
    public JobHandle submit(GenerateRequest r) throws ProviderException {
        ProviderKeys.Resolved key;
        try {
            key = keys.resolve(id());
        } catch (Exception e) {
            throw new ProviderException("internal", "密钥读取失败", e);
        }
        if (key == null) throw new ProviderException("unauthorized", "未配置 siliconflow key");

        JsonObject body = new JsonObject();
        body.addProperty("model", r.model());
        body.addProperty("prompt", r.params().get("prompt").getAsString());
        body.addProperty("image_size",
                r.params().has("size") ? r.params().get("size").getAsString() : "1024x1024");
        body.addProperty("batch_size",
                r.params().has("n") ? r.params().get("n").getAsInt() : 1);
        if (r.params().has("seed") && r.params().get("seed").getAsLong() >= 0) {
            body.addProperty("seed", r.params().get("seed").getAsLong());
        }
        try {
            String response = transport.post(baseUrl(key) + "/images/generations",
                    key.apiKey(), body);
            JsonObject parsed = JsonParser.parseString(response).getAsJsonObject();
            JsonArray images = parsed.getAsJsonArray("images");
            List<byte[]> bytes = new java.util.ArrayList<>();
            for (var img : images) {
                bytes.add(transport.download(img.getAsJsonObject().get("url").getAsString()));
            }
            return new SyncHandle(r, bytes);
        } catch (ProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderException("provider_unavailable", String.valueOf(e.getMessage()), e);
        }
    }

    private static String baseUrl(ProviderKeys.Resolved key) {
        return key.baseUrl() != null && !key.baseUrl().isBlank()
                ? key.baseUrl() : "https://api.siliconflow.cn/v1";
    }

    /** A synchronous call wrapped into the async shape the engine expects. */
    private static final class SyncHandle implements JobHandle {
        private final String externalId = java.util.UUID.randomUUID().toString();
        private final GenerateRequest request;
        private final List<byte[]> images;

        SyncHandle(GenerateRequest request, List<byte[]> images) {
            this.request = request;
            this.images = images;
        }

        @Override public String externalId() { return externalId; }

        @Override
        public PollResult poll() {
            return new PollResult(JobState.DONE, 1, null, null, null);
        }

        @Override
        public List<ArtifactDraft> collect() {
            List<ArtifactDraft> out = new java.util.ArrayList<>();
            for (byte[] b : images) {
                out.add(new ArtifactDraft(b, "image/png",
                        request.params().has("prompt")
                                ? request.params().get("prompt").getAsString() : null,
                        request.params().has("seed")
                                ? request.params().get("seed").getAsLong() : null,
                        request.params()));
            }
            return out;
        }
    }
}
