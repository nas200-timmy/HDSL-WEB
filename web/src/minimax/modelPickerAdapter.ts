import type { ModelInfo } from "./types.ts";
import type { WebuiModelPickerDraft, WebuiModelPickerEntry } from "./webui/contracts/model-view.ts";
import { isOfficialAccountSource } from "./modelSources.ts";

/**
 * 工作台运行时模型 → 上游模型选择器的目录条目。
 *
 * 运行时给的是 provider_source / provider_kind；上游选择器按 `modelSource` 把目录分成
 * 「跟随当前账号」（官方账号）与「本地配置」（自有 API Key、自建供应商）两族，所以这里
 * 把官方的 managed-login 行标成 follow-active，其余一律 provider-owned。
 * 面板账号同步出来的也是自建供应商，在选择器里就是一个普通的本地供应商文件夹——
 * 面板账户体系有自己独立的入口，不混进这个目录。
 */

/** 本仓库只有一个 MiniMax 账号，官方行的账号引用固定用它。 */
export const MINIMAX_ACCOUNT_REF = "minimax";
export const MINIMAX_ACCOUNT_LABEL = "MiniMax 账号";

export interface PickerEntryOptions {
  /** null = 账号状态未知，此时不把官方行标成不可用。 */
  accountLoggedIn: boolean | null;
  /** 本地记住的思考强度（providerId/modelId → effort）。 */
  effortFor?: (providerId: string, modelId: string) => string | undefined;
}

/** 官方 managed-login 行：跟随当前账号；未登录时标成不可用。 */
export function isManagedAccountModel(m: ModelInfo): boolean {
  if (!isOfficialAccountSource({ providerId: m.providerId, source: m.providerSource, kind: m.providerKind })) return false;
  return m.providerKind !== "minimax-api-key" && m.providerSource !== "minimax_api";
}

export function toPickerEntry(m: ModelInfo, opts: PickerEntryOptions): WebuiModelPickerEntry {
  const managed = isManagedAccountModel(m);
  const effort = opts.effortFor?.(m.providerId, m.modelId);
  return {
    providerId: m.providerId,
    providerName: m.providerName || m.providerId,
    modelId: m.modelId,
    displayName: m.displayName || m.modelId,
    variant: m.variant,
    supportedVariants: m.supportedVariants,
    effortOptions: m.effortOptions,
    ...(m.defaultEffort ? { defaultEffort: m.defaultEffort } : {}),
    // 上下文窗口档位只有官方接口能写，别的供应商不给出档位，免得出现点了没用的按钮。
    ...(m.providerId === "minimax" ? { contextWindowOptions: m.contextWindowOptions } : {}),
    contextWindowOptionHints: m.contextWindowOptionHints,
    ...(m.contextLimit > 0 ? { contextLimit: m.contextLimit } : {}),
    thinkingConfig: {
      ...(m.thinkingMode ? { mode: m.thinkingMode } : {}),
      ...(m.thinkingDefaultValue === "true" || m.thinkingDefaultValue === "false"
        ? { default_value: m.thinkingDefaultValue as "true" | "false" }
        : {}),
    },
    ...(effort ? { thinking: { effort } } : {}),
    ...(m.providerSource === "provider" || m.providerSource === "minimax_api" || m.providerSource === "custom_provider"
      ? { providerSource: m.providerSource }
      : {}),
    modelSource: managed ? { kind: "follow-active" } : { kind: "provider-owned" },
    ...(managed
      ? {
          accountLabel: MINIMAX_ACCOUNT_LABEL,
          resolvedAccountRef: MINIMAX_ACCOUNT_REF,
          ...(opts.accountLoggedIn === false ? { available: false } : {}),
        }
      : {}),
    enabled: m.enabled,
    selected: m.selected,
  };
}

export function toPickerEntries(models: readonly ModelInfo[], opts: PickerEntryOptions): WebuiModelPickerEntry[] {
  return models.filter((m) => m.enabled && m.modelId).map((m) => toPickerEntry(m, opts));
}

/** 选择器右上角的账号上下文：本仓库只有一个账号，未登录时标成需要重新授权。 */
export function pickerSourceContext(accountLoggedIn: boolean | null): {
  activeAccountRef: string;
  activeAccountLabel: string;
  accounts: { accountRef: string; displayName: string; status: string }[];
} {
  return {
    activeAccountRef: MINIMAX_ACCOUNT_REF,
    activeAccountLabel: MINIMAX_ACCOUNT_LABEL,
    accounts: [{
      accountRef: MINIMAX_ACCOUNT_REF,
      displayName: MINIMAX_ACCOUNT_LABEL,
      status: accountLoggedIn === false ? "reauth" : "ready",
    }],
  };
}

/** 目录条目 → 运行时模型：按 provider / model / variant 找回来。 */
export function findModelForEntry(models: readonly ModelInfo[], entry: WebuiModelPickerEntry): ModelInfo | null {
  return models.find((m) => m.providerId === entry.providerId && m.modelId === entry.modelId && m.variant === (entry.variant ?? "")) ?? null;
}

/**
 * 草稿 → `models/select` 的附加字段。
 * `thinkingEffort: null` 是「不覆盖，交给引擎」，对运行时来说就是默认档。
 */
export function draftToSelectExtra(draft: WebuiModelPickerDraft): Record<string, unknown> {
  const extra: Record<string, unknown> = {};
  if (draft.variant !== undefined) extra.variant = draft.variant;
  if (draft.thinkingEffort !== undefined) extra.thinking = { effort: draft.thinkingEffort ?? "default" };
  return extra;
}

/** 本地记住的思考强度键，与输入框一直用的键保持一致。 */
export function effortStorageKey(providerId: string, modelId: string): string {
  return `mm.effort.${providerId}/${modelId}`;
}

export function readStoredEffort(providerId: string, modelId: string): string | undefined {
  try {
    return localStorage.getItem(effortStorageKey(providerId, modelId)) ?? undefined;
  } catch {
    return undefined;
  }
}

export function writeStoredEffort(providerId: string, modelId: string, effort: string): void {
  try {
    localStorage.setItem(effortStorageKey(providerId, modelId), effort);
  } catch {
    // 存储不可用时仅在本次会话内生效。
  }
}
