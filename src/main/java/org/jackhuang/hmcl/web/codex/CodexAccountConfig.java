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

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jackhuang.hmcl.dsh.DshAccount;
import org.jackhuang.hmcl.dsh.ModelContexts;
import org.jackhuang.hmcl.dsh.DshVendor;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jackhuang.hmcl.util.logging.Logger;
import org.jackhuang.hmcl.util.platform.Privileges;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.net.URI;
import java.io.InputStream;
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
    static final String CATALOG_FILENAME = "hdsl-model-catalog.json";
    private static final String BASE_INSTRUCTIONS_FALLBACK =
            "You are Codex, an AI coding agent. Collaborate with the user on their task.";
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

        List<String> models = new ArrayList<>();
        models.add(model);
        if (catalog != null) {
            for (String id : catalog) {
                if (id != null && !id.isBlank() && !models.contains(id.trim())) {
                    models.add(id.trim());
                }
            }
        }
        Path codexHome = home.resolve(".codex");
        Path config = codexHome.resolve("config.toml");
        Path catalogFile = codexHome.resolve(CATALOG_FILENAME);
        try {
            Privileges.prepareAgentDirectory(codexHome, Privileges.AGENT_PRIVATE_DIRECTORY);
            String original = Files.isRegularFile(config)
                    ? Files.readString(config, StandardCharsets.UTF_8) : "";
            // 先写 catalog 再写 config，避免配置引用了尚不存在的 catalog 文件。
            Files.writeString(catalogFile, buildCatalogJson(models), StandardCharsets.UTF_8);
            Privileges.handToAgent(catalogFile, Privileges.AGENT_PRIVATE_FILE);
            Files.writeString(config, compose(original, label, baseUrl, wireApi, model, catalogFile), StandardCharsets.UTF_8);
            Privileges.handToAgent(config, Privileges.AGENT_PRIVATE_FILE);
        } catch (IOException e) {
            LOG.warning("Could not write the Codex config for account injection", e);
            return Map.of();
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
        Path codexHome = home.resolve(".codex");
        try {
            Files.deleteIfExists(codexHome.resolve(CATALOG_FILENAME));
        } catch (IOException e) {
            LOG.warning("Could not remove injected Codex model catalog", e);
        }
        Path config = codexHome.resolve("config.toml");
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

    static String compose(String original, String label, String baseUrl, String wireApi, String model, Path catalogFile) {
        String clean = stripManaged(original);
        // 实测 Codex 0.180.0：非内置模型名只写 model_context_window 会被 fallback 元数据的
        // 272000 窗口封顶（上报 258400）。提供 model_catalog_json 后 Codex 采用目录条目的
        // context_window 元数据，此时 model_auto_compact_token_limit 才真正参与自动压缩。
        // 自动压缩阈值取窗口的 75%，给回复与工具输出留出余量。
        int contextWindow = ModelContexts.contextOf(model);
        long autoCompactLimit = contextWindow * 75L / 100L;
        String catalogAbs = catalogFile.toAbsolutePath().normalize().toString();
        String top = TOP_BEGIN + "\n"
                + "model_provider = " + toml(PROVIDER_KEY) + "\n"
                + "model = " + toml(model) + "\n"
                + "model_context_window = " + contextWindow + "\n"
                + "model_auto_compact_token_limit = " + autoCompactLimit + "\n"
                + "model_catalog_json = " + toml(catalogAbs) + "\n"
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

    /// 生成 Codex 模型目录 JSON（`{"models":[...]}`）。条目必填字段按 Codex 0.180.0 内置
    /// serde 结构实测确定；instructions 直接给纯文本 `base_instructions`，不带模板占位符，
    /// 也不复制 GPT-6 型号人格。
    static String buildCatalogJson(List<String> models) {
        JsonArray arr = new JsonArray();
        int priority = 1;
        for (String m : models) {
            JsonObject obj = new JsonObject();
            obj.addProperty("slug", m);
            obj.addProperty("display_name", m);
            obj.addProperty("context_window", ModelContexts.contextOf(m));
            obj.addProperty("effective_context_window_percent", 100);
            obj.addProperty("base_instructions", baseInstructions());
            JsonArray levels = new JsonArray();
            levels.add(effortLevel("low", "轻量快速响应"));
            levels.add(effortLevel("medium", "均衡速度与推理深度"));
            levels.add(effortLevel("high", "更深度的推理（适合复杂任务）"));
            levels.add(effortLevel("xhigh", "最高推理强度"));
            obj.add("supported_reasoning_levels", levels);
            obj.addProperty("shell_type", "shell_command");
            obj.addProperty("visibility", "list");
            obj.addProperty("supported_in_api", true);
            obj.addProperty("priority", priority++);
            obj.addProperty("support_verbosity", false);
            JsonObject truncation = new JsonObject();
            truncation.addProperty("mode", "tokens");
            truncation.addProperty("limit", 10000);
            obj.add("truncation_policy", truncation);
            obj.add("experimental_supported_tools", new JsonArray());
            arr.add(obj);
        }
        JsonObject root = new JsonObject();
        root.add("models", arr);
        return new GsonBuilder().setPrettyPrinting().create().toJson(root);
    }

    private static JsonObject effortLevel(String effort, String description) {
        JsonObject o = new JsonObject();
        o.addProperty("effort", effort);
        o.addProperty("description", description);
        return o;
    }

    private static String loadBaseInstructions() {
        try (InputStream in = CodexAccountConfig.class.getResourceAsStream("/codex/catalog-base-instructions.txt")) {
            if (in != null) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (IOException ignored) {
            // 退回简短中性默认提示。
        }
        return BASE_INSTRUCTIONS_FALLBACK;
    }

    private static final String LOADED_INSTRUCTIONS = loadBaseInstructions();

    static String baseInstructions() {
        return LOADED_INSTRUCTIONS;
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
