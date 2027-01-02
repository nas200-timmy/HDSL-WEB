import type { PanelAccountOption } from "./types.ts";

/**
 * 模型来源判定：把运行时的供应商分成「官方账号」与「本地配置」两族，
 * 并认出哪些本地供应商是面板账号同步出来的。
 *
 * 选择器本身由上游 mcode-webui 的目录负责（见 webui/UPSTREAM.md）；这里只留判定，
 * 供适配层、面板账号入口与设置里的供应商面板共用。
 */

interface ProviderProbe {
  providerId: string;
  name: string;
  baseUrl: string;
  source: string;
  kind: string;
}

/** 官方账号来源：登录账号（minimax-managed）或官方 API Key 路由（minimax_api / minimax-api-key）。 */
export function isOfficialAccountSource(probe: Pick<ProviderProbe, "providerId" | "source" | "kind">): boolean {
  if (probe.kind === "minimax-managed" || probe.kind === "minimax-api-key") return true;
  if (probe.source === "minimax_api") return true;
  // 供应商列表拿不到时退回 id 判定：官方两个内置 id。
  return !probe.kind && (probe.providerId === "minimax" || probe.providerId === "minimax_api");
}

export function officialAccountBadge(kind: string, source: string): string {
  if (kind === "minimax-managed") return "登录账号";
  if (kind === "minimax-api-key" || source === "minimax_api") return "API Key";
  return "官方";
}

function normUrl(url: string): string {
  return url.trim().replace(/\/+$/, "").toLowerCase();
}

/**
 * 判断一个运行时供应商是不是某个面板账号同步出来的。
 * 优先用后端给的 / 接入时记住的 provider_id，其次用「名称 + 接口地址」精确匹配；
 * 只有名称相同而接口地址不同（或同名多个且没有地址）时不算，宁可留给本地供应商。
 */
export function matchPanelAccount(
  probe: Pick<ProviderProbe, "providerId" | "name" | "baseUrl" | "source">,
  panelAccounts: PanelAccountOption[],
  panelLinks: Record<string, string> = {},
  knownProviderIds?: Set<string>,
): PanelAccountOption | null {
  // 面板账号只会落成自建供应商；config.yaml 里的供应商与官方路由不算。
  if (probe.source === "provider" || probe.source === "minimax_api") return null;
  for (const account of panelAccounts) {
    const linked = account.providerId || panelLinks[account.key];
    if (!linked || linked !== probe.providerId) continue;
    if (knownProviderIds && !knownProviderIds.has(linked)) continue;
    return account;
  }
  const name = probe.name.trim();
  if (!name) return null;
  const sameName = panelAccounts.filter((a) => a.label.trim() === name);
  if (sameName.length === 0) return null;
  const url = normUrl(probe.baseUrl);
  if (!url) return sameName.length === 1 ? sameName[0] : null;
  return sameName.find((a) => normUrl(a.baseUrl) === url) ?? null;
}
