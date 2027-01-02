// 思考程度按钮：上游 mcode-webui 选择器里独立的那一半（见 webui/UPSTREAM.md）。
// 模型目录已经换成面板那套树，这里只留下这颗按钮和它的滑杆面板，类名与行为与上游一致。

import { useCallback, useId, useState, type ReactElement } from "react";
import { IconBolt } from "@tabler/icons-react";

import { WebuiButton } from "./webui/ui/button.tsx";
import { WebuiDropdown, type WebuiDropdownTriggerProps } from "./webui/ui/Dropdown.tsx";
import type { WebuiModelPickerDraft, WebuiModelPickerEntry } from "./webui/contracts/model-view.ts";
import { resolveModelDraftSelection } from "./webui/projection/model-draft.ts";
import {
  currentEffortValue,
  effortResetOption,
  effortScaleFor,
  isBinaryEffort,
  isUltraEffort,
} from "./webui/projection/effort-scale.ts";
import { effortLabel } from "./webui/projection/thinking-control.ts";
import { WebuiModelEffortPanel } from "./webui/ui/ModelEffortPanel.tsx";

export interface MinimaxEffortControlProps {
  readonly model: WebuiModelPickerEntry | undefined;
  /** option 是用户点选的原始档位（default / off / on / low / medium / high ...），供调用方组装 models/select 参数。 */
  readonly onDraftChange: (draft: WebuiModelPickerDraft, option: string) => void;
  readonly unavailableMessage?: string;
}

export function MinimaxEffortControl({ model, onDraftChange, unavailableMessage }: MinimaxEffortControlProps): ReactElement {
  const [open, setOpen] = useState(false);
  const [draft, setDraft] = useState<WebuiModelPickerDraft>({});
  const triggerId = useId();

  const close = useCallback(() => {
    setOpen(false);
    setDraft({});
  }, []);

  const applyOption = useCallback((option: string) => {
    if (!model) return;
    const resolution = resolveModelDraftSelection({ model, draft, change: { kind: "thinking", option } });
    // 上游 thinkingDraftPatch 对非二态的 off 会返回空补丁；本地预览直接用原始 option，保证滑杆位置跟随手。
    const nextDraft = isBinaryEffort(model)
      ? resolution.draft
      : { ...draft, thinkingEffort: option === "default" ? null : option };
    setDraft(nextDraft);
    onDraftChange(nextDraft, option);
  }, [draft, model, onDraftChange]);

  const handleReset = useCallback(() => {
    if (!model) return;
    applyOption(effortResetOption(model));
  }, [applyOption, model]);

  const scale = effortScaleFor(model);
  const binary = isBinaryEffort(model);
  const currentLevel = currentEffortValue(model, draft);
  const ultra = isUltraEffort(scale, currentLevel, binary);
  const effortText = scale.disabled ? "无思考" : effortLabel(currentLevel);

  const trigger = (triggerProps: WebuiDropdownTriggerProps): ReactElement => (
    <WebuiButton
      variant="plain"
      size="regular"
      {...triggerProps}
      id={triggerId}
      data-testid="composer-effort-trigger"
      data-webui-model-effort-trigger="true"
      data-ultra={ultra ? "true" : "false"}
      data-disabled={scale.disabled ? "true" : "false"}
      data-binary={binary ? "true" : "false"}
      className="webui-model-effort-trigger"
      aria-label={`思考程度：${effortText}`}
      title={scale.disabled ? "该模型不支持思考程度" : `思考程度：${effortText}`}
      disabled={scale.disabled || model === undefined}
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
    <div className="webui-model-selector">
      <WebuiDropdown
        open={open}
        onOpen={() => setOpen(true)}
        onClose={close}
        managed
        managedLayerId="model-picker-effort"
        onManagedRoute={(route) => {
          if (route === "request-close") close();
        }}
        role="dialog"
        labelledBy={triggerId}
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
        trigger={trigger}
      >
        <div className="webui-model-popup" data-webui-model-popup="true">
          <WebuiModelEffortPanel
            model={model}
            draft={draft}
            {...(unavailableMessage ? { unavailableMessage } : {})}
            onEffortChange={applyOption}
            onResetEffort={handleReset}
          />
        </div>
      </WebuiDropdown>
    </div>
  );
}
