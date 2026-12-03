package org.hdsl.studio.provider.fal;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.hdsl.studio.job.JobState;
import org.hdsl.studio.provider.Capability;
import org.hdsl.studio.provider.GenerateRequest;
import org.hdsl.studio.provider.JobHandle;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.provider.ModelSpec;
import org.hdsl.studio.provider.ProviderException;
import org.hdsl.studio.provider.ProviderKeys;
import org.jetbrains.annotations.Nullable;

/**
 * fal.ai Queue（docs/studio.md §2.4/§4.1 全家桶兜底）：提交即回 request_id，
 * status/result 分离，取消有端点。异步为默认——真正的长任务（视频）不再
 * 占着连接等。
 */
public final class FalProvider implements MediaProvider {

    public interface Transport {
        /** POST JSON → HTTP status + body（202 是 fal 的正常入队响应）。 */
        int[] post(String url, String apiKey, JsonObject body, StringBuilder out) throws Exception;
        int[] get(String url, String apiKey, StringBuilder out) throws Exception;
        /** fal 的取消是 PUT。 */
        int[] put(String url, String apiKey, StringBuilder out) throws Exception;
        byte[] download(String url) throws Exception;
    }

    public static final Transport HTTP = new Transport() {
        private final HttpClient client = HttpClient.newHttpClient();

        @Override
        public int[] post(String url, String apiKey, JsonObject body, StringBuilder out)
                throws Exception {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Key " + apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();
            HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
            out.append(res.body());
            return new int[]{res.statusCode()};
        }

        @Override
        public int[] get(String url, String apiKey, StringBuilder out) throws Exception {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Key " + apiKey).build();
            HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
            out.append(res.body());
            return new int[]{res.statusCode()};
        }

        @Override
        public int[] put(String url, String apiKey, StringBuilder out) throws Exception {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Key " + apiKey)
                    .PUT(HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
            out.append(res.body());
            return new int[]{res.statusCode()};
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
    };

    private static final String QUEUE = "https://queue.fal.run";

    private final ProviderKeys keys;
    private final Transport transport;

    public FalProvider(ProviderKeys keys, Transport transport) {
        this.keys = keys;
        this.transport = transport;
    }

    @Override
    public String id() {
        return "fal";
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of(Capability.T2V, Capability.I2V, Capability.T2I);
    }

    @Override
    public List<ModelSpec> models() {
        return List.of(
                videoModel("fal-ai/kling-video/v2.1/master/text-to-video", Capability.T2V),
                videoModel("fal-ai/kling-video/v2.1/master/image-to-video", Capability.I2V),
                imageModel("fal-ai/flux/schnell"));
    }

    private static ModelSpec videoModel(String id, Capability cap) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", new JsonObject());
        var p = schema.getAsJsonObject("properties");
        p.add("prompt", strProp("提示词"));
        p.add("seconds", intProp("时长（秒）", 2, 10, 5));
        if (cap == Capability.I2V) p.add("imageAssetId", strProp("首帧素材 id"));
        return new ModelSpec(id, "v2.1", schema, new JsonObject(),
                new ModelSpec.Pricing(50, "second"), true, false, null);
    }

    private static ModelSpec imageModel(String id) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", new JsonObject());
        var p = schema.getAsJsonObject("properties");
        p.add("prompt", strProp("提示词"));
        p.add("n", intProp("张数", 1, 4, 1));
        p.add("size", strProp("如 1024x1024"));
        return new ModelSpec(id, "1", schema, new JsonObject(),
                new ModelSpec.Pricing(3, "image"), false, false, null);
    }

    private static JsonObject strProp(String title) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "string");
        o.addProperty("title", title);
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
        if (m == null) return 0;
        return switch (r.capability()) {
            case T2V, I2V, FLF2V -> {
                int seconds = r.params().has("seconds") ? r.params().get("seconds").getAsInt() : 5;
                yield m.pricing().unitCents() * seconds;
            }
            default -> {
                int n = r.params().has("n") ? r.params().get("n").getAsInt() : 1;
                yield m.pricing().unitCents() * n;
            }
        };
    }

    @Override
    public JobHandle submit(GenerateRequest r) throws ProviderException {
        String key = keyOrThrow();
        JsonObject input = new JsonObject();
        input.addProperty("prompt",
                r.params().has("prompt") ? r.params().get("prompt").getAsString() : "");
        if (r.params().has("seconds")) {
            input.addProperty("duration", String.valueOf(r.params().get("seconds").getAsInt()));
        }
        if (r.params().has("n")) input.addProperty("num_images", r.params().get("n").getAsInt());
        JsonObject body = new JsonObject();
        body.add("input", input);
        StringBuilder out = new StringBuilder();
        try {
            int[] status = transport.post(QUEUE + "/" + r.model(), key, body, out);
            if (status[0] != 200 && status[0] != 202) {
                throw classify(status[0], out.toString());
            }
            String requestId = JsonParser.parseString(out.toString()).getAsJsonObject()
                    .get("request_id").getAsString();
            return new FalHandle(r, requestId, key);
        } catch (ProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderException("provider_unavailable", String.valueOf(e.getMessage()), e);
        }
    }

    @Override
    public Optional<JobHandle> reattach(String externalId) {
        try {
            String key = keyOrThrow();
            return Optional.of(new FalHandle(null, externalId, key));
        } catch (ProviderException e) {
            return Optional.empty();
        }
    }

    private String keyOrThrow() throws ProviderException {
        try {
            ProviderKeys.Resolved k = keys.resolve(id());
            if (k == null) throw new ProviderException("unauthorized", "未配置 fal key");
            return k.apiKey();
        } catch (ProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderException("internal", "密钥读取失败", e);
        }
    }

    static ProviderException classify(int status, String body) {
        String detail = body != null && body.length() > 160 ? body.substring(0, 160) : body;
        return switch (status) {
            case 401, 403 -> new ProviderException("unauthorized", "key 无效或权限不足");
            case 400, 422 -> new ProviderException("invalid_params", "参数被拒绝: " + detail);
            case 402 -> new ProviderException("insufficient_balance", "余额不足，去 fal 充值");
            case 429 -> new ProviderException("rate_limited", "触发限速，稍后重试");
            default -> new ProviderException(status >= 500 ? "provider_unavailable" : "internal",
                    "HTTP " + status + ": " + detail);
        };
    }

    private final class FalHandle implements JobHandle {
        private final @Nullable GenerateRequest request;
        private final String requestId;
        private final String key;
        private volatile boolean cancelled;
        private String modelForUrls;

        FalHandle(@Nullable GenerateRequest request, String requestId, String key) {
            this.request = request;
            this.requestId = requestId;
            this.key = key;
            this.modelForUrls = request != null ? request.model() : "";
        }

        @Override
        public String externalId() {
            return requestId;
        }

        @Override
        public PollResult poll() throws ProviderException {
            if (cancelled) return new PollResult(JobState.CANCELLED, 0, null, null, null);
            StringBuilder out = new StringBuilder();
            try {
                int[] status = transport.get(QUEUE + "/" + modelForUrls + "/requests/"
                        + requestId + "/status", key, out);
                if (status[0] != 200) throw classify(status[0], out.toString());
                JsonObject o = JsonParser.parseString(out.toString()).getAsJsonObject();
                String state = o.has("status") ? o.get("status").getAsString() : "";
                Integer queuePos = o.has("queue_position") ? o.get("queue_position").getAsInt()
                        : null;
                return switch (state) {
                    case "COMPLETED" -> new PollResult(JobState.DONE, 1, null, null, null);
                    case "IN_PROGRESS" -> new PollResult(JobState.RUNNING, 0.5, null, null, null);
                    case "IN_QUEUE" -> new PollResult(JobState.QUEUED, 0, queuePos, null, null);
                    default -> new PollResult(JobState.FAILED, 0, null, "provider_unavailable",
                            "fal 状态: " + state);
                };
            } catch (ProviderException e) {
                throw e;
            } catch (Exception e) {
                throw new ProviderException("provider_unavailable", String.valueOf(e.getMessage()),
                        e);
            }
        }

        @Override
        public void cancel() {
            cancelled = true;
            StringBuilder out = new StringBuilder();
            try {
                transport.put(QUEUE + "/" + modelForUrls + "/requests/" + requestId + "/cancel",
                        key, out);
            } catch (Exception ignored) {
            }
        }

        @Override
        public List<ArtifactDraft> collect() throws ProviderException {
            StringBuilder out = new StringBuilder();
            try {
                int[] status = transport.get(QUEUE + "/" + modelForUrls + "/requests/"
                        + requestId, key, out);
                if (status[0] != 200) throw classify(status[0], out.toString());
                JsonObject o = JsonParser.parseString(out.toString()).getAsJsonObject();
                List<ArtifactDraft> drafts = new java.util.ArrayList<>();
                String prompt = request != null && request.params().has("prompt")
                        ? request.params().get("prompt").getAsString() : null;
                // 视频与图片的返回壳不同：video.url / images[].url
                if (o.has("video")) {
                    String url = o.getAsJsonObject("video").get("url").getAsString();
                    drafts.add(new ArtifactDraft(transport.download(url), "video/mp4",
                            prompt, null,
                            request != null ? request.params() : new JsonObject()));
                }
                if (o.has("images")) {
                    for (var img : o.getAsJsonArray("images")) {
                        drafts.add(new ArtifactDraft(
                                transport.download(img.getAsJsonObject().get("url").getAsString()),
                                "image/png", prompt, null,
                                request != null ? request.params() : new JsonObject()));
                    }
                }
                if (drafts.isEmpty()) {
                    throw new ProviderException("internal", "fal 结果里没有可下载的产物");
                }
                return drafts;
            } catch (ProviderException e) {
                throw e;
            } catch (Exception e) {
                throw new ProviderException("provider_unavailable", String.valueOf(e.getMessage()),
                        e);
            }
        }
    }
}
