package org.hdsl.studio.provider.preset;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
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
 * 预设视频供应商：Runway / 火山方舟 Seedance / Luma / Vidu。
 *
 * <p>这四家文档都没有 CLI 依赖，都是「POST 建任务 → GET 轮询 → 下载 URL」，
 * 只是路径、鉴权头、字段名不同。差异集中在这个类里，新增一家 ≈ 加一个
 * Style 分支，不需要安装任何命令行工具。
 */
public final class PresetVideoProvider implements MediaProvider {

    public enum Style {
        RUNWAY("runway", "Runway", "https://api.dev.runwayml.com",
                List.of("seedance2_5", "veo3.1"), true),
        ARK("ark", "火山方舟（Seedance）", "https://ark.cn-beijing.volces.com",
                List.of("seedance-1.0-pro", "seedance-1.0-lite"), false),
        LUMA("luma", "Luma（Ray）", "https://api.lumalabs.ai",
                List.of("ray-2", "ray-flash-2"), false),
        VIDU("vidu", "Vidu", "https://api.vidu.cn",
                List.of("vidu-q1", "vidu-2.0"), false),
        KLING("kling", "可灵 Kling", "https://api-beijing.klingai.com",
                List.of("kling-4.0", "kling-2.6", "kling-2.5-turbo"), false),
        MINIMAX("minimax", "MiniMax（海螺）", "https://api.minimax.cn",
                List.of("MiniMax-Hailuo-2.3", "MiniMax-Hailuo-02", "T2V-01"), false);

        final String id;
        final String label;
        final String base;
        final List<String> videoModels;
        final boolean supportsImages;

        Style(String id, String label, String base, List<String> videoModels,
              boolean supportsImages) {
            this.id = id;
            this.label = label;
            this.base = base;
            this.videoModels = videoModels;
            this.supportsImages = supportsImages;
        }
    }

    private final Style style;
    private final ProviderKeys keys;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    public PresetVideoProvider(Style style, ProviderKeys keys) {
        this.style = style;
        this.keys = keys;
    }

    @Override
    public String id() {
        return style.id;
    }

    @Override
    public Set<Capability> capabilities() {
        return style.supportsImages
                ? Set.of(Capability.T2V, Capability.T2I)
                : Set.of(Capability.T2V);
    }

    @Override
    public List<ModelSpec> models() {
        // MiniMax 视频只在配置了 `minimax` 的视频 key 后才列出：
        // 纯 API（payg）账户由面板启动时继承；Go / 入门 Coding Plan 没有视频
        // 权益（提交返回 2068），既不继承也不默认列出，避免用户选中后留一条
        // 失败任务。需要时可在 Studio 设置 → 媒体供应商里单独填 key。
        // 图片走独立的 minimax-image 供应商，不受这里影响。
        if (style == Style.MINIMAX && !configured()) {
            return List.of();
        }
        List<ModelSpec> out = new ArrayList<>();
        JsonObject schema = style == Style.MINIMAX ? minimaxVideoSchema() : videoSchema();
        for (String id : style.videoModels) {
            out.add(new ModelSpec(id, "1.0", schema, new JsonObject(),
                    new ModelSpec.Pricing(60, "second"), true, false, null));
        }
        if (style == Style.RUNWAY) {
            out.add(new ModelSpec("gen4_image", "4.0", imageSchema(), new JsonObject(),
                    new ModelSpec.Pricing(50, "image"), true, false, null));
        }
        return out;
    }

    private static JsonObject videoSchema() {
        return JsonParser.parseString("""
                {"type":"object","properties":{
                  "prompt":{"type":"string","title":"提示词"},
                  "aspect_ratio":{"type":"string","title":"画幅","default":"16:9"},
                  "duration":{"type":"integer","title":"时长（秒）","default":5}
                }}
                """).getAsJsonObject();
    }

    /// Hailuo 2.3 / 02 只接受 6 或 10 秒；默认 5 秒会被供应商直接拒绝。
    private static JsonObject minimaxVideoSchema() {
        return JsonParser.parseString("""
                {"type":"object","properties":{
                  "prompt":{"type":"string","title":"提示词"},
                  "aspect_ratio":{"type":"string","title":"画幅","default":"16:9"},
                  "duration":{"type":"integer","title":"时长（秒）","default":6,
                    "enum":[6,10]}
                }}
                """).getAsJsonObject();
    }

    private static JsonObject imageSchema() {
        return JsonParser.parseString("""
                {"type":"object","properties":{
                  "prompt":{"type":"string","title":"提示词"},
                  "ratio":{"type":"string","title":"画幅","default":"1920:1080"}
                }}
                """).getAsJsonObject();
    }

    @Override
    public long estimateCents(GenerateRequest r) {
        if (r.capability() == Capability.T2I) return 50;
        int seconds = r.params().has("duration") ? r.params().get("duration").getAsInt() : 5;
        return 60L * Math.max(1, seconds);
    }

    @Override
    public JobHandle submit(GenerateRequest r) throws ProviderException {
        ProviderKeys.Resolved resolved;
        try {
            resolved = keys.resolve(style.id);
        } catch (Exception e) {
            throw new ProviderException("internal", "读取 " + style.label + " 配置失败", e);
        }
        if (resolved == null || resolved.apiKey() == null || resolved.apiKey().isBlank()) {
            throw new ProviderException("invalid_params",
                    "还没有配置 " + style.label + " 的 API Key（设置 → 媒体供应商）");
        }
        String key = resolved.apiKey();
        String base = resolved.baseUrl() == null || resolved.baseUrl().isBlank()
                ? style.base : resolved.baseUrl().replaceAll("/+$", "");

        String prompt = r.params().has("prompt") ? r.params().get("prompt").getAsString() : "";
        int duration = r.params().has("duration")
                ? r.params().get("duration").getAsInt()
                : (style == Style.MINIMAX ? 6 : 5);
        if (style == Style.MINIMAX && duration != 6 && duration != 10) {
            duration = 6;
        }
        String ratio = r.params().has("aspect_ratio")
                ? r.params().get("aspect_ratio").getAsString() : "16:9";

        JsonObject body = new JsonObject();
        String path;
        switch (style) {
            case RUNWAY -> {
                body.addProperty("model", r.model());
                boolean image = r.capability() == Capability.T2I;
                path = image ? "/v1/text_to_image" : "/v1/text_to_video";
                body.addProperty("promptText", prompt);
                body.addProperty("ratio", image ? "1920:1080" : "1280:720");
                if (!image) body.addProperty("duration", duration);
            }
            case ARK -> {
                body.addProperty("model", r.model());
                path = "/api/v3/contents/generations/tasks";
                JsonObject text = new JsonObject();
                text.addProperty("type", "text");
                text.addProperty("text", prompt);
                JsonArray content = new JsonArray();
                content.add(text);
                body.add("content", content);
                body.addProperty("ratio", ratio);
                body.addProperty("duration", duration);
                body.addProperty("watermark", false);
            }
            case LUMA -> {
                body.addProperty("model", r.model());
                path = "/dream-machine/v1/generations";
                body.addProperty("prompt", prompt);
                body.addProperty("aspect_ratio", ratio);
                body.addProperty("loop", false);
            }
            case VIDU -> {
                body.addProperty("model", r.model());
                path = "/ent/v2/text2video";
                body.addProperty("prompt", prompt);
                body.addProperty("duration", duration);
                body.addProperty("resolution", "720p");
                body.addProperty("aspect_ratio", ratio);
            }
            case KLING -> {
                // 新版可灵把模型版本放在路径里，鉴权就是 Bearer API Key。
                String model = r.model() == null || r.model().isBlank()
                        ? "kling-4.0" : r.model();
                path = "/text-to-video/" + model;
                JsonObject settings = new JsonObject();
                settings.addProperty("resolution", "1080p");
                settings.addProperty("aspect_ratio", ratio);
                settings.addProperty("duration", duration);
                body.add("settings", settings);
                JsonObject watermark = new JsonObject();
                watermark.addProperty("enabled", false);
                JsonObject options = new JsonObject();
                options.add("watermark_info", watermark);
                body.add("options", options);
            }
            case MINIMAX -> {
                // Go / 入门 Coding Plan 没有视频权益，提交会返回
                //   base_resp.status_code=2068（已归一成 plan_unsupported）。
                // Hailuo 2.3 / 02 只接受 6/10 秒，schema 与这里都会把其它值
                //   收敛到 6；H3 系列视频走 `/v2`，不在这个预设列表里。
                body.addProperty("model", r.model());
                path = "/v1/video_generation";
                body.addProperty("prompt", prompt);
                body.addProperty("duration", duration);
                body.addProperty("resolution", "1080P");
                body.addProperty("prompt_optimizer", true);
            }
            default -> throw new ProviderException("internal", "unknown style");
        }

        JsonObject response = sendJson("POST", base + path, key, body);
        if (style == Style.KLING && response.has("code")
                && response.get("code").getAsInt() != 0) {
            throw new ProviderException("provider_unavailable",
                    "可灵返回错误：" + response);
        }
        if (style == Style.MINIMAX && response.has("base_resp")) {
            JsonObject baseResp = response.getAsJsonObject("base_resp");
            if (baseResp.has("status_code") && baseResp.get("status_code").getAsInt() != 0) {
                if (planUnsupported(baseResp)) {
                    // 2068：套餐等级不支持。不是可重试的供应商故障，
                    // 否则 JobEngine 会按 provider_unavailable 重试三次。
                    throw new ProviderException("plan_unsupported",
                            "当前 MiniMax 套餐等级不支持该视频模型（2068）；"
                                    + "Go / 入门 Token Plan 不含视频权益。原始响应：" + baseResp);
                }
                throw new ProviderException("provider_unavailable",
                        "MiniMax 返回错误：" + baseResp);
            }
        }
        String externalId = switch (style) {
            case VIDU -> response.has("task_id") ? response.get("task_id").getAsString() : null;
            case KLING -> response.has("data") && response.getAsJsonObject("data").has("id")
                    ? response.getAsJsonObject("data").get("id").getAsString() : null;
            case MINIMAX -> response.has("task_id") ? response.get("task_id").getAsString() : null;
            default -> response.has("id") ? response.get("id").getAsString() : null;
        };
        if (externalId == null || externalId.isBlank()) {
            throw new ProviderException("provider_unavailable",
                    style.label + " 没有返回任务 id：" + response);
        }
        return new Handle(base, key, externalId, r);
    }

    private JsonObject sendJson(String method, String url, String key, JsonObject body)
            throws ProviderException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header("Authorization", auth(key));
        if (style == Style.RUNWAY) builder.header("X-Runway-Version", "2024-11-06");
        if (body != null) builder.method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
        else builder.method(method, HttpRequest.BodyPublishers.noBody());
        try {
            HttpResponse<String> response = http.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw mapError(response.statusCode(), response.body());
            }
            return JsonParser.parseString(response.body()).getAsJsonObject();
        } catch (ProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderException("provider_unavailable",
                    style.label + " 请求失败：" + e.getMessage(), e);
        }
    }

    private String auth(String key) {
        return style == Style.VIDU ? "Token " + key : "Bearer " + key;
    }

    private ProviderException mapError(int status, String body) {
        if (planUnsupported(body)) {
            return new ProviderException("plan_unsupported",
                    "当前 MiniMax 套餐等级不支持该模型（2068）；Go / 入门 Token Plan"
                            + " 不含视频权益。原始响应：" + body);
        }
        String code = switch (status) {
            case 401, 403 -> "unauthorized";
            case 429 -> "rate_limited";
            case 402 -> "insufficient_balance";
            default -> "provider_unavailable";
        };
        return new ProviderException(code, style.label + " HTTP " + status + "：" + body);
    }

    /// 2068 / 「套餐等级不支持」在 MiniMax 的 HTTP 与 JSON 里都可能出现。
    static boolean planUnsupported(Object body) {
        if (body == null) return false;
        String text = String.valueOf(body);
        return text.contains("2068") || text.contains("套餐等级不支持");
    }

    /// 供应商是否真的配了 key。MiniMax 视频默认不列模型，只有用户显式添加
    /// 视频 key（说明套餐有视频权益）后才出现。
    private boolean configured() {
        try {
            return keys.resolve(style.id) != null;
        } catch (Exception e) {
            return false;
        }
    }

    private final class Handle implements JobHandle {
        private final String base;
        private final String key;
        private final String externalId;
        private final GenerateRequest request;
        private String videoUrl;
        private String imageUrl;

        Handle(String base, String key, String externalId, GenerateRequest request) {
            this.base = base;
            this.key = key;
            this.externalId = externalId;
            this.request = request;
        }

        @Override public String externalId() { return externalId; }

        @Override
        public PollResult poll() throws ProviderException {
            String url = switch (style) {
                case RUNWAY -> base + "/v1/tasks/" + externalId;
                case ARK -> base + "/api/v3/contents/generations/tasks/" + externalId;
                case LUMA -> base + "/dream-machine/v1/generations/" + externalId;
                case VIDU -> base + "/ent/v2/tasks/" + externalId + "/creations";
                case KLING -> base + "/tasks?task_ids=" + externalId;
                case MINIMAX -> base + "/v1/query/video_generation?task_id=" + externalId;
            };
            JsonObject response = sendJson("GET", url, key, null);

            String status;
            if (style == Style.ARK) {
                status = response.has("status") ? response.get("status").getAsString() : "";
                if ("succeeded".equalsIgnoreCase(status)) {
                    videoUrl = path(response, "content", "video_url");
                }
            } else if (style == Style.RUNWAY) {
                status = response.has("status") ? response.get("status").getAsString() : "";
                if ("SUCCEEDED".equalsIgnoreCase(status)) {
                    videoUrl = firstString(response.getAsJsonArray("output"));
                    if (videoUrl == null) imageUrl = firstString(response.getAsJsonArray("output"));
                }
            } else if (style == Style.LUMA) {
                status = response.has("state") ? response.get("state").getAsString() : "";
                if ("completed".equalsIgnoreCase(status)) {
                    videoUrl = path(response, "assets", "video");
                }
            } else if (style == Style.KLING) {
                JsonObject task = response.has("data") && response.getAsJsonArray("data").size() > 0
                        ? response.getAsJsonArray("data").get(0).getAsJsonObject() : new JsonObject();
                status = task.has("status") ? task.get("status").getAsString() : "";
                if ("succeeded".equalsIgnoreCase(status) && task.has("outputs")) {
                    for (var element : task.getAsJsonArray("outputs")) {
                        JsonObject output = element.getAsJsonObject();
                        if ("video".equals(output.has("type") ? output.get("type").getAsString() : "")) {
                            videoUrl = output.has("url") ? output.get("url").getAsString() : null;
                            break;
                        }
                    }
                }
                if ("failed".equalsIgnoreCase(status) && task.has("message")) {
                    return new PollResult(JobState.FAILED, 1, null, "provider_error",
                            task.get("message").getAsString());
                }
            } else if (style == Style.MINIMAX) {
                status = response.has("status") ? response.get("status").getAsString() : "";
                if ("Success".equalsIgnoreCase(status)) {
                    String fileId = response.has("file_id")
                            ? response.get("file_id").getAsString() : null;
                    if (fileId != null) {
                        // MiniMax 要先换 file_id 才能拿到下载地址（1 小时有效）。
                        JsonObject file = sendJson("GET",
                                base + "/v1/files/retrieve?file_id=" + fileId, key, null);
                        if (file.has("file") && file.getAsJsonObject("file").has("download_url")) {
                            videoUrl = file.getAsJsonObject("file").get("download_url").getAsString();
                        }
                    }
                }
                if ("Fail".equalsIgnoreCase(status) && response.has("base_resp")) {
                    return new PollResult(JobState.FAILED, 1, null, "provider_error",
                            "MiniMax 任务失败：" + response.getAsJsonObject("base_resp"));
                }
            } else {
                status = response.has("state") ? response.get("state").getAsString() : "";
                if ("success".equalsIgnoreCase(status) && response.has("creations")) {
                    JsonArray creations = response.getAsJsonArray("creations");
                    if (!creations.isEmpty()) {
                        videoUrl = creations.get(0).getAsJsonObject()
                                .has("url") ? creations.get(0).getAsJsonObject().get("url").getAsString() : null;
                    }
                }
            }

            String lower = status.toLowerCase();
            if (lower.equals("succeeded") || lower.equals("success")
                    || lower.equals("completed")) {
                return new PollResult(JobState.DONE, 1, null, null, null);
            }
            if (lower.equals("failed") || lower.equals("fail")
                    || lower.equals("cancelled") || lower.equals("canceled")
                    || lower.equals("error")) {
                return new PollResult(JobState.FAILED, 1, null, "provider_error",
                        style.label + " 任务失败：" + response);
            }
            return new PollResult(JobState.RUNNING, 0.4, null, null, null);
        }

        @Override
        public List<ArtifactDraft> collect() throws ProviderException {
            String url = videoUrl != null ? videoUrl : imageUrl;
            if (url == null) throw new ProviderException("provider_unavailable", "没有可下载的产物");
            try {
                HttpResponse<byte[]> response = http.send(
                        HttpRequest.newBuilder(URI.create(url)).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                String mime = response.headers().firstValue("content-type").orElse("video/mp4");
                return List.of(new ArtifactDraft(response.body(), mime,
                        request.params().has("prompt")
                                ? request.params().get("prompt").getAsString() : null,
                        null, request.params().deepCopy()));
            } catch (Exception e) {
                throw new ProviderException("provider_unavailable", "下载产物失败：" + e.getMessage(), e);
            }
        }
    }

    private static String firstString(JsonArray array) {
        return array == null || array.isEmpty() ? null : array.get(0).getAsString();
    }

    private static String path(JsonObject root, String... keys) {
        JsonObject current = root;
        for (int i = 0; i < keys.length - 1; i++) {
            if (!current.has(keys[i]) || !current.get(keys[i]).isJsonObject()) return null;
            current = current.getAsJsonObject(keys[i]);
        }
        return current.has(keys[keys.length - 1])
                ? current.get(keys[keys.length - 1]).getAsString() : null;
    }
}
