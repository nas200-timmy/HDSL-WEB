// Ported from mcode-webui/minimax-code (MIT) — see ../UPSTREAM.md for the source commit and the
// adaptations made for this repository. Class names and behaviour are kept as upstream wrote them.

// The effort entry's own popup: one level, the model's real scale, and the
// reset. The model name lives on the separate model entry; this panel never
// claims a level the model's own option list did not offer.

import { useState, type ReactElement } from "react";
import { IconBolt, IconRefresh } from "@tabler/icons-react";

import { WebuiIconButton } from "./button.tsx";
import type {
  WebuiModelPickerDraft,
  WebuiModelPickerEntry,
} from "../contracts/model-view.ts";
import {
  currentEffortValue,
  effortResetOption,
  effortScaleFor,
  isBinaryEffort,
  isUltraEffort,
} from "../projection/effort-scale.ts";
import { effortLabel } from "../projection/thinking-control.ts";
import { WebuiModelEffortSlider } from "./ModelEffortSlider.tsx";

export interface WebuiModelEffortPanelProps {
  readonly model: WebuiModelPickerEntry | undefined;
  readonly draft: WebuiModelPickerDraft;
  readonly onEffortChange: (option: string) => void;
  readonly onResetEffort: () => void;
  readonly unavailableMessage?: string;
}

export function WebuiModelEffortPanel({
  model,
  draft,
  onEffortChange,
  onResetEffort,
  unavailableMessage,
}: WebuiModelEffortPanelProps): ReactElement {
  const [previewLevel, setPreviewLevel] = useState<string | undefined>();
  const scale = effortScaleFor(model);
  const binary = isBinaryEffort(model);
  const currentLevel = currentEffortValue(model, draft);
  const level = previewLevel ?? currentLevel;
  const ultra = isUltraEffort(scale, level, binary);
  const levelLabel = scale.disabled ? "不支持思考" : effortLabel(level);
  const modelName =
    model?.displayName ??
    (model ? `${model.providerId}/${model.modelId}` : "未选择模型");
  // The reset is only meaningful where there is something to reset: a level
  // that already sits where the reset would put it has nothing to put back.
  const canReset = !scale.disabled && level !== effortResetOption(model);

  return (
    <div
      className="webui-model-effort-panel"
      data-webui-model-effort-panel="true"
      data-ultra={ultra ? "true" : "false"}
      data-disabled={scale.disabled ? "true" : "false"}
      data-binary={binary ? "true" : "false"}
    >
      <div className="webui-model-effort-head">
        <IconBolt
          className="webui-model-effort-bolt"
          aria-hidden="true"
          size={19}
          stroke={1.8}
        />
        <span
          className="webui-model-effort-level"
          data-ultra={ultra ? "true" : "false"}
          data-webui-model-panel-level="true"
        >
          {levelLabel}
        </span>
        <WebuiIconButton
          tone="bare"
          size="compact"
          className="webui-model-effort-reset"
          data-webui-model-effort-reset="true"
          label="重置思考程度"
          title="重置思考程度"
          disabled={!canReset}
          onClick={onResetEffort}
        >
          <IconRefresh aria-hidden="true" size={16} stroke={1.5} />
        </WebuiIconButton>
      </div>
      <div className="webui-model-effort-sublevel" aria-hidden="true">
        {ultra ? (
          <span className="webui-model-effort-warning">使用额度消耗更快</span>
        ) : (
          <span className="webui-model-effort-model">{modelName}</span>
        )}
      </div>
      {unavailableMessage ? (
        <p
          className="webui-model-effort-unavailable"
          data-webui-model-panel-unavailable="true"
          role="status"
        >
          {unavailableMessage}
        </p>
      ) : null}
      <WebuiModelEffortSlider
        scale={scale}
        value={currentLevel}
        binary={binary}
        onCommit={onEffortChange}
        onPreviewChange={setPreviewLevel}
      />
    </div>
  );
}
