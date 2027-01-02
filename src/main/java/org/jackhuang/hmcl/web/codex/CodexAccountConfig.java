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
package org.jackhuang.hmcl.web.codex;

import org.jackhuang.hmcl.dsh.DshAccount;
import org.jackhuang.hmcl.dsh.ModelContexts;
import org.jackhuang.hmcl.dsh.DshVendor;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jackhuang.hmcl.util.logging.Logger;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// 把面板「账户」里的 OpenAI 兼容账户接入 Codex（等价于 CC Switch 写配置那一步，但密钥不落盘）。
///
/// Codex 原生支持自定义 `model_providers`：`base_url` 配合 `wire_api`（`"responses"` 或 `"chat"`），
/// 请求凭据从 `env_key` 指向的环境变量读取。因此这里只做两件事：
/// - 在实例 `<home>/.codex/config.toml` 写入一对带标记的托管块：文件顶部的顶层键块
///   （`model_provider` / `model`）与文件末尾的 `[model_providers.hdsl]` 表，不碰用户的
///   `sandbox_mode`、其它 provider 表等原有内容；解绑或改用官方登录时只移除这两个块。
/// - 把 API key 通过子进程环境变量 `HDSL_CODEX_API_KEY` 传给 Codex 进程（不写进配置文件）。
///
/// 统一使用 `wire_api = "responses"`（新版 Codex 已不再接受 `"chat"`，见上游 discussion 7782），
/// 因此账户对应的供应商端点需要支持 OpenAI Responses 接口。
/// `anthropic-messages` 协议账户 Codex 原生不能直接说，需要协议转换代理（CC Switch 的中转功能），
/// 本类不接管，由面板状态明确提示。
@NotNullByDefault
public final class CodexAccountConfig {

    public static final String KEY_ENV = "HDSL_CODEX_API_KEY";
    /// 换行分隔的可用模型目录，供内嵌 Codex Web 选择器并入列表（模型 id 本身不含换行）。
    public static final String MODELS_ENV = "HDSL_CODEX_MODELS";
    public static final String DEFAULT_MODEL_ENV = "HDSL_CODEX_DEFAULT_MODEL";
    public static final String PROVIDER_LABEL_ENV = "HDSL_CODEX_PROVIDER_LABEL";

    static final String PROVIDER_KEY = "hdsl";
    private static final String TOP_BEGIN = "# >>> HDSL PANEL ACCOUNT BEGIN";
    private static final String TOP_END = "# <<< HDSL PANEL ACCOUNT END";
    private static final String TABLE_BEGIN = "# >>> HDSL PANEL PROVIDER BEGIN";
    private static final String TABLE_END = "# <<< HDSL PANEL PROVIDER END";

    private static final Pattern TOP_BLOCK =
            Pattern.compile("(?ms)^" + Pattern.quote(TOP_BEGIN) + ".*?^" + Pattern.quote(TOP_END) + "[^\\n]*\\r?\\n?");
    private static final Pattern TABLE_BLOCK =
            Pattern.compile("(?ms)^" + Pattern.quote(TABLE_BEGIN) + ".*?^" + Pattern.quote(TABLE_END) + "[^\\n]*\\r?\\n?");

    private CodexAccountConfig() {
    }

    /// 账户实际使用的协议：先看内置厂商，再看设置里的自定义厂商，最后按 OpenAI Chat 处理。
    public static String protocolOf(DshAccount account) {
        DshVendor vendor = account.vendor();
        if (vendor != null && vendor.api() != null && !vendor.api().isBlank()) {
            return vendor.api();
        }
        try {
            for (DshVendor custom : SettingsManager.settings().getCustomVendors()) {
                if (custom.id().equalsIgnoreCase(account.vendorId()) && custom.api() != null) {
                    return custom.api();
                }
            }
        } catch (RuntimeException ignored) {
            // 设置暂不可读时退回默认协议。
        }
        return "openai-completions";
    }

    public static boolean isAnthropic(DshAccount account) {
        return protocolOf(account).toLowerCase(Locale.ROOT).contains("anthropic");
    }

    /// 写入托管块并返回要并入子进程环境的变量；账户不可用或不兼容时清掉旧托管块并返回空表。
    public static Map<String, String> prepare(Path home, DshAccount account, List<String> catalog) {
        if (home == null || account == null || isAnthropic(account)
                || account.apiKey() == null || account.apiKey().isBlank()) {
            clear(home);
            return Map.of();
        }
        String model = account.modelOrDefault().trim();
        if (model.isBlank() && catalog != null) {
            for (String id : catalog) {
                if (id != null && !id.isBlank()) {
                    model = id.trim();
                    break;
                }
            }
        }
        String baseUrl = normalizeBaseUrl(account.endpoint());
        if (model.isBlank() || baseUrl.isBlank()) {
            clear(home);
            return Map.of();
        }
        // 新版 Codex 已移除 wire_api = "chat"（上游 discussion 7782），统一写 responses。
        String wireApi = "responses";
        String label = account.label() != null && !account.label().isBlank()
                ? account.label().trim() : account.vendorId();

        Path codexHome = home.resolve(".codex");
        Path config = codexHome.resolve("config.toml");
        try {
            Privileges.prepareAgentDirectory(codexHome, Privileges.AGENT_PRIVATE_DIRECTORY);
            String original = Files.isRegularFile(config)
                    ? Files.readString(config, StandardCharsets.UTF_8) : "";
            Files.writeString(config, compose(original, label, baseUrl, wireApi, model), StandardCharsets.UTF_8);
            Privileges.handToAgent(config, Privileges.AGENT_PRIVATE_FILE);
        } catch (IOException e) {
            LOG.warning("Could not write the Codex config for account injection", e);
            return Map.of();
        }

        List<String> models = new ArrayList<>();
        models.add(model);
        if (catalog != null) {
            for (String id : catalog) {
                if (id != null && !id.isBlank() && !models.contains(id.trim())) {
                    models.add(id.trim());
                }
            }
        }
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put(KEY_ENV, account.apiKey());
        environment.put(MODELS_ENV, String.join("\n", models));
        environment.put(DEFAULT_MODEL_ENV, model);
        environment.put(PROVIDER_LABEL_ENV, label);
        return Map.copyOf(environment);
    }

    /// 移除托管块（解绑面板账户或改回官方登录时调用），保留用户其余配置原样。
    public static void clear(Path home) {
        if (home == null) {
            return;
        }
        Path config = home.resolve(".codex").resolve("config.toml");
        if (!Files.isRegularFile(config)) {
            return;
        }
        try {
            String original = Files.readString(config, StandardCharsets.UTF_8);
            String stripped = stripManaged(original);
            if (!stripped.equals(original)) {
                Files.writeString(config, stripped, StandardCharsets.UTF_8);
                Privileges.handToAgent(config, Privileges.AGENT_PRIVATE_FILE);
            }
        } catch (IOException e) {
            LOG.warning("Could not clear Codex account block", e);
        }
    }

    static String compose(String original, String label, String baseUrl, String wireApi, String model) {
        String clean = stripManaged(original);
        // Codex 对非内置模型名查不到规格时会退回 fallback 并警告元数据缺失（压缩阈值失真）。
        // 用面板 ModelContexts 的真实窗口写入顶层覆盖，自动压缩阈值取窗口的 75%，给回复留足余量。
        int contextWindow = ModelContexts.contextOf(model);
        long autoCompactLimit = contextWindow * 75L / 100L;
        String top = TOP_BEGIN + "\n"
                + "model_provider = " + toml(PROVIDER_KEY) + "\n"
                + "model = " + toml(model) + "\n"
                + "model_context_window = " + contextWindow + "\n"
                + "model_auto_compact_token_limit = " + autoCompactLimit + "\n"
                + TOP_END + "\n\n";
        String table = TABLE_BEGIN + "\n"
                + "[model_providers." + PROVIDER_KEY + "]\n"
                + "name = " + toml(label) + "\n"
                + "base_url = " + toml(baseUrl) + "\n"
                + "wire_api = " + toml(wireApi) + "\n"
                + "env_key = " + toml(KEY_ENV) + "\n"
                + TABLE_END + "\n";
        return top + (clean.isEmpty() ? "" : clean.stripTrailing() + "\n\n") + table;
    }

    static String stripManaged(String content) {
        String s = TOP_BLOCK.matcher(content).replaceAll("");
        s = TABLE_BLOCK.matcher(s).replaceAll("");
        s = s.replaceAll("\\n{3,}", "\n\n").strip();
        return s.isEmpty() ? "" : s + "\n";
    }

    /// Codex 会在 `base_url` 后追加 `/chat/completions` 或 `/responses`：裸域名补 `/v1`，
    /// 用户误粘完整请求地址时剥回基础路径，已有版本路径（如 `/compatible-mode/v1`）保持原样。
    static String normalizeBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String clean = raw.trim().replaceAll("/+$", "");
        if (clean.endsWith("/chat/completions")) {
            clean = clean.substring(0, clean.length() - "/chat/completions".length()).replaceAll("/+$", "");
        } else if (clean.endsWith("/responses")) {
            clean = clean.substring(0, clean.length() - "/responses".length()).replaceAll("/+$", "");
        }
        try {
            String path = URI.create(clean).getPath();
            if (path == null || path.isEmpty()) {
                return clean + "/v1";
            }
        } catch (RuntimeException ignored) {
            // 非标准地址原样交给 Codex 自己报错，不擅自改路径。
        }
        return clean;
    }

    private static String toml(String value) {
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\') {
                b.append("\\\\");
            } else if (c == '"') {
                b.append("\\\"");
            } else if (c == '\n') {
                b.append("\\n");
            } else if (c >= 32) {
                b.append(c);
            }
        }
        return b.append('"').toString();
    }
}
