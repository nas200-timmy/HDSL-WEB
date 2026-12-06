package org.hdsl.studio.provider.bailian;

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
import org.hdsl.studio.job.JobState;
import org.hdsl.studio.provider.Capability;
import org.hdsl.studio.provider.GenerateRequest;
import org.hdsl.studio.provider.JobHandle;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.provider.ModelSpec;
import org.hdsl.studio.provider.ProviderException;
import org.hdsl.studio.provider.ProviderKeys;

/**
 * 阿里云百炼（DashScope）图片生成。
 *
 * <p>百炼有两套生图接口，形态不同、不能互换：
 *
 * <ul>
 *   <li><b>text2image（异步）</b>：{@code POST /api/v1/services/aigc/text2image/image-synthesis}，
 *       带 {@code X-DashScope-Async: enable} 头，body 用 {@code input.prompt}；返回
 *       {@code output.task_id}，再轮询 {@code GET /api/v1/tasks/{id}} 取
 *       {@code output.results[].url}。经典文生图模型（wanx2.x、wan2.5-t2i-*）走这条。
 *   <li><b>multimodal（同步）</b>：{@code POST /api/v1/services/aigc/multimodal-generation/generation}，
 *       <b>不带</b>异步头，body 用 {@code input.messages}；直接返回
 *       {@code output.choices[].message.content[].image}。新一代模型
 *       （wan2.7-image、wan3.x、qwen-image-*）只认这条。
 * </ul>
 *
 * <p>混用会撞到三种固定报错：text2image 收新一代模型报 {@code url error}；
 * multimodal 收异步头报 {@code current user api does not support asynchronous calls}；
 * multimodal 收 {@code input.prompt} 报 {@code Field required: input.messages}。
 * 所以按模型分流，并且形态不匹配时换另一种重试。
 */
public final class BailianProvider implements MediaProvider {

    public static final String DEFAULT_BASE = "https://dashscope.aliyuncs.com";
    /** 文本模型目录走兼容模式；图片/视频生成走原生接口。 */
    public static final String MODELS_URL = "https://dashscope.aliyuncs.com/compatible-mode/v1/models";

    /** 经典文生图：异步建任务 → 轮询 → results[].url。 */
    static final String TEXT2IMAGE_PATH = "/api/v1/services/aigc/text2image/image-synthesis";
    /** 多模态生成：同步出图，choices[].message.content[].image。 */
    static final String MULTIMODAL_PATH = "/api/v1/services/aigc/multimodal-generation/generation";
    /** 异步任务查询。 */
    static final String TASK_PATH = "/api/v1/tasks/";

    public interface Transport {
        /** 异步形态：带 {@code X-DashScope-Async: enable}。 */
        JsonObject post(String url, String key, JsonObject body) throws Exception;

        /**
         * 同步形态：不能带 {@code X-DashScope-Async}——Token Plan 网关会以
         * "current user api does not support asynchronous calls" 拒绝。
         */
        JsonObject postSync(String url, String key, JsonObject body) throws Exception;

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
        public JsonObject postSync(String url, String key, JsonObject body) throws Exception {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + key)
                    .header("Content-Type", "application/json")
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
        // 新增模型按统一单价估，实际以设置页「拉取模型」后的目录与官方价目表为准。
        return List.of(
                spec("wanx2.1-t2i-turbo", "2.1", 20),
                spec("wanx2.1-t2i-plus", "2.1", 25),
                spec("wanx2.0-t2i-turbo", "2.0", 10),
                spec("wan2.5-t2i-preview", "2.5", 20),
                spec("wan2.7-image", "2.7", 20),
                spec("qwen-image-3.0", "3.0", 20),
                spec("qwen-image-3.0-pro", "3.0", 20));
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

    /**
     * 这个模型该走哪套接口。新一代模型（wan2.7 及以后、wan3.x、qwen-image-*）
     * 只认多模态生成端点；经典文生图模型走 text2image。判不准时 {@link #submit}
     * 会换一种形态重试。
     */
    static boolean prefersMultimodal(String model) {
        if (model == null) return false;
        String m = model.toLowerCase(Locale.ROOT);
        if (m.startsWith("qwen-image")) return true;
        if (m.startsWith("wanx")) return false;
        if (m.startsWith("wan2.")) return minorOf(m) >= 7;
        return m.startsWith("wan3.");
    }

    /// 解析 "wan2.7-image" 里的次版本号；解析不出返回 -1。
    private static int minorOf(String model) {
        int dot = model.indexOf('.');
        if (dot < 0) return -1;
        int value = 0;
        boolean any = false;
        for (int i = dot + 1; i < model.length(); i++) {
            char c = model.charAt(i);
            if (!Character.isDigit(c)) break;
            value = value * 10 + (c - '0');
            any = true;
        }
        return any ? value : -1;
    }

    /**
     * 报错是不是「这个端点/形态不认这个模型」。只有这一类才值得换一种形态重试；
     * 其余（鉴权、余额、限速）换形态也没用，直接抛。
     */
    static boolean shapeMismatch(String message) {
        if (message == null) return false;
        String m = message.toLowerCase(Locale.ROOT);
        return m.contains("url error")
                || m.contains("field required: input.messages")
                || m.contains("does not support asynchronous calls")
                || m.contains("does not support synchronous calls")
                || m.contains("model not exist");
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

        boolean multimodal = prefersMultimodal(r.model());
        ProviderException first = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            boolean useMultimodal = attempt == 0 ? multimodal : !multimodal;
            try {
                return useMultimodal
                        ? submitMultimodal(base, key, r)
                        : submitText2Image(base, key, r);
            } catch (ProviderException e) {
                if (first == null) first = e;
                if (!shapeMismatch(e.getMessage())) throw e;
            }
        }
        throw first != null ? first
                : new ProviderException("provider_unavailable", "百炼调用失败");
    }

    /// 经典文生图：异步建任务，轮询取 results[].url。
    private JobHandle submitText2Image(String base, String key, GenerateRequest r)
            throws ProviderException {
        JsonObject input = new JsonObject();
        input.addProperty("prompt", r.params().has("prompt")
                ? r.params().get("prompt").getAsString() : "");
        if (r.params().has("negative")) {
            input.addProperty("negative_prompt", r.params().get("negative").getAsString());
        }
        JsonObject body = new JsonObject();
        body.addProperty("model", r.model());
        body.add("input", input);
        body.add("parameters", parameters(r));
        try {
            JsonObject out = transport.post(base + TEXT2IMAGE_PATH, key, body);
            JsonObject output = out.has("output") ? out.getAsJsonObject("output")
                    : new JsonObject();
            if (output.has("task_id") && !output.get("task_id").isJsonNull()) {
                return new Handle(base, key, output.get("task_id").getAsString(), r, transport);
            }
            // 有些 key 在 text2image 上直接同步出图：没有 task_id，但有 results[].url。
            List<String> urls = resultUrls(output);
            if (!urls.isEmpty()) {
                return new CompletedHandle(downloadAll(urls, r), r);
            }
            throw new ProviderException("provider_unavailable", "百炼没有返回 task_id：" + out);
        } catch (ProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderException("provider_unavailable", "百炼调用失败：" + e.getMessage(), e);
        }
    }

    /// 多模态生成：同步出图，图片 URL 在 choices[].message.content[].image。
    private JobHandle submitMultimodal(String base, String key, GenerateRequest r)
            throws ProviderException {
        JsonObject text = new JsonObject();
        text.addProperty("text", r.params().has("prompt")
                ? r.params().get("prompt").getAsString() : "");
        JsonArray content = new JsonArray();
        content.add(text);
        JsonObject message = new JsonObject();
        message.addProperty("role", "user");
        message.add("content", content);
        JsonArray messages = new JsonArray();
        messages.add(message);
        JsonObject input = new JsonObject();
        input.add("messages", messages);
        JsonObject body = new JsonObject();
        body.addProperty("model", r.model());
        body.add("input", input);
        body.add("parameters", parameters(r));
        try {
            JsonObject out = transport.postSync(base + MULTIMODAL_PATH, key, body);
            List<String> urls = choiceUrls(out);
            if (urls.isEmpty()) {
                throw new ProviderException("provider_unavailable",
                        "百炼多模态接口没有返回图片：" + out);
            }
            return new CompletedHandle(downloadAll(urls, r), r);
        } catch (ProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderException("provider_unavailable", "百炼调用失败：" + e.getMessage(), e);
        }
    }

    /// n、size 等公共参数。
    private static JsonObject parameters(GenerateRequest r) {
        JsonObject parameters = new JsonObject();
        parameters.addProperty("n", n(r));
        if (r.params().has("size")) {
            parameters.addProperty("size",
                    r.params().get("size").getAsString().replace('x', '*'));
        }
        return parameters;
    }

    /// 异步任务结果里的图片地址。
    private static List<String> resultUrls(JsonObject output) {
        List<String> urls = new ArrayList<>();
        if (!output.has("results") || !output.get("results").isJsonArray()) return urls;
        for (JsonElement el : output.getAsJsonArray("results")) {
            if (!el.isJsonObject()) continue;
            JsonObject item = el.getAsJsonObject();
            if (item.has("url") && !item.get("url").isJsonNull()) {
                urls.add(item.get("url").getAsString());
            }
        }
        return urls;
    }

    /// 多模态响应里的图片地址：choices → message.content[] 的 image 字段。
    private static List<String> choiceUrls(JsonObject response) {
        List<String> urls = new ArrayList<>();
        try {
            JsonArray choices = response.getAsJsonObject("output").getAsJsonArray("choices");
            for (JsonElement choice : choices) {
                JsonArray content = choice.getAsJsonObject()
                        .getAsJsonObject("message").getAsJsonArray("content");
                for (JsonElement part : content) {
                    if (!part.isJsonObject()) continue;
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

    private List<MediaProvider.ArtifactDraft> downloadAll(List<String> urls, GenerateRequest r)
            throws ProviderException {
        String prompt = r.params().has("prompt")
                ? r.params().get("prompt").getAsString() : null;
        List<MediaProvider.ArtifactDraft> drafts = new ArrayList<>();
        try {
            for (String url : urls) {
                byte[] bytes = transport.download(url);
                drafts.add(new MediaProvider.ArtifactDraft(bytes, "image/png", prompt, null,
                        r.params().deepCopy()));
            }
        } catch (Exception e) {
            throw new ProviderException("provider_unavailable",
                    "下载百炼产物失败：" + e.getMessage(), e);
        }
        return drafts;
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
                JsonObject out = transport.get(base + TASK_PATH + taskId, key);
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
                JsonObject out = transport.get(base + TASK_PATH + taskId, key);
                JsonObject output = out.has("output") ? out.getAsJsonObject("output")
                        : new JsonObject();
                List<String> urls = resultUrls(output);
                String prompt = request.params().has("prompt")
                        ? request.params().get("prompt").getAsString() : null;
                List<ArtifactDraft> drafts = new ArrayList<>();
                for (String url : urls) {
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

    /// 同步接口包成引擎要的异步形状：提交即完成。
    private static final class CompletedHandle implements JobHandle {
        private final String externalId = java.util.UUID.randomUUID().toString();
        private final List<ArtifactDraft> drafts;
        private final GenerateRequest request;

        CompletedHandle(List<ArtifactDraft> drafts, GenerateRequest request) {
            this.drafts = drafts;
            this.request = request;
        }

        @Override public String externalId() { return externalId; }

        @Override public PollResult poll() {
            return new PollResult(JobState.DONE, 1, null, null, null);
        }

        @Override public List<ArtifactDraft> collect() {
            return drafts;
        }
    }
}
