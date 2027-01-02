// Ported from mcode-webui/minimax-code (MIT) — see ../UPSTREAM.md for the source commit and the
// adaptations made for this repository. Class names and behaviour are kept as upstream wrote them.

// How the model catalogue becomes groups.
//
// The picker renders the catalogue; it does not decide what a group IS. Grouping
// by provider, and the key that names one model, are catalogue facts, so they
// live here with the rest of the Models projection.
//
// There is nothing else: no shortlist is hoisted above the providers, and no
// filter narrows them. Both used to be here — a favourites section and a search
// filter — and both are gone, because both moved rows under the pointer. A
// shortlist that is re-ordered by the act of starring a model re-orders the
// list the user is starring in, and a filter that rebuilds the list on every
// keystroke moves the row a click was aimed at. The catalogue's own order is
// the one order nothing else can disturb.

import type {
  WebuiModelPickerEntry,
  WebuiModelProviderGroup,
} from "../contracts/model-view.ts";
import {
  explicitWebuiModelSource,
  hasInvalidWebuiModelSource,
  webuiModelAvailable,
  webuiModelResolvedAccountRef,
  webuiModelSourceOf,
} from "../contracts/model-source.ts";

/** Group label: the provider's display name, falling back to its id. */
export function providerGroupLabel(model: WebuiModelPickerEntry): string {
  const name = model.providerName?.trim();
  return name || model.providerId;
}

/**
 * Groups by provider, keeping the catalog's own order — the same grouping the
 * TUI picker applies (see `packages/tui/src/tui/features/model/picker.ts`).
 *
 * Buckets on `providerId` and carries the display name alongside, rather than
 * bucketing on the name itself. Same visible result for the ordinary case
 * where every provider has a distinct name, and the right result for the
 * case where two do not.
 */
export function groupModelsByProvider(
  models: readonly WebuiModelPickerEntry[],
): readonly WebuiModelProviderGroup[] {
  const order: string[] = [];
  const buckets = new Map<string, WebuiModelPickerEntry[]>();
  const labels = new Map<string, string>();
  for (const model of models) {
    const id = model.providerId;
    const bucket = buckets.get(id);
    if (bucket) {
      bucket.push(model);
      continue;
    }
    buckets.set(id, [model]);
    labels.set(id, providerGroupLabel(model));
    order.push(id);
  }
  return order.map((id) => ({
    id,
    label: labels.get(id) ?? id,
    models: buckets.get(id) ?? [],
  }));
}

/**
 * The stable identity of one model.
 *
 * Once a row declares its payment source the key is the structured tuple
 * `[source.kind, accountRef?, providerId, modelId, variant]`: the same model
 * name can be offered by two accounts and by a locally configured provider at
 * once, and keying only by provider/model would merge them into one row.
 *
 * Legacy rows without source metadata keep the historic
 * `providerId/modelId/variant` form so older hosts and fixtures round-trip
 * unchanged; the variant remains part of both forms because one model offering
 * an off/on pair is two rows.
 */
export function modelKey(model: WebuiModelPickerEntry): string {
  const source = explicitWebuiModelSource(model);
  if (!source) return `${model.providerId}/${model.modelId}/${model.variant ?? ""}`;
  return JSON.stringify([
    source.kind,
    source.kind === "pinned" ? source.accountRef : "",
    model.providerId,
    model.modelId,
    model.variant ?? "",
  ]);
}

/** One account the picker resolves pinned rows against, when it has the snapshot. */
export interface WebuiModelPickerAccount {
  readonly accountRef: string;
  readonly displayName: string;
  readonly avatarUrl?: string;
  /** Directory readiness, so the source chooser can name a blocked account. */
  readonly status?: string;
}

export interface WebuiModelPickerGroupingOptions {
  /** The active account the follow-active quick action names. */
  readonly activeAccountRef?: string;
  readonly activeAccountLabel?: string;
  readonly accounts?: readonly WebuiModelPickerAccount[];
  /** The model currently in use, whose identity the follow action keeps. */
  readonly selected?: WebuiModelPickerEntry;
  /** Put the follow-active quick action at the top of the list. */
  readonly includeFollowActiveAction?: boolean;
}

/**
 * Whether any row carries the multi-account source metadata.
 *
 * A catalogue from a host that predates account-aware routing has none, so the
 * picker keeps its provider grouping verbatim instead of inventing accounts.
 */
export function hasWebuiModelSourceMetadata(
  models: readonly WebuiModelPickerEntry[],
): boolean {
  return models.some((model) => model.modelSource !== undefined);
}

const accountLabelFor = (
  ref: string,
  options: WebuiModelPickerGroupingOptions,
): string | undefined => {
  const fromSnapshot = options.accounts?.find((account) => account.accountRef === ref);
  const label = fromSnapshot?.displayName?.trim();
  if (label) return label;
  return undefined;
};

/**
 * Group a source-aware catalogue into the picker's three families, in the
 * order the user scans them: the follow-active action, each official account,
 * then the locally configured providers.
 *
 * The follow-active family holds one row — the action that restores the
 * default policy while keeping the current model and its parameters. The
 * account's full catalogue is not copied into it: the same models already
 * appear under their own account group, and duplicating them would put two
 * rows with one model name under the pointer.
 */
export function groupModelsBySource(
  models: readonly WebuiModelPickerEntry[],
  options: WebuiModelPickerGroupingOptions = {},
): readonly WebuiModelProviderGroup[] {
  const followRows: WebuiModelPickerEntry[] = [];
  const official = new Map<
    string,
    { readonly firstIndex: number; readonly label?: string; readonly models: WebuiModelPickerEntry[] }
  >();
  const local = new Map<
    string,
    { readonly label?: string; readonly models: WebuiModelPickerEntry[] }
  >();

  for (let index = 0; index < models.length; index += 1) {
    const model = models[index]!;
    const source = webuiModelSourceOf(model);
    if (source.kind === "follow-active") {
      followRows.push(model);
      continue;
    }
    if (source.kind === "pinned") {
      const bucket = official.get(source.accountRef);
      if (bucket) {
        bucket.models.push(model);
      } else {
        official.set(source.accountRef, {
          firstIndex: index,
          ...(typeof model.accountLabel === "string" && model.accountLabel.trim()
            ? { label: model.accountLabel.trim() }
            : {}),
          models: [model],
        });
      }
      continue;
    }
    const providerId = model.providerId;
    const bucket = local.get(providerId);
    if (bucket) {
      bucket.models.push(model);
    } else {
      const providerName =
        typeof model.providerName === "string" && model.providerName.trim()
          ? model.providerName.trim()
          : undefined;
      local.set(providerId, {
        ...(providerId === "minimax_api"
          ? { label: providerName ?? "自有 API Key" }
          : providerName
            ? { label: providerName }
            : {}),
        models: [model],
      });
    }
  }

  const groups: WebuiModelProviderGroup[] = [];

  if (options.includeFollowActiveAction) {
    const selectedSource = options.selected ? webuiModelSourceOf(options.selected) : undefined;
    const selectedOfficial =
      options.selected && selectedSource !== undefined && selectedSource.kind !== "provider-owned";
    const fallbackFollow = followRows[0];
    const fallbackOfficial = () => {
      const active = options.activeAccountRef
        ? official.get(options.activeAccountRef)?.models[0]
        : undefined;
      if (active) return active;
      const first = [...official.values()].sort((a, b) => a.firstIndex - b.firstIndex)[0];
      return first?.models[0];
    };
    const base = selectedOfficial
      ? options.selected
      : fallbackFollow ?? fallbackOfficial();
    if (base) {
      const activeRef =
        options.activeAccountRef ??
        webuiModelResolvedAccountRef(base) ??
        (options.selected ? webuiModelResolvedAccountRef(options.selected) : undefined);
      const activeLabel =
        options.activeAccountLabel?.trim() ||
        (activeRef ? accountLabelFor(activeRef, options) : undefined);
      const action: WebuiModelPickerEntry = {
        ...base,
        modelSource: { kind: "follow-active" },
        ...(activeLabel ? { accountLabel: activeLabel } : {}),
        ...(activeRef ? { resolvedAccountRef: activeRef } : {}),
        // The list renders the action row's label from the group; this marker
        // keeps the underlying model name available for the secondary hint.
        followActiveUnderlyingName:
          (typeof base.displayName === "string" && base.displayName.trim()) ||
          base.modelId,
      };
      groups.push({
        id: "follow-active",
        kind: "follow-active",
        label: "跟随当前账号",
        ...(activeLabel ? { subtitle: `当前 · ${activeLabel}` } : {}),
        models: [action],
      });
    }
  } else if (followRows.length > 0) {
    groups.push({
      id: "follow-active",
      kind: "follow-active",
      label: "跟随当前账号",
      ...(options.activeAccountLabel
        ? { subtitle: `当前 · ${options.activeAccountLabel}` }
        : {}),
      models: followRows,
    });
  }

  const officialBuckets = [...official.entries()].sort(
    (a, b) => a[1].firstIndex - b[1].firstIndex,
  );
  for (const [accountRef, bucket] of officialBuckets) {
    const label =
      accountLabelFor(accountRef, options) ?? bucket.label ?? accountRef;
    groups.push({
      id: `official:${accountRef}`,
      kind: "official",
      accountRef,
      label,
      subtitle:
        accountRef === options.activeAccountRef ? "官方账号 · 当前账号" : "官方账号",
      models: bucket.models,
    });
  }

  for (const [providerId, bucket] of local.entries()) {
    groups.push({
      id: `local:${providerId}`,
      kind: "local",
      label: bucket.label ?? providerId,
      subtitle: "本地配置",
      models: bucket.models,
    });
  }

  return groups;
}

/**
 * The picker's grouping entry point: source families when the catalogue
 * declares them, otherwise the historical provider grouping.
 */
export function groupModelsForPicker(
  models: readonly WebuiModelPickerEntry[],
  options: WebuiModelPickerGroupingOptions = {},
): readonly WebuiModelProviderGroup[] {
  if (!hasWebuiModelSourceMetadata(models)) return groupModelsByProvider(models);
  return groupModelsBySource(models, options);
}

/** A row is selectable only when available and its source is not damaged. */
export function modelRowSelectable(model: WebuiModelPickerEntry): boolean {
  return webuiModelAvailable(model) && !hasInvalidWebuiModelSource(model);
}

/**
 * The one row a source switch may apply without asking the user to pick again.
 *
 * Only the same provider, model and variant qualifies, and only when that row
 * is actually selectable from the target source. A different variant or
 * provider is a different model choice, never a silent substitute.
 */
export function matchWebuiModelInSourceRows(
  selected: WebuiModelPickerEntry | undefined,
  rows: readonly WebuiModelPickerEntry[],
): WebuiModelPickerEntry | undefined {
  if (!selected) return undefined;
  const variant = selected.variant ?? "";
  return rows.find(
    (row) =>
      modelRowSelectable(row) &&
      row.providerId === selected.providerId &&
      row.modelId === selected.modelId &&
      (row.variant ?? "") === variant,
  );
}
