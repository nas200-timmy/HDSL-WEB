package org.hdsl.studio.provider.qianwen;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import org.hdsl.studio.job.JobState;
import org.hdsl.studio.provider.AssetResolver;
import org.hdsl.studio.provider.Capability;
import org.hdsl.studio.provider.GenerateRequest;
import org.hdsl.studio.provider.JobHandle;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.provider.ModelSpec;
import org.hdsl.studio.provider.ProviderException;
import org.hdsl.studio.provider.ProviderKeys;

/**
 * 千问 AI 平台（MaaS）的万相视频生成，原生 HTTP 实现。
 *
 * <p>替代原来的 `wan-cli`：不再依赖 npm 包，容器重建也不需要联网装 CLI。
 * 接口是 DashScope 原生异步式：
 *
 * <ul>
 *   <li>{@code POST {base}/services/aigc/video-generation/video-synthesis}
 *       （{@code X-DashScope-Async: enable}）→ {@code output.task_id}</li>
 *   <li>{@code GET {base}/tasks/{task_id}} → {@code output.task_status} /
 *       {@code output.video_url}</li>
 * </ul>
 *
 * <p>{@code base} 默认 {@code https://maas.qianwenaiapi.com/api/v1}；只填主机名时
 * 自动补 `/api/v1`。首帧/尾帧直接用 Studio 素材的字节内联成 data URL，素材不必
 * 公开可访问（官方支持 base64 输入）。
 */
public final class QianwenVideoProvider implements MediaProvider {

    public static final String DEFAULT_BASE = "https://maas.qianwenaiapi.com/api/v1";

    /// 平台返回的结构化错误（HTTP 非 200）。保留 code 以便分类重试。
    public static final class ApiException extends Exception {
        public final int status;
        public final String code;
        public final String detail;

        ApiException(int status, String code, String detail) {
            super((code == null ? "HTTP " + status : code)
                    + (detail == null || detail.isBlank() ? "" : ": " + detail));
            this.status = status;
            this.code = code;
            this.detail = detail;
        }
    }

    public interface Transport {
        JsonObject post(String url, String key, JsonObject body) throws Exception;

        /// 同步接口（图片生成）不能带 X-DashScope-Async：Token Plan 网关会以
        /// "current user api does not support asynchronous calls" 拒绝。
        default JsonObject postSync(String url, String key, JsonObject body) throws Exception {
            return post(url, key, body);
        }

        JsonObject get(String url, String key) throws Exception;
        byte[] download(String url) throws Exception;
    }

    public static final Transport HTTP = new Transport() {
        private final HttpClient client = HttpClient.newHttpClient();

        @Override
        public JsonObject post(String url, String key, JsonObject body) throws Exception {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + key)
                    .header("Content-Type", "application/json")
                    .header("X-DashScope-Async", "enable")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw apiError(response.statusCode(), response.body());
            }
            return JsonParser.parseString(response.body()).getAsJsonObject();
        }

        @Override
        public JsonObject postSync(String url, String key, JsonObject body) throws Exception {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + key)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw apiError(response.statusCode(), response.body());
            }
            return JsonParser.parseString(response.body()).getAsJsonObject();
        }

        @Override
        public JsonObject get(String url, String key) throws Exception {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + key)
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw apiError(response.statusCode(), response.body());
            }
            return JsonParser.parseString(response.body()).getAsJsonObject();
        }

        @Override
        public byte[] download(String url) throws Exception {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url)).GET().build();
            HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("下载视频失败 HTTP " + response.statusCode());
            }
            return response.body();
        }
    };

    private final ProviderKeys keys;
    private final AssetResolver assets;
    private final Transport transport;

    private final String id;

    public QianwenVideoProvider(ProviderKeys keys, AssetResolver assets, Transport transport) {
        this(keys, assets, transport, "qianwen");
    }

    /// 同一套实现可以注册成两个供应商：订阅（token-plan）与按量（DashScope）。
    public QianwenVideoProvider(ProviderKeys keys, AssetResolver assets, Transport transport,
                                String id) {
        this.id = id;
        this.keys = keys;
        this.assets = assets;
        this.transport = transport;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of(Capability.T2I, Capability.T2V, Capability.I2V, Capability.FLF2V);
    }

    @Override
    public List<ModelSpec> models() {
        // 订阅实例（token-plan）只有目录里实际存在的四个媒体模型；
        // 按量实例（qianwen-paid）才有 prime / 2.x 全系。
        if ("qianwen".equals(id)) {
            return List.of(
                    spec("wan3.0-video", "3.0", 60),
                    image("qwen-image-3.0-pro", "3.0", 30),
                    image("wan2.7-image", "2.7", 25),
                    image("wan2.7-image-pro", "2.7", 50));
        }
        if ("wan".equals(id)) {
            return List.of(
                    spec("wan3.0-video", "3.0", 60),
                    spec("wan2.7-t2v", "2.7", 60),
                    spec("wan2.7-i2v", "2.7", 60),
                    spec("wan2.6-t2v", "2.6", 50),
                    spec("wan2.6-i2v", "2.6", 50),
                    image("wan2.7-image", "2.7", 25),
                    image("wan2.7-image-pro", "2.7", 50),
                    image("wanx2.1-t2i-turbo", "2.1", 20));
        }
        // 兜底清单；真实可用模型以平台控制台为准，设置页可改地址/拉取。
        return List.of(
                spec("wan3.0-video-prime", "3.0", 80),
                image("qwen-image-3.0-pro", "3.0", 30),
                image("wan2.7-image", "2.7", 25),
                image("wan2.7-image-pro", "2.7", 50),
                spec("wan3.0-video", "3.0", 60),
                spec("wan2.7-t2v", "2.7", 60),
                spec("wan2.6-t2v", "2.6", 50),
                spec("wan2.5-t2v-preview", "2.5", 40),
                spec("wan2.7-i2v", "2.7", 60),
                spec("wan2.6-i2v-flash", "2.6", 30),
                spec("wan2.6-i2v", "2.6", 50),
                spec("wan2.5-i2v-preview", "2.5", 40),
                spec("wan2.2-i2v-plus", "2.2", 50));
    }

    private static ModelSpec image(String id, String version, long cents) {
        JsonObject schema = JsonParser.parseString("""
                {"type":"object","properties":{
                  "prompt":{"type":"string","title":"提示词"},
                  "size":{"type":"string","title":"尺寸","default":"1024*1024"},
                  "n":{"type":"integer","title":"张数","minimum":1,"maximum":4,"default":1}
                }}
                """).getAsJsonObject();
        return new ModelSpec(id, version, schema, new JsonObject(),
                new ModelSpec.Pricing(cents, "image"), true, false, null);
    }

    private static ModelSpec spec(String id, String version, long centsPerSecond) {
        JsonObject schema = JsonParser.parseString("""
                {"type":"object","properties":{
                  "prompt":{"type":"string","title":"提示词"},
                  "duration":{"type":"integer","title":"时长（秒）","minimum":2,"maximum":15,"default":5},
                  "resolution":{"type":"string","title":"分辨率","enum":["480P","720P","1080P"],"default":"720P"}
                }}
                """).getAsJsonObject();
        return new ModelSpec(id, version, schema, new JsonObject(),
                new ModelSpec.Pricing(centsPerSecond, "second"), true, true, null);
    }

    @Override
    public long estimateCents(GenerateRequest r) {
        if (r.capability() == Capability.T2I || r.model().contains("image")) {
            int n = r.params().has("n") ? Math.max(1, r.params().get("n").getAsInt()) : 1;
            long unit = 30;
            for (ModelSpec spec : models()) {
                if (spec.id().equals(r.model())) unit = spec.pricing().unitCents();
            }
            return unit * n;
        }
        int seconds = duration(r.params());
        String resolution = resolution(r.params());
        long rate = switch (resolution) {
            case "1080P" -> 20;
            case "720P" -> 10;
            default -> 5;
        };
        return rate * seconds;
    }

    private static int duration(JsonObject params) {
        if (params.has("duration")) return Math.max(2, Math.min(15, params.get("duration").getAsInt()));
        if (params.has("seconds")) return Math.max(2, Math.min(15, params.get("seconds").getAsInt()));
        return 5;
    }

    private static String resolution(JsonObject params) {
        if (params.has("resolution")) return params.get("resolution").getAsString();
        if (params.has("size")) {
            String size = params.get("size").getAsString();
            if (size.contains("x")) {
                String[] parts = size.toLowerCase().split("x");
                try {
                    long pixels = Long.parseLong(parts[0].trim()) * Long.parseLong(parts[1].trim());
                    if (pixels >= 1_900_000) return "1080P";
                    if (pixels >= 800_000) return "720P";
                    return "480P";
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return "720P";
    }

    @Override
    public JobHandle submit(GenerateRequest r) throws ProviderException {
        boolean imageModel = r.model().contains("image");
        boolean videoModel = r.model().contains("video") || r.model().contains("t2v")
                || r.model().contains("i2v");
        if (r.capability() == Capability.T2I && videoModel) {
            throw new ProviderException("invalid_params",
                    r.model() + " 是视频模型，不能用于文生图；请改用图片模型或切到视频模式");
        }
        if (r.capability() == Capability.T2V && imageModel) {
            throw new ProviderException("invalid_params",
                    r.model() + " 是图片模型，不能用于文生视频");
        }
        if (r.capability() == Capability.T2I || imageModel) {
            return submitImage(r);
        }
        String key;
        String base;
        try {
            ProviderKeys.Resolved resolved = keys.resolve(id);
            if (resolved == null || resolved.apiKey() == null || resolved.apiKey().isBlank()) {
                throw new ProviderException("invalid_params",
                        "还没有配置千问视频 API Key（设置 → 媒体供应商 → 千问视频）");
            }
            key = resolved.apiKey();
            base = normalizeBase(resolved.baseUrl(), id);
        } catch (ProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderException("internal", "读取千问视频配置失败", e);
        }

        JsonObject input = new JsonObject();
        if (r.params().has("prompt")) {
            input.addProperty("prompt", r.params().get("prompt").getAsString());
        }
        if (r.params().has("negative")) {
            input.addProperty("negative_prompt", r.params().get("negative").getAsString());
        }

        boolean wan27 = r.model().startsWith("wan2.7");
        String first = frameDataUrl(r, "first");
        String last = frameDataUrl(r, "last");
        JsonArray media = new JsonArray();
        if (first != null && last != null) {
            if (!wan27) {
                throw new ProviderException("invalid_params",
                        "尾帧需要 wan2.7-i2v；当前模型不支持首尾帧");
            }
            media.add(mediaItem("first_frame", first));
            media.add(mediaItem("last_frame", last));
        } else if (first != null) {
            if (wan27) {
                media.add(mediaItem("first_frame", first));
            } else {
                input.addProperty("img_url", first);
            }
        } else if (r.capability() == Capability.I2V || r.capability() == Capability.FLF2V) {
            throw new ProviderException("invalid_params", "图生视频缺少首帧素材");
        }
        // 音频驱动（wan2.7-i2v）：media 里加一段 driving_audio，和首帧并列。
        String driving = audioDataUrl(r);
        if (driving != null) {
            if (wan27) {
                media.add(mediaItem("driving_audio", driving));
            } else {
                input.addProperty("audio_url", driving);
            }
        }
        if (!media.isEmpty()) input.add("media", media);

        if (r.params().has("audioUrl")) {
            input.addProperty("audio_url", r.params().get("audioUrl").getAsString());
        }

        JsonObject parameters = new JsonObject();
        parameters.addProperty("resolution", resolution(r.params()));
        parameters.addProperty("duration", duration(r.params()));
        parameters.addProperty("prompt_extend", true);
        parameters.addProperty("watermark", false);
        if (r.params().has("seed") && !r.params().get("seed").isJsonNull()) {
            parameters.addProperty("seed", r.params().get("seed").getAsInt());
        }
        if (r.params().has("audio")) {
            parameters.addProperty("audio", r.params().get("audio").getAsBoolean());
        }
        if (r.params().has("shotType")) {
            parameters.addProperty("shot_type", r.params().get("shotType").getAsString());
        }

        JsonObject body = new JsonObject();
        body.addProperty("model", r.model());
        body.add("input", input);
        body.add("parameters", parameters);

        try {
            JsonObject response = transport.post(
                    base + "/services/aigc/video-generation/video-synthesis", key, body);
            JsonObject output = response.has("output")
                    ? response.getAsJsonObject("output") : new JsonObject();
            String taskId = output.has("task_id") ? output.get("task_id").getAsString() : null;
            if (taskId == null) {
                throw new ProviderException("provider_unavailable", "千问视频没有返回 task_id：" + response);
            }
            return new Handle(base, key, taskId, r, transport, id);
        } catch (ProviderException e) {
            throw e;
        } catch (ApiException e) {
            throw new ProviderException(codeOf(e), messageOf(e), e);
        } catch (Exception e) {
            throw new ProviderException("provider_unavailable", "千问视频调用失败：" + e.getMessage(), e);
        }
    }

    private static ApiException apiError(int status, String body) {
        String code = null;
        String message = null;
        try {
            JsonObject json = JsonParser.parseString(body).getAsJsonObject();
            if (json.has("code")) code = json.get("code").getAsString();
            if (json.has("message")) message = json.get("message").getAsString();
        } catch (Exception ignored) {
            message = body == null ? null : body.substring(0, Math.min(200, body.length()));
        }
        return new ApiException(status, code, message);
    }

    /// 平台错误 → 任务错误码（决定能不能重试）。
    static String codeOf(ApiException error) {
        if (error.status == 401 || error.status == 403) return "unauthorized";
        if (error.status == 429) return "rate_limited";
        String code = error.code == null ? "" : error.code.toLowerCase();
        if (code.contains("balance") || code.contains("arrear") || code.contains("quota")
                || error.status == 402) {
            return "insufficient_balance";
        }
        return "provider_unavailable";
    }

    /// 给用户看的一句话。
    static String messageOf(ApiException error) {
        return messageOf(null, error);
    }

    static String messageOf(String providerId, ApiException error) {
        String detail = error.detail == null || error.detail.isBlank() ? "" : "：" + error.detail;
        if (error.status == 401 || (error.status == 403
                && (error.code == null || error.code.toLowerCase().contains("apikey")))) {
            if ("wan".equals(providerId)) {
                return "万相 Wan 鉴权失败（" + (error.code == null ? "HTTP " + error.status : error.code)
                        + "）" + detail + "。请使用 wan-sk. 开头的 Wan AccessKey，与百炼 sk- / 千问订阅 sk-sp- 不互通";
            }
            return "千问鉴权失败（" + (error.code == null ? "HTTP " + error.status : error.code)
                    + "）" + detail + "。请用千问 AI 平台的 API Key，不是 wan-sk. 开头的 Wan AccessKey";
        }
        if (error.status == 403) {
            return "千问接口拒绝（403 " + (error.code == null ? "" : error.code) + "）" + detail;
        }
        if (error.status == 429) {
            return "千问视频限流（HTTP 429）" + detail;
        }
        return "千问视频调用失败（HTTP " + error.status
                + (error.code == null ? "" : " " + error.code) + "）" + detail;
    }

    /// 同步图片生成：`/services/aigc/multimodal-generation/generation` 直接返回图片 URL。
    private JobHandle submitImage(GenerateRequest r) throws ProviderException {
        String key;
        String base;
        try {
            ProviderKeys.Resolved resolved = keys.resolve(id);
            if (resolved == null || resolved.apiKey() == null || resolved.apiKey().isBlank()) {
                throw new ProviderException("invalid_params",
                        "还没有配置千问 API Key（设置 → 媒体供应商）");
            }
            key = resolved.apiKey();
            base = normalizeBase(resolved.baseUrl(), id);
        } catch (ProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderException("internal", "读取千问配置失败", e);
        }

        String prompt = r.params().has("prompt") ? r.params().get("prompt").getAsString() : "";
        String size = r.params().has("size") ? r.params().get("size").getAsString() : "1024*1024";
        size = size.replace('x', '*');   // 官方图片接口用 1024*1024，输入条给的是 1024x1024
        int n = r.params().has("n") ? Math.max(1, Math.min(4, r.params().get("n").getAsInt())) : 1;

        JsonObject text = new JsonObject();
        text.addProperty("text", prompt);
        JsonArray content = new JsonArray();
        content.add(text);
        JsonObject message = new JsonObject();
        message.addProperty("role", "user");
        message.add("content", content);
        JsonArray messages = new JsonArray();
        messages.add(message);

        JsonObject input = new JsonObject();
        input.add("messages", messages);
        JsonObject parameters = new JsonObject();
        parameters.addProperty("size", size);
        parameters.addProperty("n", n);

        JsonObject body = new JsonObject();
        body.addProperty("model", r.model());
        body.add("input", input);
        body.add("parameters", parameters);

        try {
            JsonObject response = transport.postSync(
                    base + "/services/aigc/multimodal-generation/generation", key, body);
            // n=4 时平台把 4 张图放在 output.choices[].message.content[] 里；
            // 只取第一张会让 3 张白花钱还看不到（bug：批次 n=4 只入库 1 张）。
            List<String> urls = imageUrls(response);
            if (urls.isEmpty()) {
                throw new ProviderException("provider_unavailable", "千问图片没有返回图片 URL：" + response);
            }
            Long seed = r.params().has("seed") && !r.params().get("seed").isJsonNull()
                    ? r.params().get("seed").getAsLong() : null;
            List<ArtifactDraft> drafts = new ArrayList<>();
            for (String url : urls) {
                byte[] bytes = transport.download(url);
                drafts.add(new ArtifactDraft(bytes, "image/png", prompt, seed,
                        r.params().deepCopy()));
            }
            return new CompletedHandle(drafts, r);
        } catch (ProviderException e) {
            throw e;
        } catch (ApiException e) {
            throw new ProviderException(codeOf(e), messageOf(e), e);
        } catch (Exception e) {
            throw new ProviderException("provider_unavailable", "千问图片调用失败：" + e.getMessage(), e);
        }
    }

    /** 收集响应里的全部图片 URL（choices → message.content[] 的 image 字段）。 */
    private static List<String> imageUrls(JsonObject response) {
        List<String> urls = new ArrayList<>();
        try {
            JsonArray choices = response.getAsJsonObject("output").getAsJsonArray("choices");
            for (JsonElement choice : choices) {
                JsonArray content = choice.getAsJsonObject()
                        .getAsJsonObject("message").getAsJsonArray("content");
                for (JsonElement part : content) {
                    JsonObject object = part.getAsJsonObject();
                    if (object.has("image") && !object.get("image").isJsonNull()) {
                        String url = object.get("image").getAsString();
                        if (url != null && !url.isBlank()) urls.add(url);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return urls;
    }

    /// 同步供应商（图片）也包成异步句柄：提交即完成。
    private static final class CompletedHandle implements JobHandle {
        private final List<ArtifactDraft> drafts;
        private final GenerateRequest request;

        CompletedHandle(List<ArtifactDraft> drafts, GenerateRequest request) {
            this.drafts = drafts;
            this.request = request;
        }

        @Override public String externalId() { return "sync"; }

        @Override
        public PollResult poll() {
            return new PollResult(JobState.DONE, 1, null, null, null);
        }

        @Override
        public List<ArtifactDraft> collect() {
            return drafts;
        }
    }

    private static JsonObject mediaItem(String type, String url) {
        JsonObject item = new JsonObject();
        item.addProperty("type", type);
        item.addProperty("url", url);
        return item;
    }

    private String audioDataUrl(GenerateRequest r) throws ProviderException {
        for (Reference reference : r.references()) {
            String role = reference.role() == null ? "" : reference.role();
            if (!role.equals("audio") && !role.equals("driving_audio")) continue;
            return dataUrl(reference, "音频");
        }
        return null;
    }

    private String dataUrl(Reference reference, String label) throws ProviderException {
        if (assets == null) {
            throw new ProviderException("invalid_params", "服务没有提供素材读取器，无法内联" + label);
        }
        try {
            byte[] bytes = assets.resolve(reference.assetId());
            if (bytes == null || bytes.length == 0) {
                throw new ProviderException("invalid_params", "素材不存在：" + reference.assetId());
            }
            return "data:" + mimeOfMedia(bytes) + ";base64,"
                    + Base64.getEncoder().encodeToString(bytes);
        } catch (ProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderException("internal", "读取素材失败：" + e.getMessage(), e);
        }
    }

    private String frameDataUrl(GenerateRequest r, String which) throws ProviderException {
        for (Reference reference : r.references()) {
            String role = reference.role() == null ? "" : reference.role();
            boolean match = switch (which) {
                case "first" -> role.equals("first") || role.equals("first_frame");
                case "last" -> role.equals("last") || role.equals("last_frame");
                default -> false;
            };
            if (!match) continue;
            if (assets == null) {
                throw new ProviderException("invalid_params", "服务没有提供素材读取器，无法内联首帧");
            }
            try {
                byte[] bytes = assets.resolve(reference.assetId());
                if (bytes == null || bytes.length == 0) {
                    throw new ProviderException("invalid_params", "素材不存在：" + reference.assetId());
                }
                return "data:" + mimeOf(bytes) + ";base64,"
                        + Base64.getEncoder().encodeToString(bytes);
            } catch (ProviderException e) {
                throw e;
            } catch (Exception e) {
                throw new ProviderException("internal", "读取素材失败：" + e.getMessage(), e);
            }
        }
        return null;
    }

    private static String mimeOfMedia(byte[] bytes) {
        if (bytes.length > 2 && bytes[0] == 'I' && bytes[1] == 'D' && bytes[2] == '3') return "audio/mpeg";
        if (bytes.length > 1 && (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xe0) == 0xe0) return "audio/mpeg";
        if (bytes.length > 11 && bytes[8] == 'W' && bytes[9] == 'A' && bytes[10] == 'V' && bytes[11] == 'E') {
            return "audio/wav";
        }
        if (bytes.length > 3 && bytes[0] == 'O' && bytes[1] == 'g' && bytes[2] == 'g' && bytes[3] == 'S') {
            return "audio/ogg";
        }
        return mimeOf(bytes);
    }

    private static String mimeOf(byte[] bytes) {
        if (bytes.length > 8 && (bytes[0] & 0xff) == 0x89 && bytes[1] == 'P') return "image/png";
        if (bytes.length > 3 && (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xd8) return "image/jpeg";
        if (bytes.length > 12 && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "image/webp";
        }
        return "image/png";
    }

    /// 轻量探活：用一个必然不存在的任务号发 GET。
    /// 401/403 说明 key 不认；其它状态说明鉴权已通过（任务不存在属正常）。
    public static JsonObject probe(String apiKey, String baseUrl) {
        JsonObject result = new JsonObject();
        String base = normalizeBase(baseUrl);
        try {
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(base + "/tasks/00000000-0000-0000-0000-000000000000"))
                    .header("Authorization", "Bearer " + apiKey)
                    .GET()
                    .build();
            HttpResponse<String> response = HttpClient.newHttpClient()
                    .send(request, HttpResponse.BodyHandlers.ofString());
            boolean rejected = response.statusCode() == 401 || response.statusCode() == 403;
            result.addProperty("ok", !rejected);
            result.addProperty("latencyMs", 0);
            if (rejected) {
                ApiException error = apiError(response.statusCode(), response.body());
                result.addProperty("hint", messageOf(error));
            } else {
                result.addProperty("hint", "API Key 已通过鉴权（任务号不存在属正常）");
            }
        } catch (Exception e) {
            result.addProperty("ok", false);
            result.addProperty("hint", "连不上千问视频接口：" + e.getMessage());
        }
        return result;
    }

    public static String normalizeBase(String raw) {
        return normalizeBase(raw, null);
    }

    public static String normalizeBase(String raw, String providerId) {
        if (raw == null || raw.isBlank()) {
            return "wan".equals(providerId) ? "https://dashscope.aliyuncs.com/api/v1" : DEFAULT_BASE;
        }
        String base = raw.trim().replaceAll("/+$", "");
        if (!base.contains("/api/")) base = base + "/api/v1";
        return base;
    }

    private static final class Handle implements JobHandle {
        private final String base;
        private final String key;
        private final String taskId;
        private final GenerateRequest request;
        private final Transport transport;
        private final String providerId;
        private volatile boolean cancelled;

        Handle(String base, String key, String taskId, GenerateRequest request,
               Transport transport, String providerId) {
            this.base = base;
            this.key = key;
            this.taskId = taskId;
            this.request = request;
            this.transport = transport;
            this.providerId = providerId;
        }

        @Override
        public String externalId() {
            return taskId;
        }

        @Override
        public PollResult poll() throws ProviderException {
            if (cancelled) return new PollResult(JobState.CANCELLED, 0, null, null, null);
            try {
                JsonObject output = output();
                String status = output.has("task_status")
                        ? output.get("task_status").getAsString() : "";
                return switch (status) {
                    case "SUCCEEDED" -> new PollResult(JobState.DONE, 1, null, null, null);
                    case "FAILED", "CANCELED", "UNKNOWN" -> new PollResult(JobState.FAILED, 0, null,
                            "provider_unavailable",
                            output.has("message") ? output.get("message").getAsString()
                                    : "千问视频任务失败");
                    case "PENDING" -> new PollResult(JobState.RUNNING, 0.1, null, null, null);
                    default -> new PollResult(JobState.RUNNING, 0.5, null, null, null);
                };
            } catch (ApiException e) {
                return new PollResult(JobState.FAILED, 0, null, codeOf(e), messageOf(providerId, e));
            } catch (Exception e) {
                return new PollResult(JobState.RUNNING, 0.5, null, null, null);
            }
        }

        @Override
        public void cancel() {
            cancelled = true;
        }

        @Override
        public List<ArtifactDraft> collect() throws ProviderException {
            try {
                JsonObject output = output();
                String url = output.has("video_url") ? output.get("video_url").getAsString() : null;
                if (url == null) {
                    throw new ProviderException("provider_unavailable", "千问视频没有返回 video_url");
                }
                byte[] bytes = transport.download(url);
                String prompt = request.params().has("prompt")
                        ? request.params().get("prompt").getAsString() : null;
                Long seed = request.params().has("seed") && !request.params().get("seed").isJsonNull()
                        ? request.params().get("seed").getAsLong() : null;
                List<ArtifactDraft> drafts = new ArrayList<>();
                drafts.add(new ArtifactDraft(bytes, "video/mp4", prompt, seed,
                        request.params().deepCopy()));
                return drafts;
            } catch (ProviderException e) {
                throw e;
            } catch (ApiException e) {
                throw new ProviderException(codeOf(e), messageOf(providerId, e), e);
            } catch (Exception e) {
                throw new ProviderException("provider_unavailable", "收集千问视频产物失败：" + e.getMessage(), e);
            }
        }

        private JsonObject output() throws Exception {
            JsonObject response = transport.get(base + "/tasks/" + taskId, key);
            return response.has("output") ? response.getAsJsonObject("output") : new JsonObject();
        }
    }
}
