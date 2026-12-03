import { useMemo, useState } from "react";
import { NavLink } from "react-router-dom";
import { ChatSession } from "../api";
import Icon from "../components/ui/Icon";

function ago(at: number): string {
  if (!at) return "";
  const diff = Math.max(0, Date.now() - at);
  const min = Math.floor(diff / 60000);
  if (min < 1) return "刚刚";
  if (min < 60) return `${min} 分钟前`;
  const hour = Math.floor(min / 60);
  if (hour < 24) return `${hour} 小时前`;
  const day = Math.floor(hour / 24);
  return day < 30 ? `${day} 天前` : new Date(at).toLocaleDateString("zh-CN");
}

function groupOf(at: number): string {
  const now = new Date();
  const start = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
  if (at >= start) return "今天";
  if (at >= start - 86_400_000) return "昨天";
  if (at >= start - 7 * 86_400_000) return "7 天内";
  return "更早";
}

function preview(text: string | null | undefined): string {
  if (!text) return "还没有消息";
  return text.replace(/\s+/g, " ").trim().slice(0, 60);
}

/** 聊天侧栏（面板 chat/ChatSidebar 的移植版）：新会话 + 搜索 + 按日期分组的会话。 */
export default function ChatSidebar({
  sessions,
  sessionId,
  onSelect,
  onNew,
  onRename,
  onDelete,
}: {
  sessions: ChatSession[];
  sessionId: string | null;
  onSelect: (id: string) => void;
  onNew: () => void;
  onRename: (session: ChatSession) => void;
  onDelete: (session: ChatSession) => void;
}) {
  const [query, setQuery] = useState("");

  const groups = useMemo(() => {
    const q = query.trim().toLowerCase();
    const visible = q
      ? sessions.filter((s) =>
          (s.title + " " + (s.lastMessage ?? "")).toLowerCase().includes(q)
        )
      : sessions;
    const out: { label: string; items: ChatSession[] }[] = [];
    for (const session of visible) {
      const label = groupOf(session.updatedAt || session.createdAt);
      const last = out[out.length - 1];
      if (last && last.label === label) last.items.push(session);
      else out.push({ label, items: [session] });
    }
    return out;
  }, [sessions, query]);

  return (
    <aside className="chat-sidebar">
      <div className="chat-sidebar-head">
        <span className="chat-agent-avatar">艺</span>
        <span className="chat-agent-text">
          <span className="chat-agent-name">美术 agent</span>
          <span className="chat-agent-sub">HDSL Studio · 出图 / 视频 / 素材</span>
        </span>
      </div>

      <div className="chat-sidebar-actions">
        <button type="button" className="chat-new-btn" onClick={onNew}>
          <Icon name="plus" />
          新会话
        </button>
        <label className="chat-search">
          <Icon name="search" />
          <input
            value={query}
            placeholder="搜索会话"
            onChange={(event) => setQuery(event.target.value)}
          />
        </label>
      </div>

      <div className="chat-session-list">
        {groups.length === 0 ? (
          <div className="chat-session-empty">
            <span>{query ? "没有匹配的会话" : "还没有会话"}</span>
            {!query && <span className="chat-session-empty-hint">发送第一条消息就会出现在这里。</span>}
          </div>
        ) : (
          groups.map((group) => (
            <div key={group.label} className="chat-session-group">
              <div className="chat-session-group-title">{group.label}</div>
              {group.items.map((session) => (
                <div
                  key={session.id}
                  className={`chat-session-item${session.id === sessionId ? " selected" : ""}`}
                  role="button"
                  tabIndex={0}
                  onClick={() => onSelect(session.id)}
                  onKeyDown={(event) => {
                    if (event.key === "Enter" || event.key === " ") {
                      event.preventDefault();
                      onSelect(session.id);
                    }
                  }}
                >
                  <div className="chat-session-main">
                    <div className="chat-session-title">{session.title || "新会话"}</div>
                    <div className="chat-session-preview">{preview(session.lastMessage)}</div>
                  </div>
                  <span className="chat-session-meta">
                    {ago(session.updatedAt || session.createdAt)}
                  </span>
                  <span className="chat-session-tools">
                    <button
                      type="button"
                      title="重命名"
                      onClick={(event) => {
                        event.stopPropagation();
                        onRename(session);
                      }}
                    >
                      <Icon name="pen" />
                    </button>
                    <button
                      type="button"
                      title="删除会话"
                      onClick={(event) => {
                        event.stopPropagation();
                        onDelete(session);
                      }}
                    >
                      <Icon name="trash" />
                    </button>
                  </span>
                </div>
              ))}
            </div>
          ))
        )}
      </div>

      <div className="chat-sidebar-foot">
        <NavLink
          to="/"
          end
          className={({ isActive }) => `chat-foot-btn${isActive ? " is-active" : ""}`}
        >
          <Icon name="pen" />
          创作
        </NavLink>
        <NavLink
          to="/assets"
          className={({ isActive }) => `chat-foot-btn${isActive ? " is-active" : ""}`}
        >
          <Icon name="image" />
          素材
        </NavLink>
        <NavLink
          to="/styles"
          className={({ isActive }) => `chat-foot-btn${isActive ? " is-active" : ""}`}
        >
          <Icon name="tag" />
          风格
        </NavLink>
        <NavLink
          to="/queue"
          className={({ isActive }) => `chat-foot-btn${isActive ? " is-active" : ""}`}
        >
          <Icon name="layers" />
          队列
        </NavLink>
        <NavLink
          to="/settings"
          className={({ isActive }) => `chat-foot-btn chat-foot-settings${isActive ? " is-active" : ""}`}
        >
          <Icon name="sliders" />
          设置
        </NavLink>
      </div>
    </aside>
  );
}
