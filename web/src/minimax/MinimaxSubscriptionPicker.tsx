import { useMemo } from "react";
import { ModelPicker } from "../pages/chat/ModelPicker";
import type { ModelInfo } from "./types";
import { isManagedAccountModel } from "./modelPickerAdapter";
import { buildSubscriptionGroup, SUBSCRIPTION_SOURCE } from "./subscriptionModels";
import { formatContextWindowLabel } from "./contextUsage";

interface Props {
  models: ModelInfo[];
  currentModel: ModelInfo | null;
  /** null = 账号状态未知，此时照常列出模型。 */
  accountLoggedIn: boolean | null;
  onSelect: (m: ModelInfo) => Promise<void>;
  onSelectContextLimit?: (m: ModelInfo, limit: number) => Promise<void>;
  /** 打开官方账号登录弹窗。 */
  onOpenLogin: () => void;
}

/**
 * 订阅账号（官方 managed-login）的模型选择器：直接复用面板那套树
 * （pages/chat/ModelPicker），外观与左边的「面板账号」完全一致。
 *
 * 面板账号、自建供应商与终端里配好 key 的供应商都不在这里：面板账号走左边的入口，
 * 终端配置的回终端切。触发器在当前模型不是订阅账号时仍显示它的名字，并标明「非订阅」，
 * 免得出现「不知道现在用的是哪个模型」的情况。
 */
export function MinimaxSubscriptionPicker(props: Props) {
  const { group, byId } = useMemo(
    () => buildSubscriptionGroup(props.models, props.currentModel),
    [props.models, props.currentModel],
  );
  const loggedOut = props.accountLoggedIn === false;
  const current = props.currentModel;
  const onSubscription = Boolean(current && isManagedAccountModel(current));

  const triggerLabel = !current
    ? "订阅账号"
    : onSubscription
      ? (loggedOut ? `${current.modelId} · 未登录` : current.modelId)
      : `${current.modelId} · 非订阅`;

  const contextRow = current && onSubscription && props.onSelectContextLimit && current.contextWindowOptions.length > 0 ? (
    <div className="mm-sub-context">
      <span className="mm-sub-context-label">上下文窗口</span>
      <span className="mm-sub-context-options">
        {current.contextWindowOptions.map((value) => {
          const key = String(value);
          const tip = current.contextWindowOptionTooltips[key] || current.contextWindowOptionBadges[key] || "";
          return (
            <button
              type="button"
              key={key}
              className={`mm-sub-context-option${value === current.contextLimit ? " active" : ""}`}
              title={tip || undefined}
              onClick={() => { void props.onSelectContextLimit?.(current, value); }}
            >
              {formatContextWindowLabel(value)}
              {current.contextWindowOptionHints[key] === "higher_usage" ? (
                <span className="mm-sub-context-hint">较高用量</span>
              ) : null}
            </button>
          );
        })}
      </span>
    </div>
  ) : null;

  const loginRow = (
    <div className="mm-sub-login">
      <button type="button" className="mm-sub-login-btn" onClick={props.onOpenLogin}>登录订阅账号</button>
    </div>
  );

  return (
    <div className="mm-panel-model-picker mm-sub-model-picker">
      <ModelPicker
        groups={loggedOut ? [] : [group]}
        account={onSubscription ? SUBSCRIPTION_SOURCE : null}
        model={onSubscription && current ? current.modelId : null}
        disabled={false}
        onPick={(_source, modelId) => {
          const m = byId.get(modelId);
          if (m) void props.onSelect(m);
        }}
        emptyLabel={triggerLabel}
        emptyText="登录后这里会列出订阅账号可用的模型"
        flat
        defaultExpanded
        popupClassName="mm-panel-tree-popup"
        popupFooter={loggedOut ? loginRow : contextRow}
      />
    </div>
  );
}
