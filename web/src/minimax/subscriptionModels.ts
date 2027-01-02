import type { ChatModelCapabilities, ChatModelInfo } from "../types";
import type { ModelGroup } from "../pages/chat/ModelPicker";
import type { ModelInfo } from "./types";
import { isManagedAccountModel } from "./modelPickerAdapter.ts";

/**
 * 订阅账号来源（官方 managed-login）在面板那套选择器里的来源名。
 * 刻意不叫 `minimax`：面板那套选择器的展开/隐藏状态按来源名存 localStorage，
 * 名字与聊天页账户、面板账号 key 错开，三处才不会互相折叠或隐藏。
 */
export const SUBSCRIPTION_SOURCE = "minimax-subscription";
export const SUBSCRIPTION_LABEL = "MiniMax 账号";

export interface SubscriptionGroup {
  group: ModelGroup;
  /** modelId → 运行时模型：点选时按 id 找回真正要提交的那一条。 */
  byId: Map<string, ModelInfo>;
}

/**
 * 运行时只给图片输入、思考档位与窗口大小，没有工具/文件能力字段：
 * 只声明它真正给出来的，认不出的徽章在弹层里本来就不显示。
 */
function capabilitiesOf(m: ModelInfo): ChatModelCapabilities {
  return {
    vision: m.imageInput,
    files: false,
    reasoning: m.effortOptions.length > 0 || m.thinkingMode === "forced_on" || m.thinkingMode === "switchable",
    tools: false,
    maxContext: m.contextLimit,
    maxOutput: m.maxOutputTokens,
    source: "unknown",
  };
}

/** 同一个模型 id 有多条（不同 variant）时保留哪条：当前正在用的那条优先，其次是无 variant 的。 */
function variantRank(m: ModelInfo, current: ModelInfo | null): number {
  if (current && current.modelId === m.modelId && current.variant === m.variant) return 0;
  return m.variant === "" ? 1 : 2;
}

/**
 * 订阅账号的模型分组：只收官方 managed-login 的启用模型，
 * 面板账号、自建与终端里配好 key 的供应商都不进来（它们各有各的入口）。
 */
export function buildSubscriptionGroup(
  models: readonly ModelInfo[],
  current: ModelInfo | null,
): SubscriptionGroup {
  const byId = new Map<string, ModelInfo>();
  for (const m of models) {
    if (!m.enabled || !m.modelId || !isManagedAccountModel(m)) continue;
    const kept = byId.get(m.modelId);
    if (!kept || variantRank(m, current) < variantRank(kept, current)) byId.set(m.modelId, m);
  }
  const items: ChatModelInfo[] = [...byId.values()].map((m) => ({ id: m.modelId, capabilities: capabilitiesOf(m) }));
  return {
    group: { name: SUBSCRIPTION_SOURCE, label: SUBSCRIPTION_LABEL, vendor: "MiniMax", models: items },
    byId,
  };
}
