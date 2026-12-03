package org.hdsl.studio.provider.minimax;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.hdsl.studio.job.JobState;
import org.hdsl.studio.provider.Capability;
import org.hdsl.studio.provider.GenerateRequest;
import org.hdsl.studio.provider.JobHandle;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.provider.ModelSpec;
import org.hdsl.studio.provider.ProviderException;
import org.hdsl.studio.provider.ProviderKeys;

/**
 * MiniMax 图片生成（MiniMax-H3-Image / Highspeed）的直连供应商。
 *
 * <p>官方接口是 OpenAI 风格的同步接口：{@code POST /v1/images/generations}，
 * 返回 {@code data[].url}（或 {@code data[].error}）。与硅基流动一样，按 SPI
 * 约定包成异步：submit 内完成调用并下载字节，poll 恒 DONE，collect 给产物。
 *
 * <p>key 不在这里另配：面板账户（vendor 以 {@code minimax} 开头，或 base 指向
 * {@code api.minimax.cn}）在 Studio 启动交接时由 Main 播种到
 * {@code media:minimax-image}。MiniMax Go 套餐含 H3 Image、不含 H3 视频，所以
 * 这里只注册 T2I，视频预设供应商（{@code minimax}）保持独立。
 */
public final class MiniMaxImageProvider implements MediaProvider {

    /** CN 站点的 origin；base 里即使带了 /anthropic/v1 也只取 origin。 */
    public static final String DEFAULT_BASE = "https://api.minimax.cn";

    /**
     * 是否在模型选择器里列出 Highspeed。MiniMax Go / 入门 Token Plan 套餐
     * 只含标准 H3 Image，选 Highspeed 会 402/2068；默认不列，用户明确知道自己
     * 的套餐支持时在设置里打开（`SettingsStore` 布尔值 1/true）。
     */
    public static final String HIGHSPEED_SETTING = "media.minimax.highspeed";

    public interface Transport {
        String post(String url, String apiKey, JsonObject body) throws Exception;
        byte[] download(String url) throws Exception;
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
            if (res.statusCode() / 100 != 2) {
                throw classify(res.statusCode(), res.body());
            }
            return res.body();
        }

        @Override
        public byte[] download(String url) throws Exception {
            HttpResponse<byte[]> res = client.send(
                    HttpRequest.newBuilder(URI.create(url)).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() != 200) {
                throw new ProviderException("provider_unavailable",
                        "下载 MiniMax 产物失败: HTTP " + res.statusCode());
            }
            return res.body();
        }
    };

    static ProviderException classify(int status, String body) {
        if (planUnsupported(body)) {
            return planUnsupportedError(body);
        }
        String detail = body != null && body.length() > 200 ? body.substring(0, 200) : body;
        return switch (status) {
            case 401, 403 -> new ProviderException("unauthorized", "MiniMax key 无效或权限不足");
            case 402 -> new ProviderException("insufficient_balance", "MiniMax 余额/套餐额度不足");
            case 429 -> new ProviderException("rate_limited", "MiniMax 触发限速，稍后重试");
            case 400 -> new ProviderException("invalid_params", "MiniMax 参数被拒绝: " + detail);
            default -> new ProviderException(status >= 500 ? "provider_unavailable" : "internal",
                    "MiniMax HTTP " + status + ": " + detail);
        };
    }

    /**
     * 2068 / `insufficient_balance_error` 是 MiniMax 的「当前套餐等级不支持」，
     * 不是可重试的供应商故障。归一成 `plan_unsupported`：任务直接失败、
     * 不重试，前端也能给出「套餐不支持」而不是通用错误。
     */
    static boolean planUnsupported(String body) {
        if (body == null || body.isBlank()) return false;
        return body.contains("2068")
                || body.contains("套餐等级不支持")
                || body.toLowerCase(Locale.ROOT).contains("insufficient_balance_error");
    }

    static ProviderException planUnsupportedError(String body) {
        String detail = body != null && body.length() > 240 ? body.substring(0, 240) : body;
        return new ProviderException("plan_unsupported",
                "当前 MiniMax 套餐等级不支持该模型（2068），可改用 MiniMax-H3-Image"
                        + " 或升级套餐；原始响应：" + detail);
    }

    private final ProviderKeys keys;
    private final Transport transport;
    private final BooleanSupplier highspeedEnabled;

    public MiniMaxImageProvider(ProviderKeys keys, Transport transport) {
        this(keys, transport, () -> false);
    }

    /// @param highspeedEnabled 是否把 Highspeed 列进模型选择器；默认 false
    public MiniMaxImageProvider(ProviderKeys keys, Transport transport,
                                BooleanSupplier highspeedEnabled) {
        this.keys = keys;
        this.transport = transport;
        this.highspeedEnabled = highspeedEnabled == null ? () -> false : highspeedEnabled;
    }

    @Override
    public String id() {
        return "minimax-image";
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of(Capability.T2I);
    }

    @Override
    public List<ModelSpec> models() {
        // 默认只列标准 H3：Go / 入门 Token Plan 选 Highspeed 会 402/2068，
        // 留一条失败任务比少一个选项更糟。套餐支持时用设置显式打开。
        if (highspeedEnabled.getAsBoolean()) {
            return List.of(
                    model("MiniMax-H3-Image", "H3", 15),
                    model("MiniMax-H3-Image-Highspeed", "H3", 23));
        }
        return List.of(model("MiniMax-H3-Image", "H3", 15));
    }

    private static ModelSpec model(String id, String version, long cents) {
        JsonObject schema = JsonParser.parseString("""
                {"type":"object","properties":{
                  "prompt":{"type":"string","title":"提示词"},
                  "size":{"type":"string","title":"尺寸","default":"1024x1024",
                    "enum":["1024x1024","1536x1024","1024x1536","2048x2048","2720x1536"]},
                  "n":{"type":"integer","title":"张数","minimum":1,"maximum":4,"default":1}
                }}
                """).getAsJsonObject();
        return new ModelSpec(id, version, schema, new JsonObject(),
                new ModelSpec.Pricing(cents, "image"), true, true, null);
    }

    @Override
    public long estimateCents(GenerateRequest r) {
        long unit = switch (r.model()) {
            case "MiniMax-H3-Image-Highspeed" -> 23;
            default -> 15;
        };
        return unit * Math.max(1, Math.min(4, n(r)));
    }

    private static int n(GenerateRequest r) {
        return r.params().has("n") ? Math.max(1, r.params().get("n").getAsInt()) : 1;
    }

    @Override
    public JobHandle submit(GenerateRequest r) throws ProviderException {
        ProviderKeys.Resolved key;
        try {
            key = keys.resolve(id());
        } catch (Exception e) {
            throw new ProviderException("internal", "读取 MiniMax key 失败", e);
        }
        if (key == null) {
            throw new ProviderException("unauthorized",
                    "还没有配置 MiniMax key（面板账户会自动继承，或设置 → 模型管理）");
        }

        String prompt = r.params().has("prompt")
                ? r.params().get("prompt").getAsString() : "";
        if (prompt.isBlank()) {
            throw new ProviderException("invalid_params", "prompt 不能为空");
        }
        int count = Math.max(1, Math.min(4, n(r)));
        JsonObject body = new JsonObject();
        body.addProperty("model", r.model());
        body.addProperty("prompt", prompt);
        body.addProperty("n", count);
        if (r.params().has("size")) {
            body.addProperty("size", r.params().get("size").getAsString());
        } else {
            body.addProperty("size", "1024x1024");
        }
        // 统一转 PNG：素材库缩略图与前端都按位图处理，JPEG 也没问题但没必要。
        body.addProperty("output_format", "png");
        body.addProperty("response_format", "url");

        try {
            String raw = transport.post(baseUrl(key) + "/v1/images/generations",
                    key.apiKey(), body);
            JsonObject parsed = JsonParser.parseString(raw).getAsJsonObject();
            JsonObject baseResp = parsed.has("base_resp")
                    && parsed.get("base_resp").isJsonObject()
                    ? parsed.getAsJsonObject("base_resp") : null;
            if (baseResp != null && baseResp.has("status_code")
                    && baseResp.get("status_code").getAsInt() != 0) {
                if (baseResp.get("status_code").getAsInt() == 2068
                        || planUnsupported(baseResp.toString())) {
                    throw planUnsupportedError(baseResp.toString());
                }
                throw new ProviderException("provider_unavailable",
                        "MiniMax 返回错误：" + baseResp);
            }
            JsonArray data = parsed.has("data") && parsed.get("data").isJsonArray()
                    ? parsed.getAsJsonArray("data") : new JsonArray();
            List<byte[]> images = new ArrayList<>();
            String firstError = null;
            for (JsonElement element : data) {
                if (!element.isJsonObject()) continue;
                JsonObject item = element.getAsJsonObject();
                if (item.has("url") && !item.get("url").isJsonNull()) {
                    images.add(transport.download(item.get("url").getAsString()));
                } else if (firstError == null && item.has("error")) {
                    firstError = item.get("error").toString();
                }
            }
            if (images.isEmpty()) {
                if (planUnsupported(firstError) || planUnsupported(raw)) {
                    throw planUnsupportedError(firstError != null ? firstError : raw);
                }
                throw new ProviderException("provider_unavailable",
                        "MiniMax 没有返回可用图片" + (firstError == null ? "：" + raw
                                : "：" + firstError));
            }
            return new SyncHandle(r, images);
        } catch (ProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderException("provider_unavailable",
                    "MiniMax 调用失败：" + e.getMessage(), e);
        }
    }

    private static String baseUrl(ProviderKeys.Resolved key) {
        String raw = key.baseUrl();
        if (raw == null || raw.isBlank()) return DEFAULT_BASE;
        try {
            URI uri = URI.create(raw);
            return uri.getScheme() + "://" + uri.getAuthority();
        } catch (Exception e) {
            return DEFAULT_BASE;
        }
    }

    /** 同步接口包成引擎要的异步形状。 */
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
            List<ArtifactDraft> out = new ArrayList<>();
            for (byte[] bytes : images) {
                out.add(new ArtifactDraft(bytes, "image/png",
                        request.params().has("prompt")
                                ? request.params().get("prompt").getAsString() : null,
                        null, request.params()));
            }
            return out;
        }
    }
}
