import type { ChatAccountProfile, ChatModelCapabilities, ChatModelInfo } from "../types";
import type { ModelGroup } from "../pages/chat/ModelPicker";
import type { PanelAccountOption, ModelProviderRef } from "./types";
import { matchPanelAccount } from "./modelSources.ts";

export const DEFAULT_PANEL_MODEL_CAPS: ChatModelCapabilities = {
  vision: false,
  files: false,
  reasoning: false,
  tools: false,
  maxContext: 32768,
  maxOutput: 4096,
  source: "unknown",
};

/**
 * 面板账户选择器的 ModelGroup：来源就是面板账户管理里可用（MiniMax 侧 usable）的账户，
 * 模型列表优先合并 /api/chat/accounts 返回的 modelList（带后端算好的能力徽章 capabilities），
 * 拿不到时退回 MiniMax 桥 listPanelAccounts 的 models id 列表。
 */
export function buildPanelPickerGroups(
  usable: readonly PanelAccountOption[],
  profiles: readonly ChatAccountProfile[],
): ModelGroup[] {
  const byName = new Map<string, ChatAccountProfile>();
  for (const p of profiles) byName.set(p.name, p);
  const out: ModelGroup[] = [];
  for (const a of usable) {
    if (!a.key || a.models.length === 0) continue;
    const profile = byName.get(a.key);
    let models: ChatModelInfo[];
    if (profile?.modelList && profile.modelList.length > 0) {
      const byId = new Map<string, ChatModelInfo>();
      for (const item of profile.modelList) {
        if (item && item.id) byId.set(item.id, item);
      }
      // 只保留账户当前可用模型集合里的项（与 listPanelAccounts 过滤一致），顺序沿用账户 models。
      models = a.models
        .map((id) => byId.get(id) ?? { id, capabilities: DEFAULT_PANEL_MODEL_CAPS })
        .filter((m) => Boolean(m.id));
    } else {
      models = a.models.map((id) => ({ id, capabilities: DEFAULT_PANEL_MODEL_CAPS }));
    }
    if (models.length === 0) continue;
    out.push({
      name: a.key,
      label: a.label || a.key,
      vendor: a.vendor || profile?.vendor || "",
      models,
    });
  }
  return out;
}

/** accountKey -> 实例里已同步的 MiniMax provider_id（用于高亮当前正在使用的面板模型）。 */
export function linkedProviderIdMap(
  panelAccounts: readonly PanelAccountOption[],
  providers: readonly ModelProviderRef[],
  panelLinks: Record<string, string>,
): Record<string, string> {
  const known = new Set(providers.map((p) => p.providerId));
  const map: Record<string, string> = {};
  for (const p of providers) {
    const account = matchPanelAccount(
      { providerId: p.providerId, name: p.name, baseUrl: p.baseUrl, source: p.source },
      [...panelAccounts],
      panelLinks,
      known,
    );
    if (account) map[account.key] = p.providerId;
  }
  for (const [key, pid] of Object.entries(panelLinks)) {
    if (!map[key] && known.has(pid)) map[key] = pid;
  }
  return map;
}

/** 当前选中模型若来自某个已接入的面板账户，返回它在 ModelPicker 里的 (account, model)，否则 null。 */
export function activePanelSelection(
  groups: readonly ModelGroup[],
  activeProviderId: string | undefined,
  activeModelId: string | undefined,
  linkedMap: Record<string, string>,
): { groupName: string; modelId: string } | null {
  if (!activeProviderId || !activeModelId) return null;
  for (const g of groups) {
    if (linkedMap[g.name] !== activeProviderId) continue;
    if (g.models.some((m) => m.id === activeModelId)) return { groupName: g.name, modelId: activeModelId };
  }
  return null;
}
