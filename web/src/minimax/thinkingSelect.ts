import type { ChatReasoningMode } from "../types.ts";
import type { ModelInfo } from "./types.ts";
import { readStoredEffort } from "./modelPickerAdapter.ts";

/**
 * 思考档位 → 模型配置与 models/select 参数的纯函数映射。
 *
 * 依据 mcode 运行时源码（@minimax-ai/code）核实的契约：
 * - UserModelInput 支持 wire 字段 reasoning（bool）、effort_options（string[]）、
 *   thinking_config（{ mode, default_value }）。传了非空 effort_options 会自动得到 reasoning:true
 *   与 thinking.effortOptions。
 * - mcode 给前端的视图里，custom_provider 模型只要 effortOptions 非空，展示的 thinking_config.mode
 *   就被标成 forced_on（F0l）；因此多档提交一律只发 thinking.effort，不带 variant，避开 forced_on
 *   分支对 variant 的强制校验（zIl）。
 * - models/select（带 session_id）把 thinking 存进会话 effectiveModelThinking：
 *   effort="high" → 写入 thinking_effort="high" → 最终请求写 reasoning_effort="high"；
 *   effort="default" → 删除 reasoning_effort 覆盖，回模型默认；
 *   effort="off" → 判定思考关闭；纯开关模型用 variant 开/关并用 thinking:{} 清掉旧档位残留。
 */

const SLIDER_EFFORTS = new Set(["minimal", "low", "medium", "high", "xhigh", "max"]);

/** 内置表 ReasoningMode.efforts → mcode effort_options（纯档位，不含 off/none/default）。 */
export function mcodeEffortsFromMode(mode: ChatReasoningMode): string[] {
  const raw = mode.efforts ?? [];
  if (mode.kind === "budget" && raw.length === 0) {
    const out = ["low", "medium", "high"];
    if (mode.maxBudget === 0 || mode.maxBudget >= 32768) out.push("xhigh");
    return out;
  }
  const out: string[] = [];
  for (const item of raw) {
    const v = String(item ?? "").trim().toLowerCase();
    if (SLIDER_EFFORTS.has(v) && !out.includes(v)) out.push(v);
  }
  return out;
}

/**
 * 内置表 ReasoningMode → UserModelInput 的思考字段补丁（wire snake_case）。
 * 与 Java 侧 MiniMaxPanelAccounts.applyThinkingMode 保持同一规则。
 */
export function modelThinkingPatchForMode(mode: ChatReasoningMode | null | undefined): Record<string, unknown> {
  if (!mode) return {};
  switch (mode.kind) {
    case "effort":
    case "budget": {
      const efforts = mcodeEffortsFromMode(mode);
      if (efforts.length === 0) return togglePatch(mode.canDisable);
      return {
        reasoning: true,
        effort_options: efforts,
        thinking_config: { mode: mode.canDisable ? "switchable" : "forced_on", default_value: "true" },
      };
    }
    case "toggle":
      return togglePatch(mode.canDisable);
    case "forced":
      return { reasoning: true, thinking_config: { mode: "forced_on", default_value: "true" } };
    default:
      // none：明确声明不支持思考，避免运行时给假开关。
      return { reasoning: false };
  }
}

function togglePatch(canDisable: boolean): Record<string, unknown> {
  return {
    reasoning: true,
    thinking_config: { mode: canDisable ? "switchable" : "forced_on", default_value: "true" },
  };
}

function sameStringSet(a: readonly string[], b: readonly string[]): boolean {
  if (a.length !== b.length) return false;
  const set = new Set(a);
  return b.every((x) => set.has(x));
}

/**
 * 判断运行时当前模型的思考配置是否已经符合补丁，避免每次点选面板模型都重写一次供应商。
 * 注意不比较 thinking_config.mode：视图层对带 effortOptions 的 custom_provider 会把 mode 显示成 forced_on。
 */
export function thinkingPatchAlreadyApplied(current: ModelInfo | undefined, patch: Record<string, unknown>): boolean {
  if (!current) return true;
  const wantOptions = Array.isArray(patch.effort_options) ? (patch.effort_options as string[]) : null;
  if (wantOptions && wantOptions.length > 0) {
    return sameStringSet(current.effortOptions, wantOptions);
  }
  const wantReasoning = typeof patch.reasoning === "boolean" ? patch.reasoning : undefined;
  if (wantReasoning === false) {
    return current.thinkingMode === "forced_off" || (current.effortOptions.length === 0 && current.thinkingMode !== "switchable" && current.thinkingMode !== "forced_on");
  }
  const wantTc = patch.thinking_config as { mode?: string } | undefined;
  if (wantTc?.mode) {
    return current.effortOptions.length === 0 && current.thinkingMode === wantTc.mode;
  }
  return true;
}

/**
 * 用工作台现有模型列表构造 user/:id/update 需要的完整 models 数组（wire snake_case），
 * 只给目标模型打补丁，其它模型保留原有思考配置——防止整体替换语义把供应商下其它模型删掉。
 */
export function buildProviderModelsUpdateBody(
  providerModels: readonly ModelInfo[],
  targetModelId: string,
  patch: Record<string, unknown>,
): Record<string, unknown>[] {
  return providerModels.map((m) => {
    const row: Record<string, unknown> = {
      model_id: m.modelId,
      display_name: m.displayName || m.modelId,
    };
    const existingTc: Record<string, unknown> = {};
    if (m.thinkingMode) existingTc.mode = m.thinkingMode;
    if (m.thinkingDefaultValue) existingTc.default_value = m.thinkingDefaultValue;
    const isTarget = m.modelId === targetModelId;
    if (!isTarget) {
      if (m.effortOptions.length > 0) row.effort_options = [...m.effortOptions];
      if (Object.keys(existingTc).length > 0) row.thinking_config = existingTc;
      if (m.reasoning !== undefined) row.reasoning = m.reasoning;
      return row;
    }
    // 目标模型：先放原值，再用补丁覆盖；若补丁改为纯开关或 none，去掉旧的 effort_options。
    if (m.effortOptions.length > 0) row.effort_options = [...m.effortOptions];
    if (Object.keys(existingTc).length > 0) row.thinking_config = existingTc;
    if (m.reasoning !== undefined) row.reasoning = m.reasoning;
    for (const [k, v] of Object.entries(patch)) row[k] = v;
    if (!("effort_options" in patch)) delete row.effort_options;
    return row;
  });
}

/**
 * 滑杆档位 → models/select 的附加参数。
 * - 多档模型（有 effortOptions）：只发 thinking.effort，不带 variant。
 * - 纯开关模型：开 variant:"thinking" 并清掉旧 effort 覆盖（thinking:{} 经后端 JF 转 null）；
 *   关 variant:"" 同时带 thinking.effort="off" 双保险。
 */
export function effortSelectExtra(m: ModelInfo, option: string): Record<string, unknown> {
  const multi = m.effortOptions.length > 0;
  if (multi) {
    return { thinking: { effort: option } };
  }
  if (option === "off") {
    return { variant: "", thinking: { effort: "off" } };
  }
  if (option === "on") {
    return { variant: "thinking", thinking: {} };
  }
  // default / 其它：回到开关默认位并清除档位覆盖。
  const wantOn = m.thinkingDefaultValue !== "false";
  return { variant: wantOn ? "thinking" : "", thinking: {} };
}

/**
 * 发送/排队消息 body.model 里附带的思考参数：优先用本地记住的该模型档位，
 * 保证草稿态首条消息与服务端会话字段一致；没有本地记录时回退当前模型非空 variant。
 */
export function selectionThinkingBody(m: ModelInfo): { thinking?: Record<string, unknown>; variant?: string } {
  const stored = readStoredEffort(m.providerId, m.modelId);
  if (stored) {
    const extra = effortSelectExtra(m, stored);
    const out: { thinking?: Record<string, unknown>; variant?: string } = {};
    if (extra.thinking !== undefined) out.thinking = extra.thinking as Record<string, unknown>;
    // variant: "" 不在普通发送体里强传，关闭已由 thinking.effort="off" 表达。
    if (typeof extra.variant === "string" && extra.variant !== "") out.variant = extra.variant;
    return out;
  }
  return m.variant ? { variant: m.variant } : {};
}
