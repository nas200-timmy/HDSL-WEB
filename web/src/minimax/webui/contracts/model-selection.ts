// Ported from mcode-webui/minimax-code (MIT) — see ../UPSTREAM.md for the source commit and the
// adaptations made for this repository. Class names and behaviour are kept as upstream wrote them.

// Turning a chosen model into the request the runtime consumes.
//
// This is model knowledge — what a variant is, why an empty variant is not the
// same as an absent one, which fields a per-pick override may replace — so it
// belongs to Models, and Models publishes it. It used to be built in two places
// outside Models, in two shapes: the composer reached into the sessions
// business's projection for it, and the settings dialog spelled a second,
// thinner version inline from a model's fields. Two builders for one request
// meant a field added to the selection could reach one caller and not the other.
//
// Pure functions: no I/O, no React, no clock.

import type {
  WebuiModelEntry,
  WebuiModelSelection,
} from "./models.ts";
import {
  webuiModelSourceOf,
  webuiModelChannelLabel,
  webuiModelAccountLabel,
  webuiModelResolvedAccountRef,
  type WebuiModelSource,
  type WebuiModelSourceFields,
} from "./model-source.ts";
import type {
  WebuiModelSelectionRequest,
  WebuiModelPickerDraft,
  WebuiModelPickerEntry,
} from "./model-view.ts";

/**
 * The selection request for a model, with the draft's per-pick overrides applied.
 *
 * An override replaces the model's current projection rather than merging into
 * it, and an *empty* variant stays meaningful rather than being dropped: `""`
 * is how a user turns thinking off, so treating it as absence would leave the
 * model's default in force — the picker would appear to accept the choice and
 * the model would keep its old behaviour.
 */
export interface WebuiModelSelectionRequestOptions {
  /** Overrides the row's own source, e.g. the picker's follow-active action. */
  readonly modelSource?: WebuiModelSource;
  /** The account-directory revision the caller saw; sent for follow-active writes. */
  readonly expectedAccountRevision?: number;
}

/**
 * Only a follow-active write is pinned to the directory revision it saw.
 *
 * A pinned account's execution must survive an unrelated switch of the active
 * account; sending the revision with it would turn "B stays B while A changes"
 * into a spurious conflict. The server still rejects a pinned account that was
 * removed or needs reauth.
 */
export function expectedAccountRevisionForSource(
  source: WebuiModelSource,
  revision: number | undefined,
): number | undefined {
  return source.kind === "follow-active" ? revision : undefined;
}

export function buildWebuiModelSelectionRequest(
  model: WebuiModelEntry | WebuiModelPickerEntry,
  draft: WebuiModelPickerDraft = {},
  sessionId?: string,
  options: WebuiModelSelectionRequestOptions = {},
): WebuiModelSelectionRequest {
  const modelSource = options.modelSource ?? webuiModelSourceOf(model);
  const expectedAccountRevision = expectedAccountRevisionForSource(
    modelSource,
    options.expectedAccountRevision,
  );
  const variant = draft.variant !== undefined ? draft.variant : model.variant;
  const contextLimit =
    draft.contextLimit !== undefined
      ? draft.contextLimit
      : typeof model.contextLimit === "number"
        ? model.contextLimit
        : undefined;
  const thinking =
    draft.thinkingEffort === undefined
      ? model.thinking
      : draft.thinkingEffort === null
        ? null
        : { effort: draft.thinkingEffort };
  return {
    providerId: model.providerId,
    modelId: model.modelId,
    ...(variant !== undefined ? { variant } : {}),
    ...(contextLimit !== undefined ? { contextLimit } : {}),
    ...(thinking !== undefined ? { thinking } : {}),
    ...(sessionId ? { sessionId } : {}),
    modelSource,
    ...(expectedAccountRevision !== undefined ? { expectedAccountRevision } : {}),
  };
}

/**
 * The chip label for a selected model: its name plus the channel when the
 * payment source is not the default follow-active account.
 *
 * Pinned rows name their account (`模型 X · B`) so an account switch never
 * makes the same-named model look like it moved. A local model names its
 * channel, because a BYOK MiniMax key and the subscription catalogue can share
 * a model name while billing differently.
 */
export function webuiModelChipLabel(
  model: WebuiModelSourceFields & {
    readonly displayName?: unknown;
    readonly modelId?: unknown;
    readonly accountLabel?: unknown;
  },
  accountLabelFor?: (accountRef: string) => string | undefined,
): string | undefined {
  const explicitName =
    typeof model.displayName === "string" && model.displayName.trim()
      ? model.displayName.trim()
      : undefined;
  const providerId = typeof model.providerId === "string" ? model.providerId : "";
  const modelId = typeof model.modelId === "string" ? model.modelId : "";
  const base = explicitName ?? (providerId || modelId ? `${providerId}/${modelId}` : undefined);
  if (!base) return undefined;
  const source = webuiModelSourceOf(model);
  if (source.kind === "pinned") {
    const label =
      webuiModelAccountLabel(model) ??
      accountLabelFor?.(source.accountRef) ??
      source.accountRef;
    return `${base} · ${label}`;
  }
  if (source.kind === "provider-owned") {
    const channel = webuiModelChannelLabel(model);
    return channel ? `${base} · ${channel}` : base;
  }
  const resolved = webuiModelResolvedAccountRef(model);
  const label = webuiModelAccountLabel(model) ?? (resolved ? accountLabelFor?.(resolved) : undefined);
  return label ? `${base} · ${label}` : base;
}

/** Strip the browser-only sessionId before a selection crosses the wire. */
export function toWebuiWireModelSelection(
  request: WebuiModelSelectionRequest,
): WebuiModelSelection {
  const { sessionId: _sessionId, ...selection } = request;
  return selection;
}

/**
 * The option value (`providerId/modelId/variant`) for a `<select>` model entry.
 *
 * The trailing `variant` is included even when empty so the lookup after a change
 * selects the same catalogue entry the user actually chose. It is the inverse of
 * {@link buildWebuiModelSelectionRequest}, and it lives beside it so the two
 * cannot drift: a value written by one and read by the other is a round trip,
 * and the round trip is where the trailing-slash bug lives.
 */
export function webuiModelOptionValue(model: WebuiModelEntry): string {
  return `${model.providerId}/${model.modelId}/${model.variant ?? ""}`;
}

/** The entry whose option value is `value`, or `undefined`. */
export function webuiModelFromOptionValue(
  models: readonly WebuiModelEntry[],
  value: string,
): WebuiModelEntry | undefined {
  return models.find((candidate) => webuiModelOptionValue(candidate) === value);
}
