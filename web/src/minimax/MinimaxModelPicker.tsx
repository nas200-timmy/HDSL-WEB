import { useEffect, useMemo, useRef, useState, type KeyboardEvent as ReactKeyboardEvent, type ReactNode } from "react";
import { CheckIcon, RefreshIcon, SearchIcon, SettingsIcon } from "../components/icons";
import { IconChevronDown, IconPlus } from "./MinimaxIcons";
import { formatContextWindowLabel } from "./contextUsage";
import { modelFamily } from "../pages/chat/ModelPicker";
import type { ModelInfo, PanelAccountOption } from "./types";

interface Props {
  models: ModelInfo[];
  panelAccounts: PanelAccountOption[];
  currentModel: ModelInfo | null;
  busy?: boolean;
  align?: "left" | "right";
  effortOptions?: string[];
  selectedEffort?: string;
  onSelectEffort?: (value: string) => void;
  onSelectRuntime: (m: ModelInfo) => Promise<void>;
  onSelectContextLimit?: (m: ModelInfo, limit: number) => Promise<void>;
  onSelectPanelModel: (accountKey: string, modelId: string) => Promise<boolean>;
  onSyncAllPanelAccounts: () => Promise<void>;
  onOpenProviders: () => void;
}

function effortShortText(opt: string): string {
  switch (opt) {
    case "default": return "默认";
    case "off":
    case "none-thinking": return "关";
    case "low": return "低";
    case "medium": return "中";
    case "high": return "高";
    case "max":
    case "xhigh": return "最高";
    default: return opt;
  }
}

function effortFullLabel(opt: string): string {
  const s = effortShortText(opt);
  return s.startsWith("思考") ? s : `思考·${s}`;
}

const GROUP_LIMIT = 8;

type NavAction = { kind: "runtime"; model: ModelInfo } | { kind: "panel"; account: PanelAccountOption; modelId: string };

export function MinimaxModelPicker(props: Props) {
  const [open, setOpen] = useState(false);
  const [tab, setTab] = useState<"ready" | "panel">("ready");
  const [query, setQuery] = useState("");
  const [collapsedGroups, setCollapsedGroups] = useState<Set<string>>(new Set());
  const [expandedGroups, setExpandedGroups] = useState<Set<string>>(new Set());
  const [busyLabel, setBusyLabel] = useState("");
  const [highlightIndex, setHighlightIndex] = useState(0);

  const searchRef = useRef<HTMLInputElement>(null);
  const triggerRef = useRef<HTMLButtonElement>(null);
  const bodyRef = useRef<HTMLDivElement>(null);
  const flatRef = useRef<{ action: NavAction }[]>([]);
  const keyboardNavRef = useRef(false);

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
    return [...map.values()].sort((a, b) => a.label.localeCompare(b.label, "zh-CN"));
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

  const flatItems = useMemo(() => {
    const out: { key: string; action: NavAction }[] = [];
    if (tab === "ready") {
      for (const g of runtimeGroups) {
        if (collapsedGroups.has(g.providerId) && !query.trim()) continue;
        const limit = !query.trim() && !expandedGroups.has(g.providerId) ? GROUP_LIMIT : g.items.length;
        g.items.slice(0, limit).forEach((m) => out.push({ key: `r:${m.providerId}/${m.modelId}/${m.variant}`, action: { kind: "runtime", model: m } }));
      }
    } else {
      for (const g of panelGroups) {
        if (collapsedGroups.has(`p:${g.account.key}`) && !query.trim()) continue;
        const limit = !query.trim() && !expandedGroups.has(`p:${g.account.key}`) ? GROUP_LIMIT : g.models.length;
        g.models.slice(0, limit).forEach((id) => out.push({ key: `p:${g.account.key}/${id}`, action: { kind: "panel", account: g.account, modelId: id } }));
      }
    }
    return out;
  }, [tab, runtimeGroups, panelGroups, collapsedGroups, expandedGroups, query]);

  flatRef.current = flatItems.map((f) => ({ action: f.action }));

  useEffect(() => {
    if (!open) return;
    setQuery("");
    const hasRuntime = props.models.some((m) => m.enabled);
    setTab(hasRuntime ? "ready" : "panel");
    setHighlightIndex(0);
    keyboardNavRef.current = false;
    const t = window.setTimeout(() => {
      searchRef.current?.focus();
      const sel = bodyRef.current?.querySelector('[data-selected="true"]') as HTMLElement | null;
      sel?.scrollIntoView({ block: "nearest" });
    }, 25);
    return () => window.clearTimeout(t);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open]);

  useEffect(() => {
    if (!open || !keyboardNavRef.current) return;
    const el = bodyRef.current?.querySelector(`[data-nav-index="${highlightIndex}"]`) as HTMLElement | null;
    el?.scrollIntoView({ block: "nearest" });
  }, [highlightIndex, open]);

  useEffect(() => {
    if (highlightIndex >= flatItems.length) setHighlightIndex(Math.max(0, flatItems.length - 1));
  }, [flatItems.length, highlightIndex]);

  const openMenu = () => {
    setOpen((v) => !v);
  };

  const closeMenu = () => {
    setOpen(false);
    triggerRef.current?.focus();
  };

  const toggleGroup = (key: string) => {
    setCollapsedGroups((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  };

  const toggleExpanded = (key: string) => {
    setExpandedGroups((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  };

  const isBusy = Boolean(props.busy || busyLabel);

  const pickRuntime = async (m: ModelInfo) => {
    if (isBusy) return;
    setBusyLabel(m.displayName || m.modelId);
    try {
      await props.onSelectRuntime(m);
      setOpen(false);
    } finally {
      setBusyLabel("");
    }
  };

  const pickPanel = async (a: PanelAccountOption, modelId: string) => {
    if (isBusy) return;
    setBusyLabel(modelId);
    try {
      const ok = await props.onSelectPanelModel(a.key, modelId);
      if (ok) setOpen(false);
    } finally {
      setBusyLabel("");
    }
  };

  const contextOptions = props.currentModel?.contextWindowOptions ?? [];
  const showContextBar = tab === "ready" && contextOptions.length > 1 && Boolean(props.onSelectContextLimit);

  const pickContextLimit = async (limit: number) => {
    const model = props.currentModel;
    if (!model || !props.onSelectContextLimit || isBusy) return;
    if (limit === model.contextLimit) return;
    setBusyLabel(`上下文窗口 ${formatContextWindowLabel(limit)}`);
    try {
      await props.onSelectContextLimit(model, limit);
    } finally {
      setBusyLabel("");
    }
  };

  const pickSyncAll = async () => {
    if (isBusy) return;
    setBusyLabel("同步面板账号");
    try {
      await props.onSyncAllPanelAccounts();
      setTab("ready");
    } finally {
      setBusyLabel("");
    }
  };

  const runAction = (action: NavAction) => {
    if (action.kind === "runtime") void pickRuntime(action.model);
    else void pickPanel(action.account, action.modelId);
  };

  const onMenuKeyDown = (e: ReactKeyboardEvent) => {
    if (e.key === "ArrowDown") {
      e.preventDefault();
      if (flatItems.length === 0) return;
      keyboardNavRef.current = true;
      setHighlightIndex((i) => Math.min(flatItems.length - 1, i + 1));
    } else if (e.key === "ArrowUp") {
      e.preventDefault();
      if (flatItems.length === 0) return;
      keyboardNavRef.current = true;
      setHighlightIndex((i) => Math.max(0, i - 1));
    } else if (e.key === "Enter" && e.target instanceof HTMLInputElement) {
      e.preventDefault();
      const item = flatItems[highlightIndex] || flatItems[0];
      if (item && !isBusy) runAction(item.action);
    } else if (e.key === "Escape") {
      e.preventDefault();
      e.stopPropagation();
      closeMenu();
    }
  };

  const current = props.currentModel;
  const opts = props.effortOptions ?? [];
  const effValue = opts.length > 0 ? (props.selectedEffort && opts.includes(props.selectedEffort) ? props.selectedEffort : opts[0]) : "";
  const effortSuffix = effValue && effValue !== "default" ? effValue : "";
  let navCounter = -1;

  const renderItemShell = (
    key: string,
    isSel: boolean,
    showSub: boolean,
    name: string,
    sub: string,
    tags: ReactNode,
    onPick: () => void,
    title: string,
  ) => {
    const myIndex = ++navCounter;
    return (
      <button
        type="button"
        key={key}
        data-nav-index={myIndex}
        data-selected={isSel ? "true" : undefined}
        className={`mm-mp-item${isSel ? " selected" : ""}${myIndex === highlightIndex ? " highlighted" : ""}`}
        disabled={isBusy}
        title={title}
        onMouseEnter={() => { keyboardNavRef.current = false; setHighlightIndex(myIndex); }}
        onClick={onPick}
      >
        <span className="mm-mp-item-text">
          <span className="mm-mp-item-name">{name}</span>
          {showSub && <span className="mm-mp-item-sub">{sub}</span>}
        </span>
        <span className="mm-mp-item-tags">
          {tags}
          <span className="mm-mp-check-slot">{isSel ? <CheckIcon size={14} /> : null}</span>
        </span>
      </button>
    );
  };

  return (
    <div className="mm-model-picker">
      <button
        ref={triggerRef}
        type="button"
        className={`mm-model-btn${open ? " open" : ""}`}
        title={`切换模型与思考强度${current?.providerName ? " · 当前来源 " + current.providerName : ""}`}
        aria-expanded={open}
        onClick={openMenu}
      >
        <span className="mm-model-btn-text">{current ? current.displayName : "选择模型"}</span>
        {effortSuffix && <span className="mm-model-effort-inline">{effortSuffix}</span>}
        <IconChevronDown size={12} className="mm-pill-caret" />
      </button>

      {open && (
        <>
          <div className="mm-pop-backdrop" onClick={() => setOpen(false)} />
          <div className={`mm-mp-menu${props.align === "right" ? " align-right" : ""}`} onKeyDown={onMenuKeyDown}>
            <div className="mm-mp-tabs">
              <button
                type="button"
                className={`mm-mp-tab${tab === "ready" ? " active" : ""}`}
                onClick={() => { setTab("ready"); setHighlightIndex(0); setTimeout(() => searchRef.current?.focus(), 0); }}
              >
                已接入模型
              </button>
              <button
                type="button"
                className={`mm-mp-tab${tab === "panel" ? " active" : ""}`}
                onClick={() => { setTab("panel"); setHighlightIndex(0); setTimeout(() => searchRef.current?.focus(), 0); }}
              >
                导入面板账号{props.panelAccounts.length > 0 ? ` (${props.panelAccounts.length})` : ""}
              </button>
            </div>

            <div className="mm-mp-search">
              <SearchIcon size={14} />
              <input
                ref={searchRef}
                type="text"
                value={query}
                placeholder={tab === "ready" ? "搜索模型名称、来源…（↑↓ 选择，Enter 切换）" : "搜索面板账号或模型名…"}
                onChange={(e) => { setQuery(e.target.value); setHighlightIndex(0); keyboardNavRef.current = false; }}
              />
            </div>

            {busyLabel && <div className="mm-mp-busy-bar">正在处理：{busyLabel}…</div>}

            <div className="mm-mp-body" ref={bodyRef}>
              {tab === "ready" ? (
                runtimeGroups.length === 0 ? (
                  <div className="mm-mp-empty-box">
                    <div>{query ? "没有匹配的已接入模型" : "还没有可用的模型"}</div>
                    <div className="mm-mp-empty-hint-text">
                      {query ? "换个关键词试试，或到「导入面板账号」接入面板里的 API 账号。" : "可登录 MiniMax 账号，或从「导入面板账号」把面板已有的 API 账号接进来。"}
                    </div>
                    {!query && props.panelAccounts.length > 0 && (
                      <button type="button" className="mm-btn mm-btn-secondary mm-small-btn" onClick={() => { setTab("panel"); setTimeout(() => searchRef.current?.focus(), 0); }}>
                        去导入面板账号
                      </button>
                    )}
                  </div>
                ) : (
                  runtimeGroups.map((g) => {
                    const collapsed = collapsedGroups.has(g.providerId) && !query.trim();
                    const limit = !query.trim() && !expandedGroups.has(g.providerId) ? GROUP_LIMIT : g.items.length;
                    return (
                      <div className="mm-mp-group" key={g.providerId}>
                        <button type="button" className="mm-mp-group-head" onClick={() => toggleGroup(g.providerId)}>
                          <span className={`mm-mp-caret${collapsed ? "" : " open"}`}>›</span>
                          <span className="mm-mp-group-title">{g.label}</span>
                          <span className="mm-mp-group-count">{g.items.length}</span>
                        </button>
                        {!collapsed && g.items.slice(0, limit).map((m) => {
                          const isSel = current?.providerId === m.providerId && current?.modelId === m.modelId;
                          const hasEff = m.effortOptions.length > 0 || Boolean(m.thinkingMode);
                          return renderItemShell(
                            `${m.providerId}/${m.modelId}/${m.variant}`,
                            isSel,
                            Boolean(query.trim()) && m.displayName !== m.modelId,
                            m.displayName || m.modelId,
                            `${m.modelId} · ${g.label}`,
                            <>
                              {hasEff && <em className="mm-mini-tag">思考</em>}
                              {m.imageInput && <em className="mm-mini-tag">图</em>}
                            </>,
                            () => void pickRuntime(m),
                            `${g.label} · ${m.modelId}`,
                          );
                        })}
                        {!collapsed && g.items.length > limit && (
                          <button type="button" className="mm-mp-show-more" onClick={() => toggleExpanded(g.providerId)}>
                            展开全部 {g.items.length} 个模型
                          </button>
                        )}
                        {!collapsed && g.items.length > GROUP_LIMIT && expandedGroups.has(g.providerId) && !query.trim() && (
                          <button type="button" className="mm-mp-show-more" onClick={() => toggleExpanded(g.providerId)}>
                            收起
                          </button>
                        )}
                      </div>
                    );
                  })
                )
              ) : (
                panelGroups.length === 0 ? (
                  <div className="mm-mp-empty-box">
                    <div>{query ? "没有匹配的面板账号模型" : "面板账户列表为空"}</div>
                    <div className="mm-mp-empty-hint-text">
                      {query ? "换个关键词再试试。" : "可先在面板「账户管理」添加 API 账号，之后在这里一键导入到当前实例。"}
                    </div>
                  </div>
                ) : (
                  <>
                    <div className="mm-mp-section-caption">点击模型即可自动接入当前实例并选用，密钥只在面板后端流转。</div>
                    {panelGroups.map(({ account, models }) => {
                      const gKey = `p:${account.key}`;
                      const collapsed = collapsedGroups.has(gKey) && !query.trim();
                      const limit = !query.trim() && !expandedGroups.has(gKey) ? GROUP_LIMIT : models.length;
                      const visible = models.slice(0, limit);
                      return (
                        <div className="mm-mp-group" key={gKey}>
                          <div className="mm-mp-panel-head-row">
                            <button type="button" className="mm-mp-group-head" onClick={() => toggleGroup(gKey)}>
                              <span className={`mm-mp-caret${collapsed ? "" : " open"}`}>›</span>
                              <span className="mm-mp-group-title">{account.label}</span>
                              <span className="mm-mp-group-count">{models.length}</span>
                            </button>
                          </div>
                          {!collapsed && visible.map((id) =>
                            renderItemShell(
                              `${gKey}/${id}`,
                              false,
                              false,
                              id,
                              "",
                              <span className="mm-mp-import-tag"><IconPlus size={11} /> 接入</span>,
                              () => void pickPanel(account, id),
                              `${account.label} · ${account.maskedKey || account.protocol}`,
                            )
                          )}
                          {!collapsed && models.length > limit && (
                            <button type="button" className="mm-mp-show-more" onClick={() => toggleExpanded(gKey)}>
                              展开全部 {models.length} 个
                            </button>
                          )}
                          {!collapsed && models.length > GROUP_LIMIT && expandedGroups.has(gKey) && !query.trim() && (
                            <button type="button" className="mm-mp-show-more" onClick={() => toggleExpanded(gKey)}>收起</button>
                          )}
                        </div>
                      );
                    })}
                  </>
                )
              )}
            </div>

            {tab === "ready" && opts.length > 0 && props.onSelectEffort && (
              <div className="mm-mp-effort-bar">
                <span className="mm-mp-effort-title">思考强度</span>
                <div className="mm-mp-effort-pills">
                  {opts.map((opt) => (
                    <button
                      type="button"
                      key={opt}
                      className={`mm-mp-effort-pill${effValue === opt ? " active" : ""}`}
                      title={effortFullLabel(opt)}
                      disabled={isBusy}
                      onClick={() => props.onSelectEffort?.(opt)}
                    >
                      {effortShortText(opt)}
                    </button>
                  ))}
                </div>
              </div>
            )}

            {showContextBar && (
              <div className="mm-mp-ctx-bar">
                <span className="mm-mp-ctx-title">上下文窗口</span>
                <div className="mm-mp-ctx-pills">
                  {contextOptions.map((opt) => {
                    const key = String(opt);
                    const badge = props.currentModel?.contextWindowOptionBadges[key];
                    const tooltip = props.currentModel?.contextWindowOptionTooltips[key];
                    const hint = props.currentModel?.contextWindowOptionHints[key];
                    // 官方徽标已经写了「用量较高」时不再重复渲染本地提示。
                    const fallbackHint = !badge && hint === "higher_usage" ? "用量较高" : "";
                    return (
                      <button
                        type="button"
                        key={opt}
                        className={`mm-mp-ctx-pill${opt === props.currentModel?.contextLimit ? " active" : ""}`}
                        disabled={isBusy}
                        title={tooltip || (hint === "higher_usage" ? "该档位用量较高" : undefined)}
                        onClick={() => void pickContextLimit(opt)}
                      >
                        <span>{formatContextWindowLabel(opt)}</span>
                        {badge && <em className="mm-mp-ctx-badge">{badge}</em>}
                        {fallbackHint && <span className="mm-mp-ctx-hint">{fallbackHint}</span>}
                      </button>
                    );
                  })}
                </div>
              </div>
            )}

            <div className="mm-mp-foot">
              {tab === "ready" ? (
                <>
                  <button type="button" className="mm-link-btn" onClick={() => { setTab("panel"); setQuery(""); setTimeout(() => searchRef.current?.focus(), 0); }}>
                    <IconPlus size={13} /> 导入面板账号
                  </button>
                  <span className="mm-bar-spacer" />
                  <button type="button" className="mm-link-btn" onClick={() => { setOpen(false); props.onOpenProviders(); }}>
                    <SettingsIcon size={13} /> 管理模型供应商
                  </button>
                </>
              ) : (
                <>
                  <button type="button" className="mm-link-btn" disabled={isBusy} onClick={() => void pickSyncAll()}>
                    <RefreshIcon size={13} /> 全部同步为供应商
                  </button>
                  <span className="mm-bar-spacer" />
                  <button type="button" className="mm-link-btn" onClick={() => { setOpen(false); props.onOpenProviders(); }}>
                    <SettingsIcon size={13} /> 管理模型供应商
                  </button>
                </>
              )}
            </div>
          </div>
        </>
      )}
    </div>
  );
}
