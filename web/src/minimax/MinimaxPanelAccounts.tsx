import { ModelPicker, type ModelGroup } from "../pages/chat/ModelPicker";
import { withBase } from "../base";

interface Props {
  groups: ModelGroup[];
  activeGroup: string | null;
  activeModel: string | null;
  busy: boolean;
  onUseModel: (accountKey: string, modelId: string) => Promise<boolean>;
  onManage: () => void;
}

/**
 * 面板账户来源直接复用面板那套模型选择器（pages/chat/ModelPicker：来源 → 家族 → 模型树），
 * 触发器样式与弹层底色在 mm-panel-model-picker / mm-panel-tree-popup 下覆盖成白色 MiniMax 色板。
 */
export function MinimaxPanelAccounts(props: Props) {
  return (
    <div className="mm-panel-model-picker">
      <ModelPicker
        groups={props.groups}
        account={props.activeGroup}
        model={props.activeModel}
        disabled={props.busy}
        onPick={(account, model) => { void props.onUseModel(account, model); }}
        onManage={props.onManage}
        onAdd={() => { window.open(withBase("/accounts"), "_blank", "noopener,noreferrer"); }}
        emptyLabel="面板账号"
        triggerLabel="面板账号"
        popupClassName="mm-panel-tree-popup"
      />
    </div>
  );
}
