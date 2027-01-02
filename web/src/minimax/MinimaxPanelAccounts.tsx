import { useMemo, useState } from "react";
import { IconPlus, IconRefresh } from "./MinimaxIcons.tsx";
import { matchPanelAccount } from "./modelSources.ts";
import type { ModelProviderRef, PanelAccountOption } from "./types.ts";
import { WebuiButton } from "./webui/ui/button.tsx";
import { WebuiDropdown, type WebuiDropdownTriggerProps } from "./webui/ui/Dropdown.tsx";

interface Props {
  panelAccounts: PanelAccountOption[];
  providers: ModelProviderRef[];
  /** accountKey -> provider_id：接入时后端返回并记住的映射。 */
  panelLinks: Record<string, string>;
  busy: boolean;
  onLink: (accountKey: string) => Promise<void>;
  onSyncAll: () => Promise<void>;
  /** 打开设置里的「模型供应商」页。 */
  onManage: () => void;
}

/**
 * 面板账户体系：与模型选择器分开的一个独立入口。
 *
 * 这里只管「把面板账户管理里的 API 账号接进这个实例」——接入、同步、状态；
 * 模型本身仍然在模型选择器里选（接入后的账号会作为「共享供应商」出现在那里）。
 * 密钥只在面板后端流转，浏览器只看得到掩码。
 */
export function MinimaxPanelAccounts(props: Props) {
  const [open, setOpen] = useState(false);

  const linkedKeys = useMemo(() => {
    const known = new Set(props.providers.map((p) => p.providerId));
    const out = new Set<string>();
    for (const p of props.providers) {
      const account = matchPanelAccount(
        { providerId: p.providerId, name: p.name, baseUrl: p.baseUrl, source: p.source },
        props.panelAccounts,
        props.panelLinks,
        known,
      );
      if (account) out.add(account.key);
    }
    return out;
  }, [props.providers, props.panelAccounts, props.panelLinks]);

  const trigger = (triggerProps: WebuiDropdownTriggerProps) => (
    <WebuiButton
      variant="plain"
      size="compact"
      {...triggerProps}
      className="mm-pill-trigger mm-panel-acct-trigger"
      title="面板账号：把面板账户管理里的 API 账号接进这个实例"
    >
      <IconPlus size={13} />
      <span className="mm-pill-trigger-label">面板账号</span>
      {props.panelAccounts.length > 0 && <span className="mm-mini-tag">{props.panelAccounts.length}</span>}
    </WebuiButton>
  );

  return (
    <WebuiDropdown
      open={open}
      onOpen={() => setOpen(true)}
      onClose={() => setOpen(false)}
      trigger={trigger}
      role="dialog"
      side="top"
      align="end"
      offset={12}
      collision="flip"
      className="mm-panel-acct-menu"
      popupDataAttributes={{ "data-mm-panel-accounts": "true" }}
    >
      <div className="mm-panel-acct-pop" style={{ width: 340, maxWidth: "92vw" }}>
        <div className="mm-list-card-head">面板账号（{props.panelAccounts.length}）</div>
        {props.panelAccounts.length === 0 ? (
          <div className="mm-muted-text" style={{ marginTop: 6 }}>
            面板「账户管理」里还没有可用的 API 账号。可先到{" "}
            <a href="/accounts" target="_blank" rel="noopener noreferrer">面板账户页</a> 添加。
          </div>
        ) : props.panelAccounts.map((a) => {
          const linked = linkedKeys.has(a.key);
          return (
            <div key={a.key} className="mm-panel-acct-row">
              <div className="mm-panel-acct-info">
                <span>
                  {a.label} <em className="mm-mini-tag">{a.models.length} 个模型</em>
                  <em className="mm-mini-tag">{linked ? "已接入" : "未接入"}</em>
                </span>
                <small>{a.maskedKey} · {a.baseUrl}</small>
              </div>
              <button
                type="button"
                className="mm-btn mm-btn-secondary mm-small-btn"
                disabled={props.busy}
                onClick={() => { void props.onLink(a.key); }}
              >
                {linked ? "重新同步" : "接入"}
              </button>
            </div>
          );
        })}
        <div className="mm-list-card-foot">
          <button
            type="button"
            className="mm-btn mm-btn-primary mm-small-btn"
            disabled={props.busy || props.panelAccounts.length === 0}
            onClick={() => { void props.onSyncAll(); }}
          >
            <IconRefresh size={13} /> {props.busy ? "处理中…" : "同步全部"}
          </button>
          <button type="button" className="mm-link-btn" onClick={() => { setOpen(false); props.onManage(); }}>
            管理模型供应商
          </button>
        </div>
        <p className="mm-panel-hint">接入后的账号会作为「共享供应商」出现在模型选择器里；密钥只在面板后端流转。</p>
      </div>
    </WebuiDropdown>
  );
}
