package org.hdsl.studio.provider.bailian;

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
 * 阿里云百炼（DashScope）图片生成：OpenAI 兼容的 /images/generations。
 * 模型列表不写死：models() 先给已知清单兜底，设置页可以「拉取模型」让实例
 * 直接访问 DashScope 的 /models 取实时目录（文字模型也在里面，图片模型按
 * wanx/wan/qwen-image 前缀在 UI 里标出来）。视频接口属于同一家的原生异步
 * API，这里先预留（未接入）。
 */
public final class BailianProvider implements MediaProvider {

    public static final String DEFAULT_BASE = "https://dashscope.aliyuncs.com";
    /** 文本模型目录走兼容模式；图片/视频生成走原生异步接口。 */
    public static final String MODELS_URL = "https://dashscope.aliyuncs.com/compatible-mode/v1/models";

    public interface Transport {
        JsonObject post(String url, String key, JsonObject body) throws Exception;
        JsonObject get(String url, String key) throws Exception;
        byte[] download(String url) throws Exception;
    }

    public static final Transport HTTP = new Transport() {
        private final HttpClient client = HttpClient.newHttpClient();

        @Override
        public JsonObject post(String url, String key, JsonObject body) throws Exception {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + key)
                    .header("Content-Type", "application/json")
                    .header("X-DashScope-Async", "enable")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();
            HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) {
                throw new IllegalStateException("DashScope HTTP " + res.statusCode() + ": "
                        + res.body().substring(0, Math.min(200, res.body().length())));
            }
            return JsonParser.parseString(res.body()).getAsJsonObject();
        }

        @Override
        public JsonObject get(String url, String key) throws Exception {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + key)
                    .GET()
                    .build();
            HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) {
                throw new IllegalStateException("DashScope HTTP " + res.statusCode());
            }
            return JsonParser.parseString(res.body()).getAsJsonObject();
        }

        @Override
        public byte[] download(String url) throws Exception {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).GET().build();
            HttpResponse<byte[]> res = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() != 200) {
                throw new IllegalStateException("下载失败 HTTP " + res.statusCode());
            }
            return res.body();
        }
    };

    private final ProviderKeys keys;
    private final Transport transport;

    public BailianProvider(ProviderKeys keys, Transport transport) {
        this.keys = keys;
        this.transport = transport;
    }

    @Override
    public String id() {
        return "bailian";
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of(Capability.T2I);
    }

    @Override
    public List<ModelSpec> models() {
        // 兜底清单；实时目录用 GET /api/providers/bailian/models 拉。
        return List.of(
                spec("wanx2.1-t2i-turbo", "2.1", 20),
                spec("wanx2.1-t2i-plus", "2.1", 25),
                spec("wanx2.0-t2i-turbo", "2.0", 10));
    }

    private static ModelSpec spec(String id, String version, long cents) {
        JsonObject schema = JsonParser.parseString("""
                {"type":"object","properties":{"prompt":{"type":"string","title":"提示词"}}}
                """).getAsJsonObject();
        return new ModelSpec(id, version, schema, new JsonObject(),
                new ModelSpec.Pricing(cents, "image"), true, true, null);
    }

    @Override
    public long estimateCents(GenerateRequest r) {
        for (ModelSpec m : models()) {
            if (m.id().equals(r.model())) return m.pricing().unitCents() * n(r);
        }
        return 20L * n(r);
    }

    private static int n(GenerateRequest r) {
        return r.params().has("n") ? Math.max(1, r.params().get("n").getAsInt()) : 1;
    }

    @Override
    public JobHandle submit(GenerateRequest r) throws ProviderException {
        String key;
        String base;
        try {
            ProviderKeys.Resolved resolved = keys.resolve("bailian");
            if (resolved == null) {
                throw new ProviderException("invalid_params",
                        "还没有配置百炼 API key（设置 → 模型管理 → bailian）");
            }
            key = resolved.apiKey();
            String raw = resolved.baseUrl();
            base = raw == null || raw.isBlank() ? DEFAULT_BASE
                    : java.net.URI.create(raw).getScheme() + "://" + java.net.URI.create(raw).getAuthority();
        } catch (ProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderException("internal", "读取百炼配置失败", e);
        }

        JsonObject input = new JsonObject();
        input.addProperty("prompt", r.params().has("prompt")
                ? r.params().get("prompt").getAsString() : "");
        if (r.params().has("negative")) {
            input.addProperty("negative_prompt", r.params().get("negative").getAsString());
        }
        JsonObject parameters = new JsonObject();
        parameters.addProperty("n", n(r));
        if (r.params().has("size")) {
            parameters.addProperty("size",
                    r.params().get("size").getAsString().replace('x', '*'));
        }
        JsonObject body = new JsonObject();
        body.addProperty("model", r.model());
        body.add("input", input);
        body.add("parameters", parameters);
        try {
            JsonObject out = transport.post(
                    base + "/api/v1/services/aigc/text2image/image-synthesis", key, body);
            String taskId = out.has("output") && out.getAsJsonObject("output").has("task_id")
                    ? out.getAsJsonObject("output").get("task_id").getAsString() : null;
            if (taskId == null) {
                throw new ProviderException("provider_unavailable", "百炼没有返回 task_id：" + out);
            }
            return new Handle(base, key, taskId, r, transport);
        } catch (ProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderException("provider_unavailable", "百炼调用失败：" + e.getMessage(), e);
        }
    }

    private static final class Handle implements JobHandle {
        private final String base;
        private final String key;
        private final String taskId;
        private final GenerateRequest request;
        private final Transport transport;
        private volatile boolean cancelled;

        Handle(String base, String key, String taskId, GenerateRequest request,
               Transport transport) {
            this.base = base;
            this.key = key;
            this.taskId = taskId;
            this.request = request;
            this.transport = transport;
        }

        @Override
        public String externalId() {
            return taskId;
        }

        @Override
        public PollResult poll() throws ProviderException {
            if (cancelled) return new PollResult(JobState.CANCELLED, 0, null, null, null);
            try {
                JsonObject out = transport.get(base + "/api/v1/tasks/" + taskId, key);
                JsonObject output = out.has("output") ? out.getAsJsonObject("output")
                        : new JsonObject();
                String status = output.has("task_status")
                        ? output.get("task_status").getAsString() : "";
                switch (status) {
                    case "SUCCEEDED":
                        return new PollResult(JobState.DONE, 1, null, null, null);
                    case "FAILED", "CANCELED", "UNKNOWN":
                        return new PollResult(JobState.FAILED, 0, null, "provider_unavailable",
                                output.has("message") ? output.get("message").getAsString()
                                        : "百炼任务失败");
                    default:
                        return new PollResult(JobState.RUNNING, 0.5, null, null, null);
                }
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
                JsonObject out = transport.get(base + "/api/v1/tasks/" + taskId, key);
                JsonObject output = out.has("output") ? out.getAsJsonObject("output")
                        : new JsonObject();
                JsonArray results = output.has("results") ? output.getAsJsonArray("results")
                        : new JsonArray();
                String prompt = request.params().has("prompt")
                        ? request.params().get("prompt").getAsString() : null;
                List<ArtifactDraft> drafts = new ArrayList<>();
                for (JsonElement el : results) {
                    String url = el.getAsJsonObject().has("url")
                            ? el.getAsJsonObject().get("url").getAsString() : null;
                    if (url == null) continue;
                    byte[] bytes = transport.download(url);
                    drafts.add(new ArtifactDraft(bytes, "image/png", prompt, null,
                            request.params().deepCopy()));
                }
                if (drafts.isEmpty()) {
                    throw new ProviderException("provider_unavailable", "百炼没有返回图片 URL");
                }
                return drafts;
            } catch (ProviderException e) {
                throw e;
            } catch (Exception e) {
                throw new ProviderException("provider_unavailable", "收集百炼产物失败：" + e.getMessage(), e);
            }
        }
    }
}