import { useMemo, useState } from "react";
import {
  AddIcon,
  ArchiveIcon,
  BoltIcon,
  CloseIcon,
  DeleteIcon,
  EditIcon,
  KeepIcon,
  MoreVertIcon,
  PersonIcon,
  RefreshIcon,
  SearchIcon,
  SettingsIcon,
  StarIcon,
  TuneIcon,
} from "../components/icons";
import type { AccountState, SessionItem } from "./types";
import { isAccountLoggedIn } from "./normalize";
import { formatRelativeTime, IconBtn, shortWorkspace, MmModal } from "./MinimaxUi";

interface Props {
  instanceName: string;
  sessions: SessionItem[];
  activeSessionId: string | null;
  runningIds: Record<string, boolean>;
  account: AccountState | null;
  loadingSessions: boolean;
  mobileOpen: boolean;
  onCloseMobile: () => void;
  onSelect: (sessionId: string) => void;
  onNewTask: () => void;
  onRename: (s: SessionItem, title: string) => Promise<void>;
  onDelete: (s: SessionItem) => Promise<void>;
  onArchive: (s: SessionItem, archived: boolean) => Promise<void>;
  onTogglePin: (s: SessionItem) => Promise<void>;
  onFork: (s: SessionItem) => Promise<void>;
  onOpenProviders: () => void;
  onOpenSettings: () => void;
  onOpenAppearance: () => void;
  onLoginClick: () => void;
  onLogout: () => void;
  onRefresh: () => void;
}

export function MinimaxSidebar(props: Props) {
  const {
    sessions,
    activeSessionId,
    runningIds,
    account,
  } = props;
  const [search, setSearch] = useState("");
  const [showArchived, setShowArchived] = useState(false);
  const [menuId, setMenuId] = useState<string | null>(null);
  const [renameTarget, setRenameTarget] = useState<SessionItem | null>(null);
  const [renameText, setRenameText] = useState("");
  const [deleteTarget, setDeleteTarget] = useState<SessionItem | null>(null);
  const [busyAction, setBusyAction] = useState(false);

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return sessions
      .filter((s) => (showArchived ? true : !s.archived))
      .filter((s) => {
        if (!q) return true;
        return (
          s.title.toLowerCase().includes(q)
          || s.workspaceDir.toLowerCase().includes(q)
          || s.sessionId.toLowerCase().includes(q)
        );
      })
      .sort((a, b) => {
        if (a.pinned !== b.pinned) return a.pinned ? -1 : 1;
        const ta = a.lastActiveAt || a.updatedAt || a.createdAt;
        const tb = b.lastActiveAt || b.updatedAt || b.createdAt;
        return tb - ta;
      });
  }, [sessions, search, showArchived]);

  const loggedIn = isAccountLoggedIn(account);
  const activeSessions = sessions.filter((s) => !s.archived).length;

  return (
    <aside className={`mm-sidebar${props.mobileOpen ? " is-open" : ""}`}>
      <div className="mm-side-head">
        <div className="mm-brand-badge">
          <BoltIcon size={20} />
        </div>
        <div className="mm-brand-text">
          <div className="mm-brand-title">MiniMax Code</div>
          <div className="mm-brand-sub">{props.instanceName}</div>
        </div>
        <div className="mm-side-head-actions">
          <IconBtn title="刷新会话与状态" onClick={props.onRefresh}>
            <RefreshIcon size={18} />
          </IconBtn>
          <span className="mm-mobile-only">
            <IconBtn title="收起侧栏" onClick={props.onCloseMobile}>
              <CloseIcon size={18} />
            </IconBtn>
          </span>
        </div>
      </div>

      <div className="mm-side-top">
        <button type="button" className="mm-new-btn" onClick={props.onNewTask}>
          <AddIcon size={18} />
          <span>新建任务</span>
        </button>

        <div className="mm-search-box">
          <SearchIcon size={16} />
          <input
            type="text"
            value={search}
            placeholder="搜索会话、工作区"
            onChange={(e) => setSearch(e.target.value)}
          />
          {search && (
            <button type="button" className="mm-inline-x" onClick={() => setSearch("")} aria-label="清空搜索">
              <CloseIcon size={14} />
            </button>
          )}
        </div>

        <div className="mm-side-quick">
          <button type="button" className="mm-quick-btn" onClick={props.onOpenProviders}>
            <TuneIcon size={15} />
            <span>模型供应商</span>
          </button>
          <button type="button" className="mm-quick-btn" onClick={props.onOpenAppearance}>
            <SettingsIcon size={15} />
            <span>外观设置</span>
          </button>
        </div>
      </div>

      <div className="mm-list-head">
        <span>会话 <em>{activeSessions}</em></span>
        <button
          type="button"
          className={`mm-archive-toggle${showArchived ? " active" : ""}`}
          onClick={() => setShowArchived((v) => !v)}
          title="显示或隐藏已归档会话"
        >
          <ArchiveIcon size={14} />
          <span>{showArchived ? "收起归档" : "显示归档"}</span>
        </button>
      </div>

      <div className="mm-session-list" onScroll={() => menuId && setMenuId(null)}>
        {props.loadingSessions && sessions.length === 0 && (
          <div className="mm-empty-hint">正在读取会话…</div>
        )}
        {!props.loadingSessions && filtered.length === 0 && (
          <div className="mm-empty-hint">
            {search ? "没有匹配的会话" : showArchived ? "暂无会话记录" : "还没有会话，点击上方「新建任务」开始"}
          </div>
        )}
        {filtered.map((s) => {
          const running = runningIds[s.sessionId] ?? s.running;
          const menuOpen = menuId === s.sessionId;
          return (
            <div
              key={s.sessionId}
              className={`mm-session-row${activeSessionId === s.sessionId ? " active" : ""}`}
              onClick={() => {
                setMenuId(null);
                props.onSelect(s.sessionId);
              }}
            >
              <div className="mm-session-main">
                <div className="mm-session-title-line">
                  {s.pinned && <StarIcon size={13} className="mm-pin-star" />}
                  <span className="mm-session-title">{s.title || "未命名任务"}</span>
                  {running && <span className="mm-running-dot" title="运行中" />}
                </div>
                <div className="mm-session-sub">
                  <span>{formatRelativeTime(s.lastActiveAt || s.updatedAt || s.createdAt)}</span>
                  {s.archived && <span className="mm-archived-tag">已归档</span>}
                  {s.workspaceDir && <span className="mm-session-ws" title={s.workspaceDir}>{shortWorkspace(s.workspaceDir)}</span>}
                </div>
              </div>
              <div className="mm-session-actions" onClick={(e) => e.stopPropagation()}>
                <IconBtn title={s.pinned ? "取消置顶" : "置顶会话"} onClick={() => void props.onTogglePin(s)} active={s.pinned}>
                  <StarIcon size={15} />
                </IconBtn>
                <IconBtn title="更多操作" onClick={() => setMenuId(menuOpen ? null : s.sessionId)} active={menuOpen}>
                  <MoreVertIcon size={16} />
                </IconBtn>
              </div>
              {menuOpen && (
                <>
                  <div className="mm-menu-backdrop" onClick={() => setMenuId(null)} />
                  <div className="mm-row-menu">
                    <button type="button" onClick={() => {
                      setMenuId(null);
                      setRenameTarget(s);
                      setRenameText(s.title);
                    }}>
                      <EditIcon size={14} /> 重命名
                    </button>
                    <button type="button" onClick={() => {
                      setMenuId(null);
                      void props.onFork(s);
                    }}>
                      <KeepIcon size={14} /> 分叉副本
                    </button>
                    <button type="button" onClick={() => {
                      setMenuId(null);
                      void props.onArchive(s, !s.archived);
                    }}>
                      <ArchiveIcon size={14} /> {s.archived ? "取消归档" : "归档会话"}
                    </button>
                    <button
                      type="button"
                      className="danger"
                      onClick={() => {
                        setMenuId(null);
                        setDeleteTarget(s);
                      }}
                    >
                      <DeleteIcon size={14} /> 删除
                    </button>
                  </div>
                </>
              )}
            </div>
          );
        })}
      </div>

      <div className="mm-side-foot">
        <div className="mm-account-card">
          <div className={`mm-avatar${loggedIn ? " logged" : ""}`}>
            <PersonIcon size={18} />
          </div>
          <div className="mm-account-info">
            <div className="mm-account-name">{loggedIn ? "MiniMax 账号已登录" : "未登录账号"}</div>
            <div className="mm-account-sub">
              {account?.state === "authorizing"
                ? "等待浏览器授权中"
                : account?.state === "reauthentication_required"
                  ? "登录已过期，需重新授权"
                  : account?.state === "temporarily_unavailable"
                    ? "状态暂不可用"
                    : `${(account?.region || "cn") === "global" ? "国际版" : "国内版"} · 登录态持久保存`}
            </div>
          </div>
          {loggedIn ? (
            <button type="button" className="mm-text-btn" onClick={props.onLogout}>退出</button>
          ) : (
            <button type="button" className="mm-login-btn" onClick={props.onLoginClick}>登录</button>
          )}
          <IconBtn title="运行时与设置" onClick={props.onOpenSettings}>
            <SettingsIcon size={18} />
          </IconBtn>
        </div>
      </div>

      <MmModal
        open={renameTarget !== null}
        title="重命名会话"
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
          placeholder="输入会话名称"
        />
      </MmModal>

      <MmModal
        open={deleteTarget !== null}
        title="删除会话"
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
          确定删除会话「{deleteTarget?.title || "未命名任务"}」吗？本地会话记录会被删除，此操作不可撤销。
        </p>
      </MmModal>
    </aside>
  );
}

