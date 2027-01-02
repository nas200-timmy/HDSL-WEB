import { useMemo, useState } from "react";
import { IconCheck, IconChevronDown, IconChevronRight, IconRefresh } from "./MinimaxIcons.tsx";
import { IconKey } from "@tabler/icons-react";
import { withBase } from "../base";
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
  /** 点选账户下某个模型：未接入自动同步到实例并切换选中模型，成功返回 true。 */
  onUseModel: (accountKey: string, modelId: string) => Promise<boolean>;
  onSyncAll: () => Promise<void>;
  /** 打开设置里的「模型供应商」页。 */
  onManage: () => void;
  activeProviderId?: string;
  activeModelId?: string;
}

const PREVIEW_MODEL_COUNT = 8;

/**
 * 面板账户体系直接选用入口：账户与模型来自面板账户管理（BrandAccounts），
 * 点模型即自动 linkPanelAccount(key, modelId) + models/select，省去先手动同步再找文件夹的两步。
 * 密钥只在面板后端流转，浏览器只看得到掩码。
 */
export function MinimaxPanelAccounts(props: Props) {
  const [open, setOpen] = useState(false);
  const [pendingKey, setPendingKey] = useState<string | null>(null);
  const [expanded, setExpanded] = useState<Record<string, boolean>>({});

  const linkedProviderByKey = useMemo(() => {
    const known = new Set(props.providers.map((p) => p.providerId));
    const map: Record<string, string> = {};
    for (const p of props.providers) {
      const account = matchPanelAccount(
        { providerId: p.providerId, name: p.name, baseUrl: p.baseUrl, source: p.source },
        props.panelAccounts,
        props.panelLinks,
        known,
      );
      if (account) map[account.key] = p.providerId;
    }
    for (const [key, pid] of Object.entries(props.panelLinks)) {
      if (!map[key] && known.has(pid)) map[key] = pid;
    }
    return map;
  }, [props.providers, props.panelAccounts, props.panelLinks]);

  const trigger = (triggerProps: WebuiDropdownTriggerProps) => (
    <WebuiButton
      variant="plain"
      size="compact"
      {...triggerProps}
      className={`mm-pill-trigger mm-panel-acct-trigger${open ? " open" : ""}`}
      title="面板账户模型：点选面板账户管理里的模型直接使用，未接入会自动同步"
    >
      <IconKey size={13} />
      <span className="mm-pill-trigger-label">面板账号</span>
      <IconChevronDown size={11} className="mm-pill-caret" />
    </WebuiButton>
  );

  const pickModel = async (accountKey: string, modelId: string) => {
    if (props.busy || pendingKey) return;
    const token = `${accountKey}::${modelId}`;
    setPendingKey(token);
    try {
      const ok = await props.onUseModel(accountKey, modelId);
      if (ok) setOpen(false);
    } finally {
      setPendingKey(null);
    }
  };

  return (
    <WebuiDropdown
      open={open}
      onOpen={() => setOpen(true)}
      onClose={() => setOpen(false)}
      trigger={trigger}
      role="dialog"
      side="top"
      align="end"
      offset={10}
      collision="flip"
      className="mm-panel-acct-menu"
      popupDataAttributes={{ "data-mm-panel-accounts": "true" }}
    >
      <div className="mm-panel-acct-pop">
        <div className="mm-pap-head">
          <div className="mm-pap-title">面板账户模型</div>
          <div className="mm-pap-sub">直接选用面板账户管理里的模型，未接入会自动同步到本实例</div>
        </div>

        <div className="mm-pap-list">
          {props.panelAccounts.length === 0 ? (
            <div className="mm-pap-empty">
              面板「账户管理」里还没有可用的 API 账号。添加后在这里点选模型即可直接使用。
            </div>
          ) : props.panelAccounts.map((a) => {
            const linkedPid = linkedProviderByKey[a.key];
            const linked = Boolean(linkedPid);
            const isExpanded = Boolean(expanded[a.key]);
            const shownModels = isExpanded ? a.models : a.models.slice(0, PREVIEW_MODEL_COUNT);
            return (
              <div key={a.key} className="mm-pap-account">
                <div className="mm-pap-acct-head">
                  <div className="mm-pap-acct-copy">
                    <div className="mm-pap-acct-name">
                      <span>{a.label}</span>
                      <em className={`mm-mini-tag${linked ? " ok" : ""}`}>{linked ? "已接入" : `${a.models.length} 模型`}</em>
                    </div>
                    <div className="mm-pap-acct-sub">{a.maskedKey} · {a.baseUrl}</div>
                  </div>
                  <button
                    type="button"
                    className="mm-pap-sync-btn"
                    title={linked ? "重新同步该账户的模型与密钥" : "同步该账户到实例"}
                    aria-label={`同步 ${a.label}`}
                    disabled={props.busy || pendingKey !== null}
                    onClick={() => { void props.onLink(a.key); }}
                  >
                    <IconRefresh size={13} />
                  </button>
                </div>
                <div className="mm-pap-models">
                  {shownModels.map((m) => {
                    const token = `${a.key}::${m}`;
                    const isPending = pendingKey === token;
                    const isActive = Boolean(linkedPid && props.activeProviderId === linkedPid && props.activeModelId === m);
                    return (
                      <button
                        type="button"
                        key={m}
                        className={`mm-pap-model-chip${isActive ? " active" : ""}`}
                        title={isActive ? `当前正在使用 ${m}` : `使用 ${m}（${a.label}）`}
                        disabled={props.busy || pendingKey !== null}
                        onClick={() => void pickModel(a.key, m)}
                      >
                        {isActive && <IconCheck size={11} />}
                        <span>{isPending ? `${m}…` : m}</span>
                      </button>
                    );
                  })}
                  {a.models.length > PREVIEW_MODEL_COUNT && (
                    <button
                      type="button"
                      className="mm-pap-more"
                      onClick={() => setExpanded((prev) => ({ ...prev, [a.key]: !prev[a.key] }))}
                    >
                      {isExpanded ? "收起" : `展开其余 ${a.models.length - PREVIEW_MODEL_COUNT} 个`}
                      <IconChevronRight size={11} className={isExpanded ? "up" : ""} />
                    </button>
                  )}
                </div>
              </div>
            );
          })}
        </div>

        <div className="mm-pap-foot">
          <button
            type="button"
            className="mm-btn mm-btn-secondary mm-small-btn"
            disabled={props.busy || pendingKey !== null || props.panelAccounts.length === 0}
            onClick={() => { void props.onSyncAll(); }}
          >
            {props.busy ? "处理中…" : "同步全部"}
          </button>
          <a className="mm-btn mm-btn-secondary mm-small-btn" href={withBase("/accounts")} target="_blank" rel="noopener noreferrer">
            面板账户管理
          </a>
          <button type="button" className="mm-link-btn" onClick={() => { setOpen(false); props.onManage(); }}>
            供应商设置
          </button>
        </div>
      </div>
    </WebuiDropdown>
  );
}
