// Ported from mcode-webui/minimax-code (MIT) — see ../UPSTREAM.md for the source commit and the
// adaptations made for this repository. Class names and behaviour are kept as upstream wrote them.

// Model payment-source semantics on the browser side.
//
// The runtime is the authority for which authorization an official model call
// uses. The wire carries that decision on every catalogue row as `modelSource`
// (plus the resolved account label and availability); this module only reads
// and normalises that fact so every surface — the picker, the chip, the
// selection request and the draft — names the same source the same way.
//
// Legacy rows without `modelSource` keep their old interpretation: an official
// first-party model follows the active account, while a locally configured
// provider (BYOK MiniMax key, custom provider, other OAuth) is provider-owned.
// A malformed `modelSource` is not silently repaired into another account: it
// is reported as invalid so the surface can refuse it.

import type { WebuiModelSource } from "./models.ts";

export type { WebuiModelSource } from "./models.ts";

/** The source-bearing fields a catalogue row (or picker entry) may carry. */
export interface WebuiModelSourceFields {
  readonly modelSource?: unknown;
  readonly providerSource?: unknown;
  readonly providerId?: unknown;
  readonly providerName?: unknown;
  readonly accountLabel?: unknown;
  readonly resolvedAccountRef?: unknown;
  readonly available?: unknown;
}

const MINIMAX_API_PROVIDER_ID = "minimax_api";
const CUSTOM_PROVIDER_PREFIX = "custom_provider:";

const isRecord = (value: unknown): value is Record<string, unknown> =>
  value !== null && typeof value === "object" && !Array.isArray(value);

/** Parse a wire `modelSource` value; `undefined` when it is not a valid source. */
export function parseWebuiModelSource(value: unknown): WebuiModelSource | undefined {
  if (!isRecord(value)) return undefined;
  const kind = value.kind;
  if (kind === "follow-active") return { kind: "follow-active" };
  if (kind === "provider-owned") return { kind: "provider-owned" };
  if (kind === "pinned") {
    const accountRef = value.accountRef;
    if (typeof accountRef === "string" && accountRef.trim().length > 0) {
      return { kind: "pinned", accountRef: accountRef.trim() };
    }
  }
  return undefined;
}

/**
 * True when the row declares a `modelSource` that cannot be parsed.
 *
 * A damaged explicit source must not fall through to a derived default: that
 * is how a pinned binding would silently become "whatever is active".
 */
export function hasInvalidWebuiModelSource(model: WebuiModelSourceFields): boolean {
  return model.modelSource !== undefined && parseWebuiModelSource(model.modelSource) === undefined;
}

/** The explicit source a row carries, when it carries one. */
export function explicitWebuiModelSource(
  model: WebuiModelSourceFields,
): WebuiModelSource | undefined {
  return parseWebuiModelSource(model.modelSource);
}

/**
 * The source to use for a catalogue row.
 *
 * An explicit `modelSource` wins. Legacy rows without one fall back to the
 * channel their provider announces: local MiniMax API keys and custom
 * providers are provider-owned; everything else (the first-party catalogue) is
 * official and therefore follows the active account.
 */
export function webuiModelSourceOf(model: WebuiModelSourceFields): WebuiModelSource {
  const explicit = explicitWebuiModelSource(model);
  if (explicit) return explicit;
  const providerId = typeof model.providerId === "string" ? model.providerId : "";
  const providerSource = typeof model.providerSource === "string" ? model.providerSource : undefined;
  if (
    providerSource === "minimax_api" ||
    providerSource === "custom_provider" ||
    providerId === MINIMAX_API_PROVIDER_ID ||
    providerId.startsWith(CUSTOM_PROVIDER_PREFIX)
  ) {
    return { kind: "provider-owned" };
  }
  return { kind: "follow-active" };
}

/** The unique serialisation of a source, for grouping and resource keys. */
export function webuiModelSourceKey(source: WebuiModelSource): string {
  return source.kind === "pinned"
    ? `pinned:${source.accountRef}`
    : source.kind;
}

/** True when the row is an official model bound to one account. */
export function isPinnedWebuiModelSource(source: WebuiModelSource): boolean {
  return source.kind === "pinned";
}

export function webuiModelAccountLabel(model: WebuiModelSourceFields): string | undefined {
  const raw = model.accountLabel;
  if (typeof raw !== "string") return undefined;
  const trimmed = raw.trim();
  return trimmed.length > 0 ? trimmed : undefined;
}

export function webuiModelResolvedAccountRef(
  model: WebuiModelSourceFields,
): string | undefined {
  const raw = model.resolvedAccountRef;
  if (typeof raw !== "string") return undefined;
  const trimmed = raw.trim();
  return trimmed.length > 0 ? trimmed : undefined;
}

/** A row is selectable unless the server explicitly reported it unavailable. */
export function webuiModelAvailable(model: WebuiModelSourceFields): boolean {
  return model.available !== false;
}

/** A row can be picked only when it is available and its source is not damaged. */
export function webuiModelSelectable(model: WebuiModelSourceFields): boolean {
  return webuiModelAvailable(model) && !hasInvalidWebuiModelSource(model);
}

/** The channel suffix a local (provider-owned) model shows beside its name. */
export function webuiModelChannelLabel(model: WebuiModelSourceFields): string | undefined {
  if (webuiModelSourceOf(model).kind !== "provider-owned") return undefined;
  const providerId = typeof model.providerId === "string" ? model.providerId : "";
  if (providerId === MINIMAX_API_PROVIDER_ID) return "自有 API Key";
  if (providerId.startsWith(CUSTOM_PROVIDER_PREFIX)) {
    const providerName = typeof model.providerName === "string" ? model.providerName.trim() : "";
    return providerName || "自定义供应商";
  }
  return typeof model.providerName === "string" && model.providerName.trim()
    ? model.providerName.trim()
    : "本地配置";
}

/**
 * The short source caption the model panel shows under the model name.
 * `accountLabelFor` resolves a pinned account whose row omitted the label.
 */
export function webuiModelSourceCaption(
  model: WebuiModelSourceFields | undefined,
  accountLabelFor?: (accountRef: string) => string | undefined,
): string | undefined {
  if (!model) return undefined;
  if (hasInvalidWebuiModelSource(model)) return "模型来源无效";
  const source = webuiModelSourceOf(model);
  if (source.kind === "follow-active") {
    const label = webuiModelAccountLabel(model) ?? webuiModelResolvedAccountRef(model);
    return label ? `跟随当前账号 · ${label}` : "跟随当前账号";
  }
  if (source.kind === "pinned") {
    const label =
      webuiModelAccountLabel(model) ??
      accountLabelFor?.(source.accountRef) ??
      source.accountRef;
    return `官方账号 · ${label}`;
  }
  return `本地配置 · ${webuiModelChannelLabel(model) ?? "本地"}`;
}

/** Read the structured failure code a wire refusal carries (`reasonCode` first). */
export function readWebuiModelErrorCode(reason: unknown): string | undefined {
  if (!reason || typeof reason !== "object") return undefined;
  const record = reason as Record<string, unknown>;
  const reasonCode = record.reasonCode;
  if (typeof reasonCode === "string" && reasonCode) return reasonCode;
  const code = record.code;
  return typeof code === "string" && code ? code : undefined;
}

/** Map a model-selection refusal to the operator-facing sentence. */
export function formatWebuiModelError(reason: unknown, fallback = "模型操作未能完成"): string {
  switch (readWebuiModelErrorCode(reason)) {
    case "ACTIVE_ACCOUNT_CHANGED":
      return "当前账号已发生变化，请刷新来源后确认再试。";
    case "ACCOUNT_UNAVAILABLE":
      return "模型所属账号已不可用或已被移除，请改选其他来源。";
    case "REAUTH_REQUIRED":
      return "模型所属账号需要重新授权。";
    case "AUTHORIZATION_CHANGED":
      return "模型所属账号的授权已变化，请重新授权。";
    case "IDENTITY_UNVERIFIED":
      return "暂时无法验证账号身份，请稍后重试；现有凭据未被清除。";
    case "MODEL_SOURCE_UNAVAILABLE":
      return "当前账号下没有该模型的来源，请改选其他来源的模型。";
    default:
      return reason instanceof Error && reason.message
        ? reason.message
        : typeof reason === "string" && reason
          ? reason
          : fallback;
  }
}
