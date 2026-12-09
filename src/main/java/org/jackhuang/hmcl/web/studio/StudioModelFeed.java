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
package org.jackhuang.hmcl.web.studio;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jackhuang.hmcl.dsh.DshAccount;
import org.jackhuang.hmcl.dsh.DshVendor;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jackhuang.hmcl.web.chat.ChatEndpoints;
import org.jackhuang.hmcl.web.chat.ChatService;
import org.jackhuang.hmcl.web.chat.ChatStore;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/// 面板 → Studio 的账户/模型/能力交接。
///
/// <p>Studio 启动后不再访问 models.dev，也不逐个账户拉 `/models`：模型清单与
/// 能力徽标必须与面板聊天页看到的一致，由面板在启动交接（stdin）与内部
/// `/internal/studio/accounts` 里一并给出。这里就是那份数据的唯一出处。
///
/// <p>聊天库（[ChatStore]）是可选的：交接发生在 Studio 启动时，面板的聊天模块
/// 可能因为 native SQLite 加载失败而缺席。没有库时只按账户的默认模型与内置规则
/// 给保守能力，绝不去外网补齐。
@NotNullByDefault
public final class StudioModelFeed {

    private static volatile @Nullable ChatStore chatStore;

    private StudioModelFeed() {
    }

    /// 面板启动时绑定聊天库；聊天不可用时传 null（交接仍能给出默认模型）。
    public static void bind(@Nullable ChatStore store) {
        chatStore = store;
    }

    /// 一个账户在面板聊天页实际使用的协议与端点。面板已有协议信息时必须原样
    /// 交接：Studio 只实现 `openai-completions` 与 `anthropic-messages` 两种，
    /// 不能再拿 OpenAI 的 `/chat/completions` 去猜 Anthropic 账户的地址。
    record Endpoint(String protocol, @Nullable String base, String authStyle,
                    String modelsPath, String chatPath) {
    }

    /// 一个账户的交接形状：账户字段 + 协议/端点 + `models: [{id, capabilities}]`。
    ///
    /// @param account    面板账户
    /// @param includeKey 是否带完整 key（只给 Studio 进程的内部交接用）
    public static JsonObject accountJson(DshAccount account, boolean includeKey) {
        return accountJson(account, includeKey, SettingsManager.settings().getCustomVendors());
    }

    /// 可测试的入口：自定义供应商（`Account → 自定义供应商` 里加的）不在
    /// [DshVendor#byId] 的查找范围里，但它们的 `api` 就是账户协议的唯一出处。
    static JsonObject accountJson(DshAccount account, boolean includeKey,
                                  List<DshVendor> customVendors) {
        Endpoint endpoint = endpoint(account, customVendors);
        JsonObject item = new JsonObject();
        // 和 ChatStore / ChatEndpoints 用同一个账户名：标签可能带空格，
        // 手工拼 `vendor|label` 会让识图探针找不到账户。
        item.addProperty("id", account.key());
        item.addProperty("vendor", account.vendorId());
        item.addProperty("label", account.label());
        item.addProperty("baseUrl", endpoint.base());
        item.addProperty("endpoint", account.endpoint());
        item.addProperty("protocol", endpoint.protocol());
        item.addProperty("authStyle", endpoint.authStyle());
        item.addProperty("modelsPath", endpoint.modelsPath());
        item.addProperty("chatPath", endpoint.chatPath());
        item.addProperty("model", account.model());
        if (includeKey) {
            item.addProperty("apiKey", account.apiKey());
        }
        item.add("models", models(account, endpoint));
        return item;
    }

    /// 一个账户在面板聊天页会列出的模型：账户已保存的模型清单，为空时退回
    /// 账户默认模型。每条都带面板的能力解析结果（vision/reasoning/tools/上下文）。
    public static JsonArray models(DshAccount account) {
        return models(account, endpoint(account, SettingsManager.settings().getCustomVendors()));
    }

    private static JsonArray models(DshAccount account, Endpoint endpoint) {
        ChatStore store = chatStore;
        String protocol = endpoint.protocol();
        String base = endpoint.base();
        List<String> ids = new ArrayList<>();
        try {
            if (store != null) {
                ChatEndpoints.Profile profile = ChatEndpoints.profile(store, account.key());
                if (profile != null) {
                    ids.addAll(profile.models());
                }
            }
        } catch (Exception ignored) {
            // 端点配置坏了不影响交接：下面退回默认模型与保守能力。
        }
        String fallback = account.model();
        if (fallback != null && !fallback.isBlank() && !ids.contains(fallback)) {
            ids.add(fallback);
        }
        JsonArray out = new JsonArray();
        for (String id : ids) {
            if (id == null || id.isBlank()) continue;
            try {
                out.add(ChatService.modelJson(store, account.key(), id, protocol, base));
            } catch (Exception ignored) {
                out.add(unknownModel(id));
            }
        }
        return out;
    }

    /// 账户的协议/端点：聊天设置里的手动覆盖优先，其次是供应商目录（含
    /// 自定义供应商）声明的协议，最后才退回 OpenAI 兼容。base 与 path 使用
    /// 面板聊天页同一套 `defaultPaths`，Studio 不再自己猜。
    static Endpoint endpoint(DshAccount account, List<DshVendor> customVendors) {
        ChatStore store = chatStore;
        if (store != null) {
            try {
                ChatEndpoints.Profile profile = ChatEndpoints.profile(store, account.key());
                if (profile != null) {
                    return new Endpoint(profile.protocol(), profile.base(),
                            profile.authStyle(), profile.modelsPath(), profile.chatPath());
                }
            } catch (Exception ignored) {
                // 坏掉的端点配置退回下面的默认值。
            }
        }
        String protocol = protocol(account, customVendors);
        String base = baseUrl(account, customVendors);
        String[] paths = base == null || base.isBlank()
                ? new String[]{"/models", "/chat/completions"}
                : ChatEndpoints.defaultPaths(account, protocol, base);
        return new Endpoint(protocol, base, ChatEndpoints.defaultAuthStyle(protocol),
                paths[0], paths[1]);
    }

    /// 账户协议的唯一出处：供应商目录里的 `api`（含自定义供应商）。v1 只实现
    /// 两种协议，其余一律按 OpenAI completions 走，和面板聊天页同口径。
    static String protocol(DshAccount account, List<DshVendor> customVendors) {
        DshVendor vendor = vendor(account, customVendors);
        return vendor != null && ChatEndpoints.ANTHROPIC_MESSAGES.equals(vendor.api())
                ? ChatEndpoints.ANTHROPIC_MESSAGES
                : ChatEndpoints.OPENAI_COMPLETIONS;
    }

    /// 能力查不到时的保守值：布尔全 false，不阻塞选择器，也不编造。
    private static JsonObject unknownModel(String id) {
        JsonObject item = new JsonObject();
        item.addProperty("id", id);
        JsonObject caps = new JsonObject();
        caps.addProperty("vision", false);
        caps.addProperty("files", false);
        caps.addProperty("reasoning", false);
        caps.addProperty("tools", false);
        caps.addProperty("maxContext", 32_768);
        caps.addProperty("maxOutput", 4_096);
        caps.addProperty("source", "unknown");
        item.add("capabilities", caps);
        return item;
    }

    private static @Nullable String baseUrl(DshAccount account, List<DshVendor> customVendors) {
        String baseUrl = account.baseUrl();
        if (baseUrl != null && !baseUrl.isBlank()) {
            return baseUrl.trim();
        }
        DshVendor vendor = vendor(account, customVendors);
        return vendor == null ? null : vendor.baseUrl();
    }

    /// 供应商查找：先走目录，再按 id 找自定义供应商（面板「添加账户」时
    /// 记录的那一份）。自定义供应商的 `api` 是协议信息的唯一出处。
    private static @Nullable DshVendor vendor(DshAccount account, List<DshVendor> customVendors) {
        DshVendor vendor = DshVendor.byId(account.vendorId());
        if (vendor != null) {
            return vendor;
        }
        if (customVendors == null) {
            return null;
        }
        for (DshVendor custom : customVendors) {
            if (custom.id() != null && custom.id().equalsIgnoreCase(account.vendorId())) {
                return custom;
            }
        }
        return null;
    }
}
