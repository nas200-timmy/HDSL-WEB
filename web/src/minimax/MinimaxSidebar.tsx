import { useEffect, useMemo, useRef, useState } from "react";
import type { AccountState, SessionItem } from "./types";
import { isAccountLoggedIn } from "./normalize";
import { MmModal } from "./MinimaxUi";
import { withBase } from "../base";
import { buildSidebarSections, formatSidebarTime } from "./sidebarModel";
import { UserAvatarImage } from "./DefaultAvatars";
import octopusRail from "./assets/octopus-rail.png";
import agentIcon from "./assets/agent-icon.png";
import {
  IconArchive,
  IconArrowLeft,
  IconCheck,
  IconChevronRight,
  IconClose,
  IconEdit,
  IconFork,
  IconFolder,
  IconKeyboard,
  IconList,
  IconLogout,
  IconMoon,
  IconMore,
  IconPanelLeft,
  IconPerson,
  IconPin,
  IconPlus,
  IconSearch,
  IconSettings,
  IconSliders,
  IconSun,
  MmLogoIcon,
} from "./MinimaxIcons";

interface Props {
  instanceName: string;
  sessions: SessionItem[];
  activeSessionId: string | null;
  runningIds: Record<string, boolean>;
  account: AccountState | null;
  loadingSessions: boolean;
  mobileOpen: boolean;
  collapsed: boolean;
  isDark: boolean;
  onToggleCollapse: () => void;
  onCloseMobile: () => void;
  onSelect: (sessionId: string) => void;
  onNewTask: (workspaceDir?: string) => void;
  onRename: (s: SessionItem, title: string) => Promise<void>;
  onDelete: (s: SessionItem) => Promise<void>;
  onArchive: (s: SessionItem, archived: boolean) => Promise<void>;
  onTogglePin: (s: SessionItem) => Promise<void>;
  onFork: (s: SessionItem) => Promise<void>;
  onOpenProviders: () => void;
  onOpenSettings: () => void;
  onOpenAppearance: () => void;
  onToggleTheme: () => void;
  onLoginClick: () => void;
  onLogout: () => void;
  onRefresh: () => void;
  onBackToPanel: () => void;
}

type ViewMode = "projects" | "recent";

function readStored<T>(key: string, fallback: T, parse: (v: unknown) => T | null): T {
  try {
    const raw = localStorage.getItem(key);
    if (!raw) return fallback;
    const parsed = parse(JSON.parse(raw));
    return parsed === null ? fallback : parsed;
  } catch {
    return fallback;
  }
}

function readViewMode(): ViewMode {
  return readStored<ViewMode>("mm.sidebarViewMode", "projects", (v) => (v === "recent" || v === "projects" ? v : null));
}

function readCollapsedGroups(): Set<string> {
  return new Set(readStored<string[]>("mm.sidebarCollapsedGroups", [], (v) => (Array.isArray(v) ? v.map(String) : null)));
}

const PROJECT_LIMIT = 8;

export function MinimaxSidebar(props: Props) {
  const { sessions, activeSessionId, runningIds, account } = props;
  const [searchOpen, setSearchOpen] = useState(false);
  const [search, setSearch] = useState("");
  const [searchIndex, setSearchIndex] = useState(0);
  const [viewMode, setViewMode] = useState<ViewMode>(readViewMode);
  const [collapsedGroups, setCollapsedGroups] = useState<Set<string>>(readCollapsedGroups);
  const [expandedMore, setExpandedMore] = useState<Set<string>>(new Set());
  const [pinnedOpen, setPinnedOpen] = useState(true);
  const [archivedOpen, setArchivedOpen] = useState(false);
  const [menuState, setMenuState] = useState<{ s: SessionItem; top: number; left: number } | null>(null);
  const [accountMenuOpen, setAccountMenuOpen] = useState(false);
  const [narrowViewport, setNarrowViewport] = useState(() => typeof window !== "undefined" && window.innerWidth <= 860);
  const [renameTarget, setRenameTarget] = useState<SessionItem | null>(null);
  const [renameText, setRenameText] = useState("");
  const [deleteTarget, setDeleteTarget] = useState<SessionItem | null>(null);
  const [busyAction, setBusyAction] = useState(false);
  const searchInputRef = useRef<HTMLInputElement>(null);
  const menuRef = useRef<HTMLDivElement>(null);
  const accountFootRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const onResize = () => setNarrowViewport(window.innerWidth <= 860);
    window.addEventListener("resize", onResize);
    return () => window.removeEventListener("resize", onResize);
  }, []);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") {
        e.preventDefault();
        setMenuState(null);
        setAccountMenuOpen(false);
        setSearchOpen(true);
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, []);

  useEffect(() => {
    if (searchOpen) {
      setSearch("");
      setSearchIndex(0);
      window.setTimeout(() => searchInputRef.current?.focus(), 30);
    }
  }, [searchOpen]);

  useEffect(() => {
    if (!menuState && !accountMenuOpen) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        setMenuState(null);
        setAccountMenuOpen(false);
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [menuState, accountMenuOpen]);

  const sections = useMemo(() => buildSidebarSections(sessions, ""), [sessions]);

  const searchResults = useMemo(() => {
    const q = search.trim().toLowerCase();
    const list = sessions
      .filter((s) => !s.archived || q.length > 0)
      .filter((s) => !q || `${s.title} ${s.workspaceDir} ${s.sessionId}`.toLowerCase().includes(q));
    return list
      .sort((a, b) => {
        if (a.pinned !== b.pinned) return a.pinned ? -1 : 1;
        return (b.lastActiveAt || b.updatedAt || 0) - (a.lastActiveAt || a.updatedAt || 0);
      })
      .slice(0, 40);
  }, [sessions, search]);

  useEffect(() => { setSearchIndex(0); }, [search]);

  const loggedIn = isAccountLoggedIn(account);
  const accountSub = account?.state === "authorizing"
    ? "正在等待授权"
    : account?.state === "reauthentication_required"
      ? "登录已过期，需重登"
      : account?.state === "temporarily_unavailable"
        ? "状态暂不可用"
        : loggedIn
          ? `${(account?.region || "cn") === "global" ? "国际版" : "国内版"} · 已登录`
          : `${(account?.region || "cn") === "global" ? "国际版" : "国内版"} · 未登录`;

  const persistViewMode = (m: ViewMode) => {
    setViewMode(m);
    try { localStorage.setItem("mm.sidebarViewMode", JSON.stringify(m)); } catch { /* ignore */ }
  };

  const toggleGroup = (key: string) => {
    setCollapsedGroups((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      try { localStorage.setItem("mm.sidebarCollapsedGroups", JSON.stringify([...next])); } catch { /* ignore */ }
      return next;
    });
  };

  const toggleMore = (key: string) => {
    setExpandedMore((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  };

  const openRowMenu = (s: SessionItem, el: HTMLElement) => {
    const rect = el.getBoundingClientRect();
    const menuW = 156;
    const menuH = 196;
    const left = Math.max(8, Math.min(rect.right - menuW, window.innerWidth - menuW - 8));
    const top = Math.max(8, Math.min(rect.bottom + 4, window.innerHeight - menuH - 8));
    setAccountMenuOpen(false);
    setMenuState((prev) => (prev && prev.s.sessionId === s.sessionId ? null : { s, top, left }));
  };

  const renderRow = (s: SessionItem, nested: boolean) => {
    const running = runningIds[s.sessionId] ?? s.running;
    const isActive = activeSessionId === s.sessionId;
    const menuOpen = menuState?.s.sessionId === s.sessionId;
    const ts = s.lastActiveAt || s.updatedAt || s.createdAt;
    return (
      <div
        key={s.sessionId}
        role="button"
        tabIndex={0}
        className={`mm-side-item mm-session-row${isActive ? " active" : ""}${nested ? " nested" : ""}`}
        title={`${s.title || "未命名任务"}${ts ? "\n最近活跃 " + formatShortClock(ts) : ""}${s.workspaceDir ? "\n" + s.workspaceDir : ""}`}
        onClick={() => {
          setMenuState(null);
          props.onSelect(s.sessionId);
          props.onCloseMobile();
        }}
        onKeyDown={(e) => {
          if (e.key === "Enter" || e.key === " ") {
            e.preventDefault();
            props.onSelect(s.sessionId);
            props.onCloseMobile();
          }
        }}
      >
        <span className="mm-side-item-label">
          {s.archived && <span className="mm-archived-inline">已归档</span>}
          <span className="mm-side-item-title">{s.title || "未命名任务"}</span>
        </span>
        <span className="mm-side-item-right" onClick={(e) => e.stopPropagation()}>
          {running && <span className="mm-row-spinner" title="运行中" />}
          <span className="mm-side-item-hover-actions">
            <button
              type="button"
              className={`mm-mini-icon${s.pinned ? " pinned" : ""}`}
              title={s.pinned ? "取消置顶" : "置顶"}
              onClick={() => void props.onTogglePin(s)}
            >
              <IconPin size={13} />
            </button>
            <button
              type="button"
              className="mm-mini-icon"
              title="更多操作"
              onClick={(e) => openRowMenu(s, e.currentTarget)}
            >
              <IconMore size={14} />
            </button>
          </span>
        </span>
        {menuOpen && (
          <>
            <div className="mm-menu-backdrop" onClick={(e) => { e.stopPropagation(); setMenuState(null); }} />
            <div
              ref={menuRef}
              className="mm-row-menu mm-pop-surface"
              style={{ top: menuState.top, left: menuState.left }}
              onClick={(e) => e.stopPropagation()}
            >
              <button type="button" onClick={() => { setMenuState(null); setRenameTarget(s); setRenameText(s.title); }}>
                <IconEdit size={14} /> 重命名
              </button>
              <button type="button" onClick={() => { setMenuState(null); void props.onTogglePin(s); }}>
                <IconPin size={14} /> {s.pinned ? "取消置顶" : "置顶任务"}
              </button>
              <button type="button" onClick={() => { setMenuState(null); void props.onFork(s); }}>
                <IconFork size={14} /> 分叉副本
              </button>
              <button type="button" onClick={() => { setMenuState(null); void props.onArchive(s, !s.archived); }}>
                <IconArchive size={14} /> {s.archived ? "取消归档" : "归档会话"}
              </button>
              <div className="mm-menu-sep" />
              <button type="button" className="danger" onClick={() => { setMenuState(null); setDeleteTarget(s); }}>
                <IconClose size={14} /> 删除任务
              </button>
            </div>
          </>
        )}
      </div>
    );
  };

  const railMode = props.collapsed && !narrowViewport;

  return (
    <aside className={`mm-sidebar webui-rail${props.mobileOpen ? " is-open" : ""}${railMode ? " is-collapsed" : ""}`} data-webui-rail-width={railMode ? "64" : "240"}>
      {railMode ? (
        <div className="mm-rail">
          <button type="button" className="mm-rail-logo" title="展开侧栏" aria-label="展开侧栏" onClick={props.onToggleCollapse}>
            <span className="mm-rail-logo-mark"><MmLogoIcon size={21} /></span>
            <span className="mm-rail-logo-expand"><IconPanelLeft size={17} /></span>
          </button>
          <button type="button" className="mm-rail-btn" title="新建任务" onClick={() => props.onNewTask()}>
            <IconPlus size={18} />
          </button>
          <button type="button" className="mm-rail-btn" title="搜索（Ctrl/⌘+K）" onClick={() => setSearchOpen(true)}>
            <IconSearch size={17} />
          </button>
          <button type="button" className="mm-rail-btn" title="模型供应商" onClick={props.onOpenProviders}>
            <IconSliders size={17} />
          </button>
          <div className="mm-rail-spacer" />
          <button type="button" className="mm-rail-btn" title={loggedIn ? "账号与设置" : "登录账号"} onClick={() => (loggedIn ? setAccountMenuOpen((v) => !v) : props.onLoginClick())}>
            <span className={`mm-rail-avatar${loggedIn ? " logged" : ""}`}><UserAvatarImage size={24} /></span>
          </button>
          <button type="button" className="mm-rail-btn" title="外观与设置" onClick={props.onOpenAppearance}>
            <IconSettings size={17} />
          </button>
          <span className="mm-rail-note" title="本界面是第三方实现的前端，不是 MiniMax 官方客户端">非官方</span>
          {accountMenuOpen && (
            <AccountMenu
              loggedIn={loggedIn}
              sub={accountSub}
              isDark={props.isDark}
              onClose={() => setAccountMenuOpen(false)}
              onLogin={() => { setAccountMenuOpen(false); props.onLoginClick(); }}
              onLogout={() => { setAccountMenuOpen(false); props.onLogout(); }}
              onProviders={() => { setAccountMenuOpen(false); props.onOpenProviders(); }}
              onAppearance={() => { setAccountMenuOpen(false); props.onOpenAppearance(); }}
              onToggleTheme={() => props.onToggleTheme()}
              onBack={() => { setAccountMenuOpen(false); props.onBackToPanel(); }}
            />
          )}
        </div>
      ) : (
        <>
          <div className="mm-rail-brand-block">
            <div className="webui-rail-primary-action px-4 pb-2">
              <img className="webui-brand-create-mascot" src={octopusRail} alt="" aria-hidden="true" />
              <button
                type="button"
                className="webui-mavis-button webui-mavis-button-plain webui-mavis-button-regular webui-nav-item webui-brand-pill webui-brand-create-button mm-brand-create-btn"
                title={`MiniMax Code · ${props.instanceName}（新建任务）`}
                data-webui-nav-active={activeSessionId ? "false" : "true"}
                onClick={() => { props.onNewTask(); props.onCloseMobile(); }}
              >
                <img className="webui-brand-create-mark" src={agentIcon} alt="" aria-hidden="true" />
                <span className="webui-brand-create-wordmark" aria-hidden="true">
                  <span>MiniMax</span><span>Code</span>
                </span>
                <span className="webui-brand-create-action">
                  <IconPlus size={16} />
                  <span>新建</span>
                </span>
              </button>
            </div>
          </div>

          <div className="mm-rail-nav-block px-4">
            <div className="webui-rail-navigation-group">
              <div className="mm-rail-group-head">
                <span className="webui-rail-group-label">工作区</span>
                <span className="mm-rail-group-tools">
                  <button type="button" className="mm-head-icon webui-icon-button webui-icon-button--bare" title="收起侧栏（Ctrl/⌘+B）" onClick={props.onToggleCollapse}>
                    <IconPanelLeft size={15} />
                  </button>
                </span>
              </div>
              <button type="button" className="mm-side-nav-btn webui-mavis-button webui-mavis-button-selectable-row webui-nav-item h-8 w-full px-2 text-sm" onClick={() => setSearchOpen(true)}>
                <IconSearch size={16} />
                <span className="mm-side-nav-label">搜索</span>
                <kbd className="mm-keycap">⌘K</kbd>
              </button>
              <button type="button" className="mm-side-nav-btn webui-mavis-button webui-mavis-button-selectable-row webui-nav-item h-8 w-full px-2 text-sm" onClick={props.onOpenProviders}>
                <IconSliders size={16} />
                <span className="mm-side-nav-label">插件・模型</span>
              </button>
            </div>
          </div>

          <div className="mm-session-scroll" onScroll={() => menuState && setMenuState(null)}>
            {props.loadingSessions && sessions.length === 0 && <div className="mm-side-empty">正在读取会话…</div>}

            {sections.pinned.length > 0 && (
              <div className="mm-side-section">
                <button type="button" className="mm-sec-head" onClick={() => setPinnedOpen((v) => !v)}>
                  <span className={`mm-sec-caret${pinnedOpen ? " open" : ""}`}><IconChevronRight size={12} /></span>
                  <span>置顶</span>
                </button>
                {pinnedOpen && <div className="mm-sec-items">{sections.pinned.map((s) => renderRow(s, false))}</div>}
              </div>
            )}

            {viewMode === "projects" ? (
              <div className="mm-side-section">
                <div className="mm-sec-head-row">
                  <button type="button" className="mm-sec-head" onClick={() => persistViewMode("recent")} title="切换为最近任务平铺">
                    <span>项目</span>
                  </button>
                  <div className="mm-sec-head-actions">
                    <button type="button" className="mm-mini-icon" title="切换为最近任务平铺" onClick={() => persistViewMode("recent")}>
                      <IconList size={13} />
                    </button>
                    <button type="button" className="mm-mini-icon" title="新建无项目任务" onClick={() => props.onNewTask()}>
                      <IconPlus size={14} />
                    </button>
                  </div>
                </div>
                {sections.projects.length === 0 && !props.loadingSessions && (
                  <div className="mm-side-empty">暂无项目任务</div>
                )}
                {sections.projects.map((g) => {
                  const key = g.workspace || "__none__";
                  const collapsed = collapsedGroups.has(key);
                  const showAll = expandedMore.has(key);
                  const visible = showAll ? g.items : g.items.slice(0, PROJECT_LIMIT);
                  return (
                    <div className="mm-project-group" key={key}>
                      <div className={`mm-side-item mm-project-row${collapsed ? " collapsed" : ""}`} onClick={() => toggleGroup(key)}>
                        <span className={`mm-proj-chevron${collapsed ? "" : " open"}`}><IconChevronRight size={12} /></span>
                        <IconFolder size={14.5} className="mm-proj-folder" />
                        <span className="mm-side-item-label" title={g.workspace || undefined}>{g.label}</span>
                        <span className="mm-side-item-right">
                          <span className="mm-side-item-time">{g.items.length}</span>
                          <span className="mm-side-item-hover-actions">
                            <button
                              type="button"
                              className="mm-mini-icon"
                              title={`在 ${g.label} 中新建任务`}
                              onClick={(e) => { e.stopPropagation(); props.onNewTask(g.workspace || undefined); }}
                            >
                              <IconPlus size={14} />
                            </button>
                          </span>
                        </span>
                      </div>
                      {!collapsed && (
                        <div className="mm-project-items">
                          {visible.map((s) => renderRow(s, true))}
                          {g.items.length > PROJECT_LIMIT && (
                            <button type="button" className="mm-more-btn" onClick={() => toggleMore(key)}>
                              {showAll ? "收起" : `展开其余 ${g.items.length - PROJECT_LIMIT} 项`}
                            </button>
                          )}
                        </div>
                      )}
                    </div>
                  );
                })}
              </div>
            ) : (
              <div className="mm-side-section">
                <div className="mm-sec-head-row">
                  <div className="mm-sec-head mm-sec-label"><span>最近任务</span></div>
                  <div className="mm-sec-head-actions">
                    <button type="button" className="mm-mini-icon" title="切换为按项目分组" onClick={() => persistViewMode("projects")}>
                      <IconFolder size={13} />
                    </button>
                    <button type="button" className="mm-mini-icon" title="新建任务" onClick={() => props.onNewTask()}>
                      <IconPlus size={14} />
                    </button>
                  </div>
                </div>
                <div className="mm-sec-items">
                  {sections.recent.map((s) => renderRow(s, false))}
                  {sections.recent.length === 0 && !props.loadingSessions && <div className="mm-side-empty">暂无任务</div>}
                </div>
              </div>
            )}

            {sections.archived.length > 0 && (
              <div className="mm-side-section mm-arch-section">
                <button type="button" className="mm-sec-head" onClick={() => setArchivedOpen((v) => !v)}>
                  <span className={`mm-sec-caret${archivedOpen ? " open" : ""}`}><IconChevronRight size={12} /></span>
                  <span>已归档</span>
                  <em className="mm-sec-count">{sections.archived.length}</em>
                </button>
                {archivedOpen && <div className="mm-sec-items">{sections.archived.map((s) => renderRow(s, false))}</div>}
              </div>
            )}
          </div>

          <div className="mm-side-foot" ref={accountFootRef}>
            {accountMenuOpen && (
              <AccountMenu
                loggedIn={loggedIn}
                sub={accountSub}
                isDark={props.isDark}
                onClose={() => setAccountMenuOpen(false)}
                onLogin={() => { setAccountMenuOpen(false); props.onLoginClick(); }}
                onLogout={() => { setAccountMenuOpen(false); props.onLogout(); }}
                onProviders={() => { setAccountMenuOpen(false); props.onOpenProviders(); }}
                onAppearance={() => { setAccountMenuOpen(false); props.onOpenAppearance(); }}
                onToggleTheme={() => props.onToggleTheme()}
                onBack={() => { setAccountMenuOpen(false); props.onBackToPanel(); }}
              />
            )}
            <div className="mm-unofficial-note" title="本界面是第三方实现的前端，不是 MiniMax 官方客户端">MiniMax Code 非官方前端（第三方实现）</div>
            <div className="mm-account-bar">
              <button type="button" className="mm-account-trigger" onClick={() => setAccountMenuOpen((v) => !v)}>
                <span className={`mm-avatar mm-avatar-img${loggedIn ? " logged" : ""}`}>
                  <UserAvatarImage size={28} />
                  {loggedIn && <i className="mm-online-dot" />}
                </span>
                <span className="mm-account-info">
                  <span className="mm-account-name">{loggedIn ? "MiniMax 账号" : "未登录账号"}</span>
                  <span className="mm-account-sub">{accountSub}</span>
                </span>
              </button>
              {!loggedIn && (
                <button type="button" className="mm-footer-login-btn" onClick={props.onLoginClick}>登录</button>
              )}
              <button type="button" className="mm-head-icon" title="运行时与设置" onClick={props.onOpenSettings}>
                <IconSettings size={16} />
              </button>
            </div>
          </div>
        </>
      )}

      {searchOpen && (
        <div className="mm-cmdk-backdrop" onMouseDown={(e) => { if (e.target === e.currentTarget) setSearchOpen(false); }}>
          <div className="mm-cmdk" role="dialog" aria-modal="true" aria-label="搜索会话">
            <div className="mm-cmdk-input-row">
              <IconSearch size={17} className="mm-cmdk-icon" />
              <input
                ref={searchInputRef}
                type="text"
                value={search}
                placeholder="搜索对话、工作目录…"
                onChange={(e) => setSearch(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === "Escape") setSearchOpen(false);
                  else if (e.key === "ArrowDown") {
                    e.preventDefault();
                    setSearchIndex((i) => Math.min(searchResults.length - 1, i + 1));
                  } else if (e.key === "ArrowUp") {
                    e.preventDefault();
                    setSearchIndex((i) => Math.max(0, i - 1));
                  } else if (e.key === "Enter" && searchResults[searchIndex]) {
                    e.preventDefault();
                    props.onSelect(searchResults[searchIndex].sessionId);
                    props.onCloseMobile();
                    setSearchOpen(false);
                  }
                }}
              />
              <kbd className="mm-keycap">ESC</kbd>
            </div>
            <div className="mm-cmdk-results">
              {searchResults.length === 0 ? (
                <div className="mm-side-empty">{search ? "没有匹配的会话" : "暂无会话"}</div>
              ) : (
                searchResults.map((s, idx) => (
                  <button
                    type="button"
                    key={s.sessionId}
                    className={`mm-cmdk-item${idx === searchIndex ? " active" : ""}`}
                    onMouseEnter={() => setSearchIndex(idx)}
                    onClick={() => {
                      props.onSelect(s.sessionId);
                      props.onCloseMobile();
                      setSearchOpen(false);
                    }}
                  >
                    <span className="mm-cmdk-item-main">
                      <span className="mm-cmdk-item-title">{s.title || "未命名任务"}</span>
                      <span className="mm-cmdk-item-sub">{s.workspaceDir || "未指定目录"}</span>
                    </span>
                    {s.pinned && <IconPin size={12} className="mm-cmdk-pin" />}
                    <span className="mm-cmdk-time">{formatShortClock(s.lastActiveAt || s.updatedAt || s.createdAt)}</span>
                    {idx === searchIndex && <IconCheck size={14} className="mm-cmdk-enter" />}
                  </button>
                ))
              )}
            </div>
            <div className="mm-cmdk-foot">
              <span><IconKeyboard size={13} /> ↑↓ 选择 · Enter 打开 · Esc 关闭</span>
              <button type="button" className="mm-cmdk-refresh" onClick={() => { props.onRefresh(); }} title="刷新会话列表">刷新</button>
            </div>
          </div>
        </div>
      )}

      <MmModal
        open={renameTarget !== null}
        title="重命名任务"
        onClose={() => !busyAction && setRenameTarget(null)}
        footer={
          <>
            <button type="button" className="mm-btn mm-btn-ghost" disabled={busyAction} onClick={() => setRenameTarget(null)}>取消</button>
            <button
              type="button"
              className="mm-btn mm-btn-primary"
              disabled={busyAction || !renameText.trim()}
              onClick={() => {
                if (!renameTarget) return;
                setBusyAction(true);
                void props.onRename(renameTarget, renameText.trim())
                  .then(() => setRenameTarget(null))
                  .catch(() => { /* 失败提示已由调用方弹出，保留弹窗便于重试。 */ })
                  .finally(() => setBusyAction(false));
              }}
            >
              保存
            </button>
          </>
        }
      >
        <input
          className="mm-input mm-full-input"
          type="text"
          value={renameText}
          maxLength={120}
          autoFocus
          onChange={(e) => setRenameText(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === "Enter" && !e.nativeEvent.isComposing && renameTarget && renameText.trim() && !busyAction) {
              e.preventDefault();
              setBusyAction(true);
              void props.onRename(renameTarget, renameText.trim())
                .then(() => setRenameTarget(null))
                .catch(() => {})
                .finally(() => setBusyAction(false));
            }
          }}
          placeholder="输入任务名称"
        />
      </MmModal>

      <MmModal
        open={deleteTarget !== null}
        title="删除任务"
        onClose={() => !busyAction && setDeleteTarget(null)}
        footer={
          <>
            <button type="button" className="mm-btn mm-btn-ghost" disabled={busyAction} onClick={() => setDeleteTarget(null)}>取消</button>
            <button
              type="button"
              className="mm-btn mm-btn-danger"
              disabled={busyAction}
              onClick={() => {
                if (!deleteTarget) return;
                setBusyAction(true);
                void props.onDelete(deleteTarget)
                  .then(() => setDeleteTarget(null))
                  .catch(() => { /* 失败提示已由调用方弹出，保留弹窗便于重试。 */ })
                  .finally(() => setBusyAction(false));
              }}
            >
              删除
            </button>
          </>
        }
      >
        <p className="mm-dialog-note">
          确定删除任务「{deleteTarget?.title || "未命名任务"}」吗？本地会话记录会被删除，此操作不可撤销。
        </p>
      </MmModal>
    </aside>
  );
}

function formatShortClock(ts: number): string {
  return formatSidebarTime(ts);
}

function AccountMenu(props: {
  loggedIn: boolean;
  sub: string;
  isDark: boolean;
  onClose: () => void;
  onLogin: () => void;
  onLogout: () => void;
  onProviders: () => void;
  onAppearance: () => void;
  onToggleTheme: () => void;
  onBack: () => void;
}) {
  return (
    <>
      <div className="mm-menu-backdrop" onClick={props.onClose} />
      <div className="mm-account-menu mm-pop-surface" onClick={(e) => e.stopPropagation()}>
      <div className="mm-am-head">
        <div className="mm-am-title">{props.loggedIn ? "MiniMax 账号已连接" : "MiniMax 账号"}</div>
        <div className="mm-am-sub">{props.sub}</div>
      </div>
      {!props.loggedIn && (
        <button type="button" className="mm-am-item primary" onClick={props.onLogin}>
          <IconPerson size={14.5} /> 登录 MiniMax 账号
        </button>
      )}
      {props.loggedIn && (
        <button type="button" className="mm-am-item" onClick={props.onLogout}>
          <IconLogout size={14.5} /> 退出登录
        </button>
      )}
      <div className="mm-menu-sep" />
      <button type="button" className="mm-am-item" onClick={props.onProviders}>
        <IconSliders size={14.5} /> 模型供应商与面板账号
      </button>
      <a className="mm-am-item" href={withBase("/accounts")} target="_blank" rel="noopener noreferrer" onClick={() => props.onClose()}>
        <IconPerson size={14.5} /> 面板账户管理
      </a>
      <button type="button" className="mm-am-item" onClick={props.onAppearance}>
        <IconSun size={14.5} /> 外观与壁纸
      </button>
      <button type="button" className="mm-am-item" onClick={props.onToggleTheme}>
        {props.isDark ? <IconSun size={14.5} /> : <IconMoon size={14.5} />} {props.isDark ? "切换为浅色模式" : "切换为深色模式"}
      </button>
      <div className="mm-menu-sep" />
      <button type="button" className="mm-am-item" onClick={props.onBack}>
        <IconArrowLeft size={14.5} /> 返回面板实例列表
      </button>
      </div>
    </>
  );
}
