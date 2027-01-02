/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.Set;

/// 外部回环调用会话的固定硬安全策略（叠加在 [PermissionGate] 之上）。
///
/// 安全理由：外部会话由无人值守的外部 Agent 通过回环 HTTP 驱动，调用方身份不可信、
/// 也无法像人类用户那样对审批卡片负责。因此外部会话不适用人类会话的“审批后放行”逻辑，
/// 而是叠加一层与 permission mode 无关、不可被会话内工具或 prompt 修改的固定硬策略：
///
/// - **模式锁定**：强制 `ASK`，拒绝一切模式切换（防外部脚本把会话切成 yolo/auto_edit）。
/// - **档位语义**：`diagnose` 只读白名单；`execute`（以及旧 `propose` 同义）把能力交给
///   正常会话审批：读操作自动执行，写操作/危险工具走 PermissionGate 的审批卡与硬阻断；
///   外部会话只固定 ASK、固定禁用子代理与出站 SSH，其余工具/scope 门与人类会话一致。
///   日志、文件、实例、转码等面板工具必须由操作员在可见会话中批准相应动作/scope。
/// - **HTTP 提权 action 名单**：`elevate`/`agent-auth`/`panel-token` 等由 HTTP 层物理 403，
///   工具层不执行 HTTP，这里仅提供统一名单供调用方复用，避免两处名单漂移。
/// - **预算与护栏留痕**：限制工具调用次数与墙钟时间，防止死循环烧模型额度；被护栏或本策略
///   拦截的动作记入 outcome 的 `guardActions`/`guardInterventions`，供外部审计。
///
/// 本类只读不写会话状态，绝不改变 [PermissionGate] 对普通（人类）会话的任何行为。
@NotNullByDefault
public final class ExternalSessionPolicy {

    public static final String GUARD_ACTIONS_KEY = "guardActions";
    public static final String GUARD_INTERVENTIONS_KEY = "guardInterventions";

    /// 整工具禁用名单（不区分 action）。
    private static final Set<String> ALWAYS_DISABLED_TOOLS = Set.of(
            "Agent",                  // 子代理派发：防外部→Rescue→子代理套娃扇出
            "AgentControl",           // 子代理接管/终止：防外部票干预主会话内部子代理
            "SshSession",             // 出站 SSH/SFTP：防借面板身份横向移动
            "panel_instance_action",  // 实例启停/修复：外部会话一律不允许碰实例生命周期
            "panel_mc_action",        // MC 实例启停：外部会话一律不允许碰实例生命周期（只读由 READONLY 档黑名单管）
            "panel_mc_console",       // MC 控制台命令：直接控制游戏服务器，外部会话不开放
            "panel_transcode_action", // 转码实例动作：需要 transcode scope
            "transcode_inspect",      // 含宿主机媒体路径探测信息，外部会话不开放
            "present"                 // 交付卡片：外部结果走 API 返回，不走人类 UI 卡片
    );

    /// HTTP 层需要对外部会话返回 403 的提权/模式变更 action 名。
    private static final Set<String> HTTP_ELEVATION_ACTIONS = Set.of(
            "elevate",
            "agent-auth",
            "panel-token",
            "mode",
            "plan-mode",
            "subagent-model"
    );

    private ExternalSessionPolicy() {
    }

    public static final String TIER_DIAGNOSE = "diagnose";
    public static final String TIER_READONLY = "readonly";
    public static final String TIER_EXECUTE = "execute";
    public static final String TIER_PROPOSE = "propose";

    /// diagnose 档允许的唯一工具白名单：全部是只读、无副作用的诊断工具（不含任何 shell、文件或写工具）。
    public static final Set<String> DIAGNOSE_ALLOWED_TOOLS = Set.of(
            "panel_status", "panel_self_check", "panel_logs", "panel_diagnose_instance",
            "panel_instances_list", "panel_mc_status", "panel_transcode_status",
            "jvm_diag", "net_probe", "NetInfo",
            "panel_node_status", "panel_models_list", "panel_accounts_list", "panel_config_show",
            "panel_runtime_manage" // 下方仍按 RuntimePolicy 二次限制只读 action
    );

    /// 会话审批档（execute；旧 propose 同义）仍固定禁用的工具：
    /// 子代理不继承外部会话策略、SSH 是横向移动面，即使有 scope 也不由外部票直接放开。
    private static final Set<String> SESSION_APPROVAL_DISABLED_TOOLS = Set.of("Agent", "AgentControl", "SshSession");

    /// 按档位做前置硬策略（接入真实工具执行链路：PermissionGate 钩子调用）。
    ///
    /// `diagnose` 仍是只读白名单；`execute`（以及旧 `propose`）现在走**会话审批**：
    /// 不再维护一套独立黑名单，工具是否可执行由正常 PermissionGate 的 ASK 审批、
    /// 硬阻断与 scope 门决定；外部会话只固定 ASK、固定禁用子代理与出站 SSH。
    /// 旧的 `readonly` 保持只读兼容。
    /// @return null 允许；非 null 为拒绝原因（外部会话直接掐死该工具调用）。
    public static @Nullable String checkToolCallForTier(@Nullable String tier,
                                                        @Nullable String toolName,
                                                        @Nullable JsonObject args) {
        String t = tier == null ? TIER_READONLY : tier.trim().toLowerCase(Locale.ROOT);
        switch (t) {
            case TIER_PROPOSE, TIER_EXECUTE -> {
                if (toolName == null || toolName.isBlank()) {
                    return "外部会话策略拒绝：工具名为空";
                }
                if (SESSION_APPROVAL_DISABLED_TOOLS.contains(toolName)) {
                    return "外部会话固定策略禁用工具 " + toolName + "（子代理/出站 SSH 不开放给外部票）";
                }
                return null;
            }
            case TIER_DIAGNOSE -> {
                if (toolName == null || !DIAGNOSE_ALLOWED_TOOLS.contains(toolName)) {
                    return "外部环境检查档（diagnose）仅开放只读诊断工具，禁止调用 " + toolName;
                }
                if ("panel_runtime_manage".equals(toolName) && RuntimePolicy.isMutating(args)) {
                    return "外部环境检查档禁止 panel_runtime_manage 的变更动作";
                }
                return null;
            }
            default -> {
                // readonly（兼容旧 token）：沿用外部固定黑名单策略并额外禁写类文件工具与 shell。
                String base = checkToolCall(toolName, args);
                if (base != null) return base;
                if ((TIER_READONLY.equals(t)) && isWriteLikeTool(toolName)) {
                    return "外部只读档（readonly）禁止写操作与执行类工具：" + toolName;
                }
                return null;
            }
        }
    }

    private static boolean isWriteLikeTool(String name) {
        return Set.of("Bash", "Write", "Edit", "Patch", "JsonEdit", "Download", "CopyDir", "Archive").contains(name);
    }

    /// 外部会话固定使用的权限模式：必须是 ASK，防止 yolo/auto_edit 自动放行写操作与命令。
    public static PermissionMode forcedMode() {
        return PermissionMode.ASK;
    }

    /// 外部会话是否允许切换权限/计划模式。恒为 false：模式只能由服务端固定，拒绝一切会话内/HTTP 切换。
    public static boolean isModeChangeAllowed(@Nullable String modeId) {
        return false;
    }

    /// 指定 HTTP 提权/模式变更 action 是否属于外部会话必须 403 拒绝的名单（大小写与首尾空白不敏感）。
    public static boolean isHttpElevationAction(@Nullable String action) {
        return action != null && HTTP_ELEVATION_ACTIONS.contains(action.trim().toLowerCase(Locale.ROOT));
    }

    /// 对一次外部会话的工具调用做前置硬策略检查，在工具真正 execute 之前调用。
    ///
    /// @return `null` 表示本策略允许（仍需再过 PermissionGate）；非 null 为拒绝原因（直接回给模型且不执行）
    public static @Nullable String checkToolCall(@Nullable Tool tool, @Nullable JsonObject args) {
        if (tool == null) {
            return "外部会话策略拒绝：工具对象为空";
        }
        return checkToolCall(tool.name(), args);
    }

    /// 按工具名检查的重载，供只有工具名/分发入口的调用方（如任务 C 回收 trace）复用同一规则。
    public static @Nullable String checkToolCall(@Nullable String toolName, @Nullable JsonObject args) {
        if (toolName == null || toolName.isBlank()) {
            return "外部会话策略拒绝：工具名为空";
        }
        if (ALWAYS_DISABLED_TOOLS.contains(toolName)) {
            return "外部会话固定策略禁用工具 " + toolName + "（外部调用通道不允许该能力）";
        }
        // pkg / root_file：复用 RootPolicy 的只读白名单，未列出的 action（含拼写错误）一律按变更拒绝。
        if ("pkg".equals(toolName) || "root_file".equals(toolName)) {
            if (RootPolicy.isMutating(toolName, args)) {
                return "外部会话固定策略禁止 " + toolName + " 的变更动作（只允许只读查询）";
            }
            return null;
        }
        // panel_runtime_manage：复用 RuntimePolicy.isMutating（list/resolve 只读，未知 action 按变更拒绝）。
        if (RuntimePolicy.TOOL_NAME.equals(toolName)) {
            if (RuntimePolicy.isMutating(args)) {
                return "外部会话固定策略禁止 panel_runtime_manage 的变更动作";
            }
            return null;
        }
        // transcode_manage：与 PermissionGate 的只读口径一致——仅 ffmpeg_wait（轮询进度）或空 action 只读，
        // 其余提交/队列控制/ffmpeg 安装切换等动作全部拒绝。transcode_inspect 已在上方整工具禁用。
        if ("transcode_manage".equals(toolName)) {
            String action = actionOf(args);
            if (!action.isEmpty() && !"ffmpeg_wait".equals(action)) {
                return "外部会话固定策略禁止 transcode_manage 的变更动作 " + action + "（仅允许只读轮询 ffmpeg_wait）";
            }
            return null;
        }
        return null;
    }

    /// 外部会话预算是否已耗尽：工具调用数或墙钟时间任一达到阈值即视为超限。
    /// 负数阈值视为“未配置该维度上限”；0 表示不允许任何消耗。
    public static boolean exceedsBudget(int toolCallsSoFar, long startedAtMs,
                                        int maxToolCalls, long maxWallSeconds) {
        if (maxToolCalls >= 0 && toolCallsSoFar >= maxToolCalls) {
            return true;
        }
        if (maxWallSeconds >= 0) {
            long elapsedMs = System.currentTimeMillis() - startedAtMs;
            long limitMs = maxWallSeconds > Long.MAX_VALUE / 1000L ? Long.MAX_VALUE : maxWallSeconds * 1000L;
            if (elapsedMs >= limitMs) {
                return true;
            }
        }
        return false;
    }

    /// 把一次护栏/策略拦截记录追加到 outcome 的 `guardActions` 数组，并把 `guardInterventions` 计数加一。
    public static void recordGuardAction(@Nullable JsonObject sink, @Nullable String toolName,
                                         @Nullable String reason) {
        if (sink == null) {
            return;
        }
        JsonArray actions;
        if (sink.has(GUARD_ACTIONS_KEY) && sink.get(GUARD_ACTIONS_KEY).isJsonArray()) {
            actions = sink.getAsJsonArray(GUARD_ACTIONS_KEY);
        } else {
            actions = new JsonArray();
            sink.add(GUARD_ACTIONS_KEY, actions);
        }
        JsonObject entry = new JsonObject();
        entry.addProperty("tool", toolName == null ? "" : toolName);
        entry.addProperty("reason", reason == null ? "" : reason);
        actions.add(entry);

        int count = 0;
        if (sink.has(GUARD_INTERVENTIONS_KEY) && sink.get(GUARD_INTERVENTIONS_KEY).isJsonPrimitive()) {
            try {
                count = sink.get(GUARD_INTERVENTIONS_KEY).getAsInt();
            } catch (NumberFormatException ignored) {
                count = 0;
            }
        }
        sink.addProperty(GUARD_INTERVENTIONS_KEY, count + 1);
    }

    /// 返回当前护栏干预计数（优先取 `guardInterventions`，缺省时回退为 `guardActions` 数组长度）。
    public static int guardCount(@Nullable JsonObject sink) {
        if (sink == null) {
            return 0;
        }
        if (sink.has(GUARD_INTERVENTIONS_KEY) && sink.get(GUARD_INTERVENTIONS_KEY).isJsonPrimitive()) {
            try {
                return sink.get(GUARD_INTERVENTIONS_KEY).getAsInt();
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        return sink.has(GUARD_ACTIONS_KEY) && sink.get(GUARD_ACTIONS_KEY).isJsonArray()
                ? sink.getAsJsonArray(GUARD_ACTIONS_KEY).size() : 0;
    }

    private static String actionOf(@Nullable JsonObject args) {
        if (args != null && args.has("action") && args.get("action").isJsonPrimitive()) {
            String s = args.get("action").getAsString();
            return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
        }
        return "";
    }
}
