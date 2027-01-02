/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.jackhuang.hmcl.web.minimax;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jackhuang.hmcl.dsh.AccountModels;
import org.jackhuang.hmcl.dsh.DshAccount;
import org.jackhuang.hmcl.dsh.DshVendor;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jackhuang.hmcl.web.brand.BrandAccounts;
import org.jackhuang.hmcl.web.chat.ChatCapabilities;
import org.jackhuang.hmcl.web.chat.ChatEndpoints;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Bridges the panel's own model account store (`DshAccount`, also used by `/api/accounts`
/// and `/api/chat/accounts`) into a MiniMax instance's custom BYOK providers.
///
/// The panel account's API key is read inside the panel JVM and sent straight to the
/// instance's local app-server child over its stdio tunnel. It is never serialised into
/// any JSON response to a browser (`listPanelAccounts` only emits `maskedKey`).
@NotNullByDefault
public final class MiniMaxPanelAccounts {

    private static final String MAP_FILE = "minimax-panel-providers.json";
    private static final int MAX_MODELS_PER_ACCOUNT = 100;

    private MiniMaxPanelAccounts() {
    }

    public static JsonArray listPanelAccounts() {
        JsonArray out = new JsonArray();
        for (DshAccount account : allPanelAccounts()) {
            if (!usable(account)) continue;
            JsonObject row = new JsonObject();
            row.addProperty("key", account.key());
            String label = nonBlank(account.label()) ? account.label().trim() : account.displayName();
            row.addProperty("label", label);
            row.addProperty("vendor", account.vendorId());
            row.addProperty("protocol", toMiniMaxApiFormat(account));
            row.addProperty("baseUrl", account.endpoint());
            row.addProperty("maskedKey", account.maskedKey());
            List<String> models = modelsFor(account, null);
            JsonArray arr = new JsonArray();
            for (String m : models) arr.add(m);
            row.add("models", arr);
            String defaultModel = nonBlank(account.modelOrDefault())
                    ? account.modelOrDefault()
                    : (models.isEmpty() ? "" : models.get(0));
            row.addProperty("defaultModel", defaultModel);
            out.add(row);
        }
        return out;
    }

    static String toMiniMaxApiFormat(DshAccount account) {
        DshVendor vendor = account.vendor();
        String api = vendor != null && vendor.api() != null ? vendor.api() : "";
        String lower = api.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("anthropic")) return "anthropic-messages";
        if (lower.contains("responses")) return "openai-responses";
        if (lower.contains("gemini") || lower.contains("google")) return "google-generative-ai";
        return "openai-completions";
    }

    static List<String> modelsFor(DshAccount account, @Nullable String extraModel) {
        List<String> base = new ArrayList<>();
        String def = account.modelOrDefault();
        if (nonBlank(extraModel) && !base.contains(extraModel.trim())) base.add(extraModel.trim());
        if (nonBlank(def) && !base.contains(def.trim())) base.add(def.trim());
        for (String m : AccountModels.list(account.key())) {
            if (m != null && !m.isBlank() && !base.contains(m.trim())) {
                base.add(m.trim());
                if (base.size() >= MAX_MODELS_PER_ACCOUNT) break;
            }
        }
        return base;
    }

    /**
     * Upserts one or all panel accounts into MiniMax custom providers and persists a
     * `accountKey -> provider_id` mapping file in the instance root directory.
     * Returns summary JSON including `providerId` and `modelId` when a single account
     * was requested (so the caller can immediately `models/select` it).
     */
    public static JsonObject syncAccounts(MiniMaxServerProcess server, @Nullable String accountKey,
                                          @Nullable String preferredModel, Path stateDir)
            throws IOException {
        List<DshAccount> targets = new ArrayList<>();
        if (nonBlank(accountKey)) {
            DshAccount found = BrandAccounts.find(accountKey.trim());
            if (found == null || !usable(found)) {
                throw new IOException("面板账户不存在、未配置密钥或端点不可用：" + accountKey);
            }
            targets.add(found);
        } else {
            for (DshAccount a : allPanelAccounts()) {
                if (usable(a)) targets.add(a);
            }
        }

        Map<String, String> mapping = readMapping(stateDir);
        Map<String, JsonObject> existing = listExistingUserProviders(server);
        int okCount = 0;
        int failCount = 0;
        List<String> errors = new ArrayList<>();
        String firstProviderId = null;
        String firstModelId = null;

        for (DshAccount account : targets) {
            String label = nonBlank(account.label()) ? account.label().trim() : account.displayName();
            String baseUrl = account.endpoint().trim();
            String apiFormat = toMiniMaxApiFormat(account);
            List<String> models = modelsFor(account, nonBlank(accountKey) ? preferredModel : null);
            if (models.isEmpty()) {
                failCount++;
                errors.add(label + "：账户下没有可用模型列表");
                continue;
            }
            JsonArray modelInputs = new JsonArray();
            for (String m : models) {
                modelInputs.add(modelInputFor(account, m));
            }

            String providerId = mapping.get(account.key());
            if (providerId == null || !existing.containsKey(providerId)) {
                providerId = null;
                for (Map.Entry<String, JsonObject> e : existing.entrySet()) {
                    if (label.equals(strOrEmpty(e.getValue().get("name")))) {
                        providerId = e.getKey();
                        break;
                    }
                }
            }

            try {
                String chosenModel = nonBlank(preferredModel) && models.contains(preferredModel.trim())
                        ? preferredModel.trim() : models.get(0);
                if (providerId != null) {
                    JsonObject body = providerBody(label, baseUrl, apiFormat, apiKeySafe(account), modelInputs, true);
                    HttpResult up = httpJson(server, "POST",
                            "/minimax-desktop/api/v1/model-providers/user/"
                                    + java.net.URLEncoder.encode(providerId, StandardCharsets.UTF_8)
                                    + "/update", body);
                    if (up.status < 200 || up.status >= 300) {
                        // Provider may have been removed meanwhile — recreate once.
                        providerId = createProvider(server, label, baseUrl, apiFormat, apiKeySafe(account), modelInputs, existing);
                    }
                } else {
                    providerId = createProvider(server, label, baseUrl, apiFormat, apiKeySafe(account), modelInputs, existing);
                }
                mapping.put(account.key(), providerId);
                okCount++;
                if (firstProviderId == null) {
                    firstProviderId = providerId;
                    firstModelId = chosenModel;
                }
            } catch (Exception e) {
                failCount++;
                String msg = e.getMessage() == null ? String.valueOf(e) : e.getMessage();
                // Never leak the API key even if upstream echoes part of request details.
                String key = apiKeySafe(account);
                if (!key.isEmpty()) msg = msg.replace(key, "<redacted>");
                if (msg.length() > 200) msg = msg.substring(0, 200);
                errors.add(label + "：" + msg);
                LOG.warning("Failed to sync panel account " + account.key() + " into MiniMax: " + msg);
            }
        }

        writeMapping(stateDir, mapping);
        JsonObject out = new JsonObject();
        out.addProperty("ok", failCount == 0);
        out.addProperty("synced", okCount);
        out.addProperty("failed", failCount);
        if (firstProviderId != null) {
            out.addProperty("providerId", firstProviderId);
            out.addProperty("modelId", firstModelId);
        }
        JsonArray errArr = new JsonArray();
        for (String e : errors) errArr.add(e);
        out.add("errors", errArr);
        return out;
    }

    private static String createProvider(MiniMaxServerProcess server, String label, String baseUrl,
                                         String apiFormat, String apiKey, JsonArray models,
                                         Map<String, JsonObject> existing) throws IOException {
        HttpResult res = httpJson(server, "POST", "/minimax-desktop/api/v1/model-providers/user/create",
                providerBody(label, baseUrl, apiFormat, apiKey, models, false));
        if (res.status < 200 || res.status >= 300) {
            throw new IOException("MiniMax 保存供应商失败（HTTP " + res.status + "）：" + res.errorMessage());
        }
        String fromBody = strOrEmpty(res.bodyObject().get("provider_id"));
        if (fromBody.isEmpty() && res.bodyObject().get("provider") instanceof JsonObject p) {
            fromBody = strOrEmpty(p.get("provider_id"));
        }
        if (!fromBody.isEmpty()) {
            existing.put(fromBody, res.bodyObject());
            return fromBody;
        }
        // Re-read provider list to find the id MiniMax assigned for this name.
        Map<String, JsonObject> refreshed = listExistingUserProviders(server);
        existing.clear();
        existing.putAll(refreshed);
        String found = null;
        for (Map.Entry<String, JsonObject> e : refreshed.entrySet()) {
            JsonObject p = e.getValue();
            if (label.equals(strOrEmpty(p.get("name"))) && baseUrl.equals(strOrEmpty(p.get("base_url")))) {
                found = e.getKey();
            }
        }
        if (found == null) {
            // Last resort: single provider sharing the base url.
            for (Map.Entry<String, JsonObject> e : refreshed.entrySet()) {
                if (baseUrl.equals(strOrEmpty(e.getValue().get("base_url")))) found = e.getKey();
            }
        }
        if (found == null) {
            throw new IOException("MiniMax 创建供应商后未能解析其 provider_id");
        }
        return found;
    }

    /**
     * UserModelInput 条目：除了 id 与名称，还要按面板内置表声明思考能力。
     * mcode 对自定义供应商模型只给 {@code model_id} 时会按开关模型兜底（switchable），
     * 导致支持 low/medium/high 的模型在工作台里只剩开/关。
     */
    static JsonObject modelInputFor(DshAccount account, String modelId) {
        JsonObject mi = new JsonObject();
        mi.addProperty("model_id", modelId);
        mi.addProperty("display_name", modelId);
        try {
            String protocol = ChatEndpoints.defaultProtocol(account);
            ChatCapabilities.Capabilities caps = ChatCapabilities.resolve(null, account.key(), modelId, protocol);
            ChatCapabilities.ReasoningMode mode = ChatCapabilities.reasoningMode(caps, protocol, account.endpoint(), modelId);
            applyThinkingMode(mi, mode);
            applyVisionCapability(mi, caps.vision());
        } catch (Exception e) {
            // 内置表读取失败不阻断账号同步：退回运行时的默认自定义模型配置。
            LOG.warning("Could not resolve reasoning mode for " + modelId + ": " + e.getMessage());
        }
        return mi;
    }

    /**
     * mcode 判断能否把图片内联给模型只看配置里 {@code modalities.input} 是否含 {@code "image"}；
     * 缺省 modalities 时按纯文本处理（support_image=false），工具结果里的图片会被直接丢弃。
     * 内置表判定支持视觉时显式写 modalities 与 attachment（与 mcode 自身的模型导入约定一致）。
     */
    static void applyVisionCapability(JsonObject mi, boolean vision) {
        if (!vision) return;
        mi.addProperty("attachment", true);
        JsonObject modalities = new JsonObject();
        JsonArray input = new JsonArray();
        input.add("text");
        input.add("image");
        modalities.add("input", input);
        JsonArray output = new JsonArray();
        output.add("text");
        modalities.add("output", output);
        mi.add("modalities", modalities);
    }

    /**
     * 把面板内置表的思考模式映射成 mcode UserModelInput 字段（wire：snake_case）：
     * - effort/budget：effort_options 只放纯档位（不含 off/none，避免干扰运行时默认档推导）；
     *   canDisable 时配 mode=switchable（既允许关闭、又因 effortOptions 非空显示档位滑杆），否则 forced_on。
     * - toggle：只配开关 mode，不给档位。
     * - forced：forced_on；none：reasoning=false（前端据此隐藏假开关）。
     */
    static void applyThinkingMode(JsonObject mi, @Nullable ChatCapabilities.ReasoningMode mode) {
        if (mode == null || mode.kind() == null) return;
        switch (mode.kind()) {
            case "effort", "budget" -> {
                List<String> efforts = mcodeEfforts(mode);
                if (efforts.isEmpty()) {
                    applyToggleMode(mi, mode.canDisable());
                    return;
                }
                mi.addProperty("reasoning", true);
                JsonArray arr = new JsonArray();
                for (String e : efforts) arr.add(e);
                mi.add("effort_options", arr);
                JsonObject tc = new JsonObject();
                tc.addProperty("mode", mode.canDisable() ? "switchable" : "forced_on");
                tc.addProperty("default_value", "true");
                mi.add("thinking_config", tc);
            }
            case "toggle" -> applyToggleMode(mi, mode.canDisable());
            case "forced" -> {
                mi.addProperty("reasoning", true);
                JsonObject tc = new JsonObject();
                tc.addProperty("mode", "forced_on");
                tc.addProperty("default_value", "true");
                mi.add("thinking_config", tc);
            }
            default -> mi.addProperty("reasoning", false);
        }
    }

    private static void applyToggleMode(JsonObject mi, boolean canDisable) {
        mi.addProperty("reasoning", true);
        JsonObject tc = new JsonObject();
        tc.addProperty("mode", canDisable ? "switchable" : "forced_on");
        tc.addProperty("default_value", "true");
        mi.add("thinking_config", tc);
    }

    /** mcode 的 effort 刻度集合为 minimal/low/medium/high/xhigh/max；预算型按面板 ThinkingPicker 的档位映射。 */
    static List<String> mcodeEfforts(ChatCapabilities.ReasoningMode mode) {
        List<String> out = new ArrayList<>();
        if ("budget".equals(mode.kind()) && mode.efforts().isEmpty()) {
            for (String e : List.of("low", "medium", "high")) out.add(e);
            if (mode.maxBudget() == 0 || mode.maxBudget() >= 32768) out.add("xhigh");
            return out;
        }
        for (String raw : mode.efforts()) {
            if (raw == null) continue;
            String v = raw.trim().toLowerCase(java.util.Locale.ROOT);
            if ((v.equals("minimal") || v.equals("low") || v.equals("medium") || v.equals("high")
                    || v.equals("xhigh") || v.equals("max")) && !out.contains(v)) {
                out.add(v);
            }
        }
        return out;
    }

    private static JsonObject providerBody(String name, String baseUrl, String apiFormat,
                                           String apiKey, JsonArray models, boolean update) {
        JsonObject body = new JsonObject();
        body.addProperty("name", name);
        body.addProperty("base_url", baseUrl);
        if (apiKey != null && !apiKey.isBlank()) body.addProperty("api_key", apiKey);
        body.addProperty("api_format", apiFormat);
        body.add("models", models);
        body.addProperty("save_and_use", false);
        if (update) body.addProperty("enabled", true);
        return body;
    }

    private static Map<String, JsonObject> listExistingUserProviders(MiniMaxServerProcess server) throws IOException {
        Map<String, JsonObject> out = new LinkedHashMap<>();
        HttpResult res = httpJson(server, "GET", "/minimax-desktop/api/v1/model-providers/user/list", null);
        if (res.status < 200 || res.status >= 300) return out;
        JsonArray providers = res.bodyObject().get("providers") instanceof JsonArray a ? a : new JsonArray();
        for (JsonElement el : providers) {
            if (el.isJsonObject()) {
                JsonObject p = el.getAsJsonObject();
                String id = strOrEmpty(p.get("provider_id"));
                if (!id.isEmpty()) out.put(id, p);
            }
        }
        return out;
    }

    private record HttpResult(int status, String raw) {
        JsonObject bodyObject() {
            try {
                JsonElement el = JsonParser.parseString(raw.isBlank() ? "{}" : raw);
                return el.isJsonObject() ? el.getAsJsonObject() : new JsonObject();
            } catch (RuntimeException e) {
                return new JsonObject();
            }
        }

        String errorMessage() {
            JsonObject o = bodyObject();
            String m = strOrEmpty(o.get("message"));
            if (m.isEmpty()) m = strOrEmpty(o.get("error"));
            if (m.isEmpty()) m = raw.length() > 180 ? raw.substring(0, 180) : raw;
            return m;
        }
    }

    private static HttpResult httpJson(MiniMaxServerProcess server, String method, String path,
                                       @Nullable JsonObject body) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        byte[] payload = null;
        if (body != null) {
            headers.put("Content-Type", "application/json");
            payload = body.toString().getBytes(StandardCharsets.UTF_8);
        }
        MiniMaxServerProcess.HttpExchange ex = server.openRequest(method, path, headers, payload);
        try (ex) {
            MiniMaxServerProcess.HttpHead head = ex.awaitHead(30_000);
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk;
            while ((chunk = ex.nextChunk(45_000)) != null) {
                buf.write(chunk, 0, chunk.length);
                if (buf.size() > 16 * 1024 * 1024) throw new IOException("MiniMax 响应过大");
            }
            return new HttpResult(head.status(), buf.toString(StandardCharsets.UTF_8));
        }
    }

    private static List<DshAccount> allPanelAccounts() {
        try {
            List<DshAccount> list = SettingsManager.settings().getAccounts();
            return list == null ? List.of() : list;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static boolean usable(DshAccount a) {
        return a != null
                && a.kind() != DshAccount.AccountKind.OFFLINE
                && nonBlank(a.apiKey())
                && nonBlank(a.endpoint());
    }

    private static String apiKeySafe(DshAccount a) {
        return a.apiKey() == null ? "" : a.apiKey().trim();
    }

    private static boolean nonBlank(@Nullable String s) {
        return s != null && !s.isBlank();
    }

    private static String strOrEmpty(@Nullable JsonElement el) {
        return el != null && el.isJsonPrimitive() ? el.getAsString() : "";
    }

    private static Map<String, String> readMapping(Path dir) {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            Path f = dir.resolve(MAP_FILE);
            if (Files.isRegularFile(f)) {
                JsonObject obj = JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)).getAsJsonObject();
                for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
                    if (e.getValue().isJsonPrimitive()) out.put(e.getKey(), e.getValue().getAsString());
                }
            }
        } catch (Exception ignored) {
            // Corrupt or missing mapping falls back to discovery.
        }
        return out;
    }

    private static void writeMapping(Path dir, Map<String, String> mapping) {
        try {
            Files.createDirectories(dir);
            JsonObject obj = new JsonObject();
            for (Map.Entry<String, String> e : mapping.entrySet()) obj.addProperty(e.getKey(), e.getValue());
            Path target = dir.resolve(MAP_FILE);
            Path tmp = dir.resolve(MAP_FILE + ".tmp");
            Files.writeString(tmp, obj.toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.warning("Could not save MiniMax panel provider mapping: " + e.getMessage());
        }
    }
}
