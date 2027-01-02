import { useCallback, useEffect, useState, type CSSProperties, type PointerEvent as ReactPointerEvent, type ReactNode } from "react";
import { RefreshIcon, CloseIcon, FolderIcon } from "../components/icons";
import { toast } from "../store";
import type { MinimaxApi } from "./api";
import { isAccountLoggedIn, normalizeProvider, rec, str } from "./normalize";
import { isOfficialAccountSource, matchPanelAccount, officialAccountBadge } from "./modelSources";
import type { AccountState, ModelProviderRef, PanelAccountOption } from "./types";
import { MmSettingsRow, MmSettingsSection, prettyJson } from "./MinimaxUi";
import { MinimaxAppearancePanel } from "./MinimaxAppearancePanel";
import { IconArrowLeft, IconList, IconSearch, IconSliders, IconSun, IconTerminal } from "./MinimaxIcons";
import { formatFileSize } from "./attachmentModel";
import { withBase } from "../base";

function extractList(raw: unknown, keys: string[]): Record<string, unknown>[] {
  if (Array.isArray(raw)) return raw.map(rec);
  const o = rec(raw);
  for (const k of keys) {
    const v = o[k];
    if (Array.isArray(v)) return v.map(rec);
  }
  return [];
}

export type RightTab = "files" | "tasks" | "goal";

const WORKSPACE_WIDTH_KEY = "mm.workspacePanelWidth";

function readWorkspaceWidth(): number {
  try {
    const raw = Number(localStorage.getItem(WORKSPACE_WIDTH_KEY));
    if (Number.isFinite(raw) && raw >= 360 && raw <= 900) return raw;
  } catch { /* ignore storage errors */ }
  return 520;
}

export function MinimaxRightDrawer({
  open,
  tab,
  onTabChange,
  onClose,
  api,
  sessionId,
  onQueueChanged,
}: {
  open: boolean;
  tab: RightTab;
  onTabChange: (t: RightTab) => void;
  onClose: () => void;
  api: MinimaxApi;
  sessionId: string | null;
  onQueueChanged?: () => void;
}) {
  const [width, setWidth] = useState<number>(readWorkspaceWidth);

  useEffect(() => {
    try { localStorage.setItem(WORKSPACE_WIDTH_KEY, String(width)); } catch { /* ignore */ }
  }, [width]);

  const startResize = (e: ReactPointerEvent<HTMLDivElement>) => {
    e.preventDefault();
    const startX = e.clientX;
    const startW = width;
    const onMove = (ev: PointerEvent) => {
      const delta = startX - ev.clientX;
      const maxW = Math.max(380, Math.min(900, window.innerWidth - 620));
      const next = Math.max(360, Math.min(maxW, Math.round(startW + delta)));
      setWidth(next);
    };
    const onUp = () => {
      window.removeEventListener("pointermove", onMove);
      window.removeEventListener("pointerup", onUp);
      document.body.style.cursor = "";
      document.body.style.userSelect = "";
    };
    window.addEventListener("pointermove", onMove);
    window.addEventListener("pointerup", onUp);
    document.body.style.cursor = "col-resize";
    document.body.style.userSelect = "none";
  };

  if (!open) return null;

  const tabs: { key: RightTab; label: string; icon: ReactNode }[] = [
    { key: "files", label: "变更与文件", icon: <FolderIcon size={15} /> },
    { key: "tasks", label: "队列与任务", icon: <IconList size={15} /> },
    { key: "goal", label: "目标", icon: <IconSliders size={15} /> },
  ];

  return (
    <aside
      className="mm-right-drawer webui-workspace-panel open"
      style={{ "--mm-ws-width": `${width}px` } as CSSProperties}
      data-webui-surface-tier="split"
      aria-label="工作区面板"
    >
      <div className="mm-ws-resize-handle webui-workspace-panel-resize-handle" onPointerDown={startResize} title="拖动调整工作区宽度" />
      <div className="mm-right-head webui-workspace-panel-header">
        <div className="mm-right-tabs webui-workspace-tab-list" role="tablist" aria-label="工作区标签">
          {tabs.map((t) => (
            <div key={t.key} className={`mm-ws-tab-wrap webui-workspace-tab${tab === t.key ? " is-active" : ""}`} role="presentation">
              <button
                type="button"
                role="tab"
                aria-selected={tab === t.key}
                className="mm-ws-tab-btn webui-workspace-tab-control"
                onClick={() => onTabChange(t.key)}
              >
                <span className="mm-ws-tab-icon">{t.icon}</span>
                <span className="webui-workspace-tab-label">{t.label}</span>
              </button>
            </div>
          ))}
        </div>
        <button type="button" className="mm-ws-close-btn webui-icon-button webui-icon-button--bare" onClick={onClose} title="关闭工作区" aria-label="关闭工作区">
          <CloseIcon size={15} />
        </button>
      </div>
      <div className="mm-right-body webui-workspace-panel-body">
        <div className="mm-ws-body-inner">
          {!sessionId ? (
            <div className="mm-empty-hint">打开一个会话后，可在此查看文件变更、后台任务和自治目标。</div>
          ) : tab === "files" ? (
            <FilesDiffPanel api={api} sessionId={sessionId} />
          ) : tab === "tasks" ? (
            <TasksQueuePanel api={api} sessionId={sessionId} onQueueChanged={onQueueChanged} />
          ) : (
            <GoalPanel api={api} sessionId={sessionId} />
          )}
        </div>
      </div>
    </aside>
  );
}

function FilesDiffPanel({ api, sessionId }: { api: MinimaxApi; sessionId: string }) {
  const [loading, setLoading] = useState(false);
  const [filesRaw, setFilesRaw] = useState<unknown>(null);
  const [diffRaw, setDiffRaw] = useState<unknown>(null);
  const [error, setError] = useState("");

  const load = useCallback(async () => {
    setLoading(true);
    setError("");
    try {
      const [f, d] = await Promise.all([
        api.get(`/minimax-desktop/api/v1/session/${encodeURIComponent(sessionId)}/files`).catch((e: Error) => ({ __error: e.message })),
        api.get(`/minimax-desktop/api/v1/session/${encodeURIComponent(sessionId)}/diff`).catch((e: Error) => ({ __error: e.message })),
      ]);
      setFilesRaw(f);
      setDiffRaw(d);
      const fe = str(rec(f).__error);
      const de = str(rec(d).__error);
      if (fe && de) setError(fe);
    } finally {
      setLoading(false);
    }
  }, [api, sessionId]);

  useEffect(() => { void load(); }, [load]);

  // ListSessionFilesResp 的正式字段是 nodes（DriveNode），GetSessionDiffResp 是 diffs（FileDiffInfoView，路径字段为 file）。
  const files = extractList(filesRaw, ["nodes", "files", "items", "file_changes", "changes"]);
  const diffs = extractList(diffRaw, ["diffs", "files", "file_changes", "changes", "turn_diffs"]);

  return (
    <div>
      <div className="mm-panel-toolbar">
        <button type="button" className="mm-btn mm-btn-secondary mm-small-btn" onClick={() => void load()} disabled={loading}>
          <RefreshIcon size={14} /> 刷新
        </button>
      </div>
      {error && <div className="mm-error-inline">{error}</div>}
      <div className="mm-sub-caption">会话文件（{files.length}）</div>
      {files.length === 0 && <div className="mm-empty-small">{loading ? "正在加载…" : "暂无可列出的交付文件（生成文件后会出现在这里）"}</div>}
      {files.map((f, i) => {
        const path = str(f.relative_path ?? f.relativePath ?? f.path ?? f.drive_path ?? f.drivePath ?? f.file_path, "");
        const rawName = str(f.name ?? f.file_name, path || `文件 ${i + 1}`);
        const ext = str(f.file_ext ?? f.fileExt).replace(/^\./, "");
        const label = ext && !rawName.toLowerCase().endsWith("." + ext.toLowerCase()) ? `${rawName}.${ext}` : rawName;
        const category = str(f.category, "");
        const sizeBytes = Number(f.size_bytes ?? f.sizeBytes ?? 0);
        const mime = str(f.mime_type ?? f.mimeType, "");
        return (
          <details className="mm-file-item" key={str(f.node_id) || path || label || i}>
            <summary>
              <FolderIcon size={14} />
              <span className="mm-file-summary-name" title={label}>{label}</span>
              {ext && <em className="mm-mini-tag">{ext.toUpperCase()}</em>}
            </summary>
            <div className="mm-file-meta">
              {path && <div>路径：{path}</div>}
              {category && <div>分类：{category}</div>}
              {mime && <div>类型：{mime}</div>}
              {sizeBytes > 0 && <div>大小：{formatFileSize(sizeBytes)}</div>}
            </div>
          </details>
        );
      })}

      <div className="mm-sub-caption">改动差异（{diffs.length}）</div>
      {diffs.length === 0 ? <div className="mm-empty-small">暂无 diff 汇总（发送一次修改代码的指令后再看）</div> : (
        diffs.map((d, i) => {
          const title = str(d.file ?? d.relative_path ?? d.relativePath ?? d.path, `变更 ${i + 1}`);
          const add = Number(d.additions);
          const del = Number(d.deletions);
          const patchObj = rec(d.patch);
          const patch = str(d.diff) || (typeof d.patch === "string" ? d.patch : "") || str(patchObj.diff ?? patchObj.text);
          const status = str(d.status, "");
          const lines = patch ? patch.split("\n") : [];
          const shown = lines.slice(0, 600);
          return (
            <details
              className="mm-file-item mm-diff-card"
              ref={(el) => { if (el && !el.dataset.initOpen) { el.open = i < 4; el.dataset.initOpen = "1"; } }}
              key={`d-${title}-${i}`}
            >
              <summary>
                <span className="mm-diff-file-badge" aria-hidden="true">DIFF</span>
                <span className="mm-file-summary-name" title={title}>{title}</span>
                {(Number.isFinite(add) || Number.isFinite(del)) && (
                  <span className="mm-diff-stats">
                    {Number.isFinite(add) && add > 0 && <em className="add">+{add}</em>}
                    {Number.isFinite(del) && del > 0 && <em className="del">-{del}</em>}
                  </span>
                )}
                {status && <em className="mm-mini-tag">{status}</em>}
              </summary>
              {patch ? (
                <div className="mm-diff-code" role="region" aria-label={`${title} 代码变更`}>
                  {shown.map((line, li) => {
                    const cls = line.startsWith("+") && !line.startsWith("+++") ? "is-add"
                      : line.startsWith("-") && !line.startsWith("---") ? "is-del"
                      : line.startsWith("@@") ? "is-hunk"
                      : "is-ctx";
                    return <div key={li} className={`mm-diff-code-line ${cls}`}>{line || " "}</div>;
                  })}
                  {lines.length > shown.length && <div className="mm-diff-more">其余 {lines.length - shown.length} 行已折叠省略</div>}
                </div>
              ) : <div className="mm-file-meta">无文本补丁预览</div>}
            </details>
          );
        })
      )}
    </div>
  );
}

function TasksQueuePanel({ api, sessionId, onQueueChanged }: { api: MinimaxApi; sessionId: string; onQueueChanged?: () => void }) {
  const [queue, setQueue] = useState<Record<string, unknown>[]>([]);
  const [queuePaused, setQueuePaused] = useState(false);
  const [tasks, setTasks] = useState<Record<string, unknown>[]>([]);
  const [outputs, setOutputs] = useState<Record<string, string>>({});
  const [busy, setBusy] = useState(false);

  const load = useCallback(async (silent = false) => {
    if (!silent) setBusy(true);
    try {
      const [q, t] = await Promise.all([
        api.get(`/minimax-desktop/api/v1/session/${encodeURIComponent(sessionId)}/queue`).catch(() => ({})),
        api.get(`/minimax-desktop/api/v1/session/${encodeURIComponent(sessionId)}/background-tasks`).catch(() => ({})),
      ]);
      setQueue(extractList(q, ["items", "queue", "messages"]));
      setQueuePaused(rec(q).paused === true);
      setTasks(extractList(t, ["tasks", "items", "background_tasks"]));
    } finally {
      if (!silent) setBusy(false);
    }
  }, [api, sessionId]);

  useEffect(() => {
    void load();
    const timer = window.setInterval(() => { void load(true); }, 4000);
    return () => window.clearInterval(timer);
  }, [load]);

  const steerItem = (itemId: string) => {
    void api.post(`/minimax-desktop/api/v1/session/${encodeURIComponent(sessionId)}/steer`, { queue_item_id: itemId })
      .then(() => {
        toast("info", "已插话给当前任务");
        void load(true);
        onQueueChanged?.();
      })
      .catch((e: Error) => toast("error", e.message));
  };

  const removeItem = (itemId: string) => {
    void api.del(`/minimax-desktop/api/v1/session/${encodeURIComponent(sessionId)}/queue/${encodeURIComponent(itemId)}`)
      .then(() => {
        toast("info", "已移除该条排队消息");
        void load(true);
        onQueueChanged?.();
      })
      .catch((e: Error) => toast("error", "移除失败：" + e.message));
  };

  return (
    <div>
      <div className="mm-panel-toolbar">
        <button type="button" className="mm-btn mm-btn-secondary mm-small-btn" disabled={busy} onClick={() => void load()}>
          <RefreshIcon size={14} /> 刷新
        </button>
      </div>
      {queuePaused && (
        <div className="mm-queue-paused-note">
          队列已暂停：手动停止或回合失败后上游会暂停自动出队。下次发送消息时可选择「保留队列并发送」或「清空队列并发送」恢复。
        </div>
      )}
      <div className="mm-sub-caption">消息队列（{queue.length}）</div>
      {queue.length === 0 && <div className="mm-empty-small">队列为空。任务运行中发送消息或点击「排队」会出现在这里。</div>}
      {queue.map((item, i) => {
        const itemId = str(item.item_id ?? item.itemId ?? item.id);
        const content = str(item.content ?? item.text ?? item.prompt);
        const st = str(item.status, "queued");
        const failed = str(item.failed_reason ?? item.failedReason, "");
        const statusLabel = st === "queued" ? "排队中" : st === "paused" ? "已暂停" : st === "claimed" ? "执行中" : st;
        return (
          <div className="mm-list-card" key={itemId || i}>
            <div className="mm-list-card-body">{content || "（附件或空消息）"}</div>
            <div className="mm-list-card-foot queue-foot">
              <span className="mm-muted-text">{statusLabel}{failed ? ` · ${failed}` : ""}</span>
              {itemId && st !== "claimed" && (
                <>
                  <button type="button" className="mm-link-btn" onClick={() => steerItem(itemId)}>立即插话</button>
                  <button type="button" className="mm-link-btn danger" onClick={() => removeItem(itemId)}>删除</button>
                </>
              )}
            </div>
          </div>
        );
      })}

      <div className="mm-sub-caption">后台任务（{tasks.length}）</div>
      {tasks.length === 0 && <div className="mm-empty-small">暂无后台任务</div>}
      {tasks.map((t, i) => {
        const taskId = str(t.task_id ?? t.taskId ?? t.id);
        const label = str(t.description ?? t.title ?? t.command, taskId || `任务 ${i + 1}`);
        return (
          <div className="mm-list-card" key={taskId || i}>
            <div className="mm-list-card-head">{label.slice(0, 100)}</div>
            <div className="mm-muted-text">状态：{str(t.status ?? t.state, "-")}</div>
            {taskId && (
              <div className="mm-list-card-foot">
                <button
                  type="button"
                  className="mm-link-btn"
                  onClick={() => {
                    void api.get(`/minimax-desktop/api/v1/session/${encodeURIComponent(sessionId)}/background-tasks/${encodeURIComponent(taskId)}/output`)
                      .then((r) => {
                        const o = rec(r);
                        setOutputs((prev) => ({ ...prev, [taskId]: str(o.output ?? o.text ?? o.content, prettyJson(JSON.stringify(r), 8000)) }));
                      })
                      .catch((e: Error) => toast("error", e.message));
                  }}
                >
                  查看输出
                </button>
                <button
                  type="button"
                  className="mm-link-btn danger"
                  onClick={() => {
                    void api.post(`/minimax-desktop/api/v1/session/${encodeURIComponent(sessionId)}/background-tasks/${encodeURIComponent(taskId)}/stop`, {})
                      .then(() => { toast("info", "已发送停止指令"); void load(true); })
                      .catch((e: Error) => toast("error", e.message));
                  }}
                >
                  停止任务
                </button>
              </div>
            )}
            {outputs[taskId] && <pre className="mm-raw-pre">{outputs[taskId].slice(0, 12000)}</pre>}
          </div>
        );
      })}
    </div>
  );
}

function GoalPanel({ api, sessionId }: { api: MinimaxApi; sessionId: string }) {
  const [goalRaw, setGoalRaw] = useState<unknown>(null);
  const [objective, setObjective] = useState("");
  const [editText, setEditText] = useState("");
  const [loading, setLoading] = useState(false);

  const base = `/minimax-desktop/api/v1/session/${encodeURIComponent(sessionId)}/goal`;

  const load = useCallback(async () => {
    setLoading(true);
    try {
      const r = await api.get(base).catch(() => ({}));
      setGoalRaw(r);
      const g = rec(rec(r).goal ?? r);
      setEditText(str(g.objective ?? g.text, ""));
    } finally {
      setLoading(false);
    }
  }, [api, base]);

  useEffect(() => { void load(); }, [load]);

  const g = rec(rec(goalRaw).goal ?? goalRaw);
  const hasGoal = Boolean(str(g.objective) || str(g.goal_id ?? g.goalId));

  return (
    <div>
      <div className="mm-panel-toolbar">
        <button type="button" className="mm-btn mm-btn-secondary mm-small-btn" disabled={loading} onClick={() => void load()}>
          <RefreshIcon size={14} /> 刷新
        </button>
      </div>
      <p className="mm-panel-hint">目标（Goal）会让模型围绕一个长期目标自主推进多个回合，直到完成、预算耗尽或你手动结束。</p>

      {hasGoal ? (
        <div className="mm-list-card">
          <div className="mm-sub-caption">当前目标</div>
          <div className="mm-goal-text">{str(g.objective)}</div>
          <div className="mm-muted-text">状态：{str(g.status ?? g.phase, "-")}</div>
          <div className="mm-field-label">修改目标描述</div>
          <textarea className="mm-input mm-q-textarea" rows={3} value={editText} onChange={(e) => setEditText(e.target.value)} />
          <div className="mm-list-card-foot">
            <button
              type="button"
              className="mm-btn mm-btn-secondary mm-small-btn"
              disabled={!editText.trim()}
              onClick={() => {
                void api.patch(base, { objective: editText.trim() })
                  .then(() => { toast("info", "目标已更新"); void load(); })
                  .catch((e: Error) => toast("error", e.message));
              }}
            >
              保存修改
            </button>
            <button
              type="button"
              className="mm-btn mm-btn-ghost mm-small-btn mm-deny-btn"
              onClick={() => {
                void api.del(base)
                  .then(() => { toast("info", "已清除目标"); void load(); })
                  .catch((e: Error) => toast("error", e.message));
              }}
            >
              清除目标
            </button>
          </div>
        </div>
      ) : (
        <div className="mm-list-card">
          <div className="mm-field-label">新目标描述</div>
          <textarea className="mm-input mm-q-textarea" rows={4} value={objective} placeholder="例如：把测试覆盖率补齐到 80% 并跑通全部测试" onChange={(e) => setObjective(e.target.value)} />
          <button
            type="button"
            className="mm-btn mm-btn-primary mm-small-btn"
            disabled={!objective.trim()}
            onClick={() => {
              void api.post(base, { objective: objective.trim() })
                .then(() => { toast("info", "目标已创建"); setObjective(""); void load(); })
                .catch((e: Error) => toast("error", e.message));
            }}
          >
            创建目标
          </button>
        </div>
      )}
    </div>
  );
}

export type SettingsTab = "appearance" | "providers" | "runtime";

const SETTINGS_NAV_GROUPS: {
  key: string;
  label: string;
  tabs: { key: SettingsTab; label: string; icon: "sun" | "sliders" | "terminal"; keywords: string }[];
}[] = [
  {
    key: "preferences",
    label: "偏好",
    tabs: [
      { key: "appearance", label: "外观质感", icon: "sun", keywords: "主题 颜色 强调色 壁纸 毛玻璃 浅色 深色" },
      { key: "providers", label: "模型供应商", icon: "sliders", keywords: "模型 供应商 BYOK API Key 面板账号 接入 MiniMax 账号" },
    ],
  },
  {
    key: "management",
    label: "管理",
    tabs: [
      { key: "runtime", label: "运行时与日志", icon: "terminal", keywords: "运行时 日志 区服 重启 停止 PID 版本 工作区" },
    ],
  },
];

function navIcon(icon: "sun" | "sliders" | "terminal"): ReactNode {
  if (icon === "sun") return <IconSun size={16} />;
  if (icon === "sliders") return <IconSliders size={16} />;
  return <IconTerminal size={16} />;
}

export function MinimaxSettingsModal({
  open,
  initialTab,
  onClose,
  api,
  status,
  isDark,
  account,
  running,
  panelLinks,
  onOpenLogin,
  onRegionChange,
  onRestartServer,
  onStopServer,
  onModelsChanged,
}: {
  open: boolean;
  initialTab: SettingsTab;
  onClose: () => void;
  api: MinimaxApi;
  status: { version?: string; pid?: number; region?: string; workspace?: string; startedAt?: number } | null;
  isDark: boolean;
  account?: AccountState | null;
  /** 有会话正在执行任务：重启 / 停止 / 切换区服要等回合结束。 */
  running?: boolean;
  /** accountKey -> provider_id：接入面板账号时记住的映射，用来把供应商归到「面板账号」。 */
  panelLinks?: Record<string, string>;
  onOpenLogin?: () => void;
  onRegionChange: (region: string) => Promise<void>;
  onRestartServer: () => Promise<void>;
  onStopServer: () => Promise<void>;
  onModelsChanged: () => Promise<void>;
}) {
  const [tab, setTab] = useState<SettingsTab>(initialTab);
  const [query, setQuery] = useState("");
  useEffect(() => {
    if (open) {
      setTab(initialTab);
      setQuery("");
    }
  }, [open, initialTab]);

  useEffect(() => {
    if (!open) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [open, onClose]);

  if (!open) return null;

  const q = query.trim().toLowerCase();
  const groups = SETTINGS_NAV_GROUPS.map((g) => ({
    ...g,
    tabs: g.tabs.filter((t) => !q || `${t.label} ${t.keywords}`.toLowerCase().includes(q)),
  })).filter((g) => g.tabs.length > 0);
  const activeLabel = SETTINGS_NAV_GROUPS.flatMap((g) => g.tabs).find((t) => t.key === tab)?.label || "设置";

  return (
    <div className="mm-settings-mask" role="dialog" aria-modal="true" aria-label="设置">
      <aside className="mm-settings-sidebar">
        <button type="button" className="mm-settings-back" onClick={onClose}>
          <IconArrowLeft size={16} />
          <span>返回应用</span>
        </button>
        <div className="mm-settings-search">
          <IconSearch size={14} />
          <input value={query} placeholder="搜索设置..." aria-label="搜索设置" onChange={(e) => setQuery(e.target.value)} />
          {query && (
            <button type="button" className="mm-settings-search-x" onClick={() => setQuery("")} aria-label="清空设置搜索">
              <CloseIcon size={12} />
            </button>
          )}
        </div>
        <nav aria-label="设置分类" className="mm-settings-nav">
          {groups.length > 0 ? groups.map((g) => (
            <div key={g.key} className="mm-settings-group">
              <h4>{g.label}</h4>
              {g.tabs.map((t) => (
                <button
                  type="button"
                  key={t.key}
                  className={`mm-settings-nav-item${tab === t.key ? " active" : ""}`}
                  aria-current={tab === t.key ? "page" : undefined}
                  onClick={() => setTab(t.key)}
                >
                  <span className="mm-settings-nav-icon">{navIcon(t.icon)}</span>
                  <span>{t.label}</span>
                </button>
              ))}
            </div>
          )) : <p className="mm-settings-no-results">没有匹配的设置</p>}
        </nav>
      </aside>

      <main className="mm-settings-main">
        <div className="mm-settings-content-inner">
          <header className="mm-settings-content-header">
            <h2>{activeLabel}</h2>
            <button type="button" className="mm-modal-close" onClick={onClose} aria-label="关闭设置" title="关闭设置">
              <CloseIcon size={18} />
            </button>
          </header>
          {tab === "appearance" && <MinimaxAppearancePanel isDark={isDark} />}
          {tab === "providers" && (
            <ProvidersPanel
              api={api}
              account={account ?? null}
              panelLinks={panelLinks}
              onOpenLogin={onOpenLogin}
              onModelsChanged={onModelsChanged}
            />
          )}
          {tab === "runtime" && (
            <RuntimePanel
              api={api}
              status={status}
              running={running}
              onRegionChange={onRegionChange}
              onRestartServer={onRestartServer}
              onStopServer={onStopServer}
            />
          )}
        </div>
      </main>
    </div>
  );
}

function ProvidersPanel({
  api,
  account,
  panelLinks,
  onOpenLogin,
  onModelsChanged,
}: {
  api: MinimaxApi;
  account: AccountState | null;
  panelLinks?: Record<string, string>;
  onOpenLogin?: () => void;
  onModelsChanged: () => Promise<void>;
}) {
  const [allProviders, setAllProviders] = useState<ModelProviderRef[]>([]);
  const [providers, setProviders] = useState<Record<string, unknown>[]>([]);
  const [loading, setLoading] = useState(false);
  const [showCreate, setShowCreate] = useState(false);
  const [name, setName] = useState("");
  const [baseUrl, setBaseUrl] = useState("");
  const [apiKey, setApiKey] = useState("");
  const [apiFormat, setApiFormat] = useState("openai-completions");
  const [modelsText, setModelsText] = useState("");
  const [saving, setSaving] = useState(false);
  const [discoverMap, setDiscoverMap] = useState<Record<string, string>>({});
  const [panelAccounts, setPanelAccounts] = useState<PanelAccountOption[]>([]);
  const [linkBusy, setLinkBusy] = useState(false);

  const loadPanelAccounts = useCallback(async () => {
    try {
      setPanelAccounts(await api.panelAccounts());
    } catch {
      setPanelAccounts([]);
    }
  }, [api]);

  const load = useCallback(async () => {
    setLoading(true);
    try {
      const r = await api.get("/minimax-desktop/api/v1/model-providers/user/list");
      setProviders(extractList(r, ["providers", "user_providers", "items", "custom_providers"]));
    } catch (e) {
      toast("error", (e as Error).message);
    } finally {
      setLoading(false);
    }
    // 全量供应商列表只用来区分来源（官方账号 / 面板账号 / 自建），拿不到就按旧列表展示。
    try {
      const all = await api.get("/minimax-desktop/api/v1/model-providers/list");
      setAllProviders(extractList(all, ["providers"]).map(normalizeProvider).filter((p) => p.providerId));
    } catch {
      setAllProviders([]);
    }
  }, [api]);

  useEffect(() => { void load(); void loadPanelAccounts(); }, [load, loadPanelAccounts]);

  const createProvider = async () => {
    const ids = modelsText.split(/[,，\n\s]+/).map((s) => s.trim()).filter(Boolean);
    if (!name.trim() || !baseUrl.trim() || ids.length === 0) {
      toast("error", "请填写名称、接口地址，并至少填一个模型 ID");
      return;
    }
    setSaving(true);
    try {
      await api.post("/minimax-desktop/api/v1/model-providers/user/create", {
        name: name.trim(),
        base_url: baseUrl.trim(),
        api_key: apiKey,
        api_format: apiFormat,
        models: ids.map((id) => ({ model_id: id, display_name: id, reasoning: false, tool_call: true })),
        save_and_use: false,
      });
      toast("success", "模型供应商已保存");
      setName(""); setBaseUrl(""); setApiKey(""); setModelsText("");
      setShowCreate(false);
      await load();
      await onModelsChanged();
    } catch (e) {
      toast("error", (e as Error).message);
    } finally {
      setSaving(false);
    }
  };

  const accountLoggedIn = isAccountLoggedIn(account);
  const knownProviderIds = new Set(allProviders.map((p) => p.providerId));
  const officialProviders = allProviders.filter((p) => isOfficialAccountSource({
    providerId: p.providerId,
    source: p.source,
    kind: p.kind,
  }));
  // 面板账号同步出来的供应商：优先用记住的 provider_id，其次按名称 + 接口地址匹配。
  const linkedPanelProviders = new Map<string, ModelProviderRef>();
  for (const p of allProviders) {
    const acc = matchPanelAccount(
      { providerId: p.providerId, name: p.name, baseUrl: p.baseUrl, source: p.source },
      panelAccounts,
      panelLinks ?? {},
      knownProviderIds,
    );
    if (acc) linkedPanelProviders.set(acc.key, p);
  }
  const linkedProviderIds = new Set([...linkedPanelProviders.values()].map((p) => p.providerId));
  const tuiProviders = providers.filter((p) => {
    const id = str(p.provider_id ?? p.providerId ?? p.id ?? p.name);
    return !linkedProviderIds.has(id);
  });

  return (
    <div className="mm-providers-panel mm-settings-sections">
      <MmSettingsSection
        title="MiniMax 账号"
        hint={`官方登录授权或官方 API Key · 当前${accountLoggedIn ? "已登录" : "未登录"}`}
        actions={
          <button type="button" className="mm-btn mm-btn-secondary mm-small-btn" disabled={loading} onClick={() => void load()}>
            <RefreshIcon size={14} /> 刷新
          </button>
        }
      >
        {officialProviders.length === 0 ? (
          <MmSettingsRow
            title="尚未发现官方账号模型"
            description={accountLoggedIn ? "模型列表尚未同步，可点右上角刷新。" : "登录 MiniMax 官方账号后，官方模型会出现在模型选择器的对应分区。"}
          >
            {!accountLoggedIn && onOpenLogin && (
              <button type="button" className="mm-btn mm-btn-primary mm-small-btn" onClick={onOpenLogin}>登录账号</button>
            )}
          </MmSettingsRow>
        ) : officialProviders.map((p) => (
          <MmSettingsRow
            key={p.providerId}
            title={
              <span className="mm-inline-tags">
                <span>{p.name}</span>
                <em className="mm-mini-tag">{officialAccountBadge(p.kind, p.source)}</em>
              </span>
            }
            description={p.baseUrl || p.providerId}
          >
            {p.kind === "minimax-managed" ? (
              accountLoggedIn ? (
                <em className="mm-mini-tag ok">已登录 · 可用</em>
              ) : onOpenLogin ? (
                <button type="button" className="mm-btn mm-btn-secondary mm-small-btn" onClick={onOpenLogin}>未登录 · 去登录</button>
              ) : (
                <em className="mm-mini-tag">未登录</em>
              )
            ) : (
              <em className="mm-mini-tag ok">API Key</em>
            )}
          </MmSettingsRow>
        ))}
      </MmSettingsSection>

      <MmSettingsSection
        title={`面板账号（${panelAccounts.length}）`}
        hint="复用面板账户管理里的 API 密钥，接入后作为共享供应商出现在模型选择器"
        actions={
          <span className="mm-row-btn-group">
            <a className="mm-btn mm-btn-ghost mm-small-btn" href={withBase("/accounts")} target="_blank" rel="noopener noreferrer" style={{ textDecoration: "none" }}>
              账户管理
            </a>
            {panelAccounts.length > 0 && (
            <button
              type="button"
              className="mm-btn mm-btn-primary mm-small-btn"
              disabled={linkBusy}
              onClick={() => {
                setLinkBusy(true);
                void api.linkPanelAccount()
                  .then(async (r) => {
                    if (r.failed > 0) toast("info", `同步完成：成功 ${r.synced}、失败 ${r.failed}`);
                    else toast("success", `已同步 ${r.synced} 个面板账号`);
                    await load();
                    await onModelsChanged();
                  })
                  .catch((e: Error) => toast("error", e.message))
                  .finally(() => setLinkBusy(false));
              }}
            >
              {linkBusy ? "处理中…" : "同步全部"}
            </button>
            )}
          </span>
        }
      >
        {panelAccounts.length === 0 && (
          <MmSettingsRow
            title="面板账户管理里还没有可用 API 账号"
            description="点右上角「账户管理」到面板添加（新标签页打开），或在下方手工新增 BYOK 供应商。"
          />
        )}
        {panelAccounts.map((a) => {
          const linked = linkedPanelProviders.get(a.key);
          return (
            <MmSettingsRow
              key={a.key}
              title={
                <span className="mm-inline-tags">
                  <span>{a.label}</span>
                  <em className="mm-mini-tag">{a.models.length} 个模型</em>
                  <em className={`mm-mini-tag${linked ? " ok" : ""}`}>{linked ? "已接入" : "未接入"}</em>
                </span>
              }
              description={`${a.maskedKey} · ${a.baseUrl}`}
            >
              <button
                type="button"
                className="mm-btn mm-btn-secondary mm-small-btn"
                disabled={linkBusy}
                onClick={() => {
                  setLinkBusy(true);
                  void api.linkPanelAccount(a.key)
                    .then(async (r) => {
                      if (r.failed > 0) toast("error", r.errors[0] || "同步失败");
                      else toast("success", `已接入面板账号「${a.label}」`);
                      await load();
                      await onModelsChanged();
                    })
                    .catch((e: Error) => toast("error", e.message))
                    .finally(() => setLinkBusy(false));
                }}
              >
                {linked ? "重新同步" : "接入"}
              </button>
            </MmSettingsRow>
          );
        })}
      </MmSettingsSection>

      <MmSettingsSection
        title={`MiniMax Code 供应商（${tuiProviders.length}）`}
        hint="TUI /provider 配置或下方新增的 BYOK，保存在实例 config.yaml"
        actions={
          <button type="button" className="mm-btn mm-btn-secondary mm-small-btn" onClick={() => setShowCreate((v) => !v)}>
            {showCreate ? "收起表单" : "+ 添加 BYOK"}
          </button>
        }
      >
        {showCreate && (
          <div className="mm-provider-form">
            <div className="mm-form-grid">
              <label><span>名称</span><input className="mm-input" value={name} placeholder="例如 deepseek" onChange={(e) => setName(e.target.value)} /></label>
              <label><span>协议格式</span>
                <select className="mm-input mm-native-select" value={apiFormat} onChange={(e) => setApiFormat(e.target.value)}>
                  <option value="openai-completions">openai-completions</option>
                  <option value="openai-responses">openai-responses</option>
                  <option value="anthropic-messages">anthropic-messages</option>
                  <option value="google-generative-ai">google-generative-ai</option>
                </select>
              </label>
              <label className="full"><span>接口 Base URL</span><input className="mm-input" value={baseUrl} placeholder="https://api.example.com/v1" onChange={(e) => setBaseUrl(e.target.value)} /></label>
              <label className="full"><span>API Key（留空可稍后补）</span><input className="mm-input" type="password" value={apiKey} onChange={(e) => setApiKey(e.target.value)} /></label>
              <label className="full"><span>模型 ID（多个用逗号或换行分隔）</span><textarea className="mm-input" rows={2} value={modelsText} placeholder="deepseek-chat, deepseek-reasoner" onChange={(e) => setModelsText(e.target.value)} /></label>
            </div>
            <button type="button" className="mm-btn mm-btn-primary mm-small-btn" disabled={saving} onClick={() => void createProvider()}>
              {saving ? "保存中…" : "保存供应商"}
            </button>
          </div>
        )}
        {tuiProviders.length === 0 && !loading && (
          <MmSettingsRow title="还没有自建供应商" description="官方模型请登录 MiniMax 账号，面板账号在上方一键接入。" />
        )}
        {tuiProviders.map((p, i) => {
          const id = str(p.provider_id ?? p.providerId ?? p.id ?? p.name);
          const pname = str(p.name ?? p.display_name ?? p.provider_name, id);
          const purl = str(p.base_url ?? p.baseUrl, "");
          return (
            <MmSettingsRow
              key={id || i}
              title={pname}
              description={purl}
              body={discoverMap[id] ? <pre className="mm-discover-pre">可用模型：{discoverMap[id]}</pre> : undefined}
            >
              {id && (
                <div className="mm-row-btn-group">
                  <button
                    type="button"
                    className="mm-btn mm-btn-ghost mm-small-btn"
                    onClick={() => {
                      void api.post(`/minimax-desktop/api/v1/model-providers/user/${encodeURIComponent(id)}/test`, {})
                        .then(() => toast("success", "连接测试通过"))
                        .catch((e: Error) => toast("error", "连接测试失败：" + e.message));
                    }}
                  >
                    测试连接
                  </button>
                  <button
                    type="button"
                    className="mm-btn mm-btn-ghost mm-small-btn"
                    onClick={() => {
                      void api.get(`/minimax-desktop/api/v1/model-providers/user/${encodeURIComponent(id)}/models/discover`)
                        .then((r) => {
                          const models = extractList(r, ["models", "items", "data"]).map((m) => str(m.id ?? m.model_id ?? m.name)).filter(Boolean);
                          setDiscoverMap((prev) => ({ ...prev, [id]: models.join(", ") || prettyJson(JSON.stringify(r), 1500) }));
                        })
                        .catch((e: Error) => toast("error", "发现模型失败：" + e.message));
                    }}
                  >
                    发现模型
                  </button>
                  <button
                    type="button"
                    className="mm-btn mm-btn-ghost mm-small-btn mm-deny-btn"
                    onClick={() => {
                      void api.post(`/minimax-desktop/api/v1/model-providers/user/${encodeURIComponent(id)}/delete`, {})
                        .then(async () => { toast("info", "已删除供应商"); await load(); await onModelsChanged(); })
                        .catch((e: Error) => toast("error", e.message));
                    }}
                  >
                    删除
                  </button>
                </div>
              )}
            </MmSettingsRow>
          );
        })}
      </MmSettingsSection>
    </div>
  );
}

function RuntimePanel({
  api,
  status,
  running,
  onRegionChange,
  onRestartServer,
  onStopServer,
}: {
  api: MinimaxApi;
  status: { version?: string; pid?: number; region?: string; workspace?: string; startedAt?: number } | null;
  running?: boolean;
  onRegionChange: (region: string) => Promise<void>;
  onRestartServer: () => Promise<void>;
  onStopServer: () => Promise<void>;
}) {
  const [busy, setBusy] = useState(false);
  const [logsText, setLogsText] = useState("");

  const refreshLogs = async () => {
    try {
      const r = await api.logs(300);
      setLogsText((r.lines ?? []).join("\n") || "（暂无运行时日志）");
    } catch (e) {
      setLogsText((e as Error).message);
    }
  };

  useEffect(() => { void refreshLogs(); }, []);

  return (
    <div className="mm-runtime-panel mm-settings-sections">
      {running && (
        <div className="mm-runtime-lock-note">
          有会话正在执行任务：切换区服、重启与停止已暂时禁用，避免打断正在输出的回合。等回合结束或先点停止后再操作。
        </div>
      )}
      <MmSettingsSection title="运行参数">
        <MmSettingsRow title="CLI 版本"><b className="mm-runtime-val">{status?.version || "-"}</b></MmSettingsRow>
        <MmSettingsRow title="进程 PID"><b className="mm-runtime-val">{status?.pid || "-"}</b></MmSettingsRow>
        <MmSettingsRow title="账号区服"><b className="mm-runtime-val">{status?.region === "global" ? "国际版 (global)" : "国内版 (cn)"}</b></MmSettingsRow>
        <MmSettingsRow title="默认工作区" description={status?.workspace || "-"} />
      </MmSettingsSection>

      <MmSettingsSection
        title="区服切换"
        hint="切换会重启后端运行时，请先退出当前账号"
      >
        <MmSettingsRow title="账号区服" description="国内版与国际版的账号和接口域名不通用">
          <div className="mm-segmented">
            <button
              type="button"
              className={`mm-seg-btn${status?.region !== "global" ? " active" : ""}`}
              disabled={busy || running}
              onClick={() => { setBusy(true); void onRegionChange("cn").finally(() => setBusy(false)); }}
            >
              国内版 cn
            </button>
            <button
              type="button"
              className={`mm-seg-btn${status?.region === "global" ? " active" : ""}`}
              disabled={busy || running}
              onClick={() => { setBusy(true); void onRegionChange("global").finally(() => setBusy(false)); }}
            >
              国际版 global
            </button>
          </div>
        </MmSettingsRow>
        <MmSettingsRow title="后端运行时进程" description="重启会拉起新的 app-server；停止后下次发消息会自动拉起">
          <div className="mm-row-btn-group">
            <button type="button" className="mm-btn mm-btn-secondary mm-small-btn" disabled={busy || running} onClick={() => { setBusy(true); void onRestartServer().finally(() => setBusy(false)); }}>
              重启后端运行时
            </button>
            <button type="button" className="mm-btn mm-btn-secondary mm-small-btn mm-deny-btn" disabled={busy || running} onClick={() => { setBusy(true); void onStopServer().finally(() => setBusy(false)); }}>
              停止后端运行时
            </button>
          </div>
        </MmSettingsRow>
      </MmSettingsSection>

      <MmSettingsSection
        title="后端运行日志"
        actions={
          <button type="button" className="mm-btn mm-btn-secondary mm-small-btn" onClick={() => void refreshLogs()}>
            <RefreshIcon size={14} /> 刷新日志
          </button>
        }
      >
        <div className="mm-logs-wrap"><pre className="mm-logs-pre">{logsText || "正在加载…"}</pre></div>
      </MmSettingsSection>
    </div>
  );
}
