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
import org.jackhuang.hmcl.web.chat.ChatCapabilities;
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

    /// 一个账户的交接形状：账户字段 + `models: [{id, capabilities}]`。
    ///
    /// @param account    面板账户
    /// @param includeKey 是否带完整 key（只给 Studio 进程的内部交接用）
    public static JsonObject accountJson(DshAccount account, boolean includeKey) {
        JsonObject item = new JsonObject();
        item.addProperty("id", account.vendorId()
                + (account.label() == null ? "" : "|" + account.label()));
        item.addProperty("vendor", account.vendorId());
        item.addProperty("label", account.label());
        item.addProperty("baseUrl", baseUrl(account));
        item.addProperty("endpoint", account.endpoint());
        item.addProperty("model", account.model());
        if (includeKey) {
            item.addProperty("apiKey", account.apiKey());
        }
        item.add("models", models(account));
        return item;
    }

    /// 一个账户在面板聊天页会列出的模型：账户已保存的模型清单，为空时退回
    /// 账户默认模型。每条都带面板的能力解析结果（vision/reasoning/tools/上下文）。
    public static JsonArray models(DshAccount account) {
        ChatStore store = chatStore;
        String protocol = ChatEndpoints.defaultProtocol(account);
        String base = baseUrl(account);
        List<String> ids = new ArrayList<>();
        try {
            if (store != null) {
                ChatEndpoints.Profile profile = ChatEndpoints.profile(store, account.key());
                if (profile != null) {
                    protocol = profile.protocol();
                    base = profile.base();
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

    private static @Nullable String baseUrl(DshAccount account) {
        String baseUrl = account.baseUrl();
        if (baseUrl != null && !baseUrl.isBlank()) {
            return baseUrl;
        }
        DshVendor vendor = DshVendor.byId(account.vendorId());
        return vendor == null ? null : vendor.baseUrl();
    }
}
