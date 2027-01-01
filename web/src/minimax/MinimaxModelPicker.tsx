import { useMemo, useRef, useState } from "react";
import { CheckIcon, RefreshIcon, SearchIcon, SettingsIcon } from "../components/icons";
import { IconChevronDown } from "./MinimaxIcons";
import { modelFamily } from "../pages/chat/ModelPicker";
import type { ModelInfo, PanelAccountOption } from "./types";

interface Props {
  models: ModelInfo[];
  panelAccounts: PanelAccountOption[];
  currentModel: ModelInfo | null;
  busy?: boolean;
  align?: "left" | "right";
  onSelectRuntime: (m: ModelInfo) => Promise<void>;
  onSelectPanelModel: (accountKey: string, modelId: string) => Promise<boolean>;
  onSyncAllPanelAccounts: () => Promise<void>;
  onOpenProviders: () => void;
}

/** 按系列折叠子标题（复用面板 ModelPicker 的 modelFamily 归类函数）。 */
function familiesOfModels(models: ModelInfo[]): { family: string; items: ModelInfo[] }[] {
  const map = new Map<string, ModelInfo[]>();
  for (const m of models) {
    const f = modelFamily(m.modelId);
    const arr = map.get(f);
    if (arr) arr.push(m);
    else map.set(f, [m]);
  }
  return [...map.entries()]
    .sort((a, b) => a[0].localeCompare(b[0], "zh-CN"))
    .map(([family, items]) => ({ family, items }));
}

/** 官方 MiniMax 风格的模型下拉：来源分组 + 搜索 + 思考/图标签，并内嵌面板模型账户。 */
export function MinimaxModelPicker(props: Props) {
  const [open, setOpen] = useState(false);
  const [query, setQuery] = useState("");
  const [collapsedGroups, setCollapsedGroups] = useState<Set<string>>(new Set());
  const [busyLabel, setBusyLabel] = useState("");
  const searchRef = useRef<HTMLInputElement>(null);

  const runtimeGroups = useMemo(() => {
    const q = query.trim().toLowerCase();
    const map = new Map<string, { providerId: string; label: string; items: ModelInfo[] }>();
    for (const m of props.models) {
      if (!m.enabled) continue;
      if (q) {
        const hay = `${m.displayName} ${m.modelId} ${m.providerName} ${modelFamily(m.modelId)}`.toLowerCase();
        if (!hay.includes(q)) continue;
      }
      const g = map.get(m.providerId);
      if (g) g.items.push(m);
      else map.set(m.providerId, { providerId: m.providerId, label: m.providerName || m.providerId, items: [m] });
    }
    return [...map.values()];
  }, [props.models, query]);

  const panelGroups = useMemo(() => {
    const q = query.trim().toLowerCase();
    return props.panelAccounts
      .map((a) => {
        const groupMatches = !q || a.label.toLowerCase().includes(q) || a.vendor.toLowerCase().includes(q);
        const list = groupMatches ? a.models : a.models.filter((id) => `${id} ${modelFamily(id)}`.toLowerCase().includes(q));
        return { account: a, models: list };
      })
      .filter((g) => g.models.length > 0);
  }, [props.panelAccounts, query]);

  const toggleGroup = (key: string) => {
    setCollapsedGroups((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  };

  const openMenu = () => {
    setOpen((v) => !v);
    setQuery("");
  };

  const pickRuntime = async (m: ModelInfo) => {
    if (props.busy || busyLabel) return;
    setBusyLabel(m.displayName || m.modelId);
    try {
      await props.onSelectRuntime(m);
      setOpen(false);
    } finally {
      setBusyLabel("");
    }
  };

  const pickPanel = async (a: PanelAccountOption, modelId: string) => {
    if (props.busy || busyLabel) return;
    setBusyLabel(modelId);
    try {
      const ok = await props.onSelectPanelModel(a.key, modelId);
      if (ok) setOpen(false);
    } finally {
      setBusyLabel("");
    }
  };

  const pickSyncAll = async () => {
    if (busyLabel) return;
    setBusyLabel("同步面板账号");
    try {
      await props.onSyncAllPanelAccounts();
    } finally {
      setBusyLabel("");
    }
  };

  const current = props.currentModel;

  return (
    <div className="mm-model-picker">
      <button
        type="button"
        className={`mm-model-btn${open ? " open" : ""}`}
        title={`切换模型与来源${current?.providerName ? " · 当前来源 " + current.providerName : ""}`}
        onClick={openMenu}
      >
        <span className="mm-model-btn-text">{current ? current.displayName : "选择模型"}</span>
        <IconChevronDown size={12} className="mm-pill-caret" />
      </button>

      {open && (
        <>
          <div className="mm-pop-backdrop" onClick={() => setOpen(false)} />
          <div className={`mm-mp-menu${props.align === "right" ? " align-right" : ""}`}>
            <div className="mm-mp-search">
              <SearchIcon size={14} />
              <input
                ref={searchRef}
                type="text"
                value={query}
                placeholder="搜索模型、系列或来源"
                onChange={(e) => setQuery(e.target.value)}
                onKeyDown={(e) => { if (e.key === "Escape") setOpen(false); }}
              />
              {busyLabel && <span className="mm-spinner" title={`正在处理 ${busyLabel}`} />}
            </div>

            {busyLabel && (
              <div className="mm-mp-busy-bar">正在处理：{busyLabel}…</div>
            )}

            <div className="mm-mp-body">
              {runtimeGroups.length === 0 && panelGroups.length === 0 && (
                <div className="mm-empty-hint">没有匹配的模型。可登录 MiniMax 账号、添加 BYOK 供应商或同步面板账号。</div>
              )}

              {runtimeGroups.map((g) => {
                const collapsed = collapsedGroups.has(`r:${g.providerId}`) && !query.trim();
                const families = g.items.length > 24 ? familiesOfModels(g.items) : [{ family: "", items: g.items }];
                return (
                  <div className="mm-mp-group" key={g.providerId}>
                    <button type="button" className="mm-mp-group-head" onClick={() => toggleGroup(`r:${g.providerId}`)}>
                      <span className={`mm-mp-caret${collapsed ? "" : " open"}`}>›</span>
                      <span className="mm-mp-group-title">{g.label}</span>
                      <span className="mm-mp-group-count">{g.items.length}</span>
                    </button>
                    {!collapsed && families.map((f) => (
                      <div key={`${g.providerId}:${f.family}`}>
                        {f.family && <div className="mm-mp-family-label">{f.family}</div>}
                        {f.items.map((m) => {
                          const isSel = current?.providerId === m.providerId && current?.modelId === m.modelId;
                          return (
                            <button
                              type="button"
                              key={`${m.providerId}/${m.modelId}/${m.variant}`}
                              className={`mm-mp-item${isSel ? " selected" : ""}`}
                              disabled={Boolean(busyLabel)}
                              onClick={() => void pickRuntime(m)}
                            >
                              <span className="mm-mp-item-text">
                                <span className="mm-mp-item-name">{m.displayName || m.modelId}</span>
                                {m.displayName !== m.modelId && <span className="mm-mp-item-sub">{m.modelId}</span>}
                              </span>
                              <span className="mm-mp-item-tags">
                                {(m.effortOptions.length > 0 || m.thinkingMode) && <em className="mm-mini-tag">思考</em>}
                                {m.imageInput && <em className="mm-mini-tag">图</em>}
                                {isSel && <CheckIcon size={15} />}
                              </span>
                            </button>
                          );
                        })}
                      </div>
                    ))}
                  </div>
                );
              })}

              {panelGroups.length > 0 && (
                <div className="mm-mp-panel-section">
                  <div className="mm-mp-section-caption">面板账号（点击模型自动接入当前实例，密钥不离开面板后端）</div>
                  {panelGroups.map(({ account, models }) => {
                    const key = `p:${account.key}`;
                    const collapsed = collapsedGroups.has(key) && !query.trim();
                    return (
                      <div className="mm-mp-group" key={key}>
                        <button type="button" className="mm-mp-group-head" onClick={() => toggleGroup(key)}>
                          <span className={`mm-mp-caret${collapsed ? "" : " open"}`}>›</span>
                          <span className="mm-mp-group-title">{account.label}</span>
                          <span className="mm-mp-panel-badge">面板</span>
                          <span className="mm-mp-group-count">{models.length}</span>
                        </button>
                        {!collapsed && models.map((id) => (
                          <button
                            type="button"
                            key={id}
                            className="mm-mp-item"
                            disabled={Boolean(busyLabel)}
                            onClick={() => void pickPanel(account, id)}
                          >
                            <span className="mm-mp-item-text">
                              <span className="mm-mp-item-name">{id}</span>
                              <span className="mm-mp-item-sub">{account.maskedKey || account.protocol}</span>
                            </span>
                            <span className="mm-mp-item-tags">
                              <em className="mm-mini-tag">接入</em>
                            </span>
                          </button>
                        ))}
                      </div>
                    );
                  })}
                </div>
              )}
            </div>

            <div className="mm-mp-foot">
              <button type="button" className="mm-link-btn" disabled={Boolean(busyLabel)} onClick={() => void pickSyncAll()}>
                <RefreshIcon size={13} /> 同步全部面板账号
              </button>
              <div className="mm-bar-spacer" />
              <button type="button" className="mm-link-btn" onClick={() => { setOpen(false); props.onOpenProviders(); }}>
                <SettingsIcon size={13} /> 管理模型供应商
              </button>
            </div>
          </div>
        </>
      )}
    </div>
  );
}
