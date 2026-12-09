package org.hdsl.studio.llm;

import com.google.gson.JsonObject;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jetbrains.annotations.Nullable;

/**
 * 面板交接下来的模型能力表（内存态）。
 *
 * <p>Studio 不再访问 models.dev：模型清单与能力徽标由面板在启动交接
 * （stdin）或 `/internal/studio/accounts` 里一起给出，这里只做索引。
 * 能力查不到时，如果提供了探针，会先用面板聊天同一张「发图读数字」图片实测
 * 一次并缓存；没有探针或实测失败才返回保守值（布尔全 false），不编造能力。
 *
 * <p>索引按服务 id（`panel:<account>`）与模型 id 各建一份：会话里保存的
 * 服务 id 可能与当前账户 id 不完全一致，按模型 id 的兜底仍能命中同一份
 * 面板数据。
 */
public final class PanelCatalog {

    /// 能力未知时向面板发起一次真实识图测试；返回模型是否真的读出了图上的数字。
    @FunctionalInterface
    public interface VisionProbe {
        boolean supports(String accountId, String model) throws Exception;
    }

    private final Map<String, Map<String, JsonObject>> byService = new HashMap<>();
    private final Map<String, JsonObject> byModel = new HashMap<>();
    private final @Nullable VisionProbe visionProbe;
    private final Map<String, Boolean> probed = new ConcurrentHashMap<>();
    private final Object probeLock = new Object();

    public PanelCatalog(List<PanelAccounts.Account> accounts) {
        this(accounts, null);
    }

    public PanelCatalog(List<PanelAccounts.Account> accounts, @Nullable VisionProbe visionProbe) {
        this.visionProbe = visionProbe;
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

    /// 语言模型是否真的支持图片输入。
    ///
    /// <p>面板给出 `vision=true` 时直接采用；面板明确给出 false（source 不是
    /// `unknown`）时也直接采用。只有 `source=unknown` 才发起一次识图实测：
    /// 不能在「不知道」时默认 false，也不能把能力未知的模型直接带进看图提示。
    public boolean supportsImageInput(String serviceId, @Nullable String modelId) {
        if (modelId == null || modelId.isBlank()) return false;
        JsonObject caps = capabilities(serviceId, modelId);
        if (caps.has("vision") && caps.get("vision").getAsBoolean()) return true;
        String source = caps.has("source") && caps.get("source").isJsonPrimitive()
                ? caps.get("source").getAsString() : "unknown";
        if (!"unknown".equals(source)) return false;

        String key = (serviceId == null ? "" : serviceId) + "\n" + modelId;
        Boolean cached = probed.get(key);
        if (cached != null) return cached;
        VisionProbe probe = visionProbe;
        if (probe == null) return false;
        synchronized (probeLock) {
            cached = probed.get(key);
            if (cached != null) return cached;
            boolean supported;
            try {
                supported = probe.supports(serviceId, modelId);
            } catch (Exception e) {
                // 网络/余额/端点错误都按「这次没确定」处理；不把失败当成
                // 模型没有视觉能力，但也不反复重试同一个模型。
                org.hdsl.studio.server.Log.warn("[studio] vision probe failed for "
                        + serviceId + "/" + modelId + ": " + e.getMessage());
                supported = false;
            }
            probed.put(key, supported);
            return supported;
        }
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
