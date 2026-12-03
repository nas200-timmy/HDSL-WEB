package org.hdsl.studio.llm;

import com.google.gson.JsonObject;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jetbrains.annotations.Nullable;

/**
 * 面板交接下来的模型能力表（只读、内存态）。
 *
 * <p>Studio 不再访问 models.dev：模型清单与能力徽标由面板在启动交接
 * （stdin）或 `/internal/studio/accounts` 里一起给出，这里只做索引。
 * 查不到就返回保守值（布尔全 false），不阻塞选择器、不编造能力。
 *
 * <p>索引按服务 id（`panel:<account>`）与模型 id 各建一份：会话里保存的
 * 服务 id 可能与当前账户 id 不完全一致，按模型 id 的兜底仍能命中同一份
 * 面板数据。
 */
public final class PanelCatalog {

    private final Map<String, Map<String, JsonObject>> byService = new HashMap<>();
    private final Map<String, JsonObject> byModel = new HashMap<>();

    public PanelCatalog(List<PanelAccounts.Account> accounts) {
        for (PanelAccounts.Account account : accounts) {
            Map<String, JsonObject> models = new HashMap<>();
            for (PanelAccounts.ModelInfo model : account.models()) {
                models.put(model.id(), model.capabilities());
                byModel.putIfAbsent(model.id(), model.capabilities());
            }
            byService.put(account.id(), models);
        }
    }

    public static PanelCatalog empty() {
        return new PanelCatalog(List.of());
    }

    /// 从面板交接 JSON 构建（测试与旧面板兜底都走同一条解析）。
    public static PanelCatalog fromHandoff(String json) {
        try {
            return new PanelCatalog(PanelAccounts.parseAccounts(json));
        } catch (Exception ignored) {
            return empty();
        }
    }

    /// 一个服务在面板选择器里会列出的模型；未知服务返回空。
    public List<PanelAccounts.ModelInfo> models(String serviceId) {
        Map<String, JsonObject> models = byService.get(serviceId);
        if (models == null) {
            return List.of();
        }
        return models.entrySet().stream()
                .map(entry -> new PanelAccounts.ModelInfo(entry.getKey(), entry.getValue()))
                .toList();
    }

    /// 服务内查表；服务 id 不匹配时按模型 id 全表兜底（与面板模型目录的
    /// 兜底思路一致），再查不到返回保守值。
    public JsonObject capabilities(String serviceId, @Nullable String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return unknown();
        }
        Map<String, JsonObject> models = byService.get(serviceId);
        if (models != null) {
            JsonObject caps = models.get(modelId);
            if (caps != null) {
                return caps;
            }
        }
        JsonObject fallback = byModel.get(modelId);
        return fallback == null ? unknown() : fallback;
    }

    /// 给 `/api/llm/models/caps` 的批量形状：只返回查得到的模型，不编造。
    public JsonObject modelFlags(String serviceId, List<String> modelIds) {
        JsonObject out = new JsonObject();
        for (String id : modelIds) {
            Map<String, JsonObject> models = byService.get(serviceId);
            JsonObject caps = models == null ? null : models.get(id);
            if (caps == null) {
                caps = byModel.get(id);
            }
            if (caps != null) {
                out.add(id, caps);
            }
        }
        return out;
    }

    /// 语言模型是否声明支持图片输入；查不到保守 false。
    public boolean supportsImageInput(String serviceId, @Nullable String modelId) {
        return capabilities(serviceId, modelId).has("vision")
                && capabilities(serviceId, modelId).get("vision").getAsBoolean();
    }

    /// 能力查不到时的保守值（与面板聊天同口径）。
    public static JsonObject unknown() {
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
}
