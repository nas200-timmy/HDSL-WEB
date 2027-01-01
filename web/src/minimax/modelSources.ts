import { compareFamilyNames, modelFamily } from "../pages/chat/modelFamily.ts";
import type { ModelInfo, ModelProviderRef, PanelAccountOption } from "./types.ts";

/**
 * 工作台模型选择器的来源模型：把「模型从哪来」拆成三类，
 * 面板聊天页那套「来源 → 品牌 → 模型」的资源管理器树直接建立在这上面。
 *
 * - account：MiniMax 官方账号（登录账号 managed-login，或官方 API Key 路由）；
 * - panel：面板「账户管理」里的 API 账号，由后端同步成实例里的自建供应商；
 * - tui：在 MiniMax Code TUI（/provider）或工作台设置里自己配的供应商。
 */

export type ModelSourceKind = "account" | "panel" | "tui";

export interface PickerModel {
  key: string;
  modelId: string;
  displayName: string;
  family: string;
  /** 已接入运行时的模型；null 表示面板账号还没接入，点一下会先接入再选用。 */
  runtime: ModelInfo | null;
  panelAccountKey: string | null;
  thinking: boolean;
  image: boolean;
}

export interface PickerFamily {
  name: string;
  models: PickerModel[];
}

export interface PickerSource {
  key: string;
  kind: ModelSourceKind;
  /** provider_id（账号 / TUI 供应商）或面板账号 key。 */
  id: string;
  label: string;
  sub: string;
  badge: string;
  /** false = 面板账号尚未接入运行时。 */
  linked: boolean;
  /** 非空表示这个来源当前不可用（例如官方登录账号尚未登录）。 */
  unavailable: string;
  families: PickerFamily[];
  count: number;
}

export interface PickerSection {
  kind: ModelSourceKind;
  title: string;
  hint: string;
  empty: string;
  sources: PickerSource[];
  count: number;
}

export interface SourceTreeInput {
  models: ModelInfo[];
  providers?: ModelProviderRef[];
  panelAccounts?: PanelAccountOption[];
  /** accountKey -> provider_id：接入成功时后端返回的映射，前端记住它。 */
  panelLinks?: Record<string, string>;
  /** null / undefined = 账号状态未知，此时不把官方模型标成不可用。 */
  accountLoggedIn?: boolean | null;
}

interface ProviderProbe {
  providerId: string;
  name: string;
  baseUrl: string;
  source: string;
  kind: string;
}

const SECTION_META: Record<ModelSourceKind, { title: string; hint: string }> = {
  account: {
    title: "MiniMax 账号",
    hint: "登录账号或官方 API Key 提供的模型",
  },
  panel: {
    title: "面板账号",
    hint: "面板「账户管理」里的 API 账号，密钥只在面板后端流转",
  },
  tui: {
    title: "MiniMax Code 供应商",
    hint: "在 TUI（/provider）或工作台设置里配置的供应商",
  },
};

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
 * 只有名称相同而接口地址不同（或同名多个且没有地址）时不算，宁可留给 TUI 分组。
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

function toPickerModel(m: ModelInfo, sourceKey: string): PickerModel {
  return {
    key: `${sourceKey}/${m.providerId}/${m.modelId}/${m.variant}`,
    modelId: m.modelId,
    displayName: m.displayName || m.modelId,
    family: modelFamily(m.modelId),
    runtime: m,
    panelAccountKey: null,
    thinking: m.effortOptions.length > 0 || Boolean(m.thinkingMode),
    image: m.imageInput,
  };
}

function toFamilies(models: PickerModel[]): PickerFamily[] {
  const map = new Map<string, PickerModel[]>();
  for (const model of models) {
    const list = map.get(model.family);
    if (list) list.push(model);
    else map.set(model.family, [model]);
  }
  return [...map.entries()]
    .map(([name, items]) => ({ name, models: items }))
    .sort((a, b) => compareFamilyNames(a.name, b.name));
}

function makeSource(
  kind: ModelSourceKind,
  id: string,
  label: string,
  sub: string,
  badge: string,
  models: PickerModel[],
  linked = true,
  unavailable = "",
): PickerSource {
  const key = `${kind}:${id}`;
  const families = toFamilies(models);
  return {
    key,
    kind,
    id,
    label,
    sub,
    badge,
    linked,
    unavailable,
    families,
    count: models.length,
  };
}

function byLabel(a: PickerSource, b: PickerSource): number {
  return a.label.localeCompare(b.label, "zh-CN");
}

/** 生成三段来源树：账号 / 面板 / TUI。面板账号已接入的用运行时模型，未接入的用面板模型清单。 */
export function buildModelSourceTree(input: SourceTreeInput): PickerSection[] {
  const providers = input.providers ?? [];
  const panelAccounts = input.panelAccounts ?? [];
  const panelLinks = input.panelLinks ?? {};
  const loggedIn = input.accountLoggedIn;

  const providerById = new Map<string, ModelProviderRef>();
  for (const p of providers) if (p.providerId) providerById.set(p.providerId, p);
  const knownProviderIds = new Set<string>([
    ...providers.map((p) => p.providerId),
    ...input.models.map((m) => m.providerId),
  ]);

  const accountModels = new Map<string, { probe: ProviderProbe; models: ModelInfo[] }>();
  const tuiModels = new Map<string, { probe: ProviderProbe; models: ModelInfo[] }>();
  const panelModels = new Map<string, { account: PanelAccountOption; models: ModelInfo[] }>();

  for (const m of input.models) {
    if (!m.enabled || !m.modelId) continue;
    const p = providerById.get(m.providerId);
    const probe: ProviderProbe = {
      providerId: m.providerId,
      name: p?.name || m.providerName || m.providerId,
      baseUrl: p?.baseUrl || "",
      source: m.providerSource || p?.source || "",
      kind: m.providerKind || p?.kind || "",
    };
    if (isOfficialAccountSource(probe)) {
      const g = accountModels.get(probe.providerId);
      if (g) g.models.push(m);
      else accountModels.set(probe.providerId, { probe, models: [m] });
      continue;
    }
    const account = matchPanelAccount(probe, panelAccounts, panelLinks, knownProviderIds);
    if (account) {
      const g = panelModels.get(account.key);
      if (g) g.models.push(m);
      else panelModels.set(account.key, { account, models: [m] });
      continue;
    }
    const g = tuiModels.get(probe.providerId);
    if (g) g.models.push(m);
    else tuiModels.set(probe.providerId, { probe, models: [m] });
  }

  const accountSources: PickerSource[] = [...accountModels.values()].map(({ probe, models }) => {
    const badge = officialAccountBadge(probe.kind, probe.source);
    const unavailable = probe.kind === "minimax-managed" && loggedIn === false ? "尚未登录 MiniMax 账号" : "";
    return makeSource(
      "account",
      probe.providerId,
      probe.name,
      probe.baseUrl,
      badge,
      models.map((m) => toPickerModel(m, `account:${probe.providerId}`)),
      true,
      unavailable,
    );
  });
  // 登录账号排在 API Key 前面：同一个实例里两者都存在时，先看到自己登录的那个。
  accountSources.sort((a, b) => {
    const rank = (s: PickerSource) => (s.badge === "登录账号" ? 0 : 1);
    return rank(a) - rank(b) || byLabel(a, b);
  });

  const panelSources: PickerSource[] = [];
  for (const { account, models } of panelModels.values()) {
    const key = `panel:${account.key}`;
    panelSources.push(
      makeSource(
        "panel",
        account.key,
        account.label,
        account.maskedKey || account.baseUrl,
        "已接入",
        models.map((m) => toPickerModel(m, key)),
        true,
      ),
    );
  }
  for (const account of panelAccounts) {
    if (panelModels.has(account.key)) continue;
    const key = `panel:${account.key}`;
    const models: PickerModel[] = account.models.map((id) => ({
      key: `${key}/${id}`,
      modelId: id,
      displayName: id,
      family: modelFamily(id),
      runtime: null,
      panelAccountKey: account.key,
      thinking: false,
      image: false,
    }));
    if (models.length === 0) continue;
    panelSources.push(
      makeSource("panel", account.key, account.label, account.maskedKey || account.baseUrl, "未接入", models, false),
    );
  }
  panelSources.sort(byLabel);

  const tuiSources: PickerSource[] = [...tuiModels.values()].map(({ probe, models }) =>
    makeSource(
      "tui",
      probe.providerId,
      probe.name,
      probe.baseUrl,
      probe.kind === "oauth" ? "OAuth" : "",
      models.map((m) => toPickerModel(m, `tui:${probe.providerId}`)),
    ),
  );
  tuiSources.sort(byLabel);

  const build = (kind: ModelSourceKind, sources: PickerSource[], empty: string): PickerSection => ({
    kind,
    title: SECTION_META[kind].title,
    hint: SECTION_META[kind].hint,
    empty,
    sources,
    count: sources.reduce((sum, s) => sum + s.count, 0),
  });

  return [
    build("account", accountSources, loggedIn === false ? "尚未登录 MiniMax 账号" : "这个实例还没有官方账号模型"),
    build("panel", panelSources, "面板「账户管理」里还没有可用的 API 账号"),
    build("tui", tuiSources, "还没有自建供应商"),
  ];
}

/**
 * 搜索：模型 id / 显示名 / 品牌 / 来源名 / 分区名命中即保留。
 * 来源名或分区名命中时保留该来源下的全部模型。
 */
export function filterSourceTree(sections: PickerSection[], query: string): PickerSection[] {
  const q = query.trim().toLowerCase();
  if (!q) return sections;
  return sections.map((section) => {
    const sectionMatches = section.title.toLowerCase().includes(q);
    const sources = section.sources
      .map((source) => {
        const sourceMatches = sectionMatches
          || source.label.toLowerCase().includes(q)
          || source.sub.toLowerCase().includes(q)
          || source.badge.toLowerCase().includes(q);
        if (sourceMatches) return source;
        const families = source.families
          .map((family) => ({
            name: family.name,
            models: family.models.filter((m) =>
              m.modelId.toLowerCase().includes(q)
              || m.displayName.toLowerCase().includes(q)
              || m.family.toLowerCase().includes(q)),
          }))
          .filter((family) => family.models.length > 0);
        if (families.length === 0) return null;
        return {
          ...source,
          families,
          count: families.reduce((sum, f) => sum + f.models.length, 0),
        };
      })
      .filter((s): s is PickerSource => s !== null);
    return { ...section, sources, count: sources.reduce((sum, s) => sum + s.count, 0) };
  });
}

export interface ModelLocation {
  section: PickerSection;
  source: PickerSource;
  family: PickerFamily | null;
}

/** 当前模型落在哪个分区 / 来源 / 品牌里：用于按钮上的来源标签与默认展开路径。 */
export function locateModel(
  sections: PickerSection[],
  providerId: string | undefined,
  modelId: string | undefined,
): ModelLocation | null {
  if (!modelId) return null;
  for (const section of sections) {
    for (const source of section.sources) {
      for (const family of source.families) {
        for (const model of family.models) {
          if (model.modelId !== modelId) continue;
          if (model.runtime && providerId && model.runtime.providerId !== providerId) continue;
          return { section, source, family };
        }
      }
    }
  }
  return null;
}

/** 触发按钮上的来源短标签。 */
export function sourceShortLabel(kind: ModelSourceKind): string {
  switch (kind) {
    case "account": return "账号";
    case "panel": return "面板";
    default: return "TUI";
  }
}
