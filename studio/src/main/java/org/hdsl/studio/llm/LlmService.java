package org.hdsl.studio.llm;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.hdsl.studio.crypto.KeyVault;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.server.Log;
import org.jetbrains.annotations.Nullable;

/**
 * LLM access for two wire protocols (docs/studio.md §4.2): OpenAI-compatible
 * `/chat/completions` and Anthropic `/messages`. Keys live in provider_key,
 * sealed by KeyVault; APIs echo back only the tail. Streaming is plain SSE
 * parsing — no SDK. The agent loop keeps one internal shape (OpenAI tool
 * messages); the Anthropic path converts at the boundary.
 */
public final class LlmService {

    /** One model reply: text plus any tool calls (OpenAI tools format). */
    public record LlmReply(String content, List<ToolCall> toolCalls) {}

    public record ToolCall(String id, String name, String argumentsJson) {}

    /** So tests can drive the loop without a real endpoint. */
    public interface Transport {
        /** POSTs body, feeding each SSE `data:` payload to sink; "[DONE]" excluded. */
        void stream(String baseUrl, String apiKey, JsonObject body, Consumer<String> sink)
                throws Exception;
    }

    /**
     * Anthropic Messages 协议的传输层。与 OpenAI 分开：URL 是完整的
     * `…/messages`，鉴权是 `x-api-key`（Claude）或 `Bearer`（部分兼容网关），
     * 请求体与 SSE 事件形状也不同。
     */
    /// 连接超时：连不上就快点失败，别让用户对着「生成中」干等。
    /// 请求里带了哪些工具：DSML 恢复只认这些名字，模型编出来的名字不能变成真调用。
    private static java.util.Set<String> toolNames(@Nullable JsonArray tools) {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        if (tools == null) return names;
        for (var element : tools) {
            if (!element.isJsonObject()) continue;
            JsonObject fn = element.getAsJsonObject().has("function")
                    ? element.getAsJsonObject().getAsJsonObject("function") : null;
            if (fn != null && fn.has("name")) names.add(fn.get("name").getAsString());
        }
        return names;
    }

    private static final java.time.Duration CONNECT_TIMEOUT = java.time.Duration.ofSeconds(15);
    /// 整请求超时：推理模型 + 长上下文会慢，10 分钟足够；超过就当供应商不可用。
    private static final java.time.Duration REQUEST_TIMEOUT = java.time.Duration.ofMinutes(10);

    private static HttpClient newClient() {
        return HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    public interface AnthropicTransport {
        void stream(String chatUrl, String apiKey, String authStyle, JsonObject body,
                    Consumer<String> sink) throws Exception;
    }

    /** 真正发 Anthropic 请求的传输层：完整 URL + x-api-key/Bearer + SSE。 */
        public static final AnthropicTransport HTTP_ANTHROPIC = (chatUrl, apiKey, authStyle, body, sink) -> {
        int maxAttempts = 3;
        LlmException lastError = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(chatUrl))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    // Anthropic 协议要求版本头；用 Bearer 的兼容网关也会忽略它。
                    .header("anthropic-version", "2023-06-01")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
            applyAnthropicAuth(builder, apiKey, authStyle);
            HttpResponse<java.io.InputStream> res;
            try {
                res = newClient().send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            } catch (java.io.IOException ioe) {
                lastError = new LlmException("provider_unavailable", "LLM 连接失败：" + ioe.getMessage());
                if (attempt < maxAttempts && sleepBackoff(attempt, null)) continue;
                throw lastError;
            }
            if (res.statusCode() != 200) {
                String err;
                try (java.io.InputStream eb = res.body()) {
                    err = new String(eb.readNBytes(8192), StandardCharsets.UTF_8);
                }
                lastError = toHttpException(res.statusCode(), err);
                if (attempt < maxAttempts && isRetryableStatus(res.statusCode())) {
                    if (sleepBackoff(attempt, res.headers().firstValue("Retry-After").orElse(null))) continue;
                }
                throw lastError;
            }
            boolean emitted = false;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(res.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.startsWith("data:")) continue;
                    String data = line.substring(5).strip();
                    if (data.equals("[DONE]")) break;
                    emitted = true;
                    sink.accept(data);
                }
            } catch (java.io.IOException readErr) {
                // 已经吐出部分内容时不能重试（会重复输出），直接抛错
                lastError = new LlmException("provider_unavailable",
                        "LLM 流式读取中断：" + readErr.getMessage());
                if (!emitted && attempt < maxAttempts && sleepBackoff(attempt, null)) continue;
                throw lastError;
            }
            return;
        }
        if (lastError != null) throw lastError;
    };

    private static boolean isRetryableStatus(int code) {
        return code == 429 || code == 502 || code == 503 || code == 504;
    }

    private static boolean sleepBackoff(int attempt, @Nullable String retryAfterSec) {
        long delayMs = retryAfterSec != null ? parseSeconds(retryAfterSec) : 0L;
        if (delayMs <= 0) delayMs = (long) (800 * Math.pow(2, attempt - 1)); // 800ms, 1600ms
        try {
            Thread.sleep(delayMs);
            return true;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static long parseSeconds(String raw) {
        try {
            long v = Long.parseLong(raw.trim());
            return v > 0 && v < 120 ? v * 1000L : 0L;
        } catch (Exception e) {
            return 0L;
        }
    }

    private static LlmException toHttpException(int status, String err) {
        String snippet = err == null ? "" : err.replaceAll("\\s+", " ").trim();
        snippet = snippet.substring(0, Math.min(300, snippet.length()));
        String code = switch (status) {
            case 400, 422 -> "invalid_params";
            case 401, 403 -> "unauthorized";
            case 404 -> "model_not_found";
            case 429 -> "rate_limited";
            case 408 -> "provider_timeout";
            default -> status >= 500 ? "provider_unavailable" : "bad_request";
        };
        return new LlmException(code, "LLM 接口 " + status + "：" + snippet);
    }

    /// Anthropic Messages 协议下的思考参数：Kimi 用顶层 reasoning_effort，MiniMax M4 用 output_config.effort，
    /// MiniMax M3 用 thinking.type=adaptive/disabled。与面板聊天同口径，不发 Claude budget_tokens 给 MiniMax/Kimi。
    static void applyAnthropicReasoning(JsonObject body, String model, @Nullable String effort) {
        if (effort == null || effort.isBlank()) return;
        String level = effort.trim().toLowerCase(java.util.Locale.ROOT);
        boolean off = "off".equals(level) || "none".equals(level);
        String id = model == null ? "" : model.toLowerCase(java.util.Locale.ROOT);
        if (id.contains("minimax")) {
            boolean forced = id.contains("m4") || id.contains("m3.1");
            if (forced) {
                if (off) return; // MiniMax M4 强制思考，不发 disabled/none
                JsonObject oc = new JsonObject();
                oc.addProperty("effort", switch (level) {
                    case "low", "medium", "high", "xhigh", "max" -> level;
                    case "minimal" -> "low";
                    default -> "high";
                });
                body.add("output_config", oc);
            } else {
                JsonObject th = new JsonObject();
                th.addProperty("type", off ? "disabled" : "adaptive");
                body.add("thinking", th);
            }
            return;
        }
        if (id.contains("kimi") || id.contains("moonshot") || id.startsWith("k3") || id.startsWith("k2")) {
            if (off) {
                // K3 普通版不可关思考压到 low；K3.2 Flash 强制思考 off 不发字段
                if (!(id.startsWith("k3.2") || id.contains("-k3.2"))) {
                    body.addProperty("reasoning_effort", "low");
                }
                return;
            }
            body.addProperty("reasoning_effort", switch (level) {
                case "minimal", "low" -> "low";
                case "medium", "high" -> "high";
                case "xhigh", "max", "on" -> "max";
                default -> level;
            });
        }
    }

    private static void applyAnthropicAuth(HttpRequest.Builder builder, String apiKey,
                                           @Nullable String authStyle) {
        String style = authStyle == null ? "" : authStyle.trim().toLowerCase(java.util.Locale.ROOT);
        if ("bearer".equals(style) || "authorization".equals(style)) {
            builder.header("Authorization", "Bearer " + apiKey);
        } else {
            builder.header("x-api-key", apiKey);
        }
    }

    /** The real transport: java.net.http against an OpenAI-compatible endpoint. */
    public static final Transport HTTP = (baseUrl, apiKey, body, sink) -> {
        HttpClient client = newClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl.replaceAll("/+$", "")
                        + "/chat/completions"))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        HttpResponse<java.io.InputStream> res = client.send(request,
                HttpResponse.BodyHandlers.ofInputStream());
        if (res.statusCode() != 200) {
            String err = new String(res.body().readAllBytes(), StandardCharsets.UTF_8);
            throw new LlmException("provider_unavailable",
                    "LLM 接口 " + res.statusCode() + ": " + err.substring(0, Math.min(200, err.length())));
        }
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(res.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).strip();
                if (data.equals("[DONE]")) break;
                sink.accept(data);
            }
        }
    };

    public static final class LlmException extends Exception {
        public final String code;
        public LlmException(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    public record ConfiguredKey(String profile, String label, String baseUrl, String model,
                                String keyTail) {}

    /** 模型管理页用的服务描述：内置三家 + 自定义服务 + 面板继承账户。 */
    public record ServiceInfo(String id, String label, boolean builtin, String baseUrl,
                              String protocol, String modelsPath, String chatPath,
                              boolean configured, String model, String keyTail,
                              boolean panel, List<PanelAccounts.ModelInfo> models) {}

    /// 从面板继承的账户（内存态，不落盘）：id 已带 `panel:` 前缀。
    /// `models` 与面板聊天 ModelPicker 的数据同形，能力徽标不再由 Studio 查目录。
    /// `protocol` / `authStyle` / `chatPath` / `modelsPath` 来自面板的端点解析，
    /// Studio 不再用 OpenAI 的路径去猜 Anthropic 账户。
    public record Inherited(String id, String label, String baseUrl, String model, String apiKey,
                            List<PanelAccounts.ModelInfo> models, String protocol,
                            String authStyle, String modelsPath, String chatPath) {}

    private final Db db;
    private final KeyVault vault;
    private final Transport transport;
    private final AnthropicTransport anthropic;
    private volatile List<Inherited> inherited = List.of();
    /// 面板交接下来的模型能力表；没有交接时为空表，查不到就保守 false。
    private volatile PanelCatalog panelCatalog = PanelCatalog.empty();
    /// 「默认语言模型」来源（设置页保存的 profile id）；null/不可用就退回首个已配置。
    private java.util.function.Supplier<String> defaultProfile = () -> null;

    /// 面板账户在启动时由 [PanelAccounts] 取回并注入；之后所有解析都先看它们。
    public void setInherited(List<Inherited> accounts) {
        this.inherited = List.copyOf(accounts);
    }

    /// 面板交接带来的模型能力表（不含 key，只是选择器徽标与看图判断的数据）。
    public void setPanelCatalog(PanelCatalog catalog) {
        this.panelCatalog = catalog == null ? PanelCatalog.empty() : catalog;
    }

    public PanelCatalog panelCatalog() {
        return panelCatalog;
    }

    private @Nullable Inherited inheritedById(String id) {
        for (Inherited account : inherited) {
            if (account.id().equals(id)) return account;
        }
        return null;
    }

    public LlmService(Db db, KeyVault vault, Transport transport) {
        this(db, vault, transport, HTTP_ANTHROPIC);
    }

    /// 测试可注入 Anthropic 传输层，和 OpenAI 的 [Transport] 一样不碰真网络。
    public LlmService(Db db, KeyVault vault, Transport transport,
                      AnthropicTransport anthropic) {
        this.db = db;
        this.vault = vault;
        this.transport = transport;
        this.anthropic = anthropic;
    }

    public void setDefaultProfileSupplier(java.util.function.Supplier<String> supplier) {
        this.defaultProfile = supplier;
    }

    /** Updates the model id / base_url of a configured profile without re-entering the key. */
    public void updateModel(String profileId, String model, @Nullable String baseUrl)
            throws Exception {
        db.writeLock().lock();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "UPDATE provider_key SET label = ?, base_url = COALESCE(?, base_url)"
                        + " WHERE id = ?")) {
            ps.setString(1, model);
            ps.setString(2, baseUrl != null && !baseUrl.isBlank() ? baseUrl : null);
            ps.setString(3, "llm:" + profileId);
            ps.executeUpdate();
        } finally {
            db.writeLock().unlock();
        }
    }

    // ------------------------------------------------------------ key store

    public void addKey(String profileId, String apiKey, @Nullable String baseUrl,
                       @Nullable String model) throws Exception {
        LlmProfile profile = LlmProfile.BUILTIN.get(profileId);
        if (profile == null) throw new LlmException("invalid_params", "未知语言模型: " + profileId);
        db.writeLock().lock();
        String id = "llm:" + profileId;
        String label = model != null && !model.isBlank() ? model : profile.defaultModel();
        String keyEnc = vault.seal(apiKey);
        String keyTail = KeyVault.tail(apiKey);
        String url = baseUrl != null && !baseUrl.isBlank() ? baseUrl : profile.defaultBaseUrl();
        long now = System.currentTimeMillis();
        try {
            int updated;
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "UPDATE provider_key SET key_enc=?, key_tail=?, base_url=? WHERE id=?")) {
                ps.setString(1, keyEnc);
                ps.setString(2, keyTail);
                ps.setString(3, url);
                ps.setString(4, id);
                updated = ps.executeUpdate();
            }
            if (updated == 0) {
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "INSERT INTO provider_key(id, provider, label, key_enc, key_tail, base_url,"
                                + " priority, status, created_at) VALUES(?,?,?,?,?,?,0,'ok',?)")) {
                    ps.setString(1, id);
                    ps.setString(2, profileId);
                    ps.setString(3, label);
                    ps.setString(4, keyEnc);
                    ps.setString(5, keyTail);
                    ps.setString(6, url);
                    ps.setLong(7, now);
                    ps.executeUpdate();
                }
            }
        } finally {
            db.writeLock().unlock();
        }
    }

    public List<ConfiguredKey> listKeys() throws Exception {
        List<ConfiguredKey> out = new ArrayList<>();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT provider, label, base_url, key_tail FROM provider_key"
                        + " WHERE id LIKE 'llm:%' ORDER BY provider");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String pid = rs.getString(1);
                LlmProfile p = LlmProfile.BUILTIN.get(pid);
                out.add(new ConfiguredKey(pid, p != null ? p.label() : pid,
                        rs.getString(3), rs.getString(2), rs.getString(4)));
            }
        }
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT id, label, base_url, default_model, key_tail FROM llm_service"
                        + " ORDER BY created_at");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new ConfiguredKey(rs.getString(1), rs.getString(2),
                        rs.getString(3), rs.getString(4), rs.getString(5)));
            }
        }
        for (Inherited account : inherited) {
            out.add(new ConfiguredKey(account.id(), account.label(), account.baseUrl(),
                    account.model(), KeyVault.tail(account.apiKey())));
        }
        return out;
    }

    // ------------------------------------------------- custom model services

    public List<ServiceInfo> listServices() throws Exception {
        List<ServiceInfo> out = new ArrayList<>();
        for (Inherited account : inherited) {
            out.add(new ServiceInfo(account.id(), account.label(), false, account.baseUrl(),
                    protocolOf(account.protocol()), modelsPathOf(account.modelsPath()),
                    chatPathOf(account.chatPath()), true, account.model(),
                    KeyVault.tail(account.apiKey()), true, account.models()));
        }
        var configured = new java.util.HashMap<String, ConfiguredKey>();
        for (ConfiguredKey k : listKeys()) configured.put(k.profile(), k);
        for (LlmProfile p : LlmProfile.BUILTIN.values()) {
            ConfiguredKey k = configured.get(p.id());
            String model = k != null ? k.model() : p.defaultModel();
            out.add(new ServiceInfo(p.id(), p.label(), true,
                    k != null && k.baseUrl() != null ? k.baseUrl() : p.defaultBaseUrl(),
                    "openai-completions", "/models", "/chat/completions",
                    k != null, model, k != null ? k.keyTail() : "", false,
                    localModels(p.id(), model)));
        }
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT id, label, base_url, protocol, models_path, chat_path, default_model,"
                        + " key_tail FROM llm_service ORDER BY created_at");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String id = rs.getString(1);
                String model = rs.getString(7);
                out.add(new ServiceInfo(id, rs.getString(2), false,
                        rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
                        true, model, rs.getString(8), false, localModels(id, model)));
            }
        }
        return out;
    }

    /// Studio 本地配置（内置 / 自定义）的模型：读缓存，缺省带上默认模型；
    /// 能力不在 Studio 侧编造，统一保守值。面板账户不在这里查库。
    private List<PanelAccounts.ModelInfo> localModels(String serviceId, @Nullable String model) {
        List<PanelAccounts.ModelInfo> out = new ArrayList<>();
        for (String id : cachedModels(serviceId)) {
            out.add(new PanelAccounts.ModelInfo(id, PanelCatalog.unknown()));
        }
        if (out.isEmpty() && model != null && !model.isBlank()) {
            out.add(new PanelAccounts.ModelInfo(model, PanelCatalog.unknown()));
        }
        return out;
    }

    public boolean isInherited(String serviceId) {
        return inheritedById(serviceId) != null;
    }

    /** Creates (id == null) or updates a custom service; blank key keeps the old one. */
    public ServiceInfo upsertService(@Nullable String id, String label, String baseUrl,
                                     String key, String defaultModel, String modelsPath,
                                     String chatPath) throws Exception {
        String serviceId = id;
        if (serviceId == null || serviceId.isBlank()) {
            serviceId = "custom-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        } else if (LlmProfile.BUILTIN.containsKey(serviceId)) {
            throw new LlmException("invalid_params", "内置服务不能改成自定义服务");
        }
        String mPath = modelsPath == null || modelsPath.isBlank() ? "/models" : modelsPath;
        String cPath = chatPath == null || chatPath.isBlank() ? "/chat/completions" : chatPath;
        db.writeLock().lock();
        try {
            String keyEnc = null;
            String keyTail = null;
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "SELECT key_enc, key_tail FROM llm_service WHERE id = ?")) {
                ps.setString(1, serviceId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        keyEnc = rs.getString(1);
                        keyTail = rs.getString(2);
                    }
                }
            }
            if (key != null && !key.isBlank()) {
                keyEnc = vault.seal(key);
                keyTail = KeyVault.tail(key);
            }
            if (keyEnc == null) {
                throw new LlmException("invalid_params", "新服务需要 API key");
            }
            int updated;
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "UPDATE llm_service SET label=?, base_url=?, models_path=?, chat_path=?,"
                            + " key_enc=?, key_tail=?, default_model=? WHERE id=?")) {
                ps.setString(1, label);
                ps.setString(2, baseUrl);
                ps.setString(3, mPath);
                ps.setString(4, cPath);
                ps.setString(5, keyEnc);
                ps.setString(6, keyTail);
                ps.setString(7, defaultModel);
                ps.setString(8, serviceId);
                updated = ps.executeUpdate();
            }
            if (updated == 0) {
                try (PreparedStatement ps = db.conn().prepareStatement(
                        "INSERT INTO llm_service(id, label, base_url, protocol, models_path, chat_path,"
                                + " key_enc, key_tail, default_model, created_at)"
                                + " VALUES(?,?,?,'openai-completions',?,?,?,?,?,?)")) {
                    ps.setString(1, serviceId);
                    ps.setString(2, label);
                    ps.setString(3, baseUrl);
                    ps.setString(4, mPath);
                    ps.setString(5, cPath);
                    ps.setString(6, keyEnc);
                    ps.setString(7, keyTail);
                    ps.setString(8, defaultModel);
                    ps.setLong(9, System.currentTimeMillis());
                    ps.executeUpdate();
                }
            }
        } finally {
            db.writeLock().unlock();
        }
        final String sid = serviceId;
        return listServices().stream().filter(x -> x.id().equals(sid)).findFirst()
                .orElseThrow();
    }

    public void deleteService(String id) throws Exception {
        if (LlmProfile.BUILTIN.containsKey(id)) {
            throw new LlmException("invalid_params", "内置服务请用删除 key");
        }
        try (PreparedStatement ps = db.conn().prepareStatement(
                "DELETE FROM llm_service WHERE id = ?")) {
            ps.setString(1, id);
            ps.executeUpdate();
        }
    }

    /** GET <baseUrl><modelsPath> with the service key; returns model ids and caches them. */
    public List<String> pullModels(String id) throws Exception {
        Resolved r = resolve(id);
        if (r == null) throw new LlmException("unauthorized", "这个服务还没有配置 key");
        String url = join(r.baseUrl(), r.modelsPath());
        java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient();
        java.net.http.HttpRequest.Builder builder =
                java.net.http.HttpRequest.newBuilder(java.net.URI.create(url));
        if (PanelAccounts.ANTHROPIC_MESSAGES.equals(r.protocol())) {
            builder.header("anthropic-version", "2023-06-01");
            applyAnthropicAuth(builder, r.apiKey(), r.authStyle());
        } else {
            builder.header("Authorization", "Bearer " + r.apiKey());
        }
        java.net.http.HttpRequest req = builder.GET().build();
        java.net.http.HttpResponse<String> res = client.send(req,
                java.net.http.HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) {
            throw new LlmException("provider_unavailable",
                    "拉取模型失败 HTTP " + res.statusCode() + ": "
                            + res.body().substring(0, Math.min(160, res.body().length())));
        }
        JsonObject root = JsonParser.parseString(res.body()).getAsJsonObject();
        JsonArray data = root.has("data") && root.get("data").isJsonArray()
                ? root.getAsJsonArray("data")
                : root.has("models") && root.get("models").isJsonArray()
                        ? root.getAsJsonArray("models")
                        : new JsonArray();
        List<String> out = new ArrayList<>();
        for (var el : data) {
            if (el.isJsonObject() && el.getAsJsonObject().has("id")) {
                out.add(el.getAsJsonObject().get("id").getAsString());
            } else if (el.isJsonPrimitive()) {
                out.add(el.getAsString());
            }
        }
        storeModels(id, out);
        return out;
    }

    /** Cached model ids for a service (empty when never pulled). */
    public List<String> cachedModels(String id) {
        // 面板账户的模型清单随启动交接到达，不落 Studio 的 llm_model 表，
        // 也不会在列表接口里回头访问供应商 /models。
        Inherited account = inheritedById(id);
        if (account != null) {
            return account.models().stream().map(PanelAccounts.ModelInfo::id).toList();
        }
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT model_id FROM llm_model WHERE service_id = ? ORDER BY model_id")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 缓存时间戳；0 表示从没拉过。 */
    public long modelsFetchedAt(String id) {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT MAX(fetched_at) FROM llm_model WHERE service_id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        } catch (Exception ignored) {
            return 0;
        }
    }

    private void storeModels(String serviceId, List<String> models) throws Exception {
        long now = System.currentTimeMillis();
        db.writeLock().lock();
        try {
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "DELETE FROM llm_model WHERE service_id = ?")) {
                ps.setString(1, serviceId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "INSERT INTO llm_model(service_id, model_id, fetched_at) VALUES(?,?,?)")) {
                for (String model : models) {
                    ps.setString(1, serviceId);
                    ps.setString(2, model);
                    ps.setLong(3, now);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        } finally {
            db.writeLock().unlock();
        }
    }

    private static String join(String baseUrl, String path) {
        String b = baseUrl.replaceAll("/+$", "");
        String p = path.startsWith("/") ? path : "/" + path;
        return b + p;
    }

    public void removeKey(String profileId) throws Exception {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "DELETE FROM provider_key WHERE id = ?")) {
            ps.setString(1, "llm:" + profileId);
            ps.executeUpdate();
        }
    }

    private record Resolved(String apiKey, String baseUrl, String model,
                            String chatPath, String modelsPath, String protocol,
                            String authStyle) {}

    private static String protocolOf(@Nullable String protocol) {
        return PanelAccounts.ANTHROPIC_MESSAGES.equalsIgnoreCase(
                protocol == null ? "" : protocol.trim())
                ? PanelAccounts.ANTHROPIC_MESSAGES
                : PanelAccounts.OPENAI_COMPLETIONS;
    }

    private static String authStyleOf(@Nullable String authStyle, String protocol) {
        if (authStyle != null && !authStyle.isBlank()) {
            return authStyle.trim().toLowerCase(java.util.Locale.ROOT);
        }
        return PanelAccounts.ANTHROPIC_MESSAGES.equals(protocol) ? "x-api-key" : "bearer";
    }

    private static String chatPathOf(@Nullable String chatPath) {
        return chatPath == null || chatPath.isBlank() ? "/chat/completions" : chatPath;
    }

    private static String modelsPathOf(@Nullable String modelsPath) {
        return modelsPath == null || modelsPath.isBlank() ? "/models" : modelsPath;
    }

    private @Nullable Resolved resolve(@Nullable String profileId) throws Exception {
        List<ConfiguredKey> keys = listKeys();
        if (keys.isEmpty()) return null;
        String pid = profileId;
        if (pid == null && !inherited.isEmpty()) {
            // 面板账户是用户显式配置的来源，优先于本地旧 key。
            pid = inherited.get(0).id();
        }
        if (pid == null) {
            String preferred = defaultProfile.get();
            if (preferred != null && keys.stream().anyMatch(k -> k.profile().equals(preferred))) {
                pid = preferred;
            }
        }
        if (pid == null) pid = keys.get(0).profile();
        Inherited panelAccount = inheritedById(pid);
        if (panelAccount != null) {
            String protocol = protocolOf(panelAccount.protocol());
            return new Resolved(panelAccount.apiKey(), panelAccount.baseUrl(), panelAccount.model(),
                    chatPathOf(panelAccount.chatPath()), modelsPathOf(panelAccount.modelsPath()),
                    protocol, authStyleOf(panelAccount.authStyle(), protocol));
        }
        if (!LlmProfile.BUILTIN.containsKey(pid)) {
            // 自定义服务：自带 base_url / paths / 默认模型。
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "SELECT key_enc, base_url, default_model, chat_path, models_path"
                            + " FROM llm_service WHERE id = ?")) {
                ps.setString(1, pid);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return new Resolved(vault.open(rs.getString(1)), rs.getString(2),
                                rs.getString(3), rs.getString(4), rs.getString(5),
                                PanelAccounts.OPENAI_COMPLETIONS, "bearer");
                    }
                }
            }
        }
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT key_enc, base_url, label FROM provider_key WHERE id = ?")) {
            ps.setString(1, "llm:" + pid);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new Resolved(vault.open(rs.getString(1)), rs.getString(2), rs.getString(3),
                        "/chat/completions", "/models",
                        PanelAccounts.OPENAI_COMPLETIONS, "bearer");
            }
        }
    }

    // ---------------------------------------------------------------- chat

    /**
     * One round of chat completion with streaming. Text deltas go to `onText`
     * as they arrive; the assembled reply (with any tool calls) is returned.
     */
    public LlmReply chat(@Nullable String profileId, JsonArray messages,
                         @Nullable JsonArray tools, Consumer<String> onText) throws Exception {
        return chat(profileId, messages, tools, onText, null, null);
    }

    public LlmReply chat(@Nullable String profileId, JsonArray messages,
                         @Nullable JsonArray tools, Consumer<String> onText,
                         @Nullable String reasoningEffort) throws Exception {
        return chat(profileId, messages, tools, onText, reasoningEffort, null);
    }

    /** @param reasoningEffort OpenAI 兼容的 reasoning_effort（off/low/medium/high/max）；null 不传 */
    public LlmReply chat(@Nullable String profileId, JsonArray messages,
                         @Nullable JsonArray tools, Consumer<String> onText,
                         @Nullable String reasoningEffort,
                         @Nullable Consumer<String> onReasoning) throws Exception {
        return chat(profileId, messages, tools, onText, reasoningEffort, onReasoning, null);
    }

    /**
     * @param modelOverride 本次请求临时使用的模型 id（聊天页的模型下拉）；空则用服务的默认模型
     */
    public LlmReply chat(@Nullable String profileId, JsonArray messages,
                         @Nullable JsonArray tools, Consumer<String> onText,
                         @Nullable String reasoningEffort,
                         @Nullable Consumer<String> onReasoning,
                         @Nullable String modelOverride) throws Exception {
        return chat(profileId, messages, tools, onText, reasoningEffort, onReasoning,
                modelOverride, null);
    }

    /**
     * @param onToolPrepare 流式过程中第一次看到一个工具调用的名字就回调（参数还没到）。
     *                      工具调用要等整个 SSE 流结束才组装完，没有它的话，模型边想边写的
     *                      几十秒里前端一个工具事件都收不到，看起来像卡住。
     */
    public LlmReply chat(@Nullable String profileId, JsonArray messages,
                         @Nullable JsonArray tools, Consumer<String> onText,
                         @Nullable String reasoningEffort,
                         @Nullable Consumer<String> onReasoning,
                         @Nullable String modelOverride,
                         @Nullable java.util.function.ObjIntConsumer<String> onToolPrepare)
            throws Exception {
        Resolved r = resolve(profileId);
        if (r == null) {
            throw new LlmException("unauthorized", "还没有配置语言模型 key（设置页添加）");
        }
        if (r.baseUrl() == null || r.baseUrl().isBlank()) {
            throw new LlmException("invalid_params", "该语言模型账户缺少 API 地址");
        }
        if (PanelAccounts.ANTHROPIC_MESSAGES.equals(r.protocol())) {
            // Anthropic 的请求/响应形状与 OpenAI 完全不同：单独走一条路径，
            // 避免把 OpenAI 的 tool_calls 消息直接发给 /messages 得到 400。
            return chatAnthropic(r, messages, tools, onText, onReasoning, modelOverride,
                    onToolPrepare, reasoningEffort);
        }
        JsonObject body = new JsonObject();
        body.addProperty("model", modelOverride != null && !modelOverride.isBlank()
                ? modelOverride : r.model());
        applyReasoning(body, modelOverride != null && !modelOverride.isBlank()
                ? modelOverride : r.model(), reasoningEffort);
        body.add("messages", messages);
        body.addProperty("stream", true);
        if (tools != null && !tools.isEmpty()) {
            body.add("tools", tools);
            body.addProperty("tool_choice", "auto");
        }

        StringBuilder content = new StringBuilder();
        // 可能是 DSML 标记的尾巴先扣在这里，确认不是标记才发给前端。
        StringBuilder held = new StringBuilder();
        // tool call fragments arrive indexed; assemble per index
        List<ToolCallBuilder> toolBuilders = new ArrayList<>();
        // 自定义 chat path：Transport 仍以 base_url + "/chat/completions" 拼 URL，
        // 所以把「路径里 /chat/completions 之前的部分」折进 base_url。
        String effectiveBase = r.baseUrl();
        String chatPath = r.chatPath() == null ? "/chat/completions" : r.chatPath();
        String suffix = "/chat/completions";
        if (!suffix.equals(chatPath)) {
            String full = join(r.baseUrl(), chatPath);
            effectiveBase = full.endsWith(suffix)
                    ? full.substring(0, full.length() - suffix.length())
                    : r.baseUrl();
        }
        transport.stream(effectiveBase, r.apiKey(), body, data -> {
            JsonObject chunk;
            try {
                chunk = JsonParser.parseString(data).getAsJsonObject();
            } catch (Exception e) {
                return; // ignore non-JSON keep-alives
            }
            if (!chunk.has("choices") || chunk.getAsJsonArray("choices").isEmpty()) return;
            JsonObject delta = chunk.getAsJsonArray("choices").get(0)
                    .getAsJsonObject().getAsJsonObject("delta");
            if (delta == null) return;
            if (delta.has("content") && !delta.get("content").isJsonNull()) {
                // DeepSeek 系偶尔把工具调用写成 DSML 文本。SSE 只追加，等流结束再清理
                // 用户已经看到了，所以这里边流边扣：可能是标记开头的尾巴先不发。
                held.append(delta.get("content").getAsString());
                int safe = DsmlToolCalls.safeEmitLength(held);
                if (safe > 0) {
                    String emit = held.substring(0, safe);
                    held.delete(0, safe);
                    content.append(emit);
                    onText.accept(emit);
                }
            }
            // 思考过程：DeepSeek 的 reasoning_content / 其它网关的 reasoning
            if (onReasoning != null) {
                for (String field : new String[]{"reasoning_content", "reasoning"}) {
                    if (delta.has(field) && !delta.get(field).isJsonNull()) {
                        onReasoning.accept(delta.get(field).getAsString());
                    }
                }
            }
            if (delta.has("tool_calls")) {
                for (var el : delta.getAsJsonArray("tool_calls")) {
                    JsonObject tc = el.getAsJsonObject();
                    int index = tc.has("index") ? tc.get("index").getAsInt() : 0;
                    while (toolBuilders.size() <= index) toolBuilders.add(new ToolCallBuilder());
                    ToolCallBuilder b = toolBuilders.get(index);
                    if (tc.has("id")) b.id = tc.get("id").getAsString();
                    if (tc.has("function")) {
                        JsonObject fn = tc.getAsJsonObject("function");
                        if (fn.has("name")) {
                            String name = fn.get("name").getAsString();
                            // 名字通常是整段到达的；第一次见到就预告，前端立刻能显示
                            // 「准备调用 X」。参数后面才陆续到，这里不等。
                            if (b.name.length() == 0 && !name.isEmpty() && onToolPrepare != null) {
                                onToolPrepare.accept(name, index);
                            }
                            b.name.append(name);
                        }
                        if (fn.has("arguments")) b.args.append(fn.get("arguments").getAsString());
                    }
                }
            }
        });

        List<ToolCall> calls = new ArrayList<>();
        for (ToolCallBuilder b : toolBuilders) {
            if (b.name.length() > 0) {
                // 有的网关把 id 流成空串（deepseek-flash 实测如此），空 id 会让
                // 历史里的 tool 消息对不上调用，下一轮全被补成 tool result missing。
                calls.add(new ToolCall(
                        b.id == null || b.id.isBlank() ? "call_" + UUID.randomUUID() : b.id,
                        b.name.toString(), b.args.toString()));
            }
        }
        // 扣留的尾巴：正常正文就补发出去；是 DSML 就转成调用并从正文里丢掉。
        if (held.length() > 0) {
            String tail = held.toString();
            List<DsmlToolCalls.Call> recovered = calls.isEmpty()
                    ? DsmlToolCalls.parse(tail, toolNames(tools)) : List.of();
            if (recovered.isEmpty()) {
                // 解析不出声明过的工具：这是正文（举例、讨论），原样放行，一个字都不能删。
                if (!tail.isEmpty()) {
                    content.append(tail);
                    onText.accept(tail);
                }
            } else {
                String before = DsmlToolCalls.strip(tail, toolNames(tools));
                if (!before.isEmpty()) {
                    content.append(before);
                    onText.accept(before);
                }
                for (DsmlToolCalls.Call call : recovered) {
                    calls.add(new ToolCall("call_dsml_" + calls.size(),
                            call.name(), call.argumentsJson()));
                }
            }
        }
        return new LlmReply(content.toString(), calls);
    }

    // ------------------------------------------------- anthropic messages

    /**
     * 思考强度落到模型自己的方言上：只看模型名，端点 URL 不参与（一个端点卖多家
     * 模型是常态——百炼的 aliyuncs 域名上同时有 qwen/deepseek/glm，按域名猜会把
     * deepseek 的思考静默关掉）。规则与面板聊天一致：deepseek → reasoning_effort
     * （medium/xhigh→high，minimal→low）；qwen → enable_thinking + thinking_budget
     * （不再同时补 reasoning_effort：百炼拒绝两者并存）；glm → thinking.type；
     * 其余沿用 reasoning_effort。
     */
    static void applyReasoning(JsonObject body, @Nullable String model, @Nullable String effort) {
        if (effort == null || effort.isBlank()) {
            return;
        }
        String level = effort.trim().toLowerCase(java.util.Locale.ROOT);
        boolean off = "off".equals(level) || "none".equals(level);
        // `on` 不是任何端点的合法 wire 值（toggle 类模型的「开」）：原样发出必然 400。
        boolean on = "on".equals(level);
        String id = model == null ? "" : model.toLowerCase(java.util.Locale.ROOT);
        if (id.contains("glm")) {
            JsonObject thinking = new JsonObject();
            thinking.addProperty("type", off ? "disabled" : "enabled");
            body.add("thinking", thinking);
            if (!off && !on && zhipuEffortSupported(id)) {
                body.addProperty("reasoning_effort", effortMapped(level));
            }
            return;
        }
        if (id.contains("kimi") || id.contains("moonshot") || bareKimiId(id)) {
            String bare = id.substring(id.lastIndexOf('/') + 1);
            if (bare.startsWith("k3.2") || bare.contains("-k3.2")) {
                // K3.2 Flash：五档 reasoning_effort，官方始终思考不可关（off 不发 none）
                if (off) return;
                body.addProperty("reasoning_effort", on ? "max" : minimaxEffortMapped(level));
                return;
            }
            if (bare.startsWith("kimi-k3") || bare.startsWith("k3") || bare.contains("-k3")) {
                // K3 系列始终开启思考，只认顶层 reasoning_effort（low/high/max）
                body.addProperty("reasoning_effort", off ? "low" : on ? "max" : effortMapped(level));
                return;
            }
            JsonObject thinking = new JsonObject();
            thinking.addProperty("type", off ? "disabled" : "enabled");
            body.add("thinking", thinking);
            return;
        }
        if (id.contains("qwen") || id.contains("qwq") || id.contains("qvq")) {
            if (off) {
                body.addProperty("enable_thinking", false);
                return;
            }
            body.addProperty("enable_thinking", true);
            if (!on) {
                int budget = switch (level) {
                    case "low" -> 1_024;
                    case "high" -> 16_384;
                    case "xhigh", "max" -> 32_768;
                    default -> 4_096;
                };
                body.addProperty("thinking_budget", budget);
            }
            return;
        }
        if (id.contains("minimax")) {
            // MiniMax：M4/M4-Highspeed/M3.1-Flash 强制思考、reasoning_effort 五档
            // （low/medium/high/xhigh/max，默认 max）；M3 可开关，实测
            // thinking.type=adaptive/disabled 才真正生效（effort none 被接受
            // 但思考照旧）；M2.x 历史模型沿用通用 reasoning_effort。
            boolean forced = id.contains("m4") || id.contains("m3.1");
            boolean m3 = id.contains("m3") && !id.contains("m3.1");
            if (forced) {
                if (off) {
                    return; // 强制思考：不发字段（none 会 400）
                }
                body.addProperty("reasoning_effort", on ? "max" : minimaxEffortMapped(level));
                return;
            }
            if (m3) {
                JsonObject thinking = new JsonObject();
                thinking.addProperty("type", off ? "disabled" : "adaptive");
                body.add("thinking", thinking);
                return; // 不支持深度调节
            }
        }
        if (off) {
            body.addProperty("reasoning_effort", "none");
            return;
        }
        if (id.contains("deepseek")) {
            body.addProperty("reasoning_effort", switch (level) {
                case "minimal", "low" -> "low";
                case "medium", "high", "xhigh", "on" -> "high";
                case "max" -> "max";
                default -> level;
            });
            return;
        }
        if (on) {
            // 认不出方言的模型：「开」= 用模型自己的默认（不发字段）
            return;
        }
        body.addProperty("reasoning_effort", level);
    }

    /// 智谱 reasoning_effort 仅 GLM-5.2 及以上支持（docs.bigmodel.cn）。
    private static boolean zhipuEffortSupported(String modelId) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("glm-(\\d+)(?:\\.(\\d+))?").matcher(modelId);
        if (!m.find()) {
            return false;
        }
        int major = Integer.parseInt(m.group(1));
        int minor = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
        return major > 5 || (major == 5 && minor >= 2);
    }

    private static String effortMapped(String level) {
        return switch (level) {
            case "minimal", "low" -> "low";
            case "medium", "high", "xhigh" -> "high";
            case "max" -> "max";
            default -> level;
        };
    }

    /// MiniMax effort ladder (official matrix: low/medium/high/xhigh/max).
    private static String minimaxEffortMapped(String level) {
        return switch (level) {
            case "low", "medium", "high", "xhigh", "max" -> level;
            case "minimal" -> "low";
            default -> "medium";
        };
    }

    private static boolean bareKimiId(String id) {
        String bare = id.substring(id.lastIndexOf('/') + 1);
        return bare.matches("k[23](?:[-.][a-z0-9]+)*");
    }

    /**
     * Anthropic Messages 一轮对话（流式）。AgentLoop 仍用 OpenAI 的
     * `tool_calls` 形状做内部历史；发请求前转成 `tool_use` / `tool_result`，
     * 响应里的 `tool_use` 再转回 OpenAI 形状，循环本身不用改。
     */
    private LlmReply chatAnthropic(Resolved r, JsonArray messages, @Nullable JsonArray tools,
                                   Consumer<String> onText,
                                   @Nullable Consumer<String> onReasoning,
                                   @Nullable String modelOverride,
                                   @Nullable java.util.function.ObjIntConsumer<String> onToolPrepare,
                                   @Nullable String reasoningEffort)
            throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("model", modelOverride != null && !modelOverride.isBlank()
                ? modelOverride : r.model());
        // Anthropic 的 max_tokens 必填；与面板聊天同口径取 4096，兼容旧
        // Claude 模型的输出上限，也足够一轮工具调用 + 正文。
        body.addProperty("max_tokens", 4096);
        body.addProperty("stream", true);
        applyAnthropicReasoning(body, modelOverride != null && !modelOverride.isBlank()
                ? modelOverride : r.model(), reasoningEffort);
        String system = systemText(messages);
        if (!system.isBlank()) {
            body.addProperty("system", system);
        }
        body.add("messages", anthropicMessages(messages));
        if (tools != null && !tools.isEmpty()) {
            body.add("tools", anthropicTools(tools));
            // tool_choice 省略即 auto（Anthropic 要对象形状，不能给 OpenAI 的 "auto"）。
        }

        StringBuilder content = new StringBuilder();
        java.util.Map<Integer, ToolCallBuilder> pending = new java.util.TreeMap<>();
        String[] error = {null};
        anthropic.stream(join(r.baseUrl(), chatPathOf(r.chatPath())),
                r.apiKey(), r.authStyle(), body, data -> {
                    JsonObject event;
                    try {
                        event = JsonParser.parseString(data).getAsJsonObject();
                    } catch (Exception e) {
                        return; // ignore keep-alives / non-JSON
                    }
                    String type = stringOf(event, "type");
                    switch (type == null ? "" : type) {
                        case "content_block_start" -> {
                            JsonObject block = objectOf(event, "content_block");
                            if (block != null && "tool_use".equals(stringOf(block, "type"))) {
                                ToolCallBuilder builder = new ToolCallBuilder();
                                builder.id = stringOf(block, "id");
                                builder.name.append(stringOf(block, "name") == null
                                        ? "" : stringOf(block, "name"));
                                int index = intOf(event, "index", pending.size());
                                pending.put(index, builder);
                                // Anthropic 在 content_block_start 就给全名，直接预告。
                                if (onToolPrepare != null && builder.name.length() > 0) {
                                    onToolPrepare.accept(builder.name.toString(), index);
                                }
                            }
                        }
                        case "content_block_delta" -> {
                            JsonObject delta = objectOf(event, "delta");
                            if (delta == null) return;
                            String deltaType = stringOf(delta, "type");
                            if ("text_delta".equals(deltaType)) {
                                String text = stringOf(delta, "text");
                                if (text != null && !text.isEmpty()) {
                                    content.append(text);
                                    onText.accept(text);
                                }
                            } else if ("thinking_delta".equals(deltaType)) {
                                String thinking = stringOf(delta, "thinking");
                                if (onReasoning != null && thinking != null && !thinking.isEmpty()) {
                                    onReasoning.accept(thinking);
                                }
                            } else if ("input_json_delta".equals(deltaType)) {
                                ToolCallBuilder builder = pending.get(intOf(event, "index", 0));
                                String partial = stringOf(delta, "partial_json");
                                if (builder != null && partial != null && !partial.isEmpty()) {
                                    builder.args.append(partial);
                                }
                            }
                        }
                        case "error" -> {
                            JsonObject detail = objectOf(event, "error");
                            String message = detail == null ? null : stringOf(detail, "message");
                            error[0] = message == null || message.isBlank() ? data : message;
                        }
                        default -> {
                            // message_start / ping / content_block_stop / message_delta
                            // / message_stop 不需要在这里聚合。
                        }
                    }
                });
        if (error[0] != null) {
            throw new LlmException("provider_error", "Anthropic 接口错误：" + error[0]);
        }
        List<ToolCall> calls = new ArrayList<>();
        for (ToolCallBuilder builder : pending.values()) {
            if (builder.name.length() == 0) continue;
            calls.add(new ToolCall(
                    builder.id == null || builder.id.isBlank()
                            ? "toolu_" + UUID.randomUUID() : builder.id,
                    builder.name.toString(),
                    builder.args.length() == 0 ? "{}" : builder.args.toString()));
        }
        return new LlmReply(content.toString(), calls);
    }

    /// OpenAI `messages` → Anthropic `messages`（system 单独返回给调用方）。
    static JsonArray anthropicMessages(JsonArray messages) {
        JsonArray out = new JsonArray();
        for (var element : messages) {
            if (!element.isJsonObject()) continue;
            JsonObject message = element.getAsJsonObject();
            String role = stringOf(message, "role");
            JsonArray blocks = switch (role == null ? "" : role) {
                case "assistant" -> anthropicAssistantBlocks(message);
                case "tool" -> anthropicToolResultBlocks(message);
                case "user" -> anthropicUserBlocks(message);
                default -> new JsonArray();
            };
            if (blocks.isEmpty()) continue;
            String outRole = "tool".equals(role) ? "user" : role;
            JsonObject last = out.isEmpty() ? null : out.get(out.size() - 1).getAsJsonObject();
            if (last != null && outRole.equals(stringOf(last, "role"))) {
                // Anthropic 要求 user/assistant 交替；连续同角色合并成一条。
                JsonArray merged = last.getAsJsonArray("content");
                for (var block : blocks) merged.add(block);
            } else {
                JsonObject row = new JsonObject();
                row.addProperty("role", outRole);
                row.add("content", blocks);
                out.add(row);
            }
        }
        while (!out.isEmpty()
                && "assistant".equals(stringOf(out.get(0).getAsJsonObject(), "role"))) {
            out.remove(0);
        }
        pruneOrphanAnthropicBlocks(out);
        if (out.isEmpty()) {
            JsonObject row = new JsonObject();
            row.addProperty("role", "user");
            JsonArray blocks = new JsonArray();
            JsonObject text = new JsonObject();
            text.addProperty("type", "text");
            text.addProperty("text", " ");
            blocks.add(text);
            row.add("content", blocks);
            out.add(row);
        }
        return out;
    }

    /**
     * 最终配对兜底：严格网关（Kimi Code / MiniMax Anthropic 订阅端点）要求每个
     * tool_result 都能在同一条或紧邻前一条 assistant 的 tool_use 中找到 tool_use_id，
     * 且每个 tool_use 紧跟对应的 tool_result。历史截断（loadHistory 切在工具轮中间）、
     * 旧库脏数据或剥离开头 assistant 都可能留下孤儿 tool_result / 缺结果的 tool_use，
     * 这里统一清掉；user 消息里只剩非 tool_result 的块时保留 text 等普通块，整条约空了则移除。
     */
    private static void pruneOrphanAnthropicBlocks(JsonArray out) {
        java.util.Set<String> answeredIds = new java.util.HashSet<>();
        for (var el : out) {
            JsonObject row = el.getAsJsonObject();
            if (!"assistant".equals(stringOf(row, "role"))) continue;
            for (var b : row.getAsJsonArray("content")) {
                JsonObject block = b.getAsJsonObject();
                if ("tool_use".equals(stringOf(block, "type"))) {
                    String id = stringOf(block, "id");
                    if (id != null && !id.isBlank()) answeredIds.add(id);
                }
            }
        }
        for (int i = out.size() - 1; i >= 0; i--) {
            JsonObject row = out.get(i).getAsJsonObject();
            JsonArray content = row.getAsJsonArray("content");
            for (int j = content.size() - 1; j >= 0; j--) {
                JsonObject block = content.get(j).getAsJsonObject();
                if ("tool_result".equals(stringOf(block, "type"))) {
                    String id = stringOf(block, "tool_use_id");
                    if (id == null || id.isBlank() || !answeredIds.contains(id)) content.remove(j);
                }
            }
        }
        // 每个 tool_use 必须紧跟对应 tool_result（在同一下一条 user 消息里），否则移除该 tool_use。
        for (int i = 0; i < out.size(); i++) {
            JsonObject row = out.get(i).getAsJsonObject();
            if (!"assistant".equals(stringOf(row, "role"))) continue;
            JsonArray nextBlocks = (i + 1 < out.size()
                    && "user".equals(stringOf(out.get(i + 1).getAsJsonObject(), "role")))
                    ? out.get(i + 1).getAsJsonObject().getAsJsonArray("content") : new JsonArray();
            java.util.Set<String> nextIds = new java.util.HashSet<>();
            for (var b : nextBlocks) {
                JsonObject block = b.getAsJsonObject();
                if ("tool_result".equals(stringOf(block, "type"))) {
                    nextIds.add(stringOf(block, "tool_use_id"));
                }
            }
            JsonArray content = row.getAsJsonArray("content");
            for (int j = content.size() - 1; j >= 0; j--) {
                JsonObject block = content.get(j).getAsJsonObject();
                if ("tool_use".equals(stringOf(block, "type"))
                        && !nextIds.contains(stringOf(block, "id"))) {
                    content.remove(j);
                    // 对应的 tool_result 如果在更后面的 user 里已成孤儿，下一轮统一清。
                }
            }
        }
        // 循环两遍收敛「移除 tool_use 后新产生的孤儿 tool_result」，再剔除空行与开头 assistant。
        for (int pass = 0; pass < 3; pass++) {
            java.util.Set<String> useIds = new java.util.HashSet<>();
            for (var el : out) {
                JsonObject row = el.getAsJsonObject();
                if (!"assistant".equals(stringOf(row, "role"))) continue;
                for (var b : row.getAsJsonArray("content")) {
                    JsonObject block = b.getAsJsonObject();
                    if ("tool_use".equals(stringOf(block, "type"))) useIds.add(stringOf(block, "id"));
                }
            }
            for (int i = out.size() - 1; i >= 0; i--) {
                JsonObject row = out.get(i).getAsJsonObject();
                JsonArray content = row.getAsJsonArray("content");
                for (int j = content.size() - 1; j >= 0; j--) {
                    JsonObject block = content.get(j).getAsJsonObject();
                    if ("tool_result".equals(stringOf(block, "type"))
                            && !useIds.contains(stringOf(block, "tool_use_id"))) {
                        content.remove(j);
                    }
                }
                if (content.isEmpty()) out.remove(i);
            }
            while (!out.isEmpty()
                    && "assistant".equals(stringOf(out.get(0).getAsJsonObject(), "role"))) {
                out.remove(0);
            }
            // 去掉头部没有对应 tool_use 之后留下的空 user（若有）
            for (int i = out.size() - 1; i >= 0; i--) {
                JsonObject row = out.get(i).getAsJsonObject();
                if (row.getAsJsonArray("content").isEmpty()) out.remove(i);
            }
        }
        // 首条不能是 tool_result 块（虽然它一定有前面的 tool_use，而首条前不应有 tool_use）。
        if (!out.isEmpty()) {
            JsonObject first = out.get(0).getAsJsonObject();
            if ("user".equals(stringOf(first, "role"))) {
                JsonArray content = first.getAsJsonArray("content");
                for (int j = content.size() - 1; j >= 0; j--) {
                    if ("tool_result".equals(stringOf(content.get(j).getAsJsonObject(), "type"))) {
                        content.remove(j);
                    }
                }
                if (content.isEmpty()) out.remove(0);
            }
        }
        for (int i = 1; i < out.size(); i++) {
            JsonObject prev = out.get(i - 1).getAsJsonObject();
            JsonObject cur = out.get(i).getAsJsonObject();
            if (stringOf(prev, "role") != null && stringOf(prev, "role").equals(stringOf(cur, "role"))) {
                JsonArray merged = prev.getAsJsonArray("content");
                for (var b : cur.getAsJsonArray("content")) merged.add(b);
                out.remove(i);
                i--;
            }
        }
    }

    static String systemText(JsonArray messages) {
        StringBuilder system = new StringBuilder();
        for (var element : messages) {
            if (!element.isJsonObject()) continue;
            JsonObject message = element.getAsJsonObject();
            if (!"system".equals(stringOf(message, "role"))) continue;
            String text = textOf(message.get("content"));
            if (text == null || text.isBlank()) continue;
            if (system.length() > 0) system.append("\n\n");
            system.append(text);
        }
        return system.toString();
    }

    private static JsonArray anthropicAssistantBlocks(JsonObject message) {
        JsonArray blocks = new JsonArray();
        String text = textOf(message.get("content"));
        if (text != null && !text.isBlank()) {
            JsonObject block = new JsonObject();
            block.addProperty("type", "text");
            block.addProperty("text", text);
            blocks.add(block);
        }
        if (message.has("tool_calls") && message.get("tool_calls").isJsonArray()) {
            for (var element : message.getAsJsonArray("tool_calls")) {
                if (!element.isJsonObject()) continue;
                JsonObject call = element.getAsJsonObject();
                JsonObject function = call.has("function") && call.get("function").isJsonObject()
                        ? call.getAsJsonObject("function") : null;
                if (function == null) continue;
                String name = stringOf(function, "name");
                if (name == null || name.isBlank()) continue;
                JsonObject block = new JsonObject();
                block.addProperty("type", "tool_use");
                block.addProperty("id", stringOf(call, "id") == null
                        ? "toolu_" + UUID.randomUUID() : stringOf(call, "id"));
                block.addProperty("name", name);
                block.add("input", argumentsObject(stringOf(function, "arguments")));
                blocks.add(block);
            }
        }
        return blocks;
    }

    private static JsonArray anthropicToolResultBlocks(JsonObject message) {
        JsonArray blocks = new JsonArray();
        JsonObject block = new JsonObject();
        block.addProperty("type", "tool_result");
        String id = stringOf(message, "tool_call_id");
        block.addProperty("tool_use_id", id == null ? "" : id);
        String content = textOf(message.get("content"));
        block.addProperty("content", content == null ? "" : content);
        blocks.add(block);
        return blocks;
    }

    private static JsonArray anthropicUserBlocks(JsonObject message) {
        JsonArray blocks = new JsonArray();
        var content = message.get("content");
        if (content != null && content.isJsonPrimitive()) {
            String text = content.getAsString();
            blockText(blocks, text.isBlank() ? " " : text);
        } else if (content != null && content.isJsonArray()) {
            for (var element : content.getAsJsonArray()) {
                if (!element.isJsonObject()) continue;
                JsonObject part = element.getAsJsonObject();
                String type = stringOf(part, "type");
                if ("image_url".equals(type) || part.has("image_url")) {
                    String url = null;
                    var image = part.get("image_url");
                    if (image != null && image.isJsonObject()) {
                        url = stringOf(image.getAsJsonObject(), "url");
                    } else if (image != null && image.isJsonPrimitive()) {
                        url = image.getAsString();
                    }
                    if (url != null && !url.isBlank()) {
                        JsonObject block = imageBlock(url);
                        if (block != null) blocks.add(block);
                    }
                } else {
                    String text = stringOf(part, "text");
                    if (text != null) blockText(blocks, text);
                }
            }
        }
        if (blocks.isEmpty()) blockText(blocks, " ");
        return blocks;
    }

    private static void blockText(JsonArray blocks, String text) {
        JsonObject block = new JsonObject();
        block.addProperty("type", "text");
        block.addProperty("text", text);
        blocks.add(block);
    }

    private static @Nullable JsonObject imageBlock(String url) {
        JsonObject block = new JsonObject();
        block.addProperty("type", "image");
        JsonObject source = new JsonObject();
        if (url.startsWith("data:")) {
            int comma = url.indexOf(',');
            if (comma < 0) return null;
            String meta = url.substring(5, comma);
            String mime = meta.split(";")[0];
            if (mime.isBlank()) mime = "image/png";
            source.addProperty("type", "base64");
            source.addProperty("media_type", mime);
            source.addProperty("data", url.substring(comma + 1));
        } else {
            source.addProperty("type", "url");
            source.addProperty("url", url);
        }
        block.add("source", source);
        return block;
    }

    static JsonArray anthropicTools(JsonArray tools) {
        JsonArray out = new JsonArray();
        for (var element : tools) {
            if (!element.isJsonObject()) continue;
            JsonObject tool = element.getAsJsonObject();
            JsonObject function = tool.has("function") && tool.get("function").isJsonObject()
                    ? tool.getAsJsonObject("function") : tool;
            String name = stringOf(function, "name");
            if (name == null || name.isBlank()) continue;
            JsonObject converted = new JsonObject();
            converted.addProperty("name", name);
            String description = stringOf(function, "description");
            if (description != null) converted.addProperty("description", description);
            JsonObject schema = function.has("parameters") && function.get("parameters").isJsonObject()
                    ? function.getAsJsonObject("parameters") : new JsonObject();
            if (!schema.has("type")) schema.addProperty("type", "object");
            if (!schema.has("properties")) schema.add("properties", new JsonObject());
            converted.add("input_schema", schema);
            out.add(converted);
        }
        return out;
    }

    /// tool_use 的 input 必须是对象：模型偶尔给出非法 JSON，退回空对象而不是 400。
    private static JsonObject argumentsObject(@Nullable String arguments) {
        if (arguments != null && !arguments.isBlank()) {
            try {
                var parsed = JsonParser.parseString(arguments);
                if (parsed.isJsonObject()) return parsed.getAsJsonObject();
            } catch (RuntimeException ignored) {
                // fall through
            }
        }
        return new JsonObject();
    }

    private static @Nullable String textOf(com.google.gson.JsonElement content) {
        if (content == null) return null;
        if (content.isJsonPrimitive()) return content.getAsString();
        if (!content.isJsonArray()) return null;
        StringBuilder text = new StringBuilder();
        for (var element : content.getAsJsonArray()) {
            if (!element.isJsonObject()) continue;
            JsonObject part = element.getAsJsonObject();
            String type = stringOf(part, "type");
            if (type != null && !"text".equals(type) && !part.has("text")) continue;
            String value = stringOf(part, "text");
            if (value != null) text.append(value);
        }
        return text.toString();
    }

    private static @Nullable JsonObject objectOf(JsonObject object, String key) {
        var value = object.get(key);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }

    private static @Nullable String stringOf(JsonObject object, String key) {
        var value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    }

    private static int intOf(JsonObject object, String key, int fallback) {
        var value = object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()
                ? value.getAsInt() : fallback;
    }

    /** 本次请求实际使用的模型 id（override 或服务默认）；解析不到返回 null。 */
    public @Nullable String effectiveModel(@Nullable String profileId,
                                           @Nullable String modelOverride) throws Exception {
        if (modelOverride != null && !modelOverride.isBlank()) return modelOverride;
        Resolved r = resolve(profileId);
        return r == null ? null : r.model();
    }

    private static final class ToolCallBuilder {
        String id;
        StringBuilder name = new StringBuilder();
        StringBuilder args = new StringBuilder();
    }
}
