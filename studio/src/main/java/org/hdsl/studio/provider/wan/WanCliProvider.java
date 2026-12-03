package org.hdsl.studio.provider.wan;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.hdsl.studio.job.JobState;
import org.hdsl.studio.provider.Capability;
import org.hdsl.studio.provider.GenerateRequest;
import org.hdsl.studio.provider.JobHandle;
import org.hdsl.studio.provider.MediaProvider;
import org.hdsl.studio.provider.ModelSpec;
import org.hdsl.studio.provider.ProviderException;
import org.hdsl.studio.provider.ProviderKeys;

/**
 * 万相官方 CLI（@wan-ai/cli）供应商：把商业化 CLI 当成后端。
 *
 * <p>契约来自 CLI 源码（dist/index.js）：提交命令打印 {@code {taskId, request}}；
 * 查询用 {@code wan result get <id> --output json} 打印
 * {@code {ok, taskId, status, statusLabel, errorMsg, result, task}}，其中
 * {@code result} 是产物 URL 数组。AccessKey 走环境变量 WAN_ACCESS_KEY，不出现在
 * 命令行里（进程列表可见）。
 *
 * <p>报价：CLI 没有报价接口，这里给保守估算（仅用于审批门与预算闸，实际以
 * wan 扣费为准）。
 */
public final class WanCliProvider implements MediaProvider {

    public interface Cli {
        JsonObject run(List<String> args, Map<String, String> env) throws Exception;
    }

    /** 真实实现：spawn `wan <args> --output json --quiet`，解析 stdout 的 JSON。 */
    public static final Cli PROCESS = process("wan");

    public static Cli process(String bin) {
        return (args, env) -> {
        List<String> command = new ArrayList<>();
        command.add(bin);
        command.addAll(args);
        command.add("--output");
        command.add("json");
        command.add("--quiet");
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.environment().putAll(env);
        pb.redirectErrorStream(false);
        Process p = pb.start();
        String out;
        try (InputStream in = p.getInputStream()) {
            out = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        boolean done = p.waitFor(120, TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly();
            throw new IllegalStateException("wan CLI 超时");
        }
        String trimmed = out.strip();
        int start = trimmed.indexOf('{');
        if (start < 0) {
            String err;
            try (InputStream errIn = p.getErrorStream()) {
                err = new String(errIn.readAllBytes(), StandardCharsets.UTF_8).strip();
            }
            throw new IllegalStateException("wan CLI 没有输出 JSON：" +
                    (err.isEmpty() ? trimmed : err.substring(0, Math.min(300, err.length()))));
        }
        return JsonParser.parseString(trimmed.substring(start)).getAsJsonObject();
        };
    }

    /** 用户目录里的 CLI（npm --prefix 装出来的）优先，其次 PATH 上的 wan。 */
    public static String resolveBin(Path toolsDir) {
        Path local = toolsDir.resolve("bin").resolve(
                System.getProperty("os.name", "").toLowerCase().startsWith("windows")
                        ? "wan.cmd" : "wan");
        return java.nio.file.Files.isExecutable(local) ? local.toString() : "wan";
    }

    /** 探活：容器里到底有没有 wan 命令。 */
    public static com.google.gson.JsonObject probe() {
        return probe("wan");
    }

    public static com.google.gson.JsonObject probe(String bin) {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        try {
            Process p = new ProcessBuilder(bin, "--version")
                    .redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8).strip();
            boolean done = p.waitFor(10, TimeUnit.SECONDS);
            o.addProperty("available", done && p.exitValue() == 0);
            o.addProperty("version", out);
        } catch (Exception e) {
            o.addProperty("available", false);
            o.addProperty("error", String.valueOf(e.getMessage()));
        }
        return o;
    }

    /** 真正验权：用 credits 打一次 API（auth status 只读本地配置，不认环境变量）。 */
    public static com.google.gson.JsonObject authStatus(String bin, String key, String site) {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        try {
            ProcessBuilder pb = new ProcessBuilder(bin, "--site", site, "credits",
                    "--output", "json");
            if (key != null && !key.isBlank()) pb.environment().put("WAN_ACCESS_KEY", key);
            pb.redirectErrorStream(false);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            boolean done = p.waitFor(20, TimeUnit.SECONDS);
            JsonObject parsed = null;
            if (!out.isEmpty()) {
                try {
                    parsed = JsonParser.parseString(out).getAsJsonObject();
                } catch (Exception ignored) {
                }
            }
            boolean ok = done && p.exitValue() == 0
                    && (parsed == null || !parsed.has("ok") || parsed.get("ok").getAsBoolean());
            o.addProperty("ok", ok);
            o.addProperty("site", site);
            if (parsed != null) o.add("status", parsed);
            if (!err.isEmpty()) o.addProperty("error", err);
        } catch (Exception e) {
            o.addProperty("ok", false);
            o.addProperty("error", "wan 命令不可用：" + e.getMessage());
        }
        return o;
    }

    /** 一键安装：装到实例自己的 tools 目录（不需要 root），并返回 bin 路径。 */
    public static com.google.gson.JsonObject install(Path toolsDir) {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        try {
            java.nio.file.Files.createDirectories(toolsDir);
            ProcessBuilder pb = new ProcessBuilder("npm", "install", "-g", "@wan-ai/cli@latest",
                    "--prefix", toolsDir.toString(), "--no-audit", "--no-fund");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            boolean done = p.waitFor(180, TimeUnit.SECONDS);
            o.addProperty("ok", done && p.exitValue() == 0);
            o.addProperty("output", out.length() > 4000
                    ? out.substring(out.length() - 4000) : out);
            o.addProperty("bin", resolveBin(toolsDir));
            if (!done) o.addProperty("error", "安装超时（180s）");
        } catch (Exception e) {
            o.addProperty("ok", false);
            o.addProperty("error", "npm 不可用或安装失败：" + e.getMessage());
        }
        return o;
    }

    private final ProviderKeys keys;
    private final Cli cli;
    private final java.nio.file.Path toolsDir;

    /** 站点：默认中国站；baseUrl 填 "intl" 切国际站。 */
    public static String site(ProviderKeys.Resolved resolved) {
        if (resolved != null && resolved.baseUrl() != null) {
            String b = resolved.baseUrl().trim().toLowerCase();
            if ("intl".equals(b) || b.contains("wan.video")) return "intl";
        }
        return "cn";
    }

    public WanCliProvider(ProviderKeys keys, Cli cli) {
        this(keys, cli, null);
    }

    public WanCliProvider(ProviderKeys keys, java.nio.file.Path dataDir) {
        this(keys, process(resolveBin(dataDir.resolve("tools"))),
                dataDir.resolve("tools"));
    }

    private WanCliProvider(ProviderKeys keys, Cli cli, java.nio.file.Path toolsDir) {
        this.keys = keys;
        this.cli = cli;
        this.toolsDir = toolsDir;
    }

    @Override
    public String id() {
        return "wan-cli";
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of(Capability.T2I, Capability.T2V, Capability.FLF2V);
    }

    @Override
    public List<ModelSpec> models() {
        return List.of(
                spec("wan2.7-t2i", "2.7", 20, "image"),
                spec("wan3.0-t2v", "3.0", 50, "second"),
                spec("wan3.0-flf2v", "3.0", 50, "second"));
    }

    private static ModelSpec spec(String id, String version, long cents, String unit) {
        JsonObject schema = JsonParser.parseString("""
                {"type":"object","properties":{"prompt":{"type":"string","title":"提示词"}}}
                """).getAsJsonObject();
        return new ModelSpec(id, version, schema, new JsonObject(),
                new ModelSpec.Pricing(cents, unit), true, false, null);
    }

    @Override
    public long estimateCents(GenerateRequest r) {
        return switch (r.capability()) {
            case T2I -> 20; // 万相单张约 ¥0.2 起，仅作审批门估算
            case T2V, FLF2V -> {
                int seconds = r.params().has("seconds") ? r.params().get("seconds").getAsInt() : 5;
                yield 50L * seconds;
            }
            default -> 0;
        };
    }

    @Override
    public JobHandle submit(GenerateRequest r) throws ProviderException {
        String key;
        String site = "cn";
        try {
            ProviderKeys.Resolved resolved = keys.resolve("wan-cli");
            if (resolved == null) {
                throw new ProviderException("invalid_params",
                        "还没有配置 wan AccessKey（设置 → 模型管理 → wan-cli）");
            }
            key = resolved.apiKey();
            site = site(resolved);
        } catch (ProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderException("internal", "读取 wan AccessKey 失败", e);
        }

        String prompt = r.params().has("prompt") ? r.params().get("prompt").getAsString() : "";
        List<String> args = new ArrayList<>();
        switch (r.capability()) {
            case T2I -> {
                args.add("text2image");
                args.add("--prompt");
                args.add(prompt);
                if (r.params().has("size")) {
                    String ratio = ratio(r.params().get("size").getAsString());
                    if (ratio != null) {
                        args.add("--ratio");
                        args.add(ratio);
                    }
                }
            }
            case T2V -> {
                args.add("text2video");
                args.add("--prompt");
                args.add(prompt);
            }
            case FLF2V -> {
                args.add("frame2video");
                if (r.params().has("firstFrame")) {
                    args.add("--first-frame");
                    args.add(r.params().get("firstFrame").getAsString());
                }
                if (r.params().has("lastFrame")) {
                    args.add("--last-frame");
                    args.add(r.params().get("lastFrame").getAsString());
                }
                args.add("--prompt");
                args.add(prompt);
            }
            default -> throw new ProviderException("invalid_params", "wan-cli 不支持 " + r.capability());
        }

        args.add(0, "--site");
        args.add(1, site);
        try {
            JsonObject out = cli.run(args, Map.of("WAN_ACCESS_KEY", key));
            String taskId = text(out, "taskId");
            if (taskId == null && out.has("data") && out.get("data").isJsonPrimitive()) {
                taskId = out.get("data").getAsString();
            }
            if (taskId == null || taskId.isBlank()) {
                throw new ProviderException("provider_unavailable", "wan CLI 没有返回 taskId：" + out);
            }
            return new Handle(taskId, prompt, r, cli, Map.of("WAN_ACCESS_KEY", key));
        } catch (ProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new ProviderException("provider_unavailable", "wan CLI 调用失败：" + e.getMessage(), e);
        }
    }

    private static String ratio(String size) {
        return switch (size) {
            case "1024x1024" -> "1:1";
            case "1280x720" -> "16:9";
            case "720x1280" -> "9:16";
            case "864x1152" -> "3:4";
            case "1152x864" -> "4:3";
            default -> null;
        };
    }

    private static String text(JsonObject o, String field) {
        if (o == null || !o.has(field) || !o.get(field).isJsonPrimitive()) return null;
        return o.get(field).getAsString();
    }

    private static final class Handle implements JobHandle {
        private final String taskId;
        private final String prompt;
        private final GenerateRequest request;
        private final Cli cli;
        private final Map<String, String> env;
        private volatile boolean cancelled;

        Handle(String taskId, String prompt, GenerateRequest request, Cli cli,
               Map<String, String> env) {
            this.taskId = taskId;
            this.prompt = prompt;
            this.request = request;
            this.cli = cli;
            this.env = env;
        }

        @Override
        public String externalId() {
            return taskId;
        }

        @Override
        public PollResult poll() throws ProviderException {
            if (cancelled) return new PollResult(JobState.CANCELLED, 0, null, null, null);
            try {
                JsonObject out = cli.run(List.of("result", "get", taskId), env);
                boolean ok = out.has("ok") && out.get("ok").getAsBoolean();
                String statusLabel = text(out, "statusLabel");
                String error = text(out, "errorMsg");
                if (ok || "succeeded".equals(statusLabel)) {
                    return new PollResult(JobState.DONE, 1, null, null, null);
                }
                if ("failed".equals(statusLabel)) {
                    return new PollResult(JobState.FAILED, 0, null, "provider_unavailable",
                            error != null ? error : "wan 任务失败");
                }
                String status = text(out, "status");
                boolean queued = status != null && status.toLowerCase().contains("queue");
                return new PollResult(queued ? JobState.QUEUED : JobState.RUNNING, 0.5, null, null, null);
            } catch (Exception e) {
                // 查询失败不判死：下一轮继续问（供应商抖动不该烧掉任务）。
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
                JsonObject out = cli.run(List.of("result", "get", taskId), env);
                JsonArray urls = extractUrls(out);
                if (urls.isEmpty()) {
                    throw new ProviderException("provider_unavailable", "wan 任务完成但没有产物 URL");
                }
                List<ArtifactDraft> drafts = new ArrayList<>();
                HttpClient client = HttpClient.newHttpClient();
                for (JsonElement el : urls) {
                    String url = el.getAsString();
                    HttpResponse<byte[]> res = client.send(
                            HttpRequest.newBuilder(URI.create(url)).GET().build(),
                            HttpResponse.BodyHandlers.ofByteArray());
                    if (res.statusCode() != 200) {
                        throw new ProviderException("provider_unavailable",
                                "下载产物失败：HTTP " + res.statusCode());
                    }
                    String mime = url.contains(".mp4") ? "video/mp4"
                            : url.contains(".webp") ? "image/webp"
                            : url.contains(".gif") ? "image/gif" : "image/png";
                    drafts.add(new ArtifactDraft(res.body(), mime, prompt, null,
                            request.params().deepCopy()));
                }
                return drafts;
            } catch (ProviderException e) {
                throw e;
            } catch (Exception e) {
                throw new ProviderException("provider_unavailable", "收集产物失败：" + e.getMessage(), e);
            }
        }

        private static JsonArray extractUrls(JsonObject out) {
            JsonElement result = out.has("result") ? out.get("result") : null;
            if (result == null && out.has("task") && out.get("task").isJsonObject()) {
                JsonObject task = out.getAsJsonObject("task");
                result = task.has("taskResult") ? task.get("taskResult") : null;
            }
            JsonArray urls = new JsonArray();
            if (result == null) return urls;
            if (result.isJsonArray()) {
                for (JsonElement el : result.getAsJsonArray()) addUrl(urls, el);
            } else {
                addUrl(urls, result);
            }
            return urls;
        }

        private static void addUrl(JsonArray urls, JsonElement el) {
            if (el == null || el.isJsonNull()) return;
            if (el.isJsonPrimitive()) {
                String s = el.getAsString();
                if (s.startsWith("http")) urls.add(s);
            } else if (el.isJsonObject()) {
                JsonObject o = el.getAsJsonObject();
                for (String f : new String[]{"url", "downloadUrl", "fileUrl"}) {
                    String s = text(o, f);
                    if (s != null && s.startsWith("http")) {
                        urls.add(s);
                        return;
                    }
                }
            }
        }
    }
}
