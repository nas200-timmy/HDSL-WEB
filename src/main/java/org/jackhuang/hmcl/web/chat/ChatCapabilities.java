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
package org.jackhuang.hmcl.web.chat;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jackhuang.hmcl.dsh.DshAccount;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/// 模型能力（docs/chat.md §9）。
///
/// 优先级：用户在聊天页手动覆盖 > 识图/思考实测开关（仅能力布尔位与思考声明，
/// 不含窗口/输出上限）> 供应商预设 > 内置模型表（知名模型以表为准）> models.dev 目录
/// > unknown。探测行里的 maxContext/maxOutput 只是保存当时的解析快照，不再回盖上限，
/// 否则早期 unknown 兜底的 4K 会被固化在库里，挡住后来补上的官方上限。目录是外部数据：同一个 id 在不同供应商
/// 下窗口不一，投票取最小值后会把 1M 的知名模型压成 256K（阿里云 token plan 之类
/// 的网关条目尤其不能信），所以内置表认识这个模型时以表为准；表不认识的才看目录。
/// 手动覆盖仍然压过一切，供目录和表都不对时用户自己改。
/// 这里只回答“能不能”，不改变模型实际行为；发送前的附件映射与 reasoning 折叠都读它。
@NotNullByDefault
public final class ChatCapabilities {

    public record Capabilities(
            boolean vision, boolean files, boolean reasoning, boolean tools,
            int maxContext, int maxOutput, String source,
            @Nullable ReasoningMode probedReasoning) {

        /// 兼容旧构造：没有探测出的思考声明。
        public Capabilities(boolean vision, boolean files, boolean reasoning, boolean tools,
                            int maxContext, int maxOutput, String source) {
            this(vision, files, reasoning, tools, maxContext, maxOutput, source, null);
        }
    }

    /// 这个模型的思考「怎么控」：kind = none / toggle / effort / budget / forced，
    /// efforts 是模型声明允许的英文挡位（none/minimal/low/medium/high/xhigh/max），
    /// budget 是数字预算范围。UI 只展示这里有的档，协议按厂商语法下发时再夹一次。
    ///
    /// dialect 是实测（探测）出来的真实线方言：空 = 按模型名推断（老路径）；
    /// `dashscope` = enable_thinking + thinking_budget；`dashscope-toggle` = 只有
    /// enable_thinking；`effort` = reasoning_effort；`thinking` = thinking.type；
    /// `none` = 不发任何思考字段。
    public record ReasoningMode(String kind, boolean canDisable, List<String> efforts,
                                int minBudget, int maxBudget, String source, String dialect) {

        public static final String DIALECT_DASHSCOPE = "dashscope";
        public static final String DIALECT_DASHSCOPE_TOGGLE = "dashscope-toggle";
        public static final String DIALECT_EFFORT = "effort";
        public static final String DIALECT_THINKING = "thinking";
        public static final String DIALECT_NONE = "none";
        /// Anthropic Messages: MiniMax 系用 output_config.effort 调思考深度。
        public static final String DIALECT_OUTPUT_CONFIG_EFFORT = "output-config-effort";
        /// thinking.type = adaptive / disabled（MiniMax M3 的开关语法）。
        public static final String DIALECT_ADAPTIVE_THINKING = "adaptive-thinking";
        /// Anthropic Messages: Claude 的 thinking.type=enabled + budget_tokens。
        public static final String DIALECT_ANTHROPIC_BUDGET = "anthropic-budget";

        public static final ReasoningMode NONE =
                new ReasoningMode("none", false, List.of(), 0, 0, "none");
        public static final ReasoningMode FORCED =
                new ReasoningMode("forced", false, List.of(), 0, 0, "builtin");

        /// 兼容旧构造：方言留空（按模型名推断）。
        public ReasoningMode(String kind, boolean canDisable, List<String> efforts,
                             int minBudget, int maxBudget, String source) {
            this(kind, canDisable, efforts, minBudget, maxBudget, source, "");
        }

        public ReasoningMode {
            efforts = efforts == null ? List.of() : List.copyOf(efforts);
            dialect = dialect == null ? "" : dialect;
        }

        public boolean usable() {
            return !"none".equals(kind) && !"forced".equals(kind);
        }

        /// 探测声明的持久化形状（写入 chat_model_capability.reasoning_mode_json）。
        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("kind", kind);
            o.addProperty("canDisable", canDisable);
            JsonArray values = new JsonArray();
            for (String effort : efforts) {
                values.add(effort);
            }
            o.add("efforts", values);
            o.addProperty("minBudget", minBudget);
            o.addProperty("maxBudget", maxBudget);
            o.addProperty("source", source);
            o.addProperty("dialect", dialect);
            return o;
        }

        public static @Nullable ReasoningMode fromJson(@Nullable String json) {
            if (json == null || json.isBlank()) {
                return null;
            }
            try {
                JsonElement parsed = JsonParser.parseString(json);
                if (!parsed.isJsonObject()) {
                    return null;
                }
                JsonObject o = parsed.getAsJsonObject();
                if (!o.has("kind") || !o.get("kind").isJsonPrimitive()) {
                    return null;
                }
                List<String> efforts = new ArrayList<>();
                if (o.has("efforts") && o.get("efforts").isJsonArray()) {
                    for (JsonElement el : o.getAsJsonArray("efforts")) {
                        if (el.isJsonPrimitive()) {
                            efforts.add(el.getAsString());
                        }
                    }
                }
                return new ReasoningMode(
                        o.get("kind").getAsString(),
                        o.has("canDisable") && o.get("canDisable").isJsonPrimitive()
                                && o.get("canDisable").getAsBoolean(),
                        efforts,
                        o.has("minBudget") && o.get("minBudget").isJsonPrimitive()
                                ? o.get("minBudget").getAsInt() : 0,
                        o.has("maxBudget") && o.get("maxBudget").isJsonPrimitive()
                                ? o.get("maxBudget").getAsInt() : 0,
                        o.has("source") && o.get("source").isJsonPrimitive()
                                ? o.get("source").getAsString() : "probe",
                        o.has("dialect") && o.get("dialect").isJsonPrimitive()
                                ? o.get("dialect").getAsString() : "");
            } catch (RuntimeException e) {
                return null;
            }
        }
    }

    private ChatCapabilities() {
    }

    /// 能力解析。`store` 可以为 null：Studio 的启动交接在面板聊天库尚未打开时
    /// 也要给出保守能力（此时只有模型规则 / 模型目录，没有手动覆盖）。
    /// `accountName` 也可以为 null：没有账户上下文（独立 TUI、环境变量连接）时
    /// 跳过按账户保存的手动覆盖，其余照常。
    public static Capabilities resolve(@Nullable ChatStore store, @Nullable String accountName,
                                       String model, String protocol) throws SQLException {
        String cleaned = model == null ? "" : model.trim();
        ChatStore.Capability saved = store == null || accountName == null
                ? null : store.capability(accountName, cleaned);
        // 探测出的思考声明（实测方言与档位）无论能力行来源是什么都附带上：
        // 它是真实请求得到的结论，比按模型名的推断可靠。
        ReasoningMode probed = saved == null
                ? null : ReasoningMode.fromJson(saved.reasoningModeJson());
        // 手动覆盖与「识图实测」都是用户/真实调用得出的结论，压过一切推断。
        if (saved != null && "manual".equals(saved.source())) {
            return withProbed(of(saved), probed);
        }
        Capabilities preset = preset(protocol, cleaned);
        Capabilities known = knownModel(cleaned);
        Capabilities catalog = ChatModelCatalog.resolve(cleaned);
        if (saved != null && "probe".equals(saved.source())) {
            // probe 行只采信实测的 vision/files/tools 开关与思考声明（reasoningModeJson），
            // 行里的 maxContext/maxOutput 是当时解析的快照，不能盖掉官方上限。
            // 只有预设、内置表、目录都不认识这个模型时，才退回行里保存的窗口/输出值。
            Capabilities base = preset != null ? preset : (known != null ? known : catalog);
            if (base == null) {
                return nonManual(of(saved), probed);
            }
            return nonManual(new Capabilities(saved.vision(), saved.files(),
                    saved.reasoning() || base.reasoning(), saved.tools(),
                    base.maxContext(), base.maxOutput(), "probe"), probed);
        }
        if (preset != null) {
            return nonManual(preset, probed);
        }
        // 知名模型先查内置表：models.dev 的条目来自各家供应商的投票（取最小窗口），
        // 会把 `deepseek-v4.1-flash-1017` 这种 1M 模型报成 256K——阿里云 token plan
        // 之类的条目不能真信。内置表没命中的新模型才交给目录。
        if (known != null) {
            return nonManual(known, probed);
        }
        if (catalog != null) {
            return nonManual(catalog, probed);
        }
        if (saved != null) {
            return nonManual(of(saved), probed);
        }
        return nonManual(new Capabilities(false, false, false, false, 32_768, 4_096, "unknown"), probed);
    }

    /// 非手动来源的思考模型输出预算下限：reasoning 与正文共享预算时，4K/8K 会被思考
    /// 吃光导致正文截断或为空（empty_response）。`manual` 是用户显式指定，不强行抬高。
    private static Capabilities nonManual(Capabilities caps, @Nullable ReasoningMode probed) {
        Capabilities merged = withProbed(caps, probed);
        if (merged.reasoning() && merged.maxOutput() < 16_384) {
            return new Capabilities(merged.vision(), merged.files(), true, merged.tools(),
                    merged.maxContext(), 16_384, merged.source(), merged.probedReasoning());
        }
        return merged;
    }

    private static Capabilities withProbed(Capabilities caps, @Nullable ReasoningMode probed) {
        if (probed == null) {
            return caps;
        }
        return new Capabilities(caps.vision(), caps.files(), caps.reasoning() || probed.usable(),
                caps.tools(), caps.maxContext(), caps.maxOutput(), caps.source(), probed);
    }

    /// 解析思考控制方式：模型声明（models.dev）优先，其次是各家的语法/内置规则。
    /// 只有模型确实声明了 `reasoning` 才返回可用挡位，否则 UI 不该出现选择器。
    public static ReasoningMode reasoningMode(Capabilities caps, String protocol,
                                              @Nullable String base, String model) {
        return enforceAlwaysThinking(model, normalizeVendorEffortLadder(model, reasoningModeInternal(caps, protocol, base, model)));
    }

    /**
     * Vendor canonical effort ladders: several gateways (DeepSeek official, some
     * DashScope proxies) silently MAP non-native levels (medium/xhigh -> high,
     * minimal -> low) and return HTTP 200, which fooled the probe into recording
     * alias levels as real, distinct choices. Collapse known alias levels down
     * to each vendor's real ladder. Old probe rows in the DB become clean at read
     * time too (no manual DB wipe required); probe write also calls this.
     */
    public static @Nullable ReasoningMode normalizeVendorEffortLadder(String model, @Nullable ReasoningMode mode) {
        if (mode == null) return mode;
        String id = model == null ? "" : model.trim().toLowerCase(Locale.ROOT);
        String family = OpenAiProtocol.vendorFamily(model);
        String dialect = mode.dialect();
        boolean dashscopeDialect = ReasoningMode.DIALECT_DASHSCOPE.equals(dialect)
                || ReasoningMode.DIALECT_DASHSCOPE_TOGGLE.equals(dialect);
        // 百炼 thinking_budget 方言的档位是预算映射标签，不走顶层 reasoning_effort 表。
        if (dashscopeDialect) return mode;

        if ("dashscope".equals(family) && !dashscopeDialect) {
            if (org.hdsl.rescue.model.ReasoningParams.supportsQwenEffort(model)
                    && (dialect.isEmpty() || ReasoningMode.DIALECT_EFFORT.equals(dialect))) {
                List<String> qEff = org.hdsl.rescue.model.ReasoningParams.qwenEfforts(model);
                List<String> full = new java.util.ArrayList<>();
                if (mode.canDisable()) full.add("none");
                full.addAll(qEff);
                // 若原本 mode.efforts 含 "none" 前缀或不含 "none"（probe 风格），保持一致，交由 canDisable 驱动「关」
                List<String> clean = mode.efforts().contains("none") ? full : qEff;
                return new ReasoningMode("effort", mode.canDisable(), List.copyOf(clean),
                        0, 0, mode.source(), ReasoningMode.DIALECT_EFFORT);
            } else if (!org.hdsl.rescue.model.ReasoningParams.supportsQwenEffort(model)
                    && dialect.isEmpty() && mode.efforts().contains("high")) {
                // 老款只支持预算档：将旧的 4 档标签归一化为官方 3 档预算区间 low/medium/xhigh
                return new ReasoningMode("effort", mode.canDisable(), List.of("low", "medium", "xhigh"),
                        mode.minBudget(), mode.maxBudget(), mode.source(), ReasoningMode.DIALECT_DASHSCOPE);
            }
        }

        List<String> officialEfforts = null;
        Boolean officialCanDisable = null; // null = 尊重探针/手动对「能否关闭」的实测结果
        String officialDialect = null;

        if ("deepseek".equals(family) && id.contains("deepseek") && !id.contains("reasoner")
                && (dialect.isEmpty() || ReasoningMode.DIALECT_EFFORT.equals(dialect))) {
            // DeepSeek 官方思考模式：medium->high、xhigh->high 静默映射，真实只有 low/high/max。
            officialEfforts = List.of("low", "high", "max");
            officialDialect = ReasoningMode.DIALECT_EFFORT;
        } else if ("minimax".equals(family)) {
            if (org.hdsl.rescue.model.ReasoningParams.isMinimaxForcedEffort(model)) {
                officialEfforts = minimaxEfforts(); // low/medium/high/xhigh/max 真实五档
                officialCanDisable = false;         // 官方文档：M4/M3.1-Flash 强制思考不可关
                officialDialect = dialect.isEmpty() ? ReasoningMode.DIALECT_EFFORT : dialect;
            } else if (org.hdsl.rescue.model.ReasoningParams.isMinimaxToggle(model)) {
                // MiniMax M3：官方不支持深度调节（reasoning_effort 被忽略），只给开关。
                if (!mode.efforts().isEmpty()) {
                    return new ReasoningMode("toggle", true, List.of(), mode.minBudget(), mode.maxBudget(),
                            mode.source(), ReasoningMode.DIALECT_THINKING);
                }
            }
        } else if ("kimi".equals(family)) {
            if (org.hdsl.rescue.model.ReasoningParams.isKimiK32Flash(model)) {
                // K3.2 Flash 官方五档；能否关因网关而异（Kimi Code 口 none 实测可关），尊重探针 canDisable。
                officialEfforts = List.of("low", "medium", "high", "xhigh", "max");
                officialDialect = dialect.isEmpty() ? ReasoningMode.DIALECT_EFFORT : dialect;
            } else if (org.hdsl.rescue.model.ReasoningParams.isKimiK3(model)) {
                // k3 / k3.1-pro / k3.1-pro-highspeed：OpenAI 口官方 low/high/max 三档；
                // Anthropic 口若是纯开关 toggle（efforts 为空）则保持开关，不硬塞档位。
                if (mode.efforts().isEmpty() && "toggle".equals(mode.kind())) {
                    return mode;
                }
                if (ReasoningMode.DIALECT_EFFORT.equals(dialect) || dialect.isEmpty()) {
                    officialEfforts = List.of("low", "high", "max");
                    officialDialect = ReasoningMode.DIALECT_EFFORT;
                } else if (mode.efforts().isEmpty() && ReasoningMode.DIALECT_THINKING.equals(dialect)) {
                    // Anthropic 口 K3 纯开关（enabled/disabled），没有 effort 档位，保持 toggle 不塞档位。
                    return mode;
                }
            } else if (id.contains("k2.6") || id.contains("k2.7")) {
                // K2.6/K2.7 官方不支持 reasoning_effort：只有开关。
                if (!mode.efforts().isEmpty()) {
                    return new ReasoningMode("toggle", true, List.of(), 0, 0, mode.source(), mode.dialect());
                }
            }
        } else if ("zhipu".equals(family) && org.hdsl.rescue.model.ReasoningParams.supportsZhipuEffort(model)) {
            // 智谱官方核心参数文档：
            //   GLM-5.2 接受 low/medium/high/xhigh/max，但 low 与 medium 都映射为 high、xhigh 映射为 max，
            //   真实不重复强度档只有 high / max（外加 off 关闭思考）。
            //   GLM-5.3 / 5.4 只支持 low/high/max 且强制思考不可禁用（disabled 会报错）。
            boolean glm52 = id.matches(".*glm-5\\.2(?:-.*)?$");
            if (glm52 && (dialect.isEmpty() || ReasoningMode.DIALECT_EFFORT.equals(dialect) || ReasoningMode.DIALECT_THINKING.equals(dialect))) {
                officialEfforts = List.of("high", "max");
                officialDialect = ReasoningMode.DIALECT_EFFORT;
            } else if (dialect.isEmpty() || ReasoningMode.DIALECT_EFFORT.equals(dialect) || ReasoningMode.DIALECT_THINKING.equals(dialect)) {
                officialEfforts = List.of("low", "high", "max");
                officialCanDisable = false;
                officialDialect = ReasoningMode.DIALECT_EFFORT;
            }
        }

        if (officialEfforts != null) {
            // 仅当原本 mode 就是 effort 类（或 dialect 为空需要补齐）时才替换档位；保留原 kind/dialect（如 output-config-effort 或 DeepSeek Anthropic 的 toggle）
            if ("toggle".equals(mode.kind()) && !mode.efforts().isEmpty()) {
                // 探针把开关模型误塞了档位（如 MiniMax M3），交给上面的 toggle 特例；其余非误判 toggle 保持 kind
            }
            boolean kindWasToggle = "toggle".equals(mode.kind()) && officialCanDisable == null
                    && !("deepseek".equals(family) && ReasoningMode.DIALECT_EFFORT.equals(dialect));
            if (kindWasToggle) return mode;
            String kind = "effort";
            boolean canDisable = officialCanDisable != null ? officialCanDisable : mode.canDisable();
            java.util.List<String> effList = new java.util.ArrayList<>();
            if (canDisable && mode.efforts().contains("none")) effList.add("none");
            effList.addAll(officialEfforts);
            return new ReasoningMode(kind, canDisable, List.copyOf(effList),
                    mode.minBudget(), mode.maxBudget(), mode.source(), officialDialect);
        }
        return mode;
    }

    /// 官方明确「始终思考、不支持关闭」的模型（MiniMax M4/M4-Highspeed/M3.1-Flash、
    /// Kimi K3.2 Flash）：即便某个网关用非标准 effort=none 静默映射关掉了思考，
    /// 探测/旧库记录也可能因此带上 canDisable=true。换到正式 API 时 none 会被拒或
    /// 继续思考，触发误标红。这里统一强制 canDisable=false，off 不发关闭字段。
    private static ReasoningMode enforceAlwaysThinking(String model, ReasoningMode mode) {
        if (mode == null || !mode.canDisable()) {
            return mode;
        }
        boolean always = org.hdsl.rescue.model.ReasoningParams.isMinimaxForcedEffort(model);
        if (!always) {
            return mode;
        }
        List<String> efforts = mode.efforts().isEmpty()
                ? org.hdsl.rescue.model.ReasoningParams.minimaxEfforts() : mode.efforts();
        return new ReasoningMode("effort", false, efforts, mode.minBudget(), mode.maxBudget(),
                mode.source(), mode.dialect());
    }

    private static ReasoningMode reasoningModeInternal(Capabilities caps, String protocol,
                                                       @Nullable String base, String model) {
        if (!caps.reasoning()) {
            return ReasoningMode.NONE;
        }
        // 实测探测出的声明压过一切推断（模型名规则与 models.dev 目录）：
        // 同一个模型名在不同端点上的方言可能不同，只有真发过一次请求才知道。
        if (caps.probedReasoning() != null) {
            return caps.probedReasoning();
        }
        String id = model == null ? "" : model.trim().toLowerCase(Locale.ROOT);
        // 方言与默认挡位按模型名判定，端点 URL 不参与：一个端点卖多家模型是常态
        // （百炼的 aliyuncs 域名上同时有 qwen/deepseek/glm/kimi），按域名猜会把
        // 该给 deepseek 的挡位表错给成通义的。
        String family = OpenAiProtocol.vendorFamily(model);
        ChatModelCatalog.Entry entry = ChatModelCatalog.entry(id);
        String kind = entry == null ? "none" : entry.reasoningKind();
        List<String> declared = entry == null ? List.of() : entry.reasoningValues();
        int min = entry == null ? 0 : entry.reasoningMin();
        int max = entry == null ? 0 : entry.reasoningMax();

        // Anthropic 的语法就是 budget_tokens，模型声明只用来定范围；
        // 但 MiniMax 的 Anthropic 兼容接口不用 budget_tokens：M4/M3.1-Flash 用
        // output_config.effort（五档，强制思考），M3 用 thinking.type=adaptive/disabled。
        if ("anthropic-messages".equals(protocol)) {
            if (isMinimaxModel(model)) {
                if (org.hdsl.rescue.model.ReasoningParams.isMinimaxForcedEffort(model)) {
                    return new ReasoningMode("effort", false, minimaxEfforts(), 0, 0, "vendor",
                            ReasoningMode.DIALECT_OUTPUT_CONFIG_EFFORT);
                }
                return new ReasoningMode("toggle", true, List.of(), 0, 0, "vendor",
                        ReasoningMode.DIALECT_ADAPTIVE_THINKING);
            }
            if (org.hdsl.rescue.model.ReasoningParams.isKimiK32Flash(model)) {
                // 2026-12-22 实测 Kimi Code Anthropic 口 output_config.effort=none 可 0 思考关闭（默认给可关，
                // 若某端点不支持，运行后探针实测会覆盖 canDisable）。
                return new ReasoningMode("effort", true,
                        org.hdsl.rescue.model.ReasoningParams.kimiK32FlashEfforts(),
                        0, 0, "vendor", ReasoningMode.DIALECT_OUTPUT_CONFIG_EFFORT);
            }
            if ("kimi".equals(family) && org.hdsl.rescue.model.ReasoningParams.isKimiK3(model)) {
                // 老 K3 在 Anthropic 兼容口是 enabled/disabled 纯开关（不是 adaptive）。
                return new ReasoningMode("toggle", true, List.of(), 0, 0, "vendor",
                        ReasoningMode.DIALECT_THINKING);
            }
            return new ReasoningMode("budget", true, List.of(),
                    Math.max(1_024, min), max > 0 ? Math.min(max, 32_768) : 32_768,
                    entry == null ? "vendor" : "catalog");
        }
        // DeepSeek 官方扩展模式只认 thinking.type 开关，不暴露预算或 effort 挡位。
        if (ChatEndpoints.DEEPSEEK_ANTHROPIC.equals(protocol)) {
            return new ReasoningMode("toggle", true, List.of(), 0, 0,
                    "vendor");
        }
        // 智谱：GLM-5.2 及以上支持 reasoning_effort（low/high/max，另 GLM-5.2 还接受
        // medium/xhigh/none/minimal），此前只把它当 toggle 开关，档位白扔；
        // GLM-4.5/4.6/5 只有 thinking.type 开关。
        if ("zhipu".equals(family)) {
            if (org.hdsl.rescue.model.ReasoningParams.supportsZhipuEffort(model)) {
                List<String> values = declared.isEmpty()
                        ? List.of("low", "high", "max") : declared;
                return new ReasoningMode("effort", true, values, 0, 0,
                        entry == null ? "vendor" : "catalog");
            }
            return new ReasoningMode("toggle", true, List.of(), 0, 0,
                    entry == null ? "vendor" : "catalog");
        }
        // Kimi：K3 系列始终开启思考、只认顶层 reasoning_effort（low/high/max）；
        // K3.2 Flash 五档 low/medium/high/xhigh/max 且可关（none）；K2.6/K2.7 是开关。
        if ("kimi".equals(family)) {
            if (org.hdsl.rescue.model.ReasoningParams.isKimiK32Flash(model)) {
                // K3.2 Flash 五档；默认可关（Kimi Code 口 effort=none 实测 0 思考），不支持的公开 API 网关由探针实测写回 false
                return new ReasoningMode("effort", true,
                        org.hdsl.rescue.model.ReasoningParams.kimiK32FlashEfforts(),
                        0, 0, "vendor", ReasoningMode.DIALECT_EFFORT);
            }
            if (org.hdsl.rescue.model.ReasoningParams.isKimiK3(model)) {
                List<String> values = declared.isEmpty()
                        ? List.of("low", "high", "max") : declared;
                return new ReasoningMode("effort", false, values, 0, 0,
                        entry == null ? "vendor" : "catalog");
            }
            return new ReasoningMode("toggle", true, List.of(), 0, 0,
                    entry == null ? "vendor" : "catalog");
        }
        // MiniMax（platform.minimax.cn）：M4/M4-Highspeed/M3.1-Flash 强制思考、
        // reasoning_effort 五档（low/medium/high/xhigh/max，默认 max）；M3 可开关
        // （adaptive/disabled），不支持深度调节；M2.x 历史模型沿用目录/通用规则。
        if ("minimax".equals(family)) {
            if (org.hdsl.rescue.model.ReasoningParams.isMinimaxForcedEffort(model)) {
                return new ReasoningMode("effort", false, minimaxEfforts(), 0, 0, "vendor");
            }
            if (org.hdsl.rescue.model.ReasoningParams.isMinimaxToggle(model)) {
                return new ReasoningMode("toggle", true, List.of(), 0, 0, "vendor");
            }
        }
        // DeepSeek 认 reasoning_effort = none/low/high/max（medium/xhigh 会被它
        // 自己映射成 low/high），所以挡位是真的能控；只有老的 reasoner 是纯思考模型。
        if ("deepseek".equals(family)) {
            if (id.contains("reasoner")) {
                return ReasoningMode.FORCED;
            }
            List<String> values = declared.isEmpty()
                    ? new java.util.ArrayList<>(List.of("none", "low", "high", "max"))
                    : new java.util.ArrayList<>(declared);
            if (!values.contains("none")) {
                values.add(0, "none");
            }
            return new ReasoningMode("effort", true, List.copyOf(values),
                    0, 0, entry == null ? "vendor" : "catalog");
        }
        // 千问优先原生 reasoning_effort（qwen4-max/35b 为 low/high/xhigh；qwen3.8 与 qwen3.6-flash 为 low/medium/xhigh）；
        // 其余老款 Qwen 才退回 thinking_budget（三档预算标签 low=4096 / medium=16384 / xhigh=262144）。
        if ("dashscope".equals(family)) {
            if (org.hdsl.rescue.model.ReasoningParams.supportsQwenEffort(model)) {
                return new ReasoningMode("effort", true,
                        org.hdsl.rescue.model.ReasoningParams.qwenEfforts(model), 0, 0, "vendor",
                        ReasoningMode.DIALECT_EFFORT);
            }
            List<String> values = List.of("low", "medium", "xhigh");
            return new ReasoningMode("effort", true, values, 0, 0,
                    entry == null ? "vendor" : "catalog", ReasoningMode.DIALECT_DASHSCOPE);
        }
        // 其余 OpenAI 兼容端点：reasoning_effort。预算类声明也按强度呈现，
        // 因为我们的编码器只对 Anthropic 发 budget_tokens。
        if ("effort".equals(kind) || "budget".equals(kind)) {
            List<String> values = "effort".equals(kind) && !declared.isEmpty()
                    ? declared : List.of("low", "medium", "high");
            return new ReasoningMode("effort", values.contains("none"), values, 0, 0, "catalog");
        }
        if ("toggle".equals(kind)) {
            return new ReasoningMode("toggle", true, List.of(), 0, 0, "catalog");
        }

        // 目录没覆盖：按家族给一个保守的默认
        if (id.startsWith("gpt-5") || id.startsWith("o1") || id.startsWith("o3") || id.startsWith("o4")) {
            // gpt-5.1 起才认 reasoning_effort=none；更早的型号只能往低档压
            boolean none = id.startsWith("gpt-5.1") || id.startsWith("gpt-5.2")
                    || id.startsWith("gpt-5.3") || id.startsWith("gpt-5.4")
                    || id.startsWith("gpt-5.5") || id.startsWith("gpt-5.6");
            return new ReasoningMode("effort", none,
                    none ? List.of("none", "minimal", "low", "medium", "high")
                            : List.of("minimal", "low", "medium", "high"), 0, 0, "builtin");
        }
        return new ReasoningMode("effort", true, List.of("low", "medium", "high"), 0, 0, "builtin");
    }

    private static Capabilities of(ChatStore.Capability saved) {
        return new Capabilities(saved.vision(), saved.files(), saved.reasoning(),
                saved.tools(), saved.maxContext(), saved.maxOutput(), saved.source());
    }

    /// MiniMax family check (any spelling or vendor prefix).
    public static boolean isMinimaxModel(@Nullable String model) {
        return model != null && model.toLowerCase(Locale.ROOT).contains("minimax");
    }

    /// MiniMax effort ladder from the official model matrix.
    public static List<String> minimaxEfforts() {
        return List.of("low", "medium", "high", "xhigh", "max");
    }

    private static Capabilities preset(String protocol, String model) {
        if (ChatEndpoints.DEEPSEEK_ANTHROPIC.equals(protocol)) {
            // 官方扩展模式：图片走 Files API，文档按抽取文本发送；服务端工具可用。
            return new Capabilities(true, false, true, true, 1_000_000, 64_000, "vendor");
        }
        if ("anthropic-messages".equals(protocol)) {
            boolean reasoning = model.contains("claude-3-7") || model.contains("claude-4")
                    || model.contains("claude-sonnet-4") || model.contains("thinking");
            // The Anthropic protocol preset only describes Claude itself. A
            // relay may serve any model over the Messages API (MiniMax-M4,
            // mimo, qwen, kimi …): those must fall through to the built-in
            // model table, or every one of them would be capped at 200K / 8K
            // with reasoning switched off.
            if (!model.toLowerCase(Locale.ROOT).contains("claude") && !model.contains("thinking")) {
                return null;
            }
            return new Capabilities(true, true, reasoning, true, 200_000,
                    reasoning ? 32_000 : 8_192, "vendor");
        }
        return null;
    }

    /// 内置的常见模型表。判据在 [ChatModelRules]：按模型 id 的词元匹配，
    /// 具体型号压过家族通配，认不出来的留给 `unknown` 由用户覆盖。
    static Capabilities knownModel(String model) {
        ChatModelRules.Result rule = ChatModelRules.resolve(model);
        if (rule == null) {
            return null;
        }
        return new Capabilities(rule.vision(), rule.files(), rule.reasoning(), rule.tools(),
                rule.maxContext(), rule.maxOutput(), "builtin");
    }

    /// 供应商协议本身对附件的限制：OpenAI completions 没有原生文档块，Anthropic 有。
    public static boolean nativeDocuments(String protocol) {
        return "anthropic-messages".equals(protocol);
    }

    public static String protocolOf(ChatStore store, DshAccount account) throws SQLException {
        ChatStore.AccountProfile profile = store.profile(account.key());
        if (profile != null && profile.protocol() != null && !profile.protocol().isBlank()) {
            return profile.protocol();
        }
        return ChatEndpoints.defaultProtocol(account);
    }
}