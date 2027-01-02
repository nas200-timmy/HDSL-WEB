// Ported from mcode-webui/minimax-code (MIT) — see ../UPSTREAM.md for the source commit and the
// adaptations made for this repository. Class names and behaviour are kept as upstream wrote them.

// The model catalogue: MiniMax (with its source control when accounts are
// shared), shared provider folders, provider sub-lists, and global search.
//
// The list is a projection of `groupModelsForPicker`: the picker never invents
// a model or a payment source. It only gives each source family the hierarchy
// the final design asks for — the source chooser for official MiniMax rows,
// and one searchable, scrollable folder per provider id for shared models.

import {
  Fragment,
  useEffect,
  useId,
  useMemo,
  useState,
  type ReactElement,
} from "react";
import {
  IconBrandClaude,
  IconBrandDeepseek,
  IconBrandGoogleGemini,
  IconBrandGrok,
  IconBrandMeta,
  IconBrandOpenai,
  IconBrandQwen,
  IconCheck,
  IconChevronDown,
  IconChevronLeft,
  IconChevronRight,
  IconSearch,
  IconSparkles,
  IconX,
} from "@tabler/icons-react";

import { WebuiIconBrand } from "./icons.tsx";

import { WebuiButton, WebuiIconButton } from "./button.tsx";
import type {
  WebuiModelPickerDraft,
  WebuiModelPickerEntry,
  WebuiModelProviderGroup,
} from "../contracts/model-view.ts";
import {
  hasInvalidWebuiModelSource,
  webuiModelAccountLabel,
  webuiModelChannelLabel,
  webuiModelSourceOf,
} from "../contracts/model-source.ts";
import {
  matchWebuiModelInSourceRows,
  modelKey,
  modelRowSelectable,
  type WebuiModelPickerAccount,
} from "../projection/model-picker-rows.ts";

/** The window's size, as it is written on the button: `200K`, `1M`. */
export function formatContextWindow(value: number): string {
  if (value >= 1_000_000) return `${value / 1_000_000}M`;
  if (value >= 1_000) return `${Math.round(value / 1_000)}K`;
  return String(value);
}

type MiniMaxSourceChoice =
  | { readonly kind: "follow-active" }
  | { readonly kind: "pinned"; readonly accountRef: string };

interface SharedProvider {
  readonly id: string;
  readonly providerId: string;
  readonly label: string;
  readonly models: readonly WebuiModelPickerEntry[];
}

function sharedProviderFromGroup(
  group: WebuiModelProviderGroup,
): SharedProvider {
  if (group.kind === "local") {
    const providerId = group.id.startsWith("local:")
      ? group.id.slice("local:".length)
      : group.id;
    return { id: providerId, providerId, label: group.label, models: group.models };
  }
  return { id: group.id, providerId: group.id, label: group.label, models: group.models };
}

function choiceKey(choice: MiniMaxSourceChoice): string {
  return choice.kind === "follow-active"
    ? "follow-active"
    : `pinned:${choice.accountRef}`;
}

function dedupeRows(rows: readonly WebuiModelPickerEntry[]): readonly WebuiModelPickerEntry[] {
  const seen = new Set<string>();
  const out: WebuiModelPickerEntry[] = [];
  for (const row of rows) {
    const key = modelKey(row);
    if (seen.has(key)) continue;
    seen.add(key);
    out.push(row);
  }
  return out;
}

function brandOf(value: string) {
  const name = value.trim().toLowerCase().replace(/^custom_provider:/, "");
  if (/^deepseek|^深度求索/.test(name)) return "deepseek";
  if (/^minimax/.test(name)) return "minimax";
  if (/^(?:openai|chatgpt|codex)/.test(name)) return "openai";
  if (/^opencode/.test(name)) return "opencode";
  if (/^(?:anthropic|claude)/.test(name)) return "claude";
  if (/^(?:google|gemini)/.test(name)) return "gemini";
  if (/^(?:qwen|通义千问)/.test(name)) return "qwen";
  if (/^(?:grok|xai)/.test(name)) return "grok";
  if (/^(?:meta-llama|llama)/.test(name)) return "llama";
  return undefined;
}

const brandIcons = {
  deepseek: IconBrandDeepseek,
  openai: IconBrandOpenai,
  claude: IconBrandClaude,
  gemini: IconBrandGoogleGemini,
  qwen: IconBrandQwen,
  grok: IconBrandGrok,
  llama: IconBrandMeta,
};

export function WebuiModelProviderMark({
  providerId,
  label,
  className = "",
}: {
  readonly providerId: string;
  readonly label: string;
  readonly className?: string;
}): ReactElement {
  const brand = brandOf(providerId) ?? brandOf(label) ?? "monogram";
  const Icon = brand === "minimax" || brand === "opencode" || brand === "monogram"
    ? undefined : brandIcons[brand];
  const initial = (label.trim() || providerId).replace(/^custom_provider:/i, "").match(/[\p{L}\p{N}]/u)?.[0];
  return (
    <span className={`webui-model-mark ${className}`.trim()} data-model-brand={brand} aria-hidden="true">
      {brand === "minimax" ? <WebuiIconBrand /> : Icon ? (
        <Icon size={20} stroke={1.9} />
      ) : brand === "monogram" ? initial?.toUpperCase() ?? "·" : null}
    </span>
  );
}

export function WebuiModelAccountAvatar({
  accountRef,
  label,
  avatarUrl,
  className = "",
}: {
  readonly accountRef?: string;
  readonly label?: string;
  readonly avatarUrl?: string;
  readonly className?: string;
}): ReactElement {
  const [failed, setFailed] = useState(false);
  const initial = Array.from((label ?? accountRef ?? "M").trim())[0]?.toUpperCase() || "M";
  return (
    <span className={`webui-model-account-avatar ${className}`.trim()} aria-hidden="true">
      {avatarUrl && !failed ? (
        <img
          src={avatarUrl}
          alt=""
          referrerPolicy="no-referrer"
          onError={() => setFailed(true)}
        />
      ) : (
        <span>{initial}</span>
      )}
    </span>
  );
}

export interface WebuiModelCatalogueSourceContext {
  readonly activeAccountRef?: string;
  readonly activeAccountLabel?: string;
  readonly accounts?: readonly WebuiModelPickerAccount[];
}

export interface WebuiModelCatalogueProps {
  readonly groups: readonly WebuiModelProviderGroup[];
  readonly selected: WebuiModelPickerEntry | undefined;
  readonly draft?: WebuiModelPickerDraft;
  readonly sourceContext?: WebuiModelCatalogueSourceContext;
  readonly onSelect: (model: WebuiModelPickerEntry) => void;
  readonly onSettingChange?: (
    model: WebuiModelPickerEntry,
    draft: WebuiModelPickerDraft,
  ) => void;
  readonly showContext?: boolean;
  readonly defaultOption?: {
    readonly label: string;
    readonly active: boolean;
    readonly onSelect: () => void;
  };
  readonly folderProviderId: string | undefined;
  readonly onFolderProviderIdChange: (providerId: string | undefined) => void;
  readonly sourceOpen: boolean;
  readonly onSourceOpenChange: (open: boolean) => void;
  /**
   * When true, a MiniMax source choice is a real session selection: if the
   * current MiniMax model exists and is selectable on that source, `onSourceSelect`
   * (or `onSelect`) applies it immediately. Otherwise the target source only
   * filters the rows and a visible prompt asks the user to choose a model.
   * Shared consumers such as ModelSelect leave this false and keep explicit
   * row selection semantics.
   */
  readonly applySourceChoice?: boolean;
  readonly onSourceSelect?: (model: WebuiModelPickerEntry) => void;
  readonly onClose?: () => void;
}

export function WebuiModelCatalogue({
  groups,
  selected,
  draft,
  sourceContext,
  onSelect,
  onSettingChange,
  showContext = false,
  defaultOption,
  folderProviderId,
  onFolderProviderIdChange,
  sourceOpen,
  onSourceOpenChange,
  applySourceChoice = false,
  onSourceSelect,
  onClose,
}: WebuiModelCatalogueProps): ReactElement {
  const searchId = useId();
  const [query, setQuery] = useState("");
  const [sourceNotice, setSourceNotice] = useState<string | undefined>(undefined);
  useEffect(() => {
    setQuery("");
    if (folderProviderId !== undefined) setSourceNotice(undefined);
  }, [folderProviderId, sourceOpen]);

  const sourceAware = groups.some((group) => group.kind !== undefined);
  const followModels = useMemo(
    () => groups.find((group) => group.kind === "follow-active")?.models ?? [],
    [groups],
  );
  const officialGroups = useMemo(
    () => groups.filter((group) => group.kind === "official"),
    [groups],
  );
  const sharedProviders = useMemo(
    () =>
      (sourceAware
        ? groups.filter((group) => group.kind === "local")
        : groups.filter((group) => group.kind === undefined)
      ).map(sharedProviderFromGroup),
    [groups, sourceAware],
  );
  const officialModels = useMemo(
    () => officialGroups.flatMap((group) => group.models),
    [officialGroups],
  );
  const primaryLabel =
    (officialModels[0]?.providerName ?? followModels[0]?.providerName ?? "").trim() ||
    "MiniMax";
  const primaryExists = officialGroups.length > 0 || followModels.length > 0;
  const selectedSource = selected ? webuiModelSourceOf(selected) : undefined;
  const selectedIsOfficial =
    primaryExists &&
    selected !== undefined &&
    selectedSource?.kind !== "provider-owned";
  const committedSourceKey =
    selectedIsOfficial && selectedSource
      ? selectedSource.kind === "pinned"
        ? `pinned:${selectedSource.accountRef}`
        : "follow-active"
      : undefined;

  const accounts = sourceContext?.accounts ?? [];
  const accountByRef = useMemo(
    () => new Map(accounts.map((account) => [account.accountRef, account] as const)),
    [accounts],
  );
  const accountLabelFor = (accountRef: string | undefined): string | undefined => {
    if (!accountRef) return undefined;
    const account = accountByRef.get(accountRef);
    return account?.displayName?.trim() || undefined;
  };
  const activeAccountRef = sourceContext?.activeAccountRef;
  const activeAccountLabel =
    sourceContext?.activeAccountLabel?.trim() ||
    accountLabelFor(activeAccountRef) ||
    undefined;
  const multiAccount =
    accounts.length > 1 ||
    officialGroups.length > 1;

  const initialChoice = (): MiniMaxSourceChoice => {
    const source = selected ? webuiModelSourceOf(selected) : undefined;
    if (source?.kind === "pinned") return { kind: "pinned", accountRef: source.accountRef };
    if (source?.kind === "follow-active" && (followModels.length > 0 || officialGroups.length === 0)) {
      return { kind: "follow-active" };
    }
    if (followModels.length > 0) return { kind: "follow-active" };
    const firstOfficialRef = officialGroups[0]?.accountRef;
    if (firstOfficialRef) return { kind: "pinned", accountRef: firstOfficialRef };
    return { kind: "follow-active" };
  };
  const [sourceChoice, setSourceChoice] = useState<MiniMaxSourceChoice>(initialChoice);

  const sourceChoices: readonly {
    readonly choice: MiniMaxSourceChoice;
    readonly label: string;
    readonly accountRef?: string;
    readonly avatarUrl?: string;
    readonly status?: string;
    readonly current?: boolean;
  }[] = useMemo(() => {
    const out: {
      choice: MiniMaxSourceChoice;
      label: string;
      accountRef?: string;
      avatarUrl?: string;
      status?: string;
      current?: boolean;
    }[] = [];
    const selectedSource = selected ? webuiModelSourceOf(selected) : undefined;
    if (
      primaryExists &&
      (followModels.length > 0 ||
        (selectedSource?.kind === "follow-active" && officialGroups.length === 0))
    ) {
      const followLabel = activeAccountLabel ?? "当前账号";
      out.push({
        choice: { kind: "follow-active" },
        label: `跟随当前账号 · ${followLabel}`,
      });
    }
    const seenRefs = new Set<string>();
    for (const group of officialGroups) {
      const ref = group.accountRef;
      if (!ref || seenRefs.has(ref)) continue;
      seenRefs.add(ref);
      const account = accountByRef.get(ref);
      out.push({
        choice: { kind: "pinned", accountRef: ref },
        label: account?.displayName?.trim() || group.label || ref,
        accountRef: ref,
        ...(account?.avatarUrl ? { avatarUrl: account.avatarUrl } : {}),
        ...(account?.status ? { status: account.status } : {}),
        ...(ref === activeAccountRef ? { current: true } : {}),
      });
    }
    if (
      selected &&
      selectedSource?.kind === "pinned" &&
      !seenRefs.has(selectedSource.accountRef)
    ) {
      const label =
        webuiModelAccountLabel(selected) ??
        accountLabelFor(selectedSource.accountRef) ??
        selectedSource.accountRef;
      out.push({
        choice: { kind: "pinned", accountRef: selectedSource.accountRef },
        label,
        accountRef: selectedSource.accountRef,
        current: selectedSource.accountRef === activeAccountRef,
      });
    }
    return out;
  }, [
    accountByRef,
    activeAccountLabel,
    activeAccountRef,
    officialGroups,
    primaryExists,
    selected,
  ]);

  const rowsForSource = (choice: MiniMaxSourceChoice): readonly WebuiModelPickerEntry[] => {
    if (choice.kind === "follow-active") {
      if (followModels.length > 0) return dedupeRows(followModels);
      const activeGroup =
        officialGroups.find((group) => group.accountRef === activeAccountRef) ??
        officialGroups[0];
      if (!activeGroup) return [];
      return dedupeRows(
        activeGroup.models.map((row) => ({
          ...row,
          modelSource: { kind: "follow-active" },
          ...(activeAccountRef ? { resolvedAccountRef: activeAccountRef } : {}),
          ...(activeAccountLabel ? { accountLabel: activeAccountLabel } : {}),
        })),
      );
    }
    const group = officialGroups.find(
      (candidate) => candidate.accountRef === choice.accountRef,
    );
    if (group) return dedupeRows(group.models);
    const selectedSource = selected ? webuiModelSourceOf(selected) : undefined;
    if (
      selected &&
      selectedSource?.kind === "pinned" &&
      selectedSource.accountRef === choice.accountRef
    ) {
      return [selected];
    }
    return [];
  };

  const sourceRows = primaryExists ? rowsForSource(sourceChoice) : [];
  const sourceChoiceLabel = (() => {
    if (sourceChoice.kind === "follow-active") {
      return activeAccountLabel ?? "当前账号";
    }
    const entry = sourceChoices.find(
      (option) => option.choice.kind === "pinned" && option.choice.accountRef === sourceChoice.accountRef,
    );
    return (
      entry?.label ??
      accountLabelFor(sourceChoice.accountRef) ??
      sourceChoice.accountRef
    );
  })();
  const sourceChoiceUncommitted =
    applySourceChoice && choiceKey(sourceChoice) !== committedSourceKey;
  const sourceTriggerLabel =
    sourceChoiceUncommitted
      ? `选择 · ${sourceChoiceLabel}`
      : sourceChoice.kind === "follow-active"
        ? multiAccount
          ? `跟随 · ${sourceChoiceLabel}`
          : sourceChoiceLabel
        : multiAccount
          ? `固定 · ${sourceChoiceLabel}`
          : sourceChoiceLabel;
  const handleSourceOption = (option: (typeof sourceChoices)[number]): void => {
    const choice = option.choice;
    if (!applySourceChoice) {
      setSourceChoice(choice);
      onSourceOpenChange(false);
      return;
    }
    if (committedSourceKey !== undefined && choiceKey(choice) === committedSourceKey) {
      setSourceChoice(choice);
      setSourceNotice(undefined);
      onSourceOpenChange(false);
      return;
    }
    const targetReady = option.status === undefined || option.status === "ready";
    if (targetReady) {
      const matched = selectedIsOfficial
        ? matchWebuiModelInSourceRows(selected, rowsForSource(choice))
        : undefined;
      if (matched) {
        setSourceChoice(choice);
        setSourceNotice(undefined);
        onSourceOpenChange(false);
        (onSourceSelect ?? onSelect)(matched);
        return;
      }
      setSourceChoice(choice);
      onSourceOpenChange(false);
      setSourceNotice(
        selectedIsOfficial && selected
          ? `当前模型在${option.label}没有可用的同款模型，请选择模型以切换来源。`
          : `当前模型不属于${option.label}，请选择模型以切换来源。`,
      );
      return;
    }
    setSourceNotice(`${option.label} 当前不可用，请选择模型使用可用来源。`);
  };
  const sourceAvatar = (() => {
    if (sourceChoice.kind === "pinned") {
      const account = accountByRef.get(sourceChoice.accountRef);
      return {
        accountRef: sourceChoice.accountRef,
        label: account?.displayName?.trim() || sourceChoiceLabel,
        ...(account?.avatarUrl ? { avatarUrl: account.avatarUrl } : {}),
      };
    }
    return {
      ...(activeAccountRef ? { accountRef: activeAccountRef } : {}),
      label: activeAccountLabel ?? sourceChoiceLabel,
      ...(activeAccountRef && accountByRef.get(activeAccountRef)?.avatarUrl
        ? { avatarUrl: accountByRef.get(activeAccountRef)?.avatarUrl }
        : {}),
    };
  })();

  const selectedK = selected ? modelKey(selected) : undefined;
  const needle = query.trim().toLowerCase();
  const textMatches = (...parts: readonly (string | undefined)[]): boolean =>
    needle.length === 0 ||
    parts.some((part) => (part ?? "").toLowerCase().includes(needle));
  const selectedContextLimit = draft?.contextLimit ?? selected?.contextLimit;
  const contextOptions = selected?.contextWindowOptions ?? [];
  const showContextRow =
    showContext &&
    selected !== undefined &&
    contextOptions.length > 0 &&
    folderProviderId === undefined &&
    !sourceOpen;

  const folderProvider = sharedProviders.find(
    (provider) => provider.id === folderProviderId,
  );
  const view = sourceOpen && primaryExists
    ? "source"
    : folderProvider
      ? "provider"
      : "models";

  const rowMeta = (model: WebuiModelPickerEntry): string | undefined => {
    if (!modelRowSelectable(model)) {
      return hasInvalidWebuiModelSource(model) ? "来源无效" : "当前不可用";
    }
    if (webuiModelSourceOf(model).kind === "provider-owned") {
      return (
        webuiModelChannelLabel(model) ??
        (model.providerName?.trim() || "本地配置")
      );
    }
    return undefined;
  };

  const renderModelRow = (model: WebuiModelPickerEntry): ReactElement => {
    const active = selectedK === modelKey(model);
    const selectable = modelRowSelectable(model);
    const source = webuiModelSourceOf(model);
    const meta = rowMeta(model);
    const label = model.displayName ?? model.modelId;
    return (
      <WebuiButton
        key={modelKey(model)}
        variant="selectable-row"
        size="regular"
        className={`webui-model-catalog-row ${active ? "is-active" : ""}`}
        data-webui-model-list-row={modelKey(model)}
        data-webui-model-source={source.kind}
        data-webui-model-row-available={selectable ? "true" : "false"}
        aria-pressed={active}
        disabled={!selectable}
        onClick={() => {
          if (selectable) onSelect(model);
        }}
      >
        <span className="webui-model-catalog-row-name">{label}</span>
        {meta ? <span className="webui-model-catalog-row-meta">{meta}</span> : null}
        {active ? (
          <span className="webui-model-catalog-row-check" aria-hidden="true">
            <IconCheck size={17} stroke={2} />
          </span>
        ) : null}
      </WebuiButton>
    );
  };

  const renderSourceControl = (): ReactElement => {
    if (!multiAccount) {
      return (
        <span
          className="webui-model-source-static"
          data-webui-model-source-static="true"
        >
          <WebuiModelAccountAvatar
            accountRef={sourceAvatar.accountRef}
            label={sourceAvatar.label}
            {...(sourceAvatar.avatarUrl ? { avatarUrl: sourceAvatar.avatarUrl } : {})}
          />
          <span>{sourceChoiceLabel}</span>
        </span>
      );
    }
    return (
      <WebuiButton
        variant="plain"
        size="compact"
        className="webui-model-source-trigger"
        data-testid="model-source-trigger"
        data-webui-model-source-trigger="true"
        data-webui-model-source-pending={sourceChoiceUncommitted ? "true" : "false"}
        aria-label={`MiniMax 模型来源：${sourceTriggerLabel}`}
        onClick={() => {
          setSourceNotice(undefined);
          onSourceOpenChange(true);
        }}
      >
        <WebuiModelAccountAvatar
          accountRef={sourceAvatar.accountRef}
          label={sourceAvatar.label}
          {...(sourceAvatar.avatarUrl ? { avatarUrl: sourceAvatar.avatarUrl } : {})}
        />
        <span>{sourceTriggerLabel}</span>
        <IconChevronDown aria-hidden="true" size={13} stroke={1.8} />
      </WebuiButton>
    );
  };

  const renderSearch = (placeholder: string): ReactElement => (
    <label className="webui-model-catalog-search" htmlFor={searchId}>
      <IconSearch aria-hidden="true" size={16} stroke={1.8} />
      <input
        id={searchId}
        type="search"
        className="webui-model-catalog-search-input"
        aria-label="搜索模型"
        data-webui-model-search="true"
        placeholder={placeholder}
        value={query}
        onChange={(event) => setQuery(event.target.value)}
      />
    </label>
  );

  const closeButton = onClose ? (
    <WebuiIconButton
      tone="bare"
      size="compact"
      className="webui-model-catalog-close"
      label="关闭"
      data-webui-model-close="true"
      onClick={onClose}
    >
      <IconX aria-hidden="true" size={17} stroke={1.8} />
    </WebuiIconButton>
  ) : null;

  if (view === "source") {
    return (
      <div
        className="webui-model-catalog webui-model-catalog--source"
        data-webui-model-view="source"
        data-webui-model-list="true"
      >
        <div className="webui-model-catalog-head">
          <WebuiIconButton
            tone="bare"
            size="compact"
            className="webui-model-catalog-back"
            label="返回"
            data-webui-model-back="true"
            onClick={() => onSourceOpenChange(false)}
          >
            <IconChevronLeft aria-hidden="true" size={19} stroke={1.8} />
          </WebuiIconButton>
          <span className="webui-model-catalog-title">MiniMax 模型来源</span>
          {closeButton}
        </div>
        <div className="webui-model-source-chooser">
          {sourceChoices.map((option, index) => {
            const active =
              choiceKey(option.choice) === choiceKey(sourceChoice);
            const showPinnedCaption =
              option.choice.kind === "pinned" &&
              (index === 0 || sourceChoices[index - 1]?.choice.kind !== "pinned");
            return (
              <Fragment key={choiceKey(option.choice)}>
                {showPinnedCaption ? (
                  <div className="webui-model-source-caption">固定此会话的 MiniMax 来源</div>
                ) : null}
                <WebuiButton
                  variant="selectable-row"
                  size="regular"
                  className={`webui-model-source-row ${active ? "is-active" : ""}`}
                  data-webui-model-source-option={choiceKey(option.choice)}
                  aria-pressed={active}
                  onClick={() => handleSourceOption(option)}
                >
                  {option.choice.kind === "follow-active" ? (
                    <span className="webui-model-source-auto" aria-hidden="true">
                      <IconSparkles size={16} stroke={1.9} />
                    </span>
                  ) : (
                    <WebuiModelAccountAvatar
                      accountRef={option.accountRef}
                      label={option.label}
                      {...(option.avatarUrl ? { avatarUrl: option.avatarUrl } : {})}
                    />
                  )}
                  <span className="webui-model-source-row-label">
                    {option.choice.kind === "follow-active"
                      ? `跟随当前账号 · ${activeAccountLabel ?? "当前账号"}`
                      : option.label}
                  </span>
                  {option.current && option.choice.kind === "pinned" ? (
                    <span className="webui-model-source-current">当前账号</span>
                  ) : null}
                  {option.status && option.status !== "ready" ? (
                    <span className="webui-model-source-current">
                      {option.status === "reauth" ? "需重新授权" : "待验证"}
                    </span>
                  ) : null}
                  {active ? (
                    <span className="webui-model-catalog-row-check" aria-hidden="true">
                      <IconCheck size={17} stroke={2} />
                    </span>
                  ) : null}
                </WebuiButton>
              </Fragment>
            );
          })}
          {sourceNotice ? (
            <p
              className="webui-model-source-notice"
              data-webui-model-source-notice="true"
            >
              {sourceNotice}
            </p>
          ) : null}
          <p className="webui-model-source-note">
            固定后，切换当前账号不会改变此会话的模型来源。Codex 和本地模型始终共享。
          </p>
        </div>
      </div>
    );
  }

  if (view === "provider" && folderProvider) {
    const filteredRows = folderProvider.models.filter((model) =>
      textMatches(
        folderProvider.label,
        folderProvider.providerId,
        model.displayName,
        model.modelId,
      ),
    );
    return (
      <div
        className="webui-model-catalog webui-model-catalog--provider"
        data-webui-model-view="provider"
        data-webui-model-list="true"
        data-webui-model-folder={folderProvider.id}
      >
        <div className="webui-model-catalog-head">
          <WebuiIconButton
            tone="bare"
            size="compact"
            className="webui-model-catalog-back"
            label="返回"
            data-webui-model-back="true"
            onClick={() => onFolderProviderIdChange(undefined)}
          >
            <IconChevronLeft aria-hidden="true" size={19} stroke={1.8} />
          </WebuiIconButton>
          <WebuiModelProviderMark
            providerId={folderProvider.providerId}
            label={folderProvider.label}
          />
          <span className="webui-model-catalog-title">{folderProvider.label}</span>
          <span className="webui-model-catalog-count">
            {folderProvider.models.length} 个模型
          </span>
          {closeButton}
        </div>
        {renderSearch("搜索该供应商的模型")}
        <div className="webui-model-catalog-scroll">
          <div className="webui-model-catalog-section">
            {filteredRows.map(renderModelRow)}
            {filteredRows.length === 0 ? (
              <p className="webui-model-catalog-hint">未找到匹配的模型</p>
            ) : null}
          </div>
        </div>
      </div>
    );
  }

  const officialMatches = primaryExists
    ? sourceRows.filter((model) =>
        textMatches(primaryLabel, model.displayName, model.modelId),
      )
    : [];
  const sharedMatches = sharedProviders
    .map((provider) => ({
      provider,
      models: provider.models.filter((model) =>
        textMatches(provider.label, provider.providerId, model.displayName, model.modelId),
      ),
    }))
    .filter((entry) => entry.models.length > 0);
  const hasSearchMatches = officialMatches.length > 0 || sharedMatches.length > 0;

  return (
    <div
      className="webui-model-catalog"
      data-webui-model-view="models"
      data-webui-model-list="true"
    >
      <div className="webui-model-catalog-head">
        <span className="webui-model-catalog-title">选择模型</span>
        {closeButton}
      </div>
      {renderSearch(
        folderProviderId ? "搜索该供应商的模型" : "搜索全部模型或供应商",
      )}
      {primaryExists ? (
        <p
          className="webui-model-candidate-note"
          data-webui-model-candidate-note="true"
        >
          官方账号候选仅按登录状态列出，可用性不代表已确认套餐权益。
        </p>
      ) : null}
      {applySourceChoice && sourceNotice ? (
        <p
          className="webui-model-source-notice"
          data-webui-model-source-notice="true"
        >
          {sourceNotice}
        </p>
      ) : null}
      <div className="webui-model-catalog-scroll">
        {defaultOption && needle.length === 0 ? (
          <WebuiButton
            variant="selectable-row"
            size="regular"
            className={`webui-model-catalog-row webui-model-catalog-default ${defaultOption.active ? "is-active" : ""}`}
            data-webui-model-list-default="true"
            aria-pressed={defaultOption.active}
            onClick={defaultOption.onSelect}
          >
            <span className="webui-model-catalog-row-name">{defaultOption.label}</span>
            {defaultOption.active ? (
              <span className="webui-model-catalog-row-check" aria-hidden="true">
                <IconCheck size={17} stroke={2} />
              </span>
            ) : null}
          </WebuiButton>
        ) : null}
        {!needle && primaryExists ? (
          <div
            className="webui-model-catalog-section webui-model-catalog-minimax"
            data-webui-model-list-group="minimax"
          >
            <div className="webui-model-catalog-cap">
              <span>{primaryLabel}</span>
              {renderSourceControl()}
            </div>
            {sourceRows.map(renderModelRow)}
            {sourceRows.length === 0 ? (
              <p className="webui-model-catalog-hint">此来源暂无模型</p>
            ) : null}
          </div>
        ) : null}
        {needle && officialMatches.length > 0 ? (
          <div
            className="webui-model-catalog-section webui-model-catalog-minimax"
            data-webui-model-list-group="minimax"
          >
            <div className="webui-model-catalog-cap">
              <span>{primaryLabel}</span>
              {renderSourceControl()}
            </div>
            {officialMatches.map(renderModelRow)}
          </div>
        ) : null}
        {!needle && sharedProviders.length > 0 ? (
          <div
            className="webui-model-catalog-section webui-model-catalog-shared"
            data-webui-model-list-group="shared-providers"
          >
            <div className="webui-model-catalog-cap">
              <span>共享供应商</span>
            </div>
            {sharedProviders.map((provider) => {
              const picked =
                selected &&
                selected.providerId === provider.providerId
                  ? (selected.displayName ?? selected.modelId)
                  : undefined;
              return (
                <WebuiButton
                  key={provider.id}
                  variant="selectable-row"
                  size="regular"
                  className="webui-model-catalog-row webui-model-catalog-folder"
                  data-webui-model-folder={provider.id}
                  data-webui-model-list-group={provider.id}
                  aria-label={`${provider.label}，${provider.models.length} 个模型`}
                  onClick={() => onFolderProviderIdChange(provider.id)}
                >
                  <WebuiModelProviderMark
                    providerId={provider.providerId}
                    label={provider.label}
                  />
                  <span className="webui-model-catalog-row-name">{provider.label}</span>
                  {picked ? (
                    <span className="webui-model-catalog-picked">{picked}</span>
                  ) : null}
                  <span className="webui-model-catalog-folder-end">
                    {provider.models.length} 个模型
                    <IconChevronRight aria-hidden="true" size={14} stroke={1.8} />
                  </span>
                </WebuiButton>
              );
            })}
          </div>
        ) : null}
        {needle &&
          sharedMatches.map(({ provider, models: matched }) => (
            <div
              key={provider.id}
              className="webui-model-catalog-section"
              data-webui-model-list-group={provider.id}
            >
              <div className="webui-model-catalog-cap">
                <span>{provider.label}</span>
              </div>
              {matched.map(renderModelRow)}
            </div>
          ))}
        {((!needle &&
          !primaryExists &&
          sharedProviders.length === 0 &&
          !defaultOption) ||
          (needle && !hasSearchMatches)) ? (
          <p className="webui-model-catalog-hint">未找到匹配的模型</p>
        ) : null}
      </div>
      {showContextRow ? (
        <div
          className="webui-model-catalog-context"
          data-webui-model-catalog-context="true"
        >
          <span className="webui-model-catalog-context-label">上下文窗口</span>
          <span className="webui-model-catalog-context-options">
            {contextOptions.map((value) => {
              const active =
                typeof selectedContextLimit === "number" &&
                selectedContextLimit === value;
              const higherUsage =
                selected?.contextWindowOptionHints?.[String(value)] === "higher_usage";
              return (
                <WebuiButton
                  variant="selectable-row"
                  size="inline-tiny"
                  key={String(value)}
                  type="button"
                  className={`webui-model-catalog-context-option ${active ? "is-active" : ""}`}
                  data-webui-model-context-option={String(value)}
                  aria-pressed={active}
                  disabled={!onSettingChange}
                  onClick={() => onSettingChange?.(selected, { contextLimit: value })}
                >
                  {formatContextWindow(value)}
                  {higherUsage ? (
                    <span className="webui-model-catalog-context-hint">较高用量</span>
                  ) : null}
                </WebuiButton>
              );
            })}
          </span>
        </div>
      ) : null}
    </div>
  );
}
