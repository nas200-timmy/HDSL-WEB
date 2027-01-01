import { useEffect, useMemo, useRef, useState, type KeyboardEvent as ReactKeyboardEvent } from "react";
import { CheckIcon, RefreshIcon, SearchIcon, SettingsIcon } from "../components/icons";
import { IconChevronDown, IconPlus } from "./MinimaxIcons";
import { formatContextWindowLabel } from "./contextUsage";
import {
  buildModelSourceTree,
  filterSourceTree,
  locateModel,
  sourceShortLabel,
  type PickerModel,
  type PickerSection,
  type PickerSource,
} from "./modelSources";
import type { ModelInfo, ModelProviderRef, PanelAccountOption } from "./types";

interface Props {
  models: ModelInfo[];
  providers: ModelProviderRef[];
  panelAccounts: PanelAccountOption[];
  /** accountKey -> provider_id：接入面板账号时后端返回的映射。 */
  panelLinks: Record<string, string>;
  /** null = 账号状态未知（不把官方模型标成不可用）。 */
  accountLoggedIn: boolean | null;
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
  onOpenLogin?: () => void;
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

// 展开 / 隐藏状态存 localStorage：一个面板账号动辄上百个模型，每次打开都从零展开会变成滚动马拉松。
const OPEN_KEY = "mm.modelPicker.open";
const HIDDEN_KEY = "mm.modelPicker.hidden";

function readOpenState(): Record<string, boolean> {
  try {
    const raw = JSON.parse(localStorage.getItem(OPEN_KEY) ?? "{}") as unknown;
    if (!raw || typeof raw !== "object" || Array.isArray(raw)) return {};
    const out: Record<string, boolean> = {};
    for (const [k, v] of Object.entries(raw as Record<string, unknown>)) {
      if (typeof v === "boolean") out[k] = v;
    }
    return out;
  } catch {
    return {};
  }
}

function readHidden(): Set<string> {
  try {
    const raw = JSON.parse(localStorage.getItem(HIDDEN_KEY) ?? "[]") as unknown;
    return new Set(Array.isArray(raw) ? raw.filter((x): x is string => typeof x === "string") : []);
  } catch {
    return new Set();
  }
}

function familyKey(sourceKey: string, family: string): string {
  return `${sourceKey}\u0000${family}`;
}

type NavAction =
  | { kind: "runtime"; model: ModelInfo }
  | { kind: "panel"; accountKey: string; modelId: string };

type PlanNode =
  | { t: "section"; key: string; section: PickerSection; open: boolean; defaultOpen: boolean }
  | { t: "source"; key: string; source: PickerSource; open: boolean; defaultOpen: boolean }
  | { t: "family"; key: string; sourceKey: string; name: string; count: number; open: boolean; defaultOpen: boolean }
  | { t: "model"; key: string; source: PickerSource; model: PickerModel; navIndex: number; depth: number; disabled: boolean }
  | { t: "notice"; key: string; text: string; action?: "login" | "providers"; depth: number };

/**
 * 模型选择器：资源管理器式树，分区（MiniMax 账号 / 面板账号 / MiniMax Code 供应商）
 * → 来源（账号或供应商）→ 品牌（模型家族）→ 模型。面板账号未接入时点模型会先接入再选用。
 */
export function MinimaxModelPicker(props: Props) {
  const [open, setOpen] = useState(false);
  const [query, setQuery] = useState("");
  const [openState, setOpenState] = useState<Record<string, boolean>>(readOpenState);
  const [hidden, setHidden] = useState<Set<string>>(readHidden);
  const [showHidden, setShowHidden] = useState(false);
  const [busyLabel, setBusyLabel] = useState("");
  const [highlightIndex, setHighlightIndex] = useState(0);

  const searchRef = useRef<HTMLInputElement>(null);
  const triggerRef = useRef<HTMLButtonElement>(null);
  const bodyRef = useRef<HTMLDivElement>(null);
  const keyboardNavRef = useRef(false);

  useEffect(() => {
    try {
      localStorage.setItem(OPEN_KEY, JSON.stringify(openState));
    } catch {
      // 存储不可用时只在本次会话内生效。
    }
  }, [openState]);

  useEffect(() => {
    try {
      localStorage.setItem(HIDDEN_KEY, JSON.stringify([...hidden]));
    } catch {
      // 同上。
    }
  }, [hidden]);

  const tree = useMemo(
    () => buildModelSourceTree({
      models: props.models,
      providers: props.providers,
      panelAccounts: props.panelAccounts,
      panelLinks: props.panelLinks,
      accountLoggedIn: props.accountLoggedIn,
    }),
    [props.models, props.providers, props.panelAccounts, props.panelLinks, props.accountLoggedIn],
  );

  const visibleTree = useMemo(() => filterSourceTree(tree, query), [tree, query]);

  const current = props.currentModel;
  const location = useMemo(
    () => locateModel(tree, current?.providerId, current?.modelId),
    [tree, current?.providerId, current?.modelId],
  );

  // 默认展开策略：MiniMax 账号分区整段展开（登录账号的模型一打开就要看得见），
  // 其余分区只展开当前模型所在的来源 / 品牌，点过的分支会被记住。
  const autoOpen = useMemo(() => {
    const keys = new Set<string>();
    if (location) {
      keys.add(`s:${location.section.kind}`);
      keys.add(location.source.key);
      if (location.family) keys.add(familyKey(location.source.key, location.family.name));
    }
    return keys;
  }, [location]);

  const searching = query.trim().length > 0;

  const plan = useMemo(() => {
    const nodes: PlanNode[] = [];
    const actions: { action: NavAction; disabled: boolean }[] = [];
    let nav = 0;

    const pushModel = (source: PickerSource, model: PickerModel, depth: number) => {
      const disabled = Boolean(source.unavailable);
      nodes.push({ t: "model", key: model.key, source, model, navIndex: nav, depth, disabled });
      actions.push({
        action: model.runtime
          ? { kind: "runtime", model: model.runtime }
          : { kind: "panel", accountKey: model.panelAccountKey ?? "", modelId: model.modelId },
        disabled,
      });
      nav += 1;
    };

    const isOpen = (key: string, defaultOpen: boolean): boolean => {
      if (searching) return true;
      const explicit = openState[key];
      return explicit === undefined ? defaultOpen : explicit;
    };

    for (const section of visibleTree) {
      const sKey = `s:${section.kind}`;
      const sOpen = isOpen(sKey, true);
      nodes.push({ t: "section", key: sKey, section, open: sOpen, defaultOpen: true });
      if (!sOpen) continue;
      const sources = section.sources.filter((s) => !hidden.has(s.key));
      if (sources.length === 0) {
        const action = section.kind === "tui"
          ? "providers"
          : section.kind === "account" && props.accountLoggedIn === false ? "login" : undefined;
        nodes.push({ t: "notice", key: `${sKey}/empty`, text: section.empty, action, depth: 1 });
        continue;
      }
      // 账号分区默认整段展开：付费订阅的官方模型不能藏在折叠的分支里。
      const expandAll = section.kind === "account";
      for (const source of sources) {
        const srcDefault = expandAll || autoOpen.has(source.key) || sources.length === 1;
        const srcOpen = isOpen(source.key, srcDefault);
        nodes.push({ t: "source", key: source.key, source, open: srcOpen, defaultOpen: srcDefault });
        if (!srcOpen) continue;
        if (source.unavailable) {
          nodes.push({ t: "notice", key: `${source.key}/unavailable`, text: source.unavailable, action: "login", depth: 1 });
        }
        if (source.families.length <= 1) {
          for (const model of source.families[0]?.models ?? []) pushModel(source, model, 1);
          continue;
        }
        for (const family of source.families) {
          const fKey = familyKey(source.key, family.name);
          const fDefault = expandAll || autoOpen.has(fKey);
          const fOpen = isOpen(fKey, fDefault);
          nodes.push({ t: "family", key: fKey, sourceKey: source.key, name: family.name, count: family.models.length, open: fOpen, defaultOpen: fDefault });
          if (!fOpen) continue;
          for (const model of family.models) pushModel(source, model, 2);
        }
      }
    }
    return { nodes, actions };
  }, [visibleTree, openState, hidden, autoOpen, searching, props.accountLoggedIn]);

  const flatCount = plan.actions.length;

  useEffect(() => {
    if (!open) return;
    setQuery("");
    setHighlightIndex(0);
    setShowHidden(false);
    keyboardNavRef.current = false;
    // 不把选中项滚进视口：当前模型常在树底部（面板 / TUI），一滚就把最上面的
    // MiniMax 账号分区顶出去了。菜单每次重挂载，列表本来就从顶部开始。
    const t = window.setTimeout(() => {
      searchRef.current?.focus();
      if (bodyRef.current) bodyRef.current.scrollTop = 0;
    }, 25);
    return () => window.clearTimeout(t);
  }, [open]);

  useEffect(() => {
    if (!open || !keyboardNavRef.current) return;
    const el = bodyRef.current?.querySelector(`[data-nav-index="${highlightIndex}"]`) as HTMLElement | null;
    el?.scrollIntoView({ block: "nearest" });
  }, [highlightIndex, open]);

  useEffect(() => {
    if (highlightIndex >= flatCount) setHighlightIndex(Math.max(0, flatCount - 1));
  }, [flatCount, highlightIndex]);

  const closeMenu = () => {
    setOpen(false);
    triggerRef.current?.focus();
  };

  const toggleOpen = (key: string, defaultOpen: boolean) => {
    setOpenState((prev) => {
      const now = prev[key] === undefined ? defaultOpen : prev[key];
      return { ...prev, [key]: !now };
    });
  };

  const hideSource = (key: string) => {
    setHidden((prev) => new Set(prev).add(key));
    setOpenState((prev) => {
      if (prev[key] === undefined) return prev;
      const next = { ...prev };
      delete next[key];
      return next;
    });
  };

  const showSource = (key: string) => {
    setHidden((prev) => {
      const next = new Set(prev);
      next.delete(key);
      return next;
    });
  };

  const hiddenSources = useMemo(
    () => tree.flatMap((section) => section.sources
      .filter((s) => hidden.has(s.key))
      .map((source) => ({ source, sectionTitle: section.title }))),
    [tree, hidden],
  );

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

  const pickPanel = async (accountKey: string, modelId: string) => {
    if (isBusy) return;
    setBusyLabel(modelId);
    try {
      const ok = await props.onSelectPanelModel(accountKey, modelId);
      if (ok) setOpen(false);
    } finally {
      setBusyLabel("");
    }
  };

  const contextOptions = current?.contextWindowOptions ?? [];
  const showContextBar = contextOptions.length > 1 && Boolean(props.onSelectContextLimit);

  const pickContextLimit = async (limit: number) => {
    const model = current;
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
    } finally {
      setBusyLabel("");
    }
  };

  const runAction = (action: NavAction) => {
    if (action.kind === "runtime") void pickRuntime(action.model);
    else void pickPanel(action.accountKey, action.modelId);
  };

  const onMenuKeyDown = (e: ReactKeyboardEvent) => {
    if (e.key === "ArrowDown") {
      e.preventDefault();
      if (flatCount === 0) return;
      keyboardNavRef.current = true;
      setHighlightIndex((i) => Math.min(flatCount - 1, i + 1));
    } else if (e.key === "ArrowUp") {
      e.preventDefault();
      if (flatCount === 0) return;
      keyboardNavRef.current = true;
      setHighlightIndex((i) => Math.max(0, i - 1));
    } else if (e.key === "Enter" && e.target instanceof HTMLInputElement) {
      e.preventDefault();
      const item = plan.actions[highlightIndex] ?? plan.actions[0];
      if (item && !item.disabled && !isBusy) runAction(item.action);
    } else if (e.key === "Escape") {
      e.preventDefault();
      e.stopPropagation();
      closeMenu();
    }
  };

  const opts = props.effortOptions ?? [];
  const effValue = opts.length > 0 ? (props.selectedEffort && opts.includes(props.selectedEffort) ? props.selectedEffort : opts[0]) : "";
  const effortSuffix = effValue && effValue !== "default" ? effValue : "";

  const renderModelRow = (node: Extract<PlanNode, { t: "model" }>) => {
    const { model, source } = node;
    const runtime = model.runtime;
    const isSel = Boolean(runtime && current && current.providerId === runtime.providerId && current.modelId === runtime.modelId);
    const showSub = searching && model.displayName !== model.modelId;
    const title = runtime
      ? `${source.label} · ${model.modelId}${node.disabled ? ` · ${source.unavailable}` : ""}`
      : `${source.label} · ${model.modelId}（点击后接入当前实例并选用）`;
    return (
      <button
        type="button"
        key={node.key}
        data-nav-index={node.navIndex}
        data-selected={isSel ? "true" : undefined}
        className={`mm-mp-item depth-${node.depth}${isSel ? " selected" : ""}${node.navIndex === highlightIndex ? " highlighted" : ""}`}
        disabled={isBusy || node.disabled}
        title={title}
        onMouseEnter={() => { keyboardNavRef.current = false; setHighlightIndex(node.navIndex); }}
        onClick={() => {
          if (node.disabled) return;
          if (runtime) void pickRuntime(runtime);
          else void pickPanel(model.panelAccountKey ?? "", model.modelId);
        }}
      >
        <span className="mm-mp-item-text">
          <span className="mm-mp-item-name">{model.displayName}</span>
          {showSub && <span className="mm-mp-item-sub">{model.modelId}</span>}
        </span>
        <span className="mm-mp-item-tags">
          {model.thinking && <em className="mm-mini-tag">思考</em>}
          {model.image && <em className="mm-mini-tag">图</em>}
          {!runtime && <span className="mm-mp-import-tag"><IconPlus size={11} /> 接入</span>}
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
        title={location
          ? `切换模型与思考强度 · 当前来源：${location.section.title} / ${location.source.label}`
          : "切换模型与思考强度"}
        aria-expanded={open}
        onClick={() => setOpen((v) => !v)}
      >
        <span className="mm-model-btn-text">{current ? current.displayName : "选择模型"}</span>
        {location && (
          <span className={`mm-model-src kind-${location.section.kind}`}>{sourceShortLabel(location.section.kind)}</span>
        )}
        {effortSuffix && <span className="mm-model-effort-inline">{effortSuffix}</span>}
        <IconChevronDown size={12} className="mm-pill-caret" />
      </button>

      {open && (
        <>
          <div className="mm-pop-backdrop" onClick={() => setOpen(false)} />
          <div className={`mm-mp-menu${props.align === "right" ? " align-right" : ""}`} onKeyDown={onMenuKeyDown}>
            <div className="mm-mp-search">
              <SearchIcon size={14} />
              <input
                ref={searchRef}
                type="text"
                value={query}
                placeholder="搜索模型、品牌或来源（↑↓ 选择，Enter 切换）"
                onChange={(e) => { setQuery(e.target.value); setHighlightIndex(0); keyboardNavRef.current = false; }}
              />
            </div>

            {busyLabel && <div className="mm-mp-busy-bar">正在处理：{busyLabel}…</div>}

            <div className="mm-mp-body" ref={bodyRef}>
              {plan.nodes.map((node) => {
                if (node.t === "section") {
                  return (
                    <div className="mm-mp-section" key={node.key}>
                      <button
                        type="button"
                        className={`mm-mp-section-head${node.open ? " open" : ""}`}
                        onClick={() => toggleOpen(node.key, node.defaultOpen)}
                      >
                        <span className={`mm-mp-caret${node.open ? " open" : ""}`}>›</span>
                        <span className="mm-mp-section-title">{node.section.title}</span>
                        <span className="mm-mp-group-count">{node.section.count}</span>
                      </button>
                      {node.open && <div className="mm-mp-section-hint">{node.section.hint}</div>}
                    </div>
                  );
                }
                if (node.t === "source") {
                  const { source } = node;
                  const badge = source.kind === "account" && source.badge === "登录账号" && props.accountLoggedIn === true
                    ? "已登录"
                    : source.badge;
                  return (
                    <div className="mm-mp-src-row" key={node.key}>
                      <button
                        type="button"
                        className="mm-mp-group-head"
                        title={source.sub ? `${source.label} · ${source.sub}` : source.label}
                        onClick={() => toggleOpen(node.key, node.defaultOpen)}
                      >
                        <span className={`mm-mp-caret${node.open ? " open" : ""}`}>›</span>
                        <span className="mm-mp-group-title">{source.label}</span>
                        {badge && <span className="mm-mp-panel-badge">{badge}</span>}
                        <span className="mm-mp-group-count">{source.count}</span>
                      </button>
                      <button
                        type="button"
                        className="mm-mp-src-hide"
                        title="隐藏这个来源"
                        onClick={() => hideSource(source.key)}
                      >
                        隐藏
                      </button>
                    </div>
                  );
                }
                if (node.t === "family") {
                  return (
                    <button
                      type="button"
                      key={node.key}
                      className="mm-mp-family-head"
                      onClick={() => toggleOpen(node.key, node.defaultOpen)}
                    >
                      <span className={`mm-mp-caret${node.open ? " open" : ""}`}>›</span>
                      <span className="mm-mp-family-name">{node.name}</span>
                      <span className="mm-mp-group-count">{node.count}</span>
                    </button>
                  );
                }
                if (node.t === "notice") {
                  return (
                    <div className={`mm-mp-notice depth-${node.depth}`} key={node.key}>
                      <span>{node.text}</span>
                      {node.action === "login" && props.onOpenLogin && (
                        <button type="button" className="mm-link-btn" onClick={() => { setOpen(false); props.onOpenLogin?.(); }}>
                          去登录
                        </button>
                      )}
                      {node.action === "providers" && (
                        <button type="button" className="mm-link-btn" onClick={() => { setOpen(false); props.onOpenProviders(); }}>
                          去添加
                        </button>
                      )}
                    </div>
                  );
                }
                return renderModelRow(node);
              })}

              {!searching && hiddenSources.length > 0 && (
                <div className="mm-mp-hidden">
                  <button type="button" className="mm-mp-hidden-toggle" onClick={() => setShowHidden((v) => !v)}>
                    {showHidden ? "收起已隐藏来源" : `已隐藏 ${hiddenSources.length} 个来源`}
                  </button>
                  {showHidden && hiddenSources.map(({ source, sectionTitle }) => (
                    <div className="mm-mp-hidden-row" key={source.key}>
                      <span>{sectionTitle} · {source.label}</span>
                      <button type="button" onClick={() => showSource(source.key)}>显示</button>
                    </div>
                  ))}
                </div>
              )}
            </div>

            {opts.length > 0 && props.onSelectEffort && (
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
                    const badge = current?.contextWindowOptionBadges[key];
                    const tooltip = current?.contextWindowOptionTooltips[key];
                    const hint = current?.contextWindowOptionHints[key];
                    // 官方徽标已经写了「用量较高」时不再重复渲染本地提示。
                    const fallbackHint = !badge && hint === "higher_usage" ? "用量较高" : "";
                    return (
                      <button
                        type="button"
                        key={opt}
                        className={`mm-mp-ctx-pill${opt === current?.contextLimit ? " active" : ""}`}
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
              <button type="button" className="mm-link-btn" disabled={isBusy} onClick={() => void pickSyncAll()}>
                <RefreshIcon size={13} /> 同步面板账号
              </button>
              <span className="mm-bar-spacer" />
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
