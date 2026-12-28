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
import com.google.gson.JsonObject;
import org.jackhuang.hmcl.dsh.DshAccount;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/// 真实调用一次模型的两类测试（入口在聊天设置 → 模型服务）：
///
/// - 对话测试：发一条「只回复 OK」，验证 key、协议、chat path 真的能跑通，
///   而不只是 `/models` 能列出来。消耗几个 token。
/// - 识图测试：把 jar 里内置的 [#PROBE_CODE] 图片发过去，让模型读出图上的数字。
///   读对了 = 确认支持图片；明确拒收/说自己不看图 = 确认不支持；其余 = 存疑。
///
/// 只在**确定**时写能力库（source=`probe`）；存疑不落库——猜错一次下一次发图就是 400。
@NotNullByDefault
public final class ChatProbeService {

    /// 内置测试图上的数字。换图时同步改这里（图和 `vision-probe.png` 一起换）。
    static final String PROBE_CODE = "7314";

    private static final String PROBE_PROMPT =
            "这张图里有一串数字。只回复你看到的数字本身，不要解释，不要加标点。";

    private static final int MAX_ANSWER = 600;

    /// 模型明确表示「看不到图」的说法。命中按不支持处理（HTTP 200 也可能这样答）。
    private static final List<String> REFUSALS = List.of(
            "无法查看", "无法看到", "看不到图", "不能查看", "不能看到图", "不支持图片", "不支持图像",
            "无法识别图片", "无法读取图片", "没有图片", "未提供图片", "没有看到图片", "无法访问图片",
            "cannot see", "can't see", "can not see", "unable to view", "unable to see",
            "don't have access to images", "do not have access to images", "not support image",
            "does not support image", "no image provided", "no image was provided",
            "i can't view", "i cannot view", "text-only");

    /// 4xx 响应里出现这些词，说明是「端点/模型不收图」，而不是 key 错了。
    private static final List<String> IMAGE_ERROR_WORDS = List.of(
            "image", "vision", "modality", "multimodal", "content type", "image_url", "unsupported");

    private final ChatStore store;
    private final Path dataDir;
    private final Map<String, ChatProtocol> protocols = Map.of(
            ChatEndpoints.OPENAI_COMPLETIONS, new OpenAiProtocol(),
            ChatEndpoints.ANTHROPIC_MESSAGES, new AnthropicProtocol(),
            ChatEndpoints.DEEPSEEK_ANTHROPIC, new DeepseekProtocol());
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(20))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public ChatProbeService(ChatStore store, Path dataDir) {
        this.store = store;
        this.dataDir = dataDir;
    }

    /// 对话测试：`model` 为空时用已拉取列表的第一个。
    public JsonObject chatTest(String accountName, @Nullable String model,
                               ChatSettings.Settings settings)
            throws ChatException, SQLException, IOException {
        return chatTest(profile(accountName, settings), model);
    }

    JsonObject chatTest(ChatEndpoints.Profile profile, @Nullable String model)
            throws ChatException, SQLException, IOException {
        String target = model != null && !model.isBlank() ? model.trim() : pickModel(profile);
        ChatProtocol protocol = protocol(profile);
        // 8 个 token 对思考模型来说全花在 reasoning 上，正文必然为空；
        // 64 够它想完再回一个 OK，同时仍然很便宜。
        ChatProtocol.ChatRequest request = new ChatProtocol.ChatRequest(target, null,
                List.of(new ChatProtocol.ChatMessage("user", "只回复两个字母：OK", List.of())),
                null, 64, null, null);
        Call call = call(protocol, profile, request);
        JsonObject json = new JsonObject();
        json.addProperty("model", target);
        json.addProperty("ok", call.error() == null);
        json.addProperty("latencyMs", call.latencyMs());
        json.addProperty("answer", call.answer());
        json.addProperty("reasoningChars", call.reasoning().length());
        json.addProperty("empty", call.answer().isBlank() && call.reasoning().isBlank());
        if (call.status() != null) {
            json.addProperty("status", call.status());
        }
        if (call.error() != null) {
            json.addProperty("error", call.error());
        }
        return json;
    }

    /// 识图测试。判定为支持/不支持时写库（source=`probe`），存疑只回结果。
    public JsonObject visionTest(String accountName, String model, ChatSettings.Settings settings)
            throws ChatException, SQLException, IOException {
        return visionTest(profile(accountName, settings), model);
    }

    JsonObject visionTest(ChatEndpoints.Profile profile, String model)
            throws ChatException, SQLException, IOException {
        String accountName = profile.accountName();
        ChatProtocol protocol = protocol(profile);
        Path image = probeImage();
        ChatProtocol.Attachment attachment = new ChatProtocol.Attachment(
                "vision-probe.png", "image/png", "image", Files.size(image), image, null);
        // 识图测试也要给思考留空间：24 个 token 会被推理吃光，正文空 = 误判成「存疑」。
        ChatProtocol.ChatRequest request = new ChatProtocol.ChatRequest(model, null,
                List.of(new ChatProtocol.ChatMessage("user", PROBE_PROMPT, List.of(attachment))),
                null, 1_024, null, null);
        Call call = call(protocol, profile, request);

        String verdict = classify(call);
        JsonObject json = new JsonObject();
        json.addProperty("model", model);
        json.addProperty("verdict", verdict);
        json.addProperty("supported", "supported".equals(verdict));
        json.addProperty("latencyMs", call.latencyMs());
        json.addProperty("answer", call.answer());
        json.addProperty("reasoningChars", call.reasoning().length());
        if (call.status() != null) {
            json.addProperty("status", call.status());
        }
        if (call.error() != null) {
            json.addProperty("error", call.error());
        }
        json.addProperty("expected", PROBE_CODE);
        if ("supported".equals(verdict) || "unsupported".equals(verdict)) {
            ChatCapabilities.Capabilities current =
                    ChatCapabilities.resolve(store, accountName, model, profile.protocol());
            ChatStore.Capability existing = store.capability(accountName, model);
            store.saveCapability(new ChatStore.Capability(accountName, model,
                    "supported".equals(verdict), current.files(), current.reasoning(),
                    current.tools(), current.maxContext(), current.maxOutput(),
                    "probe", System.currentTimeMillis(),
                    existing == null ? null : existing.reasoningModeJson()));
            json.addProperty("saved", true);
        } else {
            json.addProperty("saved", false);
        }
        return json;
    }

    /// 思考档位探测：真实发几次最小请求，确定这个端点/模型真正接受哪一种
    /// 思考字段（方言）以及哪些档位，把结论写成统一的档位声明
    /// （`chat_model_capability.reasoning_mode_json`，source=probe）。
    /// 与识图测试同一原则：只有明确测出「哪种字段真的让模型产出思考」才写库，
    /// 猜不出就只回结果、不动声明。
    public JsonObject reasoningTest(String accountName, String model, ChatSettings.Settings settings)
            throws ChatException, SQLException, IOException {
        return reasoningTest(profile(accountName, settings), model);
    }

    JsonObject reasoningTest(ChatEndpoints.Profile profile, String model)
            throws ChatException, SQLException, IOException {
        return reasoningTest(profile, model, null);
    }

    private JsonObject reasoningTest(ChatEndpoints.Profile profile, String model, @Nullable Batch batch)
            throws ChatException, SQLException, IOException {
        String accountName = profile.accountName();
        ChatProtocol protocol = protocol(profile);
        JsonObject json = new JsonObject();
        json.addProperty("model", model);
        boolean anthropic = protocol instanceof AnthropicProtocol
                || ChatEndpoints.ANTHROPIC_MESSAGES.equals(profile.protocol());
        if (!(protocol instanceof OpenAiProtocol) && !anthropic) {
            addReasoningDetails(json, "", "none", false, List.of(), List.of());
            json.addProperty("verdict", "skipped");
            json.addProperty("saved", false);
            json.addProperty("error", "该协议使用固定的思考参数，无需探测");
            return json;
        }

        List<Trial> trials = new ArrayList<>();
        String dialect = "";
        String kind = "none";
        boolean canDisable = false;
        List<String> efforts = List.of();
        // 官方 MiniMax 的 Anthropic 兼容接口（M4/M3.1-Flash 强制思考用
        // output_config.effort；M3 用 thinking.type=adaptive/disabled）。
        boolean minimaxToggle = org.hdsl.rescue.model.ReasoningParams.isMinimaxToggle(model);

        // 0) 基线对照：不带任何思考字段。DeepSeek 官方、GLM-5.4、Kimi K3 等
        //    模型默认就思考——没有这个对照，「发了字段后仍有思考」会把所有
        //    默认思考模型误判成百炼方言（7 个模型全被判成 dashscope）。
        Trial baseline = probeCall(profile, protocol, model, batch,
                "baseline（不带思考字段）", new JsonObject());
        trials.add(baseline);
        boolean defaultThinking = baseline.reasoned();
        if (baselineShouldAbort(baseline)) {
            addReasoningDetails(json, "", "none", false, List.of(), trials);
            json.addProperty("defaultThinking", false);
            json.addProperty("verdict", "error");
            json.addProperty("saved", false);
            json.addProperty("error", baseline.error() == null ? "基线请求未成功" : baseline.error());
            return json;
        }

        if (!defaultThinking) {
            // 模型默认不思考：发字段后产出思考才是字段生效的证据。

            if (anthropic) {
                // Anthropic Messages：先试 MiniMax 的 output_config.effort，
                // 再试 adaptive 开关，最后才试 Claude 的 enabled+budget_tokens。
                Trial ocTrial = probeCall(profile, protocol, model, batch,
                        "output_config.effort=low", outputConfigBody("low"));
                trials.add(ocTrial);
                if (ocTrial.reasoned()) {
                    dialect = ChatCapabilities.ReasoningMode.DIALECT_OUTPUT_CONFIG_EFFORT;
                    kind = "effort";
                    canDisable = false;
                    efforts = probeOutputConfigEfforts(profile, protocol, model, batch, trials);
                }
            } else {
                // 1) 优先原生 reasoning_effort（用户拍板：能用 reasoning_effort 就不用 thinking_budget；
                //    百炼官方规定两者互斥不可同发）。探测顺序也严格先 effort 后 budget。
                {
                    List<String> accepted = new ArrayList<>();
                    for (String effort : EFFORT_LEVELS) {
                        JsonObject body = new JsonObject();
                        body.addProperty("reasoning_effort", effort);
                        Trial t = probeCall(profile, protocol, model, batch, "reasoning_effort=" + effort, body);
                        trials.add(t);
                        if (t.reasoned()) {
                            accepted.add(effort);
                        } else if (effort.equals("low") && !t.accepted()) {
                            break; // reasoning_effort 字段被拒（400），退回 thinking_budget 预算探测
                        }
                    }
                    if (!accepted.isEmpty()) {
                        dialect = ChatCapabilities.ReasoningMode.DIALECT_EFFORT;
                        kind = "effort";
                        efforts = List.copyOf(accepted);
                        JsonObject off = new JsonObject();
                        off.addProperty("reasoning_effort", "none");
                        Trial offTrial = probeCall(profile, protocol, model, batch, "reasoning_effort=none", off);
                        trials.add(offTrial);
                        canDisable = offTrial.accepted() && offTrial.silent();
                    }
                }

                // 2) 仅在 reasoning_effort 不可用时才退回百炼 thinking_budget 预算方言
                if (dialect.isEmpty()) {
                    JsonObject dsBudget = new JsonObject();
                    dsBudget.addProperty("enable_thinking", true);
                    dsBudget.addProperty("thinking_budget", 4_096);
                    Trial dsTrial = probeCall(profile, protocol, model, batch, "enable_thinking + thinking_budget", dsBudget);
                    trials.add(dsTrial);
                    if (dsTrial.reasoned()) {
                        dialect = ChatCapabilities.ReasoningMode.DIALECT_DASHSCOPE;
                        kind = "effort";
                        efforts = List.of("low", "medium", "xhigh");
                        JsonObject off = new JsonObject();
                        off.addProperty("enable_thinking", false);
                        Trial offTrial = probeCall(profile, protocol, model, batch, "enable_thinking=false", off);
                        trials.add(offTrial);
                        canDisable = offTrial.accepted() && offTrial.silent();
                    }
                }

                // 3) 百炼开关：只有 enable_thinking（不带 budget）
                if (dialect.isEmpty()) {
                    JsonObject toggle = new JsonObject();
                    toggle.addProperty("enable_thinking", true);
                    Trial t = probeCall(profile, protocol, model, batch, "enable_thinking", toggle);
                    trials.add(t);
                    if (t.reasoned()) {
                        dialect = ChatCapabilities.ReasoningMode.DIALECT_DASHSCOPE_TOGGLE;
                        kind = "toggle";
                        JsonObject off = new JsonObject();
                        off.addProperty("enable_thinking", false);
                        Trial offTrial = probeCall(profile, protocol, model, batch, "enable_thinking=false", off);
                        trials.add(offTrial);
                        canDisable = offTrial.accepted() && offTrial.silent();
                    }
                }

                // 4) thinking.type 开关（智谱 / Kimi K2 等）
                if (dialect.isEmpty()) {
                    Trial t = probeCall(profile, protocol, model, batch,
                            "thinking.type=enabled", thinkingBody("enabled"));
                    trials.add(t);
                    if (t.reasoned()) {
                        dialect = ChatCapabilities.ReasoningMode.DIALECT_THINKING;
                        Trial offTrial = probeCall(profile, protocol, model, batch,
                                "thinking.type=disabled", thinkingBody("disabled"));
                        trials.add(offTrial);
                        canDisable = offTrial.accepted() && offTrial.silent();
                        kind = canDisable ? "toggle" : "forced";
                    }
                }
            }

            if (anthropic && dialect.isEmpty()) {
                // thinking.type = adaptive / disabled（MiniMax M3 的开关语法）。
                Trial adaptive = probeCall(profile, protocol, model, batch,
                        "thinking.type=adaptive", thinkingBody("adaptive"));
                trials.add(adaptive);
                if (adaptive.reasoned()) {
                    dialect = ChatCapabilities.ReasoningMode.DIALECT_ADAPTIVE_THINKING;
                    kind = "toggle";
                    Trial offTrial = probeCall(profile, protocol, model, batch,
                            "thinking.type=disabled", thinkingBody("disabled"));
                    trials.add(offTrial);
                    canDisable = offTrial.accepted() && offTrial.silent();
                }
            }
            if (anthropic && dialect.isEmpty()) {
                // Claude 扩展思考：thinking.type=enabled + budget_tokens。
                Trial budgetTrial = probeCall(profile, protocol, model, batch,
                        "thinking.type=enabled + budget_tokens", anthropicBudgetBody(1_024));
                trials.add(budgetTrial);
                if (budgetTrial.reasoned()) {
                    dialect = ChatCapabilities.ReasoningMode.DIALECT_ANTHROPIC_BUDGET;
                    kind = "budget";
                    canDisable = false;
                }
            }
        } else {
            // 模型默认就思考：只能靠「哪个字段真的能把思考关掉」来认方言；
            // 关不掉的是强制思考模型，再用「哪个字段被端点接受」来区分。
            if (anthropic) {
                Trial thinkOff = probeCall(profile, protocol, model, batch,
                        "thinking.type=disabled", thinkingBody("disabled"));
                trials.add(thinkOff);
                if (thinkOff.accepted() && thinkOff.silent()) {
                    // MiniMax 的 adaptive/disabled 才是 adaptive-thinking；Kimi 老 K3 等标准
                    // enabled/disabled 开关标记为 thinking 方言（adaptive 标签会让「开」发 adaptive 而非 enabled）。
                    dialect = org.hdsl.rescue.model.ReasoningParams.isMinimaxModel(model)
                            ? ChatCapabilities.ReasoningMode.DIALECT_ADAPTIVE_THINKING
                            : ChatCapabilities.ReasoningMode.DIALECT_THINKING;
                    kind = "toggle";
                    canDisable = true;
                }
                if (dialect.isEmpty()) {
                    // MiniMax M4/M3.1-Flash 或 Kimi K3.2/K3.1（Kimi Code 的 Anthropic 口）：
                    // 用 output_config.effort 调深度。MiniMax 不可关；Kimi 的 Anthropic 口
                    // 不吃 thinking.type=disabled（400），但 output_config.effort=none 能关。
                    Trial ocTrial = probeCall(profile, protocol, model, batch,
                            "output_config.effort=low", outputConfigBody("low"));
                    trials.add(ocTrial);
                    if (ocTrial.accepted()) {
                        dialect = ChatCapabilities.ReasoningMode.DIALECT_OUTPUT_CONFIG_EFFORT;
                        kind = "effort";
                        Trial ocNone = probeCall(profile, protocol, model, batch,
                                "output_config.effort=none", outputConfigBody("none"));
                        trials.add(ocNone);
                        canDisable = ocNone.accepted() && ocNone.silent();
                        efforts = probeOutputConfigEfforts(profile, protocol, model, batch, trials);
                    }
                }
                if (dialect.isEmpty()) {
                    Trial budgetTrial = probeCall(profile, protocol, model, batch,
                            "thinking.type=enabled + budget_tokens", anthropicBudgetBody(1_024));
                    trials.add(budgetTrial);
                    if (budgetTrial.accepted()) {
                        dialect = ChatCapabilities.ReasoningMode.DIALECT_ANTHROPIC_BUDGET;
                        kind = "budget";
                        canDisable = false;
                    }
                }
            } else {
                JsonObject effortNone = new JsonObject();
                effortNone.addProperty("reasoning_effort", "none");
                Trial noneTrial = probeCall(profile, protocol, model, batch, "reasoning_effort=none", effortNone);
                trials.add(noneTrial);
                if (noneTrial.accepted() && noneTrial.silent()) {
                    dialect = ChatCapabilities.ReasoningMode.DIALECT_EFFORT;
                    kind = minimaxToggle ? "toggle" : "effort";
                    canDisable = true;
                }

                Trial enableOff = null;
                if (dialect.isEmpty()) {
                    JsonObject off = new JsonObject();
                    off.addProperty("enable_thinking", false);
                    enableOff = probeCall(profile, protocol, model, batch, "enable_thinking=false", off);
                    trials.add(enableOff);
                    if (enableOff.accepted() && enableOff.silent()) {
                        canDisable = true;
                        // 先确认 reasoning_effort 是否被端点原生接受，能用则优先 effort 方言
                        Trial effLow = probeCall(profile, protocol, model, batch,
                                "reasoning_effort=low", effortBody("low"));
                        trials.add(effLow);
                        if (effLow.accepted()) {
                            dialect = ChatCapabilities.ReasoningMode.DIALECT_EFFORT;
                            kind = "effort";
                            efforts = probeEfforts(profile, protocol, model, batch, trials);
                        } else {
                            dialect = ChatCapabilities.ReasoningMode.DIALECT_DASHSCOPE;
                            kind = "effort";
                            efforts = List.of("low", "medium", "xhigh");
                        }
                    }
                }

                Trial thinkOff = null;
                if (dialect.isEmpty()) {
                    thinkOff = probeCall(profile, protocol, model, batch,
                            "thinking.type=disabled", thinkingBody("disabled"));
                    trials.add(thinkOff);
                    if (thinkOff.accepted() && thinkOff.silent()) {
                        // MiniMax（含百炼转售的 MiniMax/*）的 OpenAI 兼容口只认
                        // adaptive/disabled；记成 adaptive-thinking，发送侧才会在
                        // 「开」时用 adaptive 而不是 Claude/智谱的 enabled（会 400）。
                        dialect = org.hdsl.rescue.model.ReasoningParams.isMinimaxModel(model)
                                ? ChatCapabilities.ReasoningMode.DIALECT_ADAPTIVE_THINKING
                                : ChatCapabilities.ReasoningMode.DIALECT_THINKING;
                        kind = "toggle";
                        canDisable = true;
                    }
                }

                // 强制思考（关不掉）：用「哪个档位字段被接受」区分方言；都被拒时
                // 再看非法值是否被端点校验（400）。
                if (dialect.isEmpty()) {
                    Trial effortLow = probeCall(profile, protocol, model, batch,
                            "reasoning_effort=low", effortBody("low"));
                    trials.add(effortLow);
                    if (effortLow.accepted()) {
                        dialect = ChatCapabilities.ReasoningMode.DIALECT_EFFORT;
                        kind = "effort";
                        efforts = probeEfforts(profile, protocol, model, batch, trials);
                    }
                }
                if (dialect.isEmpty()) {
                    boolean effortValidated = noneTrial.status() != null && noneTrial.status() == 400
                            && mentionsField(noneTrial.error(), "reasoning_effort");
                    boolean thinkingValidated = thinkOff != null && thinkOff.status() != null
                            && thinkOff.status() == 400 && mentionsField(thinkOff.error(), "thinking");
                    boolean dashscopeValidated = enableOff != null && enableOff.status() != null
                            && enableOff.status() == 400
                            && (mentionsField(enableOff.error(), "enable_thinking")
                                    || mentionsField(enableOff.error(), "thinking_budget"));
                    if (!effortValidated) {
                        Trial invalid = probeCall(profile, protocol, model, batch,
                                "reasoning_effort=<invalid>", effortBody("__hdsl_invalid__"));
                        trials.add(invalid);
                        effortValidated = invalid.status() != null && invalid.status() == 400
                                && mentionsField(invalid.error(), "reasoning_effort");
                    }
                    if (!thinkingValidated) {
                        Trial invalid = probeCall(profile, protocol, model, batch,
                                "thinking.type=<invalid>", thinkingBody("__hdsl_invalid__"));
                        trials.add(invalid);
                        thinkingValidated = invalid.status() != null && invalid.status() == 400
                                && mentionsField(invalid.error(), "thinking");
                    }
                    int validated = (effortValidated ? 1 : 0) + (thinkingValidated ? 1 : 0)
                            + (dashscopeValidated ? 1 : 0);
                    if (validated == 1) {
                        if (thinkingValidated) {
                            dialect = ChatCapabilities.ReasoningMode.DIALECT_THINKING;
                            kind = "forced";
                        } else if (effortValidated) {
                            dialect = ChatCapabilities.ReasoningMode.DIALECT_EFFORT;
                            kind = "effort";
                        } else {
                            dialect = ChatCapabilities.ReasoningMode.DIALECT_DASHSCOPE;
                            kind = "effort";
                            efforts = List.of("low", "medium", "xhigh");
                        }
                    }
                    canDisable = false;
                }
            }

            // 已确定方言后，探测它支持的档位（强制思考模型无法用「有无思考」判断，
            // 只看端点是否接受该档位）。
            if (ChatCapabilities.ReasoningMode.DIALECT_EFFORT.equals(dialect) && efforts.isEmpty()
                    && !"toggle".equals(kind)) {
                efforts = probeEfforts(profile, protocol, model, batch, trials);
            } else if (ChatCapabilities.ReasoningMode.DIALECT_THINKING.equals(dialect) && efforts.isEmpty()
                    && !"toggle".equals(kind)
                    && org.hdsl.rescue.model.ReasoningParams.supportsZhipuEffort(model)) {
                // 智谱 GLM-5.2+：thinking.type 开关 + reasoning_effort 强度。只有端点
                // 校验 reasoning_effort 时才把它列进档位（避免把忽略未知字段的端点误标）。
                // 其它 thinking 方言模型（如 MiniMax M3）不支持深度调节，不能无差别补档。
                Trial invalidTrial = probeCall(profile, protocol, model, batch,
                        "reasoning_effort=<invalid>", effortBody("__hdsl_invalid__"));
                trials.add(invalidTrial);
                if (invalidTrial.status() != null && invalidTrial.status() == 400) {
                    List<String> accepted = probeEfforts(profile, protocol, model, batch, trials);
                    efforts = accepted;
                    if (!efforts.isEmpty()) {
                        kind = "effort";
                    }
                }
            }
        }

        json.addProperty("defaultThinking", defaultThinking);
        // 强制思考特例只保留 MiniMax（M4/M3.1-Flash 发 effort=none 会 400）；
        // Kimi K3.2 Flash 等模型一律以探针实测为准：此前 92e7db7b 把 K3.2 一并强制改回 false，
        // 导致探针明明测出 output_config.effort=none 能 0 思考关闭、写库却又覆盖成不可关。
        if (canDisable && org.hdsl.rescue.model.ReasoningParams.isMinimaxForcedEffort(model)) {
            canDisable = false;
            kind = "effort";
            if (efforts.isEmpty()) {
                efforts = ChatCapabilities.minimaxEfforts();
            }
        }

        if ("effort".equals(kind) && !efforts.isEmpty()) {
            ChatCapabilities.ReasoningMode normalized = ChatCapabilities.normalizeVendorEffortLadder(
                    model, new ChatCapabilities.ReasoningMode(kind, canDisable, efforts, 0, 0, "probe", dialect));
            efforts = normalized.efforts();
        }
        addReasoningDetails(json, dialect, kind, canDisable, efforts, trials);

        if (!dialect.isEmpty()) {
            if (batch != null) {
                batch.checkCancelled();
            }
            ChatCapabilities.Capabilities current =
                    ChatCapabilities.resolve(store, accountName, model, profile.protocol());
            ChatCapabilities.ReasoningMode declared = new ChatCapabilities.ReasoningMode(
                    kind, canDisable, efforts, 0, 0, "probe", dialect);
            store.saveCapability(new ChatStore.Capability(accountName, model,
                    current.vision(), current.files(), true, current.tools(),
                    current.maxContext(), current.maxOutput(),
                    "probe", System.currentTimeMillis(),
                    declared.toJson().toString()));
            // 重新探测成功：清掉运行时健康里的连续 miss 记录（声明已刷新，
            // 之前的失效标记作废）。
            store.clearReasoningHealth(accountName, model);
            json.addProperty("verdict", "probed");
            json.addProperty("saved", true);
        } else if (trials.stream().noneMatch(Trial::accepted)) {
            String failure = "所有探测请求均失败";
            for (Trial trial : trials) {
                if (trial.error() != null) {
                    failure = trial.error();
                    break;
                }
            }
            json.addProperty("verdict", "error");
            json.addProperty("saved", false);
            json.addProperty("error", failure);
        } else {
            json.addProperty("verdict", "unsupported");
            json.addProperty("saved", false);
        }
        return json;
    }

    private static boolean baselineShouldAbort(Trial baseline) {
        if (baseline.accepted()) {
            return false;
        }
        Integer status = baseline.status();
        return status == null || (status != 400 && status != 422);
    }

    /// Effort ladder tried during probing, lowest to highest (includes xhigh:
    /// MiniMax M4/M3.1-Flash and GLM-5.2+ accept it).
    private static final List<String> EFFORT_LEVELS =
            List.of("low", "medium", "high", "xhigh", "max");

    private static JsonObject thinkingBody(String type) {
        JsonObject thinking = new JsonObject();
        thinking.addProperty("type", type);
        JsonObject body = new JsonObject();
        body.add("thinking", thinking);
        return body;
    }

    private static JsonObject outputConfigBody(String effort) {
        JsonObject config = new JsonObject();
        config.addProperty("effort", effort);
        JsonObject body = new JsonObject();
        body.add("output_config", config);
        return body;
    }

    private static JsonObject anthropicBudgetBody(int budget) {
        JsonObject thinking = new JsonObject();
        thinking.addProperty("type", "enabled");
        thinking.addProperty("budget_tokens", budget);
        JsonObject body = new JsonObject();
        body.add("thinking", thinking);
        return body;
    }

    private static JsonObject effortBody(String effort) {
        JsonObject body = new JsonObject();
        body.addProperty("reasoning_effort", effort);
        return body;
    }

    private List<String> probeEfforts(ChatEndpoints.Profile profile, ChatProtocol protocol,
                                      String model, @Nullable Batch batch, List<Trial> trials) {
        List<String> accepted = new ArrayList<>();
        for (String effort : EFFORT_LEVELS) {
            Trial t = probeCall(profile, protocol, model, batch,
                    "reasoning_effort=" + effort, effortBody(effort));
            trials.add(t);
            if (t.accepted()) {
                accepted.add(effort);
            }
        }
        return List.copyOf(accepted);
    }

    private List<String> probeOutputConfigEfforts(ChatEndpoints.Profile profile, ChatProtocol protocol,
                                                  String model, @Nullable Batch batch, List<Trial> trials) {
        List<String> accepted = new ArrayList<>();
        for (String effort : EFFORT_LEVELS) {
            Trial t = probeCall(profile, protocol, model, batch,
                    "output_config.effort=" + effort, outputConfigBody(effort));
            trials.add(t);
            if (t.accepted()) {
                accepted.add(effort);
            }
        }
        return List.copyOf(accepted);
    }

    private static boolean mentionsField(@Nullable String error, String field) {
        return error != null && error.toLowerCase(Locale.ROOT).contains(field.toLowerCase(Locale.ROOT));
    }

    private static void addReasoningDetails(JsonObject json, String dialect, String kind,
                                            boolean canDisable, List<String> efforts, List<Trial> trials) {
        json.addProperty("dialect", dialect);
        json.addProperty("kind", kind);
        json.addProperty("canDisable", canDisable);
        JsonArray effortArray = new JsonArray();
        efforts.forEach(effortArray::add);
        json.add("efforts", effortArray);
        JsonArray trialArray = new JsonArray();
        for (Trial trial : trials) {
            JsonObject item = new JsonObject();
            item.addProperty("label", trial.label());
            item.addProperty("accepted", trial.accepted());
            item.addProperty("reasoned", trial.reasoned());
            item.addProperty("reasoningChars", trial.reasoningChars());
            if (trial.reasoningTokens() >= 0) {
                item.addProperty("reasoningTokens", trial.reasoningTokens());
            }
            item.addProperty("answer", trial.answer());
            item.addProperty("latencyMs", trial.latencyMs());
            if (trial.status() != null) {
                item.addProperty("status", trial.status());
            }
            if (trial.error() != null) {
                item.addProperty("error", trial.error());
            }
            trialArray.add(item);
        }
        json.add("trials", trialArray);
    }

    /// 只探测看起来是聊天/文本的模型：图像、语音、视频、embedding、rerank、
    /// OCR、翻译、实时语音这些模型发 chat completions 只会 400 或超时，白白
    /// 烧掉一轮请求。规则保守（只排除明确非聊天的名字），认不出的照样探测。
    static boolean looksLikeChatModel(String model) {
        if (model == null || model.isBlank()) {
            return false;
        }
        String id = model.toLowerCase(Locale.ROOT);
        int slash = id.lastIndexOf('/');
        String bare = slash >= 0 ? id.substring(slash + 1) : id;
        if (bare.contains("embedding") || bare.contains("rerank") || bare.contains("moderation")) {
            return false;
        }
        if (bare.startsWith("tts") || bare.contains("-tts-") || bare.endsWith("-tts")
                || bare.startsWith("asr") || bare.contains("-asr-") || bare.endsWith("-asr")
                || bare.contains("livetranslate") || bare.contains("realtime")) {
            return false;
        }
        if (bare.contains("image") || bare.contains("video") || bare.contains("video-")
                || bare.contains("wan") || bare.startsWith("z-image") || bare.startsWith("cogview")
                || bare.startsWith("cogvideo") || bare.contains("sora") || bare.contains("seedream")
                || bare.contains("seedance") || bare.contains("kling") || bare.contains("hailuo")
                || bare.contains("speech")) {
            return false;
        }
        // MiniMax 视频系列（MiniMax-H3*）与语音模型不是聊天模型。
        if (bare.startsWith("minimax-h3") || bare.startsWith("minimax-h2")) {
            return false;
        }
        if (bare.contains("ocr") || bare.contains("audio") || bare.contains("voiceclone")
                || bare.contains("voicedesign") || bare.contains("s2s") || bare.contains("character")
                || bare.contains("intent") || bare.contains("deep-research")) {
            return false;
        }
        if (bare.equals("auto") || bare.equals("happywan") || bare.startsWith("gui-plus")
                || bare.contains("decision-model") || bare.startsWith("qwen-mt")
                || bare.contains("mt-uni") || bare.contains("translate")) {
            return false;
        }
        return true;
    }

    /// 一个账户的批量思考档位探测：逐个模型调用 [#reasoningTest]，把进度与
    /// 每个模型的结果留在内存里（重启即丢，不持久化——结果本身已经写进
    /// chat_model_capability）。同一账户同时只允许一个批次。
    public static final class Batch {
        private final String accountName;
        private final List<String> models;
        private final Map<String, JsonObject> results = new java.util.LinkedHashMap<>();
        private final java.util.Set<java.util.concurrent.CompletableFuture<?>> requests =
                java.util.concurrent.ConcurrentHashMap.newKeySet();
        private final java.util.Set<InputStream> responseBodies =
                java.util.concurrent.ConcurrentHashMap.newKeySet();
        private volatile List<java.util.concurrent.Future<?>> jobs = List.of();
        private volatile int done;
        private volatile boolean finished;
        private volatile boolean cancelled;
        private final long startedAt = System.currentTimeMillis();
        private volatile long finishedAt;

        Batch(String accountName, List<String> models) {
            this.accountName = accountName;
            this.models = List.copyOf(models);
        }

        public String accountName() {
            return accountName;
        }

        public List<String> models() {
            return models;
        }

        public int done() {
            return done;
        }

        public int total() {
            return models.size();
        }

        public boolean finished() {
            return finished;
        }

        public synchronized void cancel() {
            if (finished) {
                return;
            }
            cancelled = true;
            for (java.util.concurrent.Future<?> job : jobs) {
                job.cancel(true);
            }
            for (java.util.concurrent.CompletableFuture<?> request : requests) {
                request.cancel(true);
            }
            for (InputStream body : responseBodies) {
                closeQuietly(body);
            }
        }

        public boolean cancelled() {
            return cancelled;
        }

        void checkCancelled() {
            if (cancelled) {
                throw new java.util.concurrent.CancellationException("探测已取消");
            }
        }

        void jobs(List<java.util.concurrent.Future<?>> jobs) {
            this.jobs = List.copyOf(jobs);
            if (cancelled) {
                for (java.util.concurrent.Future<?> job : jobs) {
                    job.cancel(true);
                }
            }
        }

        void track(java.util.concurrent.CompletableFuture<?> request) {
            requests.add(request);
            if (cancelled && requests.remove(request)) {
                request.cancel(true);
                checkCancelled();
            }
            try {
                checkCancelled();
            } catch (java.util.concurrent.CancellationException e) {
                requests.remove(request);
                request.cancel(true);
                throw e;
            }
        }

        void untrack(java.util.concurrent.CompletableFuture<?> request) {
            requests.remove(request);
        }

        void track(InputStream body) {
            responseBodies.add(body);
            if (cancelled && responseBodies.remove(body)) {
                closeQuietly(body);
            }
            try {
                checkCancelled();
            } catch (java.util.concurrent.CancellationException e) {
                responseBodies.remove(body);
                closeQuietly(body);
                throw e;
            }
        }

        void untrack(InputStream body) {
            responseBodies.remove(body);
        }

        public synchronized JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("account", accountName);
            o.addProperty("total", models.size());
            o.addProperty("done", done);
            o.addProperty("finished", finished);
            o.addProperty("cancelled", cancelled);
            o.addProperty("startedAt", startedAt);
            if (finishedAt > 0) {
                o.addProperty("finishedAt", finishedAt);
            }
            JsonArray items = new JsonArray();
            for (JsonObject result : results.values()) {
                items.add(result);
            }
            o.add("results", items);
            return o;
        }

        synchronized void record(JsonObject result) {
            results.put(result.has("model") ? result.get("model").getAsString() : "#" + done, result);
            done++;
        }

        synchronized void markFinished() {
            finished = true;
            finishedAt = System.currentTimeMillis();
        }

        private static void closeQuietly(InputStream body) {
            try {
                body.close();
            } catch (IOException ignored) {
            }
        }
    }

    /// 批量思考档位探测同时测试的模型数。大规模思考参数实测（例如百炼一整页模型）
    /// 大多是推理思考延迟，IO 等待为主，提到 10 路并发可显著缩短总耗时。
    static final int BATCH_CONCURRENCY = 10;

    /// 批量探测的任务表：账户名 → 当前批次。
    private final Map<String, Batch> batches = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ExecutorService batchPool =
            java.util.concurrent.Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "chat-reasoning-batch");
                thread.setDaemon(true);
                return thread;
            });

    /// 当前批次状态；没有跑过返回 null。
    public @Nullable Batch batch(String accountName) {
        return batches.get(accountName);
    }

    /// 启动一个账户所有（可聊天的）模型的批量探测。返回批次快照。
    /// `models` 为空时从账户的模型列表与默认模型推导。
    public Batch startBatch(String accountName, List<String> models, ChatSettings.Settings settings)
            throws ChatException, SQLException, IOException {
        return startBatch(profile(accountName, settings), models);
    }

    /// Package-private form: tests drive it with a fake profile directly.
    Batch startBatch(ChatEndpoints.Profile profile, List<String> models) throws ChatException {
        String accountName = profile.accountName();
        List<String> targets = new ArrayList<>();
        if (models != null && !models.isEmpty()) {
            targets.addAll(models);
        } else {
            targets.addAll(profile.models());
            if (targets.isEmpty()) {
                DshAccount account = ChatEndpoints.account(accountName);
                if (account != null && account.model() != null && !account.model().isBlank()) {
                    targets.add(account.model());
                }
            }
        }
        java.util.Set<String> chatModels = new java.util.LinkedHashSet<>();
        for (String m : targets) {
            if (looksLikeChatModel(m)) chatModels.add(m);
        }
        Batch batch = new Batch(profile.accountName(), new ArrayList<>(chatModels));
        synchronized (batches) {
            Batch previous = batches.get(accountName);
            if (previous != null && !previous.finished()) {
                throw new ChatException(409, "reasoning_batch_running", "该来源已有探测任务，请先等待完成或取消");
            }
            batches.put(accountName, batch);
        }
        batchPool.execute(() -> {
            try {
                protocol(profile);
            } catch (ChatException e) {
                for (String model : batch.models()) {
                    batch.record(errorResult(model, e));
                }
                batch.markFinished();
                return;
            }
            // 每个模型单独发 1~10 个小请求；并发 10 个模型，长列表不至于要等半小时。
            java.util.concurrent.ExecutorService workers =
                    java.util.concurrent.Executors.newFixedThreadPool(BATCH_CONCURRENCY, runnable -> {
                        Thread t = new Thread(runnable, "chat-reasoning-batch-worker");
                        t.setDaemon(true);
                        return t;
                    });
            try {
                List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
                for (String model : batch.models()) {
                    futures.add(workers.submit(() -> {
                        if (batch.cancelled()) return;
                        try {
                            JsonObject result = reasoningTest(profile, model, batch);
                            if (!batch.cancelled()) {
                                batch.record(result);
                            }
                        } catch (java.util.concurrent.CancellationException e) {
                            // 取消只保留已经完成的模型结果。
                        } catch (ChatException | SQLException | IOException | RuntimeException e) {
                            if (!batch.cancelled()) {
                                batch.record(errorResult(model, e));
                            }
                        }
                    }));
                }
                batch.jobs(futures);
                for (java.util.concurrent.Future<?> future : futures) {
                    try {
                        future.get();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        batch.cancel();
                    } catch (ExecutionException | java.util.concurrent.CancellationException ignored) {
                    }
                }
            } finally {
                workers.shutdownNow();
                batch.markFinished();
            }
        });
        return batch;
    }

    private static JsonObject errorResult(String model, Exception error) {
        JsonObject result = new JsonObject();
        result.addProperty("model", model);
        result.addProperty("verdict", "error");
        result.addProperty("error", error.getMessage() == null ? error.toString() : error.getMessage());
        return result;
    }

    private static final String REASONING_PROBE_PROMPT =
            "一个笼子里有鸡和兔共 7 只，脚共 20 只。鸡和兔各有几只？请思考后只回复两个数字，用逗号分隔。";

    private static final int REASONING_PROBE_MAX_TOKENS = 1_024;

    /// 一次探测调用的结果。`accepted` 表示 HTTP 2xx 且流读完；
    /// `reasoned` 表示这次响应里真的产出了思考文本。
    private record Trial(String label, @Nullable Integer status, int reasoningChars,
                         String answer, boolean accepted, @Nullable String error,
                         long latencyMs, int reasoningTokens) {
        boolean reasoned() {
            // 有的端点把思考写进正文（MiniMax coding-plan 的 M3/M2.x：
            // reasoning_content 恒空，usage 里却有 reasoning_tokens），
            // 单看 reasoningChars 会把它们误判成「没思考」。
            return accepted && (reasoningChars > 0 || reasoningTokens > 0);
        }

        /// 「思考真的关掉了」的证据：既没有思考文本，也没有思考 token。
        boolean silent() {
            return reasoningChars == 0 && reasoningTokens <= 0;
        }
    }

    private Trial probeCall(ChatEndpoints.Profile profile, ChatProtocol protocol,
                            String model, @Nullable Batch batch, String label, JsonObject extra) {
        if (batch != null) {
            batch.checkCancelled();
        }
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("stream", true);
        boolean anthropic = protocol instanceof AnthropicProtocol
                || ChatEndpoints.ANTHROPIC_MESSAGES.equals(profile.protocol());
        if (!anthropic) {
            JsonObject streamOptions = new JsonObject();
            streamOptions.addProperty("include_usage", true);
            body.add("stream_options", streamOptions);
        }
        body.addProperty("max_tokens", REASONING_PROBE_MAX_TOKENS);
        com.google.gson.JsonArray messages = new com.google.gson.JsonArray();
        JsonObject message = new JsonObject();
        message.addProperty("role", "user");
        message.addProperty("content", REASONING_PROBE_PROMPT);
        messages.add(message);
        body.add("messages", messages);
        for (Map.Entry<String, com.google.gson.JsonElement> entry : extra.entrySet()) {
            body.add(entry.getKey(), entry.getValue());
        }
        long start = System.currentTimeMillis();
        HttpRequest httpRequest;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(java.net.URI.create(profile.chatUri().toString()))
                    .timeout(Duration.ofMinutes(2))
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .header("User-Agent", org.jackhuang.hmcl.Metadata.NAME + "/" + org.jackhuang.hmcl.Metadata.VERSION)
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
            ChatEndpoints.applyAuth(builder, profile);
            httpRequest = builder.build();
        } catch (RuntimeException e) {
            return new Trial(label, null, 0, "", false, "请求构造失败：" + message(e),
                    System.currentTimeMillis() - start, -1);
        }
        Collector sink = new Collector();
        int status = -1;
        java.util.concurrent.CompletableFuture<HttpResponse<InputStream>> pending =
                client.sendAsync(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
        if (batch != null) {
            batch.track(pending);
        }
        try {
            HttpResponse<InputStream> response = pending.get(120, TimeUnit.SECONDS);
            status = response.statusCode();
            if (status < 200 || status >= 300) {
                String text;
                try (InputStream errorBody = response.body()) {
                    if (batch != null) {
                        batch.track(errorBody);
                    }
                    try {
                        text = new String(errorBody.readNBytes(8192), StandardCharsets.UTF_8)
                                .replaceAll("\\s+", " ").trim();
                    } finally {
                        if (batch != null) {
                            batch.untrack(errorBody);
                        }
                    }
                }
                return new Trial(label, status, 0, "", false, truncate(text),
                        System.currentTimeMillis() - start, -1);
            }
            try (InputStream responseBody = response.body()) {
                if (batch != null) {
                    batch.track(responseBody);
                }
                try {
                    protocol.read(responseBody, sink);
                } finally {
                    if (batch != null) {
                        batch.untrack(responseBody);
                    }
                }
            }
        } catch (TimeoutException e) {
            if (batch != null) batch.checkCancelled();
            pending.cancel(true);
            return new Trial(label, null, 0, sink.text(), false, "探测超时（120s）",
                    System.currentTimeMillis() - start, sink.reasoningTokens());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (batch != null) batch.checkCancelled();
            pending.cancel(true);
            return new Trial(label, null, 0, sink.text(), false, "探测被打断",
                    System.currentTimeMillis() - start, sink.reasoningTokens());
        } catch (ExecutionException e) {
            if (batch != null) batch.checkCancelled();
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return new Trial(label, null, 0, sink.text(), false, "请求失败：" + message(cause),
                    System.currentTimeMillis() - start, sink.reasoningTokens());
        } catch (IOException e) {
            if (batch != null) batch.checkCancelled();
            return new Trial(label, status < 0 ? null : status, 0, sink.text(), false,
                    "读取响应失败：" + message(e), System.currentTimeMillis() - start, sink.reasoningTokens());
        } finally {
            if (batch != null) {
                batch.untrack(pending);
            }
        }
        long latency = System.currentTimeMillis() - start;
        return new Trial(label, status, sink.reasoning().length(), truncate(sink.text()),
                sink.error == null, sink.error, latency, sink.reasoningTokens());
    }

    private static String classify(Call call) {
        // 思考内容里读到了数字也算证据；模型可能只在 reasoning 里写答案。
        return verdict(call.status(), call.answer() + " " + call.reasoning(), call.error());
    }

    /// 把一次识图调用归成 supported / unsupported / uncertain / error。
    /// 4xx + 提到 image/vision 才叫「不支持」；429/5xx 是这次没测成，不写库。
    static String verdict(@Nullable Integer status, String answer, @Nullable String error) {
        if (error != null) {
            if (status != null && status >= 400 && status < 500 && mentionsImage(error)) {
                return "unsupported";
            }
            return "error";
        }
        String text = answer == null ? "" : answer;
        if (text.contains(PROBE_CODE)) {
            return "supported";
        }
        String lower = text.toLowerCase(Locale.ROOT);
        for (String refusal : REFUSALS) {
            if (lower.contains(refusal)) {
                return "unsupported";
            }
        }
        return "uncertain";
    }

    private static boolean mentionsImage(String error) {
        String lower = error.toLowerCase(Locale.ROOT);
        for (String word : IMAGE_ERROR_WORDS) {
            if (lower.contains(word)) {
                return true;
            }
        }
        return false;
    }

    private ChatEndpoints.Profile profile(String accountName, ChatSettings.Settings settings)
            throws ChatException, SQLException, IOException {
        ChatEndpoints.Profile profile;
        try {
            profile = ChatEndpoints.profile(store, accountName);
        } catch (IllegalArgumentException e) {
            throw new ChatException(404, "account_not_found", e.getMessage());
        }
        if (profile == null) {
            throw new ChatException(404, "account_not_found", "account not found");
        }
        ChatEndpoints.checkPrivateEndpoint(profile, settings);
        return profile;
    }

    private ChatProtocol protocol(ChatEndpoints.Profile profile) throws ChatException {
        ChatProtocol protocol = protocols.get(profile.protocol());
        if (protocol == null) {
            throw new ChatException(400, "unsupported_protocol",
                    "protocol " + profile.protocol() + " is not supported");
        }
        return protocol;
    }

    private static String pickModel(ChatEndpoints.Profile profile) throws ChatException {
        if (!profile.models().isEmpty()) {
            return profile.models().get(0);
        }
        throw new ChatException(400, "no_model",
                "这个账户还没有模型列表，先「拉取模型」或指定一个模型");
    }

    private Call call(ChatProtocol protocol, ChatEndpoints.Profile profile,
                      ChatProtocol.ChatRequest request) throws ChatException {
        HttpRequest httpRequest;
        try {
            httpRequest = protocol.prepare(profile, request);
        } catch (IOException | RuntimeException e) {
            throw new ChatException(400, "bad_request", message(e));
        }
        long start = System.currentTimeMillis();
        Collector sink = new Collector();
        int status = -1;
        try {
            HttpResponse<InputStream> response = client
                    .sendAsync(httpRequest, HttpResponse.BodyHandlers.ofInputStream())
                    .get(120, TimeUnit.SECONDS);
            status = response.statusCode();
            if (status < 200 || status >= 300) {
                String text;
                try (InputStream body = response.body()) {
                    text = new String(body.readNBytes(8192), StandardCharsets.UTF_8)
                            .replaceAll("\\s+", " ").trim();
                }
                // 协议与端点配错时服务商只回一个 404，把「该改哪里」一起说出来。
                String hint = profile.mismatchHint();
                if (hint != null) {
                    text = text.isEmpty() ? hint : text + "（" + hint + "）";
                }
                return new Call(status, "", truncate(text), System.currentTimeMillis() - start, "");
            }
            try (InputStream body = response.body()) {
                protocol.read(body, sink);
            }
        } catch (TimeoutException e) {
            return new Call(null, sink.text(), "测试超时（120s），端点没有在时限内返回",
                    System.currentTimeMillis() - start, sink.reasoning());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Call(null, sink.text(), "测试被打断", System.currentTimeMillis() - start,
                    sink.reasoning());
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return new Call(null, sink.text(), "请求失败：" + message(cause),
                    System.currentTimeMillis() - start, sink.reasoning());
        } catch (IOException e) {
            return new Call(status < 0 ? null : status, sink.text(), "读取响应失败：" + message(e),
                    System.currentTimeMillis() - start, sink.reasoning());
        }
        long latency = System.currentTimeMillis() - start;
        // HTTP 2xx + 流读完就算联通；正文为空是「思考吃掉了 / 端点没按 SSE 回」，
        // 由调用方展示成提示，而不是判成失败——deepseek 这类模型的 reasoning
        // 本来就可能把很小的 max_tokens 用光。
        return new Call(status, sink.text(), sink.error, latency, sink.reasoning());
    }

    private static String truncate(String text) {
        String value = text == null ? "" : text.trim();
        return value.length() <= MAX_ANSWER ? value : value.substring(0, MAX_ANSWER) + "…";
    }

    private static String message(Throwable error) {
        String text = error.getMessage();
        if (text == null || text.isBlank()) {
            return error.getClass().getSimpleName();
        }
        return text;
    }

    Path probeImage() throws IOException {
        Path dir = dataDir.resolve("chat");
        Files.createDirectories(dir);
        Path file = dir.resolve("vision-probe.png");
        if (!Files.exists(file) || Files.size(file) == 0) {
            try (InputStream in = ChatProbeService.class.getResourceAsStream("vision-probe.png")) {
                if (in == null) {
                    throw new IOException("vision probe image is missing from the jar");
                }
                Files.copy(in, file, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        return file;
    }

    /// 一次调用的结果。`error` 非空表示这次调用本身没成功（网络/HTTP/流错误）。
    private record Call(@Nullable Integer status, String answer, @Nullable String error,
                        long latencyMs, String reasoning) {
    }

    /// 把 SSE 的增量收成一段文本，最多留 [MAX_ANSWER] 个字符。
    private static final class Collector implements ChatProtocol.ChatEventSink {
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder thinking = new StringBuilder();
        private volatile @Nullable String error;
        /// usage 里单独报的思考 token 数；-1 = 服务商没报。
        private volatile int reasoningTokens = -1;

        String reasoning() {
            return thinking.toString();
        }

        int reasoningTokens() {
            return reasoningTokens;
        }

        @Override
        public void reasoningUsage(int tokens) {
            if (tokens >= 0) {
                reasoningTokens = tokens;
            }
        }

        String text() {
            return text.toString();
        }

        @Override
        public void text(String delta) {
            if (delta != null && text.length() < MAX_ANSWER * 2) {
                text.append(delta);
            }
        }

        @Override
        public void reasoning(String delta) {
            // 思考挡位高的模型可能只吐 reasoning；联网测试要把它算成「有输出」，
            // 识图判定也可能在 reasoning 里读到图上的数字（最多留 8k 字）。
            if (delta != null && thinking.length() < 8_192) {
                thinking.append(delta);
            }
        }

        @Override
        public void usage(int input, int output) {
            // 测试不做用量统计
        }

        @Override
        public void done(String finishReason) {
            // 流结束
        }

        @Override
        public void error(String code, String message, boolean retryable) {
            this.error = message;
        }
    }
}