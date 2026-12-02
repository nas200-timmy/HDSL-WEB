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
 * OpenAI-compatible LLM access (docs/studio.md §4.2). Keys live in
 * provider_key, sealed by KeyVault; APIs echo back only the tail. Streaming is
 * plain SSE parsing — no SDK.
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

    /** The real transport: java.net.http against an OpenAI-compatible endpoint. */
    public static final Transport HTTP = (baseUrl, apiKey, body, sink) -> {
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl.replaceAll("/+$", "")
                        + "/chat/completions"))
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
    public record Inherited(String id, String label, String baseUrl, String model, String apiKey,
                            List<PanelAccounts.ModelInfo> models) {}

    private final Db db;
    private final KeyVault vault;
    private final Transport transport;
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
        this.db = db;
        this.vault = vault;
        this.transport = transport;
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
        try (PreparedStatement ps = db.conn().prepareStatement(
                "INSERT INTO provider_key(id, provider, label, key_enc, key_tail, base_url,"
                        + " priority, status, created_at) VALUES(?,?,?,?,?,?,0,'ok',?)"
                        + " ON CONFLICT(id) DO UPDATE SET key_enc=excluded.key_enc,"
                        + " key_tail=excluded.key_tail, base_url=excluded.base_url")) {
            ps.setString(1, "llm:" + profileId);
            ps.setString(2, profileId);
            ps.setString(3, model != null && !model.isBlank() ? model : profile.defaultModel());
            ps.setString(4, vault.seal(apiKey));
            ps.setString(5, KeyVault.tail(apiKey));
            ps.setString(6, baseUrl != null && !baseUrl.isBlank() ? baseUrl : profile.defaultBaseUrl());
            ps.setLong(7, System.currentTimeMillis());
            ps.executeUpdate();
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
                    "openai-completions", "/models", "/chat/completions",
                    true, account.model(), KeyVault.tail(account.apiKey()), true,
                    account.models()));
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
            try (PreparedStatement ps = db.conn().prepareStatement(
                    "INSERT INTO llm_service(id, label, base_url, protocol, models_path, chat_path,"
                            + " key_enc, key_tail, default_model, created_at)"
                            + " VALUES(?,?,?,'openai-completions',?,?,?,?,?,?)"
                            + " ON CONFLICT(id) DO UPDATE SET label=excluded.label,"
                            + " base_url=excluded.base_url, models_path=excluded.models_path,"
                            + " chat_path=excluded.chat_path, key_enc=excluded.key_enc,"
                            + " key_tail=excluded.key_tail, default_model=excluded.default_model")) {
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
        java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                .header("Authorization", "Bearer " + r.apiKey())
                .GET().build();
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
                            String chatPath, String modelsPath) {}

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
            return new Resolved(panelAccount.apiKey(), panelAccount.baseUrl(), panelAccount.model(),
                    "/chat/completions", "/models");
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
                                rs.getString(3), rs.getString(4), rs.getString(5));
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
                        "/chat/completions", "/models");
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
        Resolved r = resolve(profileId);
        if (r == null) {
            throw new LlmException("unauthorized", "还没有配置语言模型 key（设置页添加）");
        }
        if (r.baseUrl() == null || r.baseUrl().isBlank()) {
            throw new LlmException("invalid_params", "该语言模型账户缺少 API 地址");
        }
        JsonObject body = new JsonObject();
        body.addProperty("model", modelOverride != null && !modelOverride.isBlank()
                ? modelOverride : r.model());
        if (reasoningEffort != null && !reasoningEffort.isBlank()) {
            body.addProperty("reasoning_effort", reasoningEffort);
        }
        body.add("messages", messages);
        body.addProperty("stream", true);
        if (tools != null && !tools.isEmpty()) {
            body.add("tools", tools);
            body.addProperty("tool_choice", "auto");
        }

        StringBuilder content = new StringBuilder();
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
                String text = delta.get("content").getAsString();
                content.append(text);
                onText.accept(text);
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
                        if (fn.has("name")) b.name.append(fn.get("name").getAsString());
                        if (fn.has("arguments")) b.args.append(fn.get("arguments").getAsString());
                    }
                }
            }
        });

        List<ToolCall> calls = new ArrayList<>();
        for (ToolCallBuilder b : toolBuilders) {
            if (b.name.length() > 0) {
                calls.add(new ToolCall(
                        b.id != null ? b.id : "call_" + UUID.randomUUID(),
                        b.name.toString(), b.args.toString()));
            }
        }
        return new LlmReply(content.toString(), calls);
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
