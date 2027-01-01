import { useCallback, useEffect, useState } from "react";
import { RefreshIcon, CloseIcon, FolderIcon } from "../components/icons";
import { toast } from "../store";
import type { MinimaxApi } from "./api";
import { normalizeProvider, rec, str } from "./normalize";
import { isOfficialAccountSource, matchPanelAccount, officialAccountBadge } from "./modelSources";
import type { ModelProviderRef, PanelAccountOption } from "./types";
import { prettyJson, MmModal } from "./MinimaxUi";
import { MinimaxAppearancePanel } from "./MinimaxAppearancePanel";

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

export function MinimaxRightDrawer({
  open,
  tab,
  onTabChange,
  onClose,
  api,
  sessionId,
}: {
  open: boolean;
  tab: RightTab;
  onTabChange: (t: RightTab) => void;
  onClose: () => void;
  api: MinimaxApi;
  sessionId: string | null;
}) {
  return (
    <aside className={`mm-right-drawer${open ? " open" : ""}`}>
      <div className="mm-right-head">
        <div className="mm-right-tabs">
          <button type="button" className={tab === "files" ? "active" : ""} onClick={() => onTabChange("files")}>变更与文件</button>
          <button type="button" className={tab === "tasks" ? "active" : ""} onClick={() => onTabChange("tasks")}>队列与任务</button>
          <button type="button" className={tab === "goal" ? "active" : ""} onClick={() => onTabChange("goal")}>目标</button>
        </div>
        <button type="button" className="mm-icon-btn" onClick={onClose} title="关闭面板"><CloseIcon size={16} /></button>
      </div>
      <div className="mm-right-body">
        {!sessionId ? (
          <div className="mm-empty-hint">打开一个会话后，可在此查看文件变更、后台任务和自治目标。</div>
        ) : tab === "files" ? (
          <FilesDiffPanel api={api} sessionId={sessionId} />
        ) : tab === "tasks" ? (
          <TasksQueuePanel api={api} sessionId={sessionId} />
        ) : (
          <GoalPanel api={api} sessionId={sessionId} />
        )}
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

  const files = extractList(filesRaw, ["files", "items", "file_changes", "changes"]);
  const diffs = extractList(diffRaw, ["files", "diffs", "changes", "turn_diffs", "results"]);

  return (
    <div>
      <div className="mm-panel-toolbar">
        <button type="button" className="mm-btn mm-btn-secondary mm-small-btn" onClick={() => void load()} disabled={loading}>
          <RefreshIcon size={14} /> 刷新
        </button>
      </div>
      {error && <div className="mm-error-inline">{error}</div>}
      <div className="mm-sub-caption">会话文件（{files.length}）</div>
      {files.length === 0 && !loading && <RawFallback data={filesRaw} emptyText="暂无可列出的文件记录" />}
      {files.map((f, i) => {
        const path = str(f.relative_path ?? f.relativePath ?? f.path ?? f.file_path ?? f.filePath, "");
        const name = path || str(f.name ?? f.file_name, `文件 ${i + 1}`);
        return (
          <details className="mm-file-item" key={path || i}>
            <summary><FolderIcon size={14} /> <span>{name}</span></summary>
            {path !== name && <div className="mm-path-full">{path}</div>}
            <pre>{prettyJson(JSON.stringify(f), 8000)}</pre>
          </details>
        );
      })}

      <div className="mm-sub-caption">改动差异（{diffs.length}）</div>
      {diffs.length === 0 ? <RawFallback data={diffRaw} emptyText="暂无 diff 汇总（发送一次修改代码的指令后再看）" /> : (
        diffs.map((d, i) => {
          const title = str(d.relative_path ?? d.relativePath ?? d.path ?? d.file_path ?? d.filePath, `变更 ${i + 1}`);
          const patch = str(d.diff ?? d.patch ?? d.content ?? d.patch_text, "");
          return (
            <details className="mm-file-item" key={`d-${title}-${i}`}>
              <summary><span>{title}</span></summary>
              <pre className="mm-diff-pre">{patch || prettyJson(JSON.stringify(d), 12000)}</pre>
            </details>
          );
        })
      )}
    </div>
  );
}

function RawFallback({ data, emptyText }: { data: unknown; emptyText: string }) {
  if (data === null || data === undefined) return <div className="mm-empty-small">{emptyText}</div>;
  const text = prettyJson(JSON.stringify(data), 4000);
  if (!text || text === "{}" || text === "[]") return <div className="mm-empty-small">{emptyText}</div>;
  return <pre className="mm-raw-pre">{text}</pre>;
}

function TasksQueuePanel({ api, sessionId }: { api: MinimaxApi; sessionId: string }) {
  const [queue, setQueue] = useState<Record<string, unknown>[]>([]);
  const [tasks, setTasks] = useState<Record<string, unknown>[]>([]);
  const [outputs, setOutputs] = useState<Record<string, string>>({});
  const [busy, setBusy] = useState(false);

  const load = useCallback(async () => {
    setBusy(true);
    try {
      const [q, t] = await Promise.all([
        api.get(`/minimax-desktop/api/v1/session/${encodeURIComponent(sessionId)}/queue`).catch(() => ({})),
        api.get(`/minimax-desktop/api/v1/session/${encodeURIComponent(sessionId)}/background-tasks`).catch(() => ({})),
      ]);
      setQueue(extractList(q, ["items", "queue", "messages", "results"]));
      setTasks(extractList(t, ["tasks", "items", "background_tasks"]));
    } finally {
      setBusy(false);
    }
  }, [api, sessionId]);

  useEffect(() => { void load(); }, [load]);

  return (
    <div>
      <div className="mm-panel-toolbar">
        <button type="button" className="mm-btn mm-btn-secondary mm-small-btn" disabled={busy} onClick={() => void load()}>
          <RefreshIcon size={14} /> 刷新
        </button>
      </div>
      <div className="mm-sub-caption">消息队列（{queue.length}）</div>
      {queue.length === 0 && <div className="mm-empty-small">队列为空。任务运行中发送消息选择「排队」会出现在这里。</div>}
      {queue.map((item, i) => {
        const itemId = str(item.item_id ?? item.itemId ?? item.id);
        const content = str(item.content ?? item.text ?? item.prompt);
        return (
          <div className="mm-list-card" key={itemId || i}>
            <div className="mm-list-card-body">{content || prettyJson(JSON.stringify(item), 300)}</div>
            <div className="mm-list-card-foot">
              <span className="mm-muted-text">{str(item.status, "")}</span>
              {itemId && (
                <button
                  type="button"
                  className="mm-link-btn"
                  onClick={() => {
                    void api.post(`/minimax-desktop/api/v1/session/${encodeURIComponent(sessionId)}/steer`, { queue_item_id: itemId })
                      .then(() => {
                        toast("info", "已插话给当前任务");
                        void load();
                      })
                      .catch((e: Error) => toast("error", e.message));
                  }}
                >
                  立即插话
                </button>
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
                      .then(() => { toast("info", "已发送停止指令"); void load(); })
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

export function MinimaxSettingsModal({
  open,
  initialTab,
  onClose,
  api,
  status,
  isDark,
  running,
  panelLinks,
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
  /** 有会话正在执行任务：重启 / 停止 / 切换区服要等回合结束。 */
  running?: boolean;
  /** accountKey -> provider_id：接入面板账号时记住的映射，用来把供应商归到「面板账号」。 */
  panelLinks?: Record<string, string>;
  onRegionChange: (region: string) => Promise<void>;
  onRestartServer: () => Promise<void>;
  onStopServer: () => Promise<void>;
  onModelsChanged: () => Promise<void>;
}) {
  const [tab, setTab] = useState<SettingsTab>(initialTab);
  useEffect(() => { if (open) setTab(initialTab); }, [open, initialTab]);

  return (
    <MmModal open={open} title="工作台设置" wide onClose={onClose}>
      <div className="mm-settings-tabs">
        <button type="button" className={tab === "appearance" ? "active" : ""} onClick={() => setTab("appearance")}>外观质感</button>
        <button type="button" className={tab === "providers" ? "active" : ""} onClick={() => setTab("providers")}>模型供应商</button>
        <button type="button" className={tab === "runtime" ? "active" : ""} onClick={() => setTab("runtime")}>运行时与日志</button>
      </div>
      <div className="mm-settings-body">
        {tab === "appearance" && <MinimaxAppearancePanel isDark={isDark} />}
        {tab === "providers" && <ProvidersPanel api={api} panelLinks={panelLinks} onModelsChanged={onModelsChanged} />}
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
    </MmModal>
  );
}

function ProvidersPanel({
  api,
  panelLinks,
  onModelsChanged,
}: {
  api: MinimaxApi;
  panelLinks?: Record<string, string>;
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

  const knownProviderIds = new Set(allProviders.map((p) => p.providerId));
  const officialProviders = allProviders.filter((p) => isOfficialAccountSource({
    providerId: p.providerId,
    source: p.source,
    kind: p.kind,
  }));
  // 面板账号同步出来的供应商：优先用记住的 provider_id，其次按名称 + 接口地址匹配。
  const linkedPanelProviders = new Map<string, ModelProviderRef>();
  for (const p of allProviders) {
    const account = matchPanelAccount(
      { providerId: p.providerId, name: p.name, baseUrl: p.baseUrl, source: p.source },
      panelAccounts,
      panelLinks ?? {},
      knownProviderIds,
    );
    if (account) linkedPanelProviders.set(account.key, p);
  }
  const linkedProviderIds = new Set([...linkedPanelProviders.values()].map((p) => p.providerId));
  const tuiProviders = providers.filter((p) => {
    const id = str(p.provider_id ?? p.providerId ?? p.id ?? p.name);
    return !linkedProviderIds.has(id);
  });

  return (
    <div className="mm-providers-panel">
      <div className="mm-panel-toolbar">
        <button type="button" className="mm-btn mm-btn-secondary mm-small-btn" disabled={loading} onClick={() => void load()}>
          <RefreshIcon size={14} /> 刷新
        </button>
        <button type="button" className="mm-btn mm-btn-primary mm-small-btn" onClick={() => setShowCreate((v) => !v)}>
          {showCreate ? "收起表单" : "+ 添加 BYOK 供应商"}
        </button>
      </div>
      <p className="mm-panel-hint">
        模型来源分三类：MiniMax 账号（登录授权或官方 API Key）、面板账号（复用面板账户管理里的密钥）、MiniMax Code 供应商（在 TUI 或这里自己配的 BYOK）。模型选择器按这三类分区。
      </p>

      <div className="mm-list-card">
        <div className="mm-list-card-head">MiniMax 账号（{officialProviders.length}）</div>
        {officialProviders.length === 0 ? (
          <div className="mm-muted-text" style={{ marginTop: 6 }}>
            这个实例还没有官方账号模型。点顶栏「登录」授权 MiniMax 账号后，官方模型会出现在模型选择器的「MiniMax 账号」分区。
          </div>
        ) : officialProviders.map((p) => (
          <div key={p.providerId} className="mm-panel-acct-row">
            <div className="mm-panel-acct-info">
              <span>
                {p.name} <em className="mm-mini-tag">{officialAccountBadge(p.kind, p.source)}</em>
                {p.kind === "minimax-managed" && <em className="mm-mini-tag">未登录时不可用</em>}
              </span>
              <small>{p.baseUrl || p.providerId}</small>
            </div>
          </div>
        ))}
      </div>

      <div className="mm-list-card">
        <div className="mm-list-card-head">面板账号（{panelAccounts.length}）</div>
        {panelAccounts.length === 0 && (
          <div className="mm-muted-text" style={{ marginTop: 6 }}>
            面板账户管理里还没有可用 API 账号。可先到 <a href="/accounts" target="_blank" rel="noopener noreferrer">面板账户页</a> 添加，或在下方手工新增 BYOK 供应商。
          </div>
        )}
        {panelAccounts.map((a) => {
          const linked = linkedPanelProviders.get(a.key);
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
            </div>
          );
        })}
        {panelAccounts.length > 0 && (
          <div className="mm-list-card-foot">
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
              {linkBusy ? "处理中…" : "同步全部面板账号"}
            </button>
          </div>
        )}
      </div>

      <div className="mm-sub-caption">MiniMax Code 供应商（{tuiProviders.length}）</div>
      <p className="mm-panel-hint">
        在 TUI 里用 /provider 配置的供应商、以及这里手工新增的 BYOK 供应商都落在这个实例的 config.yaml 里。密钥只在后端流转，不会回到浏览器。
      </p>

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
          <button type="button" className="mm-btn mm-btn-primary" disabled={saving} onClick={() => void createProvider()}>
            {saving ? "保存中…" : "保存供应商"}
          </button>
        </div>
      )}

      {tuiProviders.length === 0 && !loading && (
        <div className="mm-empty-hint">还没有自建供应商；官方模型请登录 MiniMax 账号，面板账号在上方接入。</div>
      )}
      {tuiProviders.map((p, i) => {
        const id = str(p.provider_id ?? p.providerId ?? p.id ?? p.name);
        const pname = str(p.name ?? p.display_name ?? p.provider_name, id);
        const purl = str(p.base_url ?? p.baseUrl, "");
        return (
          <div className="mm-list-card" key={id || i}>
            <div className="mm-list-card-head">{pname}</div>
            {purl && <div className="mm-muted-text">{purl}</div>}
            <div className="mm-list-card-foot">
              {id && (
                <>
                  <button
                    type="button"
                    className="mm-link-btn"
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
                    className="mm-link-btn"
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
                    className="mm-link-btn danger"
                    onClick={() => {
                      void api.post(`/minimax-desktop/api/v1/model-providers/user/${encodeURIComponent(id)}/delete`, {})
                        .then(async () => { toast("info", "已删除供应商"); await load(); await onModelsChanged(); })
                        .catch((e: Error) => toast("error", e.message));
                    }}
                  >
                    删除
                  </button>
                </>
              )}
            </div>
            {discoverMap[id] && <pre className="mm-raw-pre">可用模型：{discoverMap[id]}</pre>}
          </div>
        );
      })}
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
    <div className="mm-runtime-panel">
      <div className="mm-list-card">
        <div className="mm-sub-caption">运行参数</div>
        <div className="mm-kv"><span>CLI 版本</span><b>{status?.version || "-"}</b></div>
        <div className="mm-kv"><span>进程 PID</span><b>{status?.pid || "-"}</b></div>
        <div className="mm-kv"><span>账号区服</span><b>{status?.region === "global" ? "国际版 (global)" : "国内版 (cn)"}</b></div>
        <div className="mm-kv"><span>默认工作区</span><b>{status?.workspace || "-"}</b></div>
      </div>

      <div className="mm-list-card">
        <div className="mm-sub-caption">区服切换（切换会重启后端运行时，请先退出当前账号）</div>
        {running && (
          <div className="mm-runtime-lock">
            有会话正在执行任务：切换区服、重启与停止已暂时禁用，避免打断正在输出的回合。等回合结束或先点停止后再操作。
          </div>
        )}
        <div className="mm-btn-row">
          <button type="button" className={`mm-btn ${status?.region !== "global" ? "mm-btn-primary" : "mm-btn-secondary"}`} disabled={busy || running} onClick={() => { setBusy(true); void onRegionChange("cn").finally(() => setBusy(false)); }}>国内版 cn</button>
          <button type="button" className={`mm-btn ${status?.region === "global" ? "mm-btn-primary" : "mm-btn-secondary"}`} disabled={busy || running} onClick={() => { setBusy(true); void onRegionChange("global").finally(() => setBusy(false)); }}>国际版 global</button>
        </div>
      </div>

      <div className="mm-btn-row">
        <button type="button" className="mm-btn mm-btn-secondary" disabled={busy || running} onClick={() => { setBusy(true); void onRestartServer().finally(() => setBusy(false)); }}>重启后端运行时</button>
        <button type="button" className="mm-btn mm-btn-secondary mm-deny-btn" disabled={busy || running} onClick={() => { setBusy(true); void onStopServer().finally(() => setBusy(false)); }}>停止后端运行时</button>
      </div>
      <div className="mm-panel-toolbar">
        <span className="mm-sub-caption">后端运行日志</span>
        <button type="button" className="mm-btn mm-btn-secondary mm-small-btn" onClick={() => void refreshLogs()}>
          <RefreshIcon size={14} /> 刷新日志
        </button>
      </div>
      <pre className="mm-logs-pre">{logsText || "正在加载…"}</pre>
    </div>
  );
}
