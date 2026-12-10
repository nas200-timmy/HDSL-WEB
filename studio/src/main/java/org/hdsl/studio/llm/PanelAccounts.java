package org.hdsl.studio.llm;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.Nullable;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;

/**
 * 从面板取账户（账户继承）。
 *
 * <p>面板在启动 Studio 时通过环境变量给出 loopback 地址与实例 id，启动令牌仍在
 * 命令行里。Studio 启动时用这三个值向面板的内部端点要账户；key 只在内存里，
 * 不落盘、不进日志。
 *
 * <p>面板可能只有 HTTPS 连接器，而 loopback 的 IP 不在证书 SAN 里，所以这一次
 * 内部请求不校验证书——对端是同一容器里的面板，且请求本身带启动令牌。
 */
public final class PanelAccounts {

    /** 面板给出的一个模型 + 能力（形状与面板聊天 ModelPicker 的 ChatModelInfo 一致）。 */
    public record ModelInfo(String id, JsonObject capabilities) {}

    /**
     * 一条面板账户。`id` 已加 `panel:` 前缀，避免与本地 profile 撞名。
     *
     * <p>`protocol` 是面板聊天页实际使用的协议（`openai-completions` /
     * `anthropic-messages`）。老面板没有这个字段时，按供应商 / base 做最小
     * 推断：只认明确带 Anthropic 语义的账户（Claude、Z.ai、MiniMax 的
     * `/anthropic` 端点），其余保持 OpenAI 兼容，绝不把普通账户改错。
     */
    public record Account(String id, String vendor, String label, String baseUrl, String model,
                          String apiKey, List<ModelInfo> models, String protocol,
                          String authStyle, String modelsPath, String chatPath) {}

    /// 面板交接里的运行中 ComfyUI 实例（带 loopback 端口）。CLI 代打已移除，
    /// 老面板即使还下发 kind=agent 的条目，Studio 也只会拿它做兼容解析、不会绑定。
    public record Peer(String kind, String brand, String instanceId, String name, int port) {}

    private PanelAccounts() {
    }

    public static List<Account> fetch(String panelBaseUrl, String instanceId, String launchToken)
            throws Exception {
        return parseAccounts(getJson(panelBaseUrl, instanceId, launchToken, "/accounts").toString());
    }

    public static List<Account> parseAccounts(String json) throws Exception {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        JsonArray array = root.has("accounts") ? root.getAsJsonArray("accounts") : new JsonArray();
        List<Account> out = new ArrayList<>();
        for (var element : array) {
            JsonObject item = element.getAsJsonObject();
            String id = text(item, "id");
            String key = text(item, "apiKey");
            if (id == null || key == null || key.isBlank()) continue;
            String vendor = text(item, "vendor");
            String label = text(item, "label");
            String model = text(item, "model");
            String baseUrl = text(item, "baseUrl");
            String protocol = protocolOf(text(item, "protocol"), vendor, baseUrl);
            String display = (label != null && !label.isBlank() ? label : vendor);
            out.add(new Account("panel:" + id, vendor,
                    display == null ? "面板账户" : display,
                    baseUrl, model, key, modelsOf(item, model), protocol,
                    authStyleOf(text(item, "authStyle"), protocol),
                    modelsPathOf(text(item, "modelsPath"), protocol, baseUrl),
                    chatPathOf(text(item, "chatPath"), protocol, baseUrl)));
        }
        return out;
    }

    /// 面板交接里的 `models` 数组：`[{id, capabilities}]`。老面板没有这个字段，
    /// 就退回账户默认模型 + 保守能力（不联网补）。
    private static List<ModelInfo> modelsOf(JsonObject account, String defaultModel) {
        List<ModelInfo> out = new ArrayList<>();
        if (account.has("models") && account.get("models").isJsonArray()) {
            for (var element : account.getAsJsonArray("models")) {
                if (!element.isJsonObject()) continue;
                JsonObject item = element.getAsJsonObject();
                String id = text(item, "id");
                if (id == null || id.isBlank()) continue;
                JsonObject caps = item.has("capabilities") && item.get("capabilities").isJsonObject()
                        ? item.getAsJsonObject("capabilities") : unknownCapabilities();
                out.add(new ModelInfo(id, caps));
            }
        }
        if (out.isEmpty() && defaultModel != null && !defaultModel.isBlank()) {
            out.add(new ModelInfo(defaultModel, unknownCapabilities()));
        }
        return out;
    }

    public static final String OPENAI_COMPLETIONS = "openai-completions";
    public static final String ANTHROPIC_MESSAGES = "anthropic-messages";

    /**
     * 面板给的协议优先；老面板没给时只做保守推断。Studio 只实现两种协议，
     * 其它（如 `openai-responses`）按 OpenAI completions 走。
     */
    static String protocolOf(String protocol, String vendor, String baseUrl) {
        if (protocol != null && !protocol.isBlank()) {
            String value = protocol.trim().toLowerCase(java.util.Locale.ROOT);
            return ANTHROPIC_MESSAGES.equals(value) ? ANTHROPIC_MESSAGES : OPENAI_COMPLETIONS;
        }
        String v = vendor == null ? "" : vendor.trim().toLowerCase(java.util.Locale.ROOT);
        String b = baseUrl == null ? "" : baseUrl.trim().toLowerCase(java.util.Locale.ROOT);
        boolean anthropic = v.equals("anthropic") || v.startsWith("zai")
                || b.contains("api.anthropic.com")
                || (v.startsWith("minimax") && b.contains("/anthropic"))
                || b.contains("/anthropic/v1");
        return anthropic ? ANTHROPIC_MESSAGES : OPENAI_COMPLETIONS;
    }

    /// 面板 `authStyle`：`anthropic` / `x-api-key` 都是 x-api-key；其余 Bearer。
    static String authStyleOf(String authStyle, String protocol) {
        if (authStyle != null && !authStyle.isBlank()) {
            return authStyle.trim().toLowerCase(java.util.Locale.ROOT);
        }
        return ANTHROPIC_MESSAGES.equals(protocol) ? "x-api-key" : "bearer";
    }

    static String modelsPathOf(String modelsPath, String protocol, String baseUrl) {
        if (modelsPath != null && !modelsPath.isBlank()) return modelsPath.trim();
        if (ANTHROPIC_MESSAGES.equals(protocol)) {
            return baseEndsWithVersion(baseUrl) ? "/models" : "/v1/models?limit=1000";
        }
        return "/models";
    }

    static String chatPathOf(String chatPath, String protocol, String baseUrl) {
        if (chatPath != null && !chatPath.isBlank()) return chatPath.trim();
        if (ANTHROPIC_MESSAGES.equals(protocol)) {
            return baseEndsWithVersion(baseUrl) ? "/messages" : "/v1/messages";
        }
        return "/chat/completions";
    }

    /// base 已带版本段（`…/anthropic/v1`、`…/v4`）时路径不再重复 `/v1`。
    private static boolean baseEndsWithVersion(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) return false;
        try {
            String path = URI.create(baseUrl.trim()).getPath();
            return path != null && path.matches(".*/v[0-9]+$");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static JsonObject unknownCapabilities() {
        JsonObject caps = new JsonObject();
        caps.addProperty("vision", false);
        caps.addProperty("files", false);
        caps.addProperty("reasoning", false);
        caps.addProperty("tools", false);
        caps.addProperty("maxContext", 32_768);
        caps.addProperty("maxOutput", 4_096);
        caps.addProperty("source", "unknown");
        return caps;
    }

    public static List<Peer> fetchPeers(String panelBaseUrl, String instanceId, String launchToken)
            throws Exception {
        return parsePeers(getJson(panelBaseUrl, instanceId, launchToken, "/peers").toString());
    }

    /// One media-provider key as the panel hands it over. `id` is Studio's
    /// provider id (`minimax-image`, `fal`, …).
    public record MediaKey(String id, String apiKey, String baseUrl) {}

    /// Whether a handoff JSON carries the media section at all. An old panel
    /// does not, and then Studio keeps its historical account-derived seeding.
    public static boolean hasMediaProviders(String json) {
        try {
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            return root.has("mediaProviders");
        } catch (RuntimeException e) {
            return false;
        }
    }

    public static List<MediaKey> parseMediaProviders(String json) throws Exception {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        JsonArray array = root.has("mediaProviders")
                ? root.getAsJsonArray("mediaProviders") : new JsonArray();
        List<MediaKey> out = new ArrayList<>();
        for (var element : array) {
            if (!element.isJsonObject()) continue;
            JsonObject item = element.getAsJsonObject();
            String id = text(item, "id");
            String key = text(item, "apiKey");
            if (id == null || key == null || key.isBlank()) continue;
            out.add(new MediaKey(id, key, text(item, "baseUrl")));
        }
        return out;
    }

    public static List<MediaKey> fetchMedia(String panelBaseUrl, String instanceId,
                                            String launchToken) throws Exception {
        return parseMediaProviders(
                getJson(panelBaseUrl, instanceId, launchToken, "/media-providers").toString());
    }

    /// A key source for [ProviderKeys] that keeps the panel authoritative.
    ///
    /// <p>The handoff gives the first snapshot; a save in the panel settings is
    /// picked up on the next generation after [ttlMillis] without restarting the
    /// instance. A failed refresh keeps the previous snapshot, so a blip does
    /// not take keys away.
    public static org.hdsl.studio.provider.ProviderKeys.Remote mediaKeySource(
            @Nullable String panelBaseUrl, @Nullable String instanceId,
            @Nullable String launchToken, List<MediaKey> initial, long ttlMillis) {
        java.util.concurrent.ConcurrentHashMap<String, org.hdsl.studio.provider.ProviderKeys.Resolved>
                cache = new java.util.concurrent.ConcurrentHashMap<>();
        for (MediaKey key : initial) {
            cache.putIfAbsent(key.id(), new org.hdsl.studio.provider.ProviderKeys.Resolved(
                    key.apiKey(), key.baseUrl()));
        }
        java.util.concurrent.atomic.AtomicLong fetchedAt =
                new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis());
        Object lock = new Object();
        return provider -> {
            if (panelBaseUrl != null && instanceId != null
                    && System.currentTimeMillis() - fetchedAt.get() > ttlMillis) {
                synchronized (lock) {
                    if (System.currentTimeMillis() - fetchedAt.get() > ttlMillis) {
                        try {
                            List<MediaKey> fresh = fetchMedia(panelBaseUrl, instanceId, launchToken);
                            cache.clear();
                            for (MediaKey key : fresh) {
                                cache.putIfAbsent(key.id(),
                                        new org.hdsl.studio.provider.ProviderKeys.Resolved(
                                                key.apiKey(), key.baseUrl()));
                            }
                        } catch (Exception e) {
                            org.hdsl.studio.server.Log.warn(
                                    "[studio] panel media keys refresh failed: " + e.getMessage());
                        } finally {
                            fetchedAt.set(System.currentTimeMillis());
                        }
                    }
                }
            }
            return cache.get(provider);
        };
    }

    /// Pushes the instance's pre-panel key table into the panel. Idempotent by
    /// key value, so every managed start can call it.
    public static void migrateMediaKeys(String panelBaseUrl, String instanceId,
                                        String launchToken,
                                        List<org.hdsl.studio.provider.ProviderKeys.Stored> keys)
            throws Exception {
        if (keys.isEmpty()) return;
        JsonArray array = new JsonArray();
        for (var key : keys) {
            JsonObject item = new JsonObject();
            item.addProperty("provider", key.provider());
            item.addProperty("apiKey", key.apiKey());
            if (key.baseUrl() != null) item.addProperty("baseUrl", key.baseUrl());
            if (key.label() != null) item.addProperty("label", key.label());
            item.addProperty("createdAt", key.createdAt());
            array.add(item);
        }
        JsonObject body = new JsonObject();
        body.add("keys", array);
        requestJson("POST", panelBaseUrl, instanceId, launchToken,
                "/media-providers/migrate", body);
    }

    public static List<Peer> parsePeers(String json) throws Exception {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        JsonArray array = root.has("peers") ? root.getAsJsonArray("peers") : new JsonArray();
        List<Peer> out = new ArrayList<>();
        for (var element : array) {
            JsonObject item = element.getAsJsonObject();
            int port = item.has("port") ? item.get("port").getAsInt() : 0;
            if (port <= 0) continue;
            out.add(new Peer(text(item, "kind"), text(item, "brand"),
                    text(item, "instanceId"), text(item, "name"), port));
        }
        return out;
    }

    private static JsonObject getJson(String panelBaseUrl, String instanceId, String launchToken,
                                      String path) throws Exception {
        return requestJson("GET", panelBaseUrl, instanceId, launchToken, path, null);
    }

    /// 用面板聊天里的「发图读数字」探针实测一个模型是否真的能看图。
    ///
    /// <p>Studio 在能力未知时不自己猜：调用这个接口，探针会真的发一次内置图片；
    /// 确定结果写进聊天能力库，之后启动交接和当前进程都拿到 `source=probe`。
    public static boolean probeVision(String panelBaseUrl, String instanceId, String launchToken,
                                      String accountId, String model) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("account", accountId);
        body.addProperty("model", model);
        JsonObject result = requestJson("POST", panelBaseUrl, instanceId, launchToken,
                "/vision-probe", body);
        return result.has("supported") && result.get("supported").isJsonPrimitive()
                && result.get("supported").getAsBoolean();
    }

    private static JsonObject requestJson(String method, String panelBaseUrl, String instanceId,
                                          String launchToken, String path, @Nullable JsonObject body)
            throws Exception {
        // 用 HttpsURLConnection 而不是 HttpClient：面板证书签给域名（如 nas200.top），
        // 而这里连的是 127.0.0.1，JDK HttpClient 的主机名校验无法按连接关闭，
        // 会报 certificate_unknown（SAN 不匹配）。只对这几次内部请求放开主机名校验，
        // 不影响 Studio 调外部供应商时的校验。
        URL url = URI.create(panelBaseUrl.replaceAll("/+$", "") + "/internal/studio" + path).toURL();
        URLConnection connection = url.openConnection();
        if (connection instanceof HttpsURLConnection https) {
            https.setSSLSocketFactory(trustAll().getSocketFactory());
            https.setHostnameVerifier((host, session) -> true);
        }
        connection.setConnectTimeout(5000);
        // 识图探针要等模型真的回一轮；GET 账户列表仍然只等 10 秒。
        connection.setReadTimeout(body == null ? 10000 : 90000);
        connection.setRequestProperty("X-Studio-Instance", instanceId);
        connection.setRequestProperty("X-Studio-Token", launchToken);

        HttpURLConnection http = (HttpURLConnection) connection;
        http.setRequestMethod(method);
        if (body != null) {
            http.setDoOutput(true);
            http.setRequestProperty("Content-Type", "application/json");
            try (var out = http.getOutputStream()) {
                out.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
        }
        int status = http.getResponseCode();
        InputStream stream = status == 200 ? http.getInputStream() : http.getErrorStream();
        String response = stream == null ? "" : new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        if (status != 200) {
            throw new IllegalStateException("panel " + path + " HTTP " + status + ": " + response);
        }
        return JsonParser.parseString(response).getAsJsonObject();
    }

    private static String text(JsonObject object, String field) {
        return object.has(field) && !object.get(field).isJsonNull()
                ? object.get(field).getAsString() : null;
    }

    private static SSLContext trustAll() throws Exception {
        TrustManager[] managers = {new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }};
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, managers, new SecureRandom());
        return context;
    }
}
