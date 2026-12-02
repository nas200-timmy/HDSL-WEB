package org.hdsl.studio.provider.comfyui;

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
import java.util.UUID;
import org.hdsl.studio.job.JobState;
import org.hdsl.studio.provider.Capability;
import org.hdsl.studio.provider.GenerateRequest;
import org.hdsl.studio.provider.JobHandle;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.provider.ModelSpec;
import org.hdsl.studio.provider.ProviderException;
import org.hdsl.studio.provider.ProviderKeys;

/**
 * ComfyUI 供应商：直接把面板里跑的 ComfyUI 当后端（docs/studio.md §2.7）。
 *
 * <p>契约：`POST /prompt {prompt: workflow, client_id}` → `{prompt_id, number}`；
 * `GET /history/<id>` 拿产物；`GET /queue` 判断排队。默认工作流是一张标准
 * SD txt2img 图；用户可在 params.workflow 里传自己的 API 格式工作流，
 * 用 `{{prompt}}`、`{{negative}}`、`{{seed}}`、`{{width}}`、`{{height}}`、
 * `{{steps}}`、`{{checkpoint}}` 占位。这样 agent 不只"连上"ComfyUI，
 * 而是能像调其它供应商一样亲自提任务、换工作流。
 *
 * <p>本地部署不计费：estimateCents=0（审批门不会因它拦人，日预算也不受影响）。
 */
public final class ComfyUiProvider implements MediaProvider {

    public interface Transport {
        JsonObject post(String url, JsonObject body) throws Exception;

        JsonObject get(String url) throws Exception;

        byte[] download(String url) throws Exception;
    }

    public static final Transport HTTP = new Transport() {
        private final HttpClient client = HttpClient.newHttpClient();

        @Override
        public JsonObject post(String url, JsonObject body) throws Exception {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();
            HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) {
                throw new IllegalStateException("ComfyUI HTTP " + res.statusCode() + ": " + res.body());
            }
            return JsonParser.parseString(res.body()).getAsJsonObject();
        }

        @Override
        public JsonObject get(String url) throws Exception {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).GET().build();
            HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) {
                throw new IllegalStateException("ComfyUI HTTP " + res.statusCode());
            }
            return JsonParser.parseString(res.body()).getAsJsonObject();
        }

        @Override
        public byte[] download(String url) throws Exception {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).GET().build();
            HttpResponse<byte[]> res = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() != 200) {
                throw new IllegalStateException("ComfyUI 下载失败 HTTP " + res.statusCode());
            }
            return res.body();
        }
    };

    static final String DEFAULT_WORKFLOW = """
            {
              "3": {"class_type":"KSampler","inputs":{"seed":{{seed}},"steps":{{steps}},"cfg":7,
                "sampler_name":"euler","scheduler":"normal","denoise":1,
                "model":["4",0],"positive":["6",0],"negative":["7",0],"latent_image":["5",0]}},
              "4": {"class_type":"CheckpointLoaderSimple","inputs":{"ckpt_name":"{{checkpoint}}"}},
              "5": {"class_type":"EmptyLatentImage","inputs":{"width":{{width}},"height":{{height}},
                "batch_size":{{batch}}}},
              "6": {"class_type":"CLIPTextEncode","inputs":{"text":"{{prompt}}","clip":["4",1]}},
              "7": {"class_type":"CLIPTextEncode","inputs":{"text":"{{negative}}","clip":["4",1]}},
              "8": {"class_type":"VAEDecode","inputs":{"samples":["3",0],"vae":["4",2]}},
              "9": {"class_type":"SaveImage","inputs":{"filename_prefix":"hdsl","images":["8",0]}}
            }
            """;

    private final ProviderKeys keys;
    private final Transport transport;

    public ComfyUiProvider(ProviderKeys keys, Transport transport) {
        this.keys = keys;
        this.transport = transport;
    }

    @Override
    public String id() {
        return "comfyui";
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of(Capability.T2I);
    }

    @Override
    public List<ModelSpec> models() {
        JsonObject schema = JsonParser.parseString("""
                {"type":"object","properties":{
                  "prompt":{"type":"string","title":"提示词"},
                  "checkpoint":{"type":"string","title":"Checkpoint 文件名"},
                  "workflow":{"type":"string","title":"自定义工作流 JSON（可选）"}}}
                """).getAsJsonObject();
        return List.of(new ModelSpec("comfyui-txt2img", "local", schema, new JsonObject(),
                new ModelSpec.Pricing(0, "image"), true, false, null));
    }

    @Override
    public long estimateCents(GenerateRequest r) {
        return 0; // 本地部署：不按次计费
    }

    /** 读 comfyui 的 base_url（面板实例地址或用户手填地址）。 */
    public static String resolveBaseUrl(ProviderKeys keys) throws ProviderException {
        try {
            ProviderKeys.Resolved resolved = keys.resolve("comfyui");
            if (resolved == null || resolved.baseUrl() == null || resolved.baseUrl().isBlank()) {
                throw new ProviderException("invalid_params",
                        "还没有配置 ComfyUI 地址（设置 → 模型管理 → comfyui 填 base_url）");
            }
            return resolved.baseUrl().replaceAll("/+$", "");
        } catch (ProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderException("internal", "读取 ComfyUI 配置失败", e);
        }
    }

    @Override
    public JobHandle submit(GenerateRequest r) throws ProviderException {
        String baseUrl = resolveBaseUrl(keys);

        JsonObject params = r.params();
        String prompt = params.has("prompt") ? params.get("prompt").getAsString() : "";
        String negative = params.has("negative") ? params.get("negative").getAsString()
                : "lowres, blurry, watermark, text";
        int width = 1024;
        int height = 1024;
        if (params.has("size")) {
            String[] wh = params.get("size").getAsString().split("x");
            if (wh.length == 2) {
                width = Integer.parseInt(wh[0]);
                height = Integer.parseInt(wh[1]);
            }
        }
        int batch = params.has("n") ? Math.max(1, params.get("n").getAsInt()) : 1;
        int steps = params.has("steps") ? params.get("steps").getAsInt() : 20;
        long seed = params.has("seed") && params.get("seed").getAsLong() >= 0
                ? params.get("seed").getAsLong()
                : (long) (Math.random() * 1_000_000_000L);
        String checkpoint = params.has("checkpoint") ? params.get("checkpoint").getAsString()
                : "v1-5-pruned-emaonly.safetensors";

        String template = params.has("workflow") ? params.get("workflow").getAsString()
                : DEFAULT_WORKFLOW;
        String filled = template
                .replace("{{prompt}}", escape(prompt))
                .replace("{{negative}}", escape(negative))
                .replace("{{seed}}", String.valueOf(seed))
                .replace("{{steps}}", String.valueOf(steps))
                .replace("{{width}}", String.valueOf(width))
                .replace("{{height}}", String.valueOf(height))
                .replace("{{batch}}", String.valueOf(batch))
                .replace("{{checkpoint}}", escape(checkpoint));

        JsonObject graph;
        try {
            graph = JsonParser.parseString(filled).getAsJsonObject();
        } catch (Exception e) {
            throw new ProviderException("invalid_params", "工作流 JSON 解析失败：" + e.getMessage());
        }

        JsonObject body = new JsonObject();
        body.add("prompt", graph);
        body.addProperty("client_id", UUID.randomUUID().toString());
        try {
            JsonObject out = transport.post(baseUrl + "/prompt", body);
            String promptId = out.has("prompt_id") ? out.get("prompt_id").getAsString() : null;
            if (promptId == null) {
                String err = out.has("error") ? out.get("error").toString() : out.toString();
                throw new ProviderException("invalid_params", "ComfyUI 拒绝了工作流：" + err);
            }
            return new Handle(baseUrl, promptId, prompt, r, transport);
        } catch (ProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderException("provider_unavailable",
                    "连不上 ComfyUI（" + baseUrl + "）：" + e.getMessage(), e);
        }
    }

    /** 工作流是 JSON 字符串：引号与反斜杠要转义，换行变空格。 */
    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", " ").replace("\r", " ");
    }

    private static final class Handle implements JobHandle {
        private final String baseUrl;
        private final String promptId;
        private final String prompt;
        private final GenerateRequest request;
        private final Transport transport;
        private volatile boolean cancelled;

        Handle(String baseUrl, String promptId, String prompt, GenerateRequest request,
               Transport transport) {
            this.baseUrl = baseUrl;
            this.promptId = promptId;
            this.prompt = prompt;
            this.request = request;
            this.transport = transport;
        }

        @Override
        public String externalId() {
            return promptId;
        }

        @Override
        public PollResult poll() throws ProviderException {
            if (cancelled) return new PollResult(JobState.CANCELLED, 0, null, null, null);
            try {
                JsonObject history = transport.get(baseUrl + "/history/" + promptId);
                if (history.has(promptId)) {
                    JsonObject entry = history.getAsJsonObject(promptId);
                    JsonObject outputs = entry.has("outputs") ? entry.getAsJsonObject("outputs")
                            : new JsonObject();
                    if (!outputs.isEmpty()) {
                        return new PollResult(JobState.DONE, 1, null, null, null);
                    }
                    if (entry.has("status") && entry.getAsJsonObject("status").has("status_str")
                            && "error".equals(entry.getAsJsonObject("status")
                                    .get("status_str").getAsString())) {
                        return new PollResult(JobState.FAILED, 0, null, "provider_unavailable",
                                "ComfyUI 工作流执行失败");
                    }
                }
                return new PollResult(JobState.RUNNING, 0.5, null, null, null);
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
                JsonObject history = transport.get(baseUrl + "/history/" + promptId);
                JsonObject entry = history.has(promptId) ? history.getAsJsonObject(promptId)
                        : new JsonObject();
                JsonObject outputs = entry.has("outputs") ? entry.getAsJsonObject("outputs")
                        : new JsonObject();
                List<ArtifactDraft> drafts = new ArrayList<>();
                for (String nodeId : outputs.keySet()) {
                    JsonObject node = outputs.getAsJsonObject(nodeId);
                    if (!node.has("images")) continue;
                    for (JsonElement el : node.getAsJsonArray("images")) {
                        JsonObject img = el.getAsJsonObject();
                        String filename = img.has("filename") ? img.get("filename").getAsString() : null;
                        if (filename == null) continue;
                        String subfolder = img.has("subfolder") ? img.get("subfolder").getAsString() : "";
                        String type = img.has("type") ? img.get("type").getAsString() : "output";
                        String url = baseUrl + "/view?filename=" + enc(filename)
                                + "&subfolder=" + enc(subfolder) + "&type=" + enc(type);
                        byte[] bytes = transport.download(url);
                        String mime = filename.endsWith(".webp") ? "image/webp"
                                : filename.endsWith(".jpg") ? "image/jpeg" : "image/png";
                        drafts.add(new ArtifactDraft(bytes, mime, prompt, null,
                                request.params().deepCopy()));
                    }
                }
                if (drafts.isEmpty()) {
                    throw new ProviderException("provider_unavailable", "ComfyUI 完成但没有图片输出");
                }
                return drafts;
            } catch (ProviderException e) {
                throw e;
            } catch (Exception e) {
                throw new ProviderException("provider_unavailable", "收集 ComfyUI 产物失败：" + e.getMessage(), e);
            }
        }

        private static String enc(String s) {
            return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8);
        }
    }
}
