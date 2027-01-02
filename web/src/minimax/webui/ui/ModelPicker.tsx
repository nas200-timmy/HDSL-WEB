// Ported from mcode-webui/minimax-code (MIT) — see ../UPSTREAM.md for the source commit and the
// adaptations made for this repository. Class names and behaviour are kept as upstream wrote them.

// The composer's model entry and its two independent popups.
//
// The model chip opens the catalogue; the thinking-level button opens the
// effort panel. They share one selection contract and one set of drafts, but
// neither is a state inside the other popup: the model name is one entry, the
// thinking level another.

import {
  useCallback,
  useId,
  useState,
  type ReactElement,
} from "react";
import { IconBolt, IconChevronDown } from "@tabler/icons-react";

import { WebuiButton } from "./button.tsx";
import {
  WebuiDropdown,
  type WebuiDropdownTriggerProps,
} from "./Dropdown.tsx";
import type {
  WebuiModelPickerDraft,
  WebuiModelPickerEntry,
  WebuiModelProviderGroup,
} from "../contracts/model-view.ts";
import {
  hasInvalidWebuiModelSource,
  webuiModelAccountLabel,
  webuiModelChannelLabel,
  webuiModelResolvedAccountRef,
  webuiModelSourceOf,
} from "../contracts/model-source.ts";
import { webuiModelChipLabel } from "../contracts/model-selection.ts";
import {
  preserveWebuiModelDraftForSourceSwitch,
  resolveModelDraftSelection,
} from "../projection/model-draft.ts";
import {
  currentEffortValue,
  effortResetOption,
  effortScaleFor,
  isBinaryEffort,
  isUltraEffort,
} from "../projection/effort-scale.ts";
import {
  groupModelsForPicker,
  type WebuiModelPickerAccount,
} from "../projection/model-picker-rows.ts";
import { effortLabel } from "../projection/thinking-control.ts";
import {
  WebuiModelAccountAvatar,
  WebuiModelCatalogue,
  WebuiModelProviderMark,
} from "./ModelCatalogue.tsx";
import { WebuiModelEffortPanel } from "./ModelEffortPanel.tsx";

export type {
  WebuiModelPickerDraft,
  WebuiModelPickerEntry,
  WebuiModelProviderGroup,
};

export interface ModelPickerProps {
  readonly models: readonly WebuiModelPickerEntry[];
  readonly selected: WebuiModelPickerEntry | undefined;
  readonly onSelect: (
    model: WebuiModelPickerEntry,
    draft: WebuiModelPickerDraft,
  ) => void;
  readonly onSettingChange: (
    model: WebuiModelPickerEntry,
    draft: WebuiModelPickerDraft,
  ) => void;
  readonly sourceContext?: {
    readonly activeAccountRef?: string;
    readonly activeAccountLabel?: string;
    readonly accounts?: readonly WebuiModelPickerAccount[];
  };
  readonly triggerLabel?: string;
}

type OpenMenu = "models" | "effort" | undefined;

export function WebuiModelPicker({
  models,
  selected,
  onSelect,
  onSettingChange,
  sourceContext,
  triggerLabel,
}: ModelPickerProps): ReactElement {
  const [menu, setMenu] = useState<OpenMenu>(undefined);
  const [groups, setGroups] = useState<readonly WebuiModelProviderGroup[]>([]);
  const [draft, setDraft] = useState<WebuiModelPickerDraft>({});
  const [folderProviderId, setFolderProviderId] = useState<string | undefined>(undefined);
  const [sourceOpen, setSourceOpen] = useState(false);
  const modelTriggerId = useId();
  const effortTriggerId = useId();

  const close = useCallback(() => {
    setMenu(undefined);
    setDraft({});
  }, []);

  const accountLabelFor = useCallback(
    (accountRef: string): string | undefined =>
      sourceContext?.accounts?.find((account) => account.accountRef === accountRef)
        ?.displayName?.trim(),
    [sourceContext?.accounts],
  );

  const handleModelOpen = useCallback(() => {
    setGroups(
      groupModelsForPicker(models, {
        ...(sourceContext?.activeAccountRef
          ? { activeAccountRef: sourceContext.activeAccountRef }
          : {}),
        ...(sourceContext?.activeAccountLabel
          ? { activeAccountLabel: sourceContext.activeAccountLabel }
          : {}),
        ...(sourceContext?.accounts ? { accounts: sourceContext.accounts } : {}),
        ...(selected ? { selected } : {}),
        includeFollowActiveAction: false,
      }),
    );
    setFolderProviderId(undefined);
    setSourceOpen(false);
    setMenu("models");
  }, [models, selected, sourceContext]);

  const handleEffortOpen = useCallback(() => {
    setMenu("effort");
  }, []);

  const handleSelectModel = useCallback(
    (model: WebuiModelPickerEntry) => {
      const resolution = resolveModelDraftSelection({
        model,
        draft: {},
        change: { kind: "select" },
      });
      setDraft(resolution.draft);
      onSelect(model, resolution.draft);
      // The design opens the thinking control right after a model that has
      // one; models without a thinking scale end at the model choice.
      if (effortScaleFor(model).disabled) close();
      else setMenu("effort");
    },
    [close, onSelect],
  );

  const handleCatalogueSettingChange = useCallback(
    (model: WebuiModelPickerEntry, change: WebuiModelPickerDraft) => {
      const nextDraft = { ...draft, ...change };
      setDraft(nextDraft);
      onSettingChange(model, nextDraft);
      close();
    },
    [close, draft, onSettingChange],
  );

  const handleSourceSelect = useCallback(
    (model: WebuiModelPickerEntry) => {
      onSelect(model, preserveWebuiModelDraftForSourceSwitch(selected, draft));
      close();
    },
    [close, draft, onSelect, selected],
  );

  const handleEffortChange = useCallback(
    (option: string) => {
      if (!selected) return;
      const resolution = resolveModelDraftSelection({
        model: selected,
        draft,
        change: { kind: "thinking", option },
      });
      setDraft(resolution.draft);
      onSettingChange(selected, resolution.draft);
    },
    [draft, onSettingChange, selected],
  );

  const handleResetEffort = useCallback(() => {
    if (!selected) return;
    const resolution = resolveModelDraftSelection({
      model: selected,
      draft,
      change: { kind: "thinking", option: effortResetOption(selected) },
    });
    setDraft(resolution.draft);
    onSettingChange(selected, resolution.draft);
  }, [draft, onSettingChange, selected]);

  const selectedSource = selected ? webuiModelSourceOf(selected) : undefined;
  const accountByRef = new Map(
    (sourceContext?.accounts ?? []).map((account) => [account.accountRef, account] as const),
  );
  const activeAccountRef = sourceContext?.activeAccountRef;
  const activeAccountLabel =
    sourceContext?.activeAccountLabel?.trim() ||
    accountLabelFor(activeAccountRef ?? "") ||
    undefined;
  const multiAccount =
    (sourceContext?.accounts?.length ?? 0) > 1 ||
    selectedSource?.kind === "pinned";
  const officialAccountRef =
    selectedSource?.kind === "pinned"
      ? selectedSource.accountRef
      : selected && selectedSource?.kind === "follow-active"
        ? (webuiModelResolvedAccountRef(selected) ?? activeAccountRef)
        : undefined;
  const officialAccount = officialAccountRef
    ? accountByRef.get(officialAccountRef)
    : undefined;
  const officialAccountName =
    (selected && selectedSource?.kind === "pinned"
      ? webuiModelAccountLabel(selected) ??
        (officialAccountRef ? accountLabelFor(officialAccountRef) : undefined) ??
        officialAccountRef
      : activeAccountLabel ??
        (selected ? webuiModelAccountLabel(selected) : undefined) ??
        (officialAccountRef ? accountLabelFor(officialAccountRef) : undefined)) ||
    officialAccountRef;
  const providerOwnedCaption =
    selected
      ? selected.providerName?.trim() ||
        webuiModelChannelLabel(selected) ||
        selected.providerId
      : undefined;
  const providerCaption =
    selectedSource?.kind === "provider-owned"
      ? providerOwnedCaption
      : selectedSource
        ? multiAccount
          ? `${selectedSource.kind === "pinned" ? "固定" : "跟随"} · ${officialAccountName ?? "当前账号"}`
          : officialAccountName
        : undefined;
  const triggerText =
    (selected ? webuiModelChipLabel(selected, accountLabelFor) : undefined) ??
    triggerLabel ??
    "Model";
  const modelTitle = selected?.displayName ?? selected?.modelId ?? triggerText;
  const modelTriggerLabel = `选择模型：${modelTitle}${providerCaption ? ` ${providerCaption}` : ""}`;
  const unavailableMessage = selected
    ? hasInvalidWebuiModelSource(selected)
      ? "模型来源无效，请重新选择模型"
      : selected.available === false
        ? "当前账号不可用，请改选其他来源的模型"
        : undefined
    : undefined;

  const scale = effortScaleFor(selected);
  const binary = isBinaryEffort(selected);
  const currentLevel = currentEffortValue(selected, draft);
  const ultra = isUltraEffort(scale, currentLevel, binary);
  const effortText = scale.disabled ? "无思考" : effortLabel(currentLevel);

  const modelTrigger = (triggerProps: WebuiDropdownTriggerProps): ReactElement => (
    <WebuiButton
      variant="plain"
      size="regular"
      {...triggerProps}
      id={modelTriggerId}
      data-testid="composer-model-trigger"
      data-webui-model-trigger="model"
      className="webui-model-trigger"
      aria-label={modelTriggerLabel}
      title={selected ? triggerText : undefined}
    >
      {selectedSource?.kind === "provider-owned" ? (
        <WebuiModelProviderMark
          providerId={selected?.providerId ?? ""}
          label={providerCaption ?? providerOwnedCaption ?? ""}
          className="webui-model-trigger-mark"
        />
      ) : selectedSource ? (
        <WebuiModelAccountAvatar
          accountRef={officialAccountRef}
          label={officialAccountName}
          {...(officialAccount?.avatarUrl ? { avatarUrl: officialAccount.avatarUrl } : {})}
          className="webui-model-trigger-avatar"
        />
      ) : (
        <WebuiModelProviderMark
          providerId="minimax"
          label="MiniMax"
          className="webui-model-trigger-mark"
        />
      )}
      <span className="webui-model-trigger-title">{modelTitle}</span>
      <IconChevronDown
        aria-hidden="true"
        size={13}
        stroke={1.8}
        className="webui-model-trigger-chevron"
      />
    </WebuiButton>
  );

  const effortTrigger = (triggerProps: WebuiDropdownTriggerProps): ReactElement => (
    <WebuiButton
      variant="plain"
      size="regular"
      {...triggerProps}
      id={effortTriggerId}
      data-testid="composer-effort-trigger"
      data-webui-model-effort-trigger="true"
      data-ultra={ultra ? "true" : "false"}
      data-disabled={scale.disabled ? "true" : "false"}
      data-binary={binary ? "true" : "false"}
      className="webui-model-effort-trigger"
      aria-label={`思考程度：${effortText}`}
      title={scale.disabled ? "该模型不支持思考程度" : `思考程度：${effortText}`}
      disabled={scale.disabled || selected === undefined}
    >
      <IconBolt
        aria-hidden="true"
        size={14}
        stroke={1.9}
        className="webui-model-effort-trigger-icon"
      />
      <span className="webui-model-effort-trigger-label">{effortText}</span>
    </WebuiButton>
  );

  return (
    <div className="webui-model-selector" data-webui-model-selector="true">
      <WebuiDropdown
        open={menu === "models"}
        onOpen={handleModelOpen}
        onClose={close}
        managed
        managedLayerId="model-picker-models"
        onManagedRoute={(route, event) => {
          if (route !== "request-close") return;
          if (event?.kind === "escape" && sourceOpen) {
            setSourceOpen(false);
            return;
          }
          if (event?.kind === "escape" && folderProviderId !== undefined) {
            setFolderProviderId(undefined);
            return;
          }
          close();
        }}
        role="dialog"
        labelledBy={modelTriggerId}
        side="top"
        align="end"
        offset={12}
        placementKey={`models-${folderProviderId ?? "root"}-${sourceOpen ? "source" : "root"}`}
        collision="flip"
        className="webui-model-menu webui-model-menu--models"
        popupDataAttributes={{
          "data-webui-model-menu": "true",
          "data-webui-model-menu-kind": "models",
        }}
        trigger={modelTrigger}
      >
        <div className="webui-model-popup" data-webui-model-popup="true">
          <WebuiModelCatalogue
            groups={groups}
            selected={selected}
            draft={draft}
            {...(sourceContext ? { sourceContext } : {})}
            onSelect={handleSelectModel}
            applySourceChoice
            onSourceSelect={handleSourceSelect}
            onSettingChange={handleCatalogueSettingChange}
            showContext
            folderProviderId={folderProviderId}
            onFolderProviderIdChange={setFolderProviderId}
            sourceOpen={sourceOpen}
            onSourceOpenChange={setSourceOpen}
            onClose={close}
          />
        </div>
      </WebuiDropdown>
      <WebuiDropdown
        open={menu === "effort"}
        onOpen={handleEffortOpen}
        onClose={close}
        managed
        managedLayerId="model-picker-effort"
        onManagedRoute={(route) => {
          if (route === "request-close") close();
        }}
        role="dialog"
        labelledBy={effortTriggerId}
        side="top"
        align="end"
        offset={12}
        placementKey="effort"
        collision="flip"
        className="webui-model-menu webui-model-menu--effort"
        popupDataAttributes={{
          "data-webui-model-menu": "true",
          "data-webui-model-menu-kind": "effort",
        }}
        trigger={effortTrigger}
      >
        <div className="webui-model-popup" data-webui-model-popup="true">
          <WebuiModelEffortPanel
            model={selected}
            draft={draft}
            {...(unavailableMessage ? { unavailableMessage } : {})}
            onEffortChange={handleEffortChange}
            onResetEffort={handleResetEffort}
          />
        </div>
      </WebuiDropdown>
    </div>
  );
}
