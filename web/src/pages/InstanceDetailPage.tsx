// One dsh instance: overview + actions, live logs, the in-place terminal,
// sessions/skills/plugins and a minimal ACP console. Live updates ride the
// `instance:<id>` topic (instance-state / log / acp-*).

import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { Link, useNavigate, useParams } from "react-router-dom";
import { instancesApi } from "../api";
import type { DshInstance } from "../api/types";
import {
  Empty, ErrorNote, Field, Modal, Progress, Spinner, StateBadge,
} from "../components/ui";
import { TerminalView } from "../components/TerminalView";
import { useToast } from "../state/toast";
import { useGateway, useBusEvents } from "../state/gateway";
import { formatUptime } from "../lib/format";

type Tab = "overview" | "logs" | "terminal" | "sessions" | "skills" | "plugins" | "acp";

const TABS: { id: Tab; label: string }[] = [
  { id: "overview", label: "概览" },
  { id: "logs", label: "日志" },
  { id: "terminal", label: "终端" },
  { id: "sessions", label: "会话" },
  { id: "skills", label: "技能" },
  { id: "plugins", label: "插件" },
  { id: "acp", label: "ACP 控制台" },
];

export function InstanceDetailPage() {
  const { id = "" } = useParams();
  const navigate = useNavigate();
  const toast = useToast();
  const [instance, setInstance] = useState<DshInstance | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [tab, setTab] = useState<Tab>("overview");
  const [editing, setEditing] = useState(false);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const [busy, setBusy] = useState<string | null>(null);

  const reload = useCallback(async () => {
    try {
      setInstance(await instancesApi.get(id));
      setError(null);
    } catch (e) {
      setError(e);
    }
  }, [id]);

  useEffect(() => { void reload(); }, [reload]);

  useBusEvents((event) => {
    if (event.instance === id && event.type === "instance-state") {
      void reload();
    }
  });

  const act = async (key: string, action: () => Promise<unknown>, okMessage?: string) => {
    setBusy(key);
    try {
      await action();
      if (okMessage) toast.success(okMessage);
      await reload();
    } catch (e) {
      toast.error(e);
    } finally {
      setBusy(null);
    }
  };

  const state = String(instance?.state ?? "");
  const canStart = state === "STOPPED" || state === "FAILED";
  const canStop = state === "RUNNING" || state === "STARTING";

  return (
    <div className="page">
      <div className="page-head">
        <Link to="/instances" className="btn btn-sm">← 实例列表</Link>
        <h1>{instance?.name ?? id}</h1>
        {instance && <StateBadge state={state} />}
        <span className="spacer" />
        {canStart && (
          <button
            className="btn btn-primary"
            disabled={busy !== null}
            onClick={() => void act("launch", () => instancesApi.launch(id), "启动中…")}
          >
            {busy === "launch" ? "启动中…" : "启动"}
          </button>
        )}
        {canStop && (
          <>
            <button
              className="btn"
              disabled={busy !== null}
              onClick={() => void act("open", async () => {
                const answer = await instancesApi.open(id);
                window.open(answer.url, "_blank", "noopener");
              })}
            >
              打开网页
            </button>
            <button
              className="btn btn-danger"
              disabled={busy !== null}
              onClick={() => void act("stop", () => instancesApi.stop(id), "停止中…")}
            >
              {busy === "stop" ? "停止中…" : "停止"}
            </button>
          </>
        )}
      </div>

      {error != null && <ErrorNote error={error} onRetry={() => void reload()} />}
      {!instance && !error && <Spinner label="加载实例…" />}

      {instance && (
        <>
          {instance.error && <p className="error-note">{instance.error}</p>}
          {instance.installProgress && (instance.installProgress.state === "running"
            || instance.installProgress.state === "waiting_approval") && (
            <div style={{ marginBottom: 12 }}>
              <Progress
                fraction={instance.installProgress.fraction}
                label={instance.installProgress.message
                  ?? (instance.installProgress.state === "waiting_approval" ? "等待批准" : undefined)}
              />
            </div>
          )}

          <div className="tabs">
            {TABS.map((entry) => (
              <button
                key={entry.id}
                className={`tab${tab === entry.id ? " tab-active" : ""}`}
                onClick={() => setTab(entry.id)}
              >
                {entry.label}
              </button>
            ))}
          </div>

          {tab === "overview" && <OverviewTab instance={instance}
            onEdit={() => setEditing(true)}
            onDelete={() => setConfirmDelete(true)}
            onInstall={() => void act("install", () => instancesApi.install(id), "安装任务已提交")}
            busy={busy}
          />}
          {tab === "logs" && <LogsTab id={id} />}
          {tab === "terminal" && (
            <TerminalTab id={id} webRunning={state === "RUNNING" || state === "STARTING"} />
          )}
          {tab === "sessions" && <SessionsTab id={id} />}
          {tab === "skills" && <SkillsTab id={id} />}
          {tab === "plugins" && <PluginsTab id={id} />}
          {tab === "acp" && <AcpTab id={id} />}
        </>
      )}

      {editing && instance && (
        <EditModal
          instance={instance}
          onClose={() => setEditing(false)}
          onSaved={async () => { setEditing(false); await reload(); }}
        />
      )}
      {confirmDelete && instance && (
        <Modal title={`删除实例 ${instance.name}`} onClose={() => setConfirmDelete(false)}>
          <p>实例目录、它的 home 与会话记录都会被删除。运行中的实例不能删除。</p>
          <div className="modal-actions">
            <button className="btn" onClick={() => setConfirmDelete(false)}>取消</button>
            <button
              className="btn btn-danger"
              onClick={() => void act("delete", async () => {
                await instancesApi.remove(id);
                setConfirmDelete(false);
                navigate("/instances");
              }, "实例已删除")}
            >
              删除
            </button>
          </div>
        </Modal>
      )}
    </div>
  );
}

// ---------------------------------------------------------------- overview --

function OverviewTab({ instance, onEdit, onDelete, onInstall, busy }: {
  instance: DshInstance;
  onEdit: () => void;
  onDelete: () => void;
  onInstall: () => void;
  busy: string | null;
}) {
  const node = instance.nodeResolved;
  return (
    <div className="cards">
      <div className="card">
        <h2>实例</h2>
        <dl className="kv">
          <dt>ID</dt><dd>{instance.id}</dd>
          <dt>版本</dt><dd>{instance.version}</dd>
          <dt>状态</dt><dd><StateBadge state={String(instance.state)} /></dd>
          {instance.uptimeSec != null && (
            <><dt>已运行</dt><dd>{formatUptime(instance.uptimeSec)}</dd></>
          )}
          <dt>home 模式</dt><dd>{instance.homeMode}</dd>
          <dt>端口</dt>
          <dd>{instance.port ?? "自动分配"}（{instance.portMode}）</dd>
          <dt>账户</dt><dd>{instance.account ?? "未绑定（启动时用全局默认）"}</dd>
          {instance.url && (
            <><dt>网页</dt><dd><a href={instance.url} target="_blank" rel="noopener noreferrer">{instance.url}</a></dd></>
          )}
        </dl>
        <div className="card-actions">
          <button className="btn btn-sm" onClick={onEdit}>编辑</button>
          <button className="btn btn-sm" disabled={busy !== null} onClick={onInstall}>
            重装 / 安装版本
          </button>
          <button className="btn btn-sm btn-danger" onClick={onDelete}>删除实例</button>
        </div>
      </div>
      <div className="card">
        <h2>Node.js 运行时</h2>
        {node ? (
          <dl className="kv">
            <dt>选择</dt><dd>{instance.nodeRuntime ?? "auto（面板默认）"}</dd>
            <dt>解析结果</dt>
            <dd>
              {node.version ?? "无"}（来源 {node.source}）
              {" "}
              {node.compatible
                ? <span className="badge badge-ok">兼容</span>
                : <span className="badge badge-bad">不兼容</span>}
            </dd>
            {node.reason && <><dt>说明</dt><dd>{node.reason}</dd></>}
          </dl>
        ) : <Spinner />}
        <div className="card-actions">
          <Link className="btn btn-sm" to="/node">Node.js 管理</Link>
        </div>
      </div>
    </div>
  );
}

// -------------------------------------------------------------------- logs --

function LogsTab({ id }: { id: string }) {
  const [lines, setLines] = useState<{ level?: string; time?: string; text: string }[]>([]);
  const [loading, setLoading] = useState(true);
  const viewRef = useRef<HTMLDivElement | null>(null);
  const [follow, setFollow] = useState(true);

  useEffect(() => {
    let cancelled = false;
    instancesApi.logs(id, 400)
      .then((answer) => {
        if (cancelled) return;
        const raw = (answer as { lines?: unknown[] }).lines ?? [];
        setLines(raw.map(normalizeLine));
        setLoading(false);
      })
      .catch(() => setLoading(false));
    return () => { cancelled = true; };
  }, [id]);

  useBusEvents((event) => {
    if (event.type === "log" && event.instance === id) {
      setLines((current) => {
        const next = [...current, normalizeLine({
          level: event.level, time: undefined, text: String(event.line ?? ""),
        })];
        return next.length > 1200 ? next.slice(next.length - 1200) : next;
      });
    }
    if (event.type === "instance-state" && event.instance === id
      && (event.state === "STOPPED" || event.state === "FAILED")
      && typeof event.crashTail === "string") {
      setLines((current) => [...current, { text: `—— 崩溃输出 ——\n${event.crashTail}`, level: "ERROR" }]);
    }
  });

  useEffect(() => {
    if (follow && viewRef.current) {
      viewRef.current.scrollTop = viewRef.current.scrollHeight;
    }
  }, [lines, follow]);

  if (loading) return <Spinner label="加载日志…" />;

  return (
    <div>
      <div className="row" style={{ marginBottom: 8 }}>
        <label className="row-tight">
          <input type="checkbox" checked={follow} onChange={(e) => setFollow(e.target.checked)} />
          跟随滚动
        </label>
        <span className="spacer" />
        <button className="btn btn-sm" onClick={() => setLines([])}>清屏</button>
      </div>
      <div className="log-view" ref={viewRef}>
        {lines.length === 0 ? "（暂无输出）" : lines.map((line, index) => (
          <div key={index} className={line.level === "ERROR" || line.level === "WARN" ? "log-bad" : undefined}>
            <span className="log-time">{line.time ? `${line.time} ` : ""}</span>
            {line.level ? `[${line.level}] ` : ""}{line.text}
          </div>
        ))}
      </div>
    </div>
  );
}

function normalizeLine(entry: unknown): { level?: string; time?: string; text: string } {
  if (typeof entry === "string") return { text: entry };
  if (entry && typeof entry === "object") {
    const record = entry as Record<string, unknown>;
    return {
      level: typeof record.level === "string" ? record.level : undefined,
      time: typeof record.time === "string" ? record.time : undefined,
      text: String(record.text ?? record.log ?? record.line ?? ""),
    };
  }
  return { text: String(entry) };
}

// ---------------------------------------------------------------- terminal --

function TerminalTab({ id, webRunning }: { id: string; webRunning: boolean }) {
  const [acknowledged, setAcknowledged] = useState(!webRunning);
  const openTicket = useCallback(() => instancesApi.terminal(id), [id]);

  if (!acknowledged) {
    return (
      <div className="card">
        <h2>打开终端会接管这个实例</h2>
        <p className="hint">
          网页运行时和 TUI 共享同一份 DSH_HOME：打开终端会先停掉网页进程，
          两者不能同时运行。终端需要开发者提权（HTTPS 下）。
        </p>
        <div className="card-actions">
          <button className="btn btn-primary" onClick={() => setAcknowledged(true)}>
            停掉网页并打开终端
          </button>
        </div>
      </div>
    );
  }
  return <TerminalView openTicket={openTicket} />;
}

// ---------------------------------------------------------------- sessions --

function SessionsTab({ id }: { id: string }) {
  const [data, setData] = useState<Record<string, unknown> | null>(null);
  const [error, setError] = useState<unknown>(null);

  useEffect(() => {
    instancesApi.sessions(id).then(setData).catch(setError);
  }, [id]);

  if (error) return <ErrorNote error={error} />;
  if (!data) return <Spinner label="加载会话…" />;
  const sessions = extractList(data, "sessions");
  return (
    <div className="card">
      <h2>会话（{sessions.length}）</h2>
      {sessions.length === 0 ? (
        <Empty>这个实例的 home 里还没有会话。</Empty>
      ) : (
        <div className="table-wrap">
          <table className="table">
            <thead>
              <tr><th>会话</th><th>工作区</th><th>更新时间</th></tr>
            </thead>
            <tbody>
              {sessions.map((session, index) => {
                const record = session as Record<string, unknown>;
                return (
                  <tr key={String(record.id ?? index)}>
                    <td>{String(record.title ?? record.name ?? record.id ?? "—")}</td>
                    <td>{String(record.workspace ?? record.cwd ?? "—")}</td>
                    <td>{String(record.updatedAt ?? record.modified ?? "—")}</td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}

// ------------------------------------------------------------------ skills --

function SkillsTab({ id }: { id: string }) {
  const toast = useToast();
  const [data, setData] = useState<Record<string, unknown> | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [source, setSource] = useState("");

  const reload = useCallback(() => {
    instancesApi.skills(id).then(setData).catch(setError);
  }, [id]);
  useEffect(reload, [reload]);

  const skills = data ? extractList(data, "skills") : [];

  return (
    <div className="card">
      <h2>技能包（{skills.length}）</h2>
      {error != null && <ErrorNote error={error} />}
      {skills.length === 0 && !error && <Empty>还没有安装技能。</Empty>}
      <ul>
        {skills.map((skill, index) => {
          const record = skill as Record<string, unknown>;
          const skillId = String(record.id ?? record.name ?? index);
          return (
            <li key={skillId} className="row" style={{ marginBottom: 6 }}>
              <strong>{String(record.name ?? skillId)}</strong>
              {record.description ? <span className="hint">{String(record.description)}</span> : null}
              <span className="spacer" />
              <button
                className="btn btn-sm btn-danger"
                onClick={async () => {
                  try {
                    await instancesApi.removeSkill(id, skillId);
                    toast.success("技能已删除");
                    reload();
                  } catch (e) { toast.error(e); }
                }}
              >
                删除
              </button>
            </li>
          );
        })}
      </ul>
      <div className="row" style={{ marginTop: 10 }}>
        <input
          className="input"
          style={{ maxWidth: 360 }}
          placeholder="GitHub owner/repo（可带技能名）或目录查询"
          value={source}
          onChange={(e) => setSource(e.target.value)}
        />
        <button
          className="btn"
          disabled={!source.trim()}
          onClick={async () => {
            try {
              await instancesApi.installSkill(id, source.trim());
              toast.success("安装任务已提交，进度见「任务」页");
              setSource("");
            } catch (e) { toast.error(e); }
          }}
        >
          安装技能
        </button>
      </div>
    </div>
  );
}

// ----------------------------------------------------------------- plugins --

function PluginsTab({ id }: { id: string }) {
  const toast = useToast();
  const [plugins, setPlugins] = useState<Record<string, unknown> | null>(null);
  const [tui, setTui] = useState<Record<string, unknown> | null>(null);
  const [error, setError] = useState<unknown>(null);

  const reload = useCallback(() => {
    Promise.all([instancesApi.plugins(id), instancesApi.tuiPlugins(id)])
      .then(([p, t]) => { setPlugins(p); setTui(t); })
      .catch(setError);
  }, [id]);
  useEffect(() => { reload(); }, [reload]);

  const installed = plugins ? extractList(plugins, "plugins") : [];
  const tuiList = tui ? extractList(tui, "plugins") : [];

  const changeTui = async (pkg: string, install: boolean) => {
    try {
      if (install) await instancesApi.installTuiPlugin(id, pkg);
      else await instancesApi.removeTuiPlugin(id, pkg);
      toast.success(install ? "终端插件安装任务已提交" : "终端插件移除任务已提交");
      reload();
    } catch (e) { toast.error(e); }
  };

  return (
    <div>
      {error != null && <ErrorNote error={error} />}
      <div className="card" style={{ marginBottom: 14 }}>
        <h2>终端插件（TUI）</h2>
        <p className="hint">终端页跑的就是这里选中的交互界面；每个 TUI 插件有自己独立的 profile。</p>
        {tuiList.length === 0 && !error && <Spinner label="加载…" />}
        <div className="table-wrap">
          <table className="table">
            <thead><tr><th>包</th><th>钉扎版本</th><th>已安装</th><th /></tr></thead>
            <tbody>
              {tuiList.map((entry, index) => {
                const record = entry as Record<string, unknown>;
                const pkg = String(record.package ?? record.name ?? index);
                const isInstalled = Boolean(record.installed);
                return (
                  <tr key={pkg}>
                    <td><code>{pkg}</code><div className="hint">{String(record.description ?? "")}</div></td>
                    <td>{String(record.version ?? record.pinned ?? "—")}</td>
                    <td>{isInstalled ? <span className="badge badge-ok">已安装</span> : <span className="badge badge-idle">未安装</span>}</td>
                    <td>
                      <button
                        className="btn btn-sm"
                        onClick={() => void changeTui(pkg, !isInstalled)}
                      >
                        {isInstalled ? "移除" : "安装"}
                      </button>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      </div>

      <div className="card">
        <h2>网页插件（profile 依赖）</h2>
        {installed.length === 0 && !error && <Empty>没有额外安装的插件。</Empty>}
        <ul>
          {installed.map((entry, index) => {
            const record = entry as Record<string, unknown>;
            return (
              <li key={String(record.name ?? index)}>
                <code>{String(record.name ?? index)}</code> {String(record.version ?? "")}
                {record.bundled ? <span className="badge badge-idle" style={{ marginLeft: 6 }}>内置</span> : null}
              </li>
            );
          })}
        </ul>
        <InstallPluginForm onInstall={async (specs) => {
          await instancesApi.installPlugins(id, specs);
          toast.success("插件安装任务已提交");
        }} />
      </div>
    </div>
  );
}

function InstallPluginForm({ onInstall }: { onInstall: (specs: string[]) => Promise<void> }) {
  const [spec, setSpec] = useState("");
  const [busy, setBusy] = useState(false);
  return (
    <div className="row" style={{ marginTop: 10 }}>
      <input
        className="input"
        style={{ maxWidth: 360 }}
        placeholder="npm 包名，例如 @scope/plugin（逗号分隔多个）"
        value={spec}
        onChange={(e) => setSpec(e.target.value)}
      />
      <button
        className="btn"
        disabled={busy || !spec.trim()}
        onClick={async () => {
          setBusy(true);
          try {
            await onInstall(spec.split(",").map((s) => s.trim()).filter(Boolean));
            setSpec("");
          } finally {
            setBusy(false);
          }
        }}
      >
        安装
      </button>
    </div>
  );
}

// --------------------------------------------------------------------- acp --

function AcpTab({ id }: { id: string }) {
  const gateway = useGateway();
  const [events, setEvents] = useState<Record<string, unknown>[]>([]);
  const [prompt, setPrompt] = useState("");
  const [session, setSession] = useState("");

  useBusEvents((event) => {
    if (event.instance === id && String(event.type ?? "").startsWith("acp-")) {
      setEvents((current) => [...current.slice(-199), event]);
      if (event.type === "acp-ready" && typeof event.session === "string") {
        setSession(event.session);
      }
    }
  });

  const send = (type: string, extra: Record<string, unknown> = {}) => {
    gateway?.sendAcp({ type, instance: id, ...extra });
  };

  return (
    <div className="card">
      <h2>ACP 控制台</h2>
      <p className="hint">
        直接对实例的 ACP 会话发消息；事件从 <code>instance:{id}</code> topic 流回来。
      </p>
      <div className="row" style={{ marginBottom: 10 }}>
        <button className="btn btn-sm" onClick={() => send("acp-start")}>启动会话</button>
        <button className="btn btn-sm" disabled={!session}
          onClick={() => send("acp-cancel", { session })}>取消当前轮</button>
        <button className="btn btn-sm btn-danger" onClick={() => send("acp-stop")}>停止</button>
        <span className="hint">{session ? `会话：${session}` : "（未启动）"}</span>
      </div>
      <div className="row">
        <input
          className="input"
          placeholder="给 agent 的提示词…"
          value={prompt}
          onChange={(e) => setPrompt(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === "Enter" && prompt.trim() && session) {
              send("acp-prompt", { session, text: prompt.trim() });
              setPrompt("");
            }
          }}
        />
        <button
          className="btn"
          disabled={!prompt.trim() || !session}
          onClick={() => {
            send("acp-prompt", { session, text: prompt.trim() });
            setPrompt("");
          }}
        >
          发送
        </button>
      </div>
      <div className="log-view" style={{ marginTop: 10, height: 320 }}>
        {events.length === 0 ? "（暂无事件）" : events.map((event, index) => (
          <div key={index}>{JSON.stringify(event)}</div>
        ))}
      </div>
    </div>
  );
}

// ------------------------------------------------------------------- edit ----

function EditModal({ instance, onClose, onSaved }: {
  instance: DshInstance;
  onClose: () => void;
  onSaved: () => Promise<void>;
}) {
  const toast = useToast();
  const [name, setName] = useState(instance.name);
  const [homeMode, setHomeMode] = useState(instance.homeMode);
  const [portMode, setPortMode] = useState(instance.portMode);
  const [port, setPort] = useState(instance.port != null ? String(instance.port) : "");
  const [account, setAccount] = useState(instance.account ?? "");
  const [busy, setBusy] = useState(false);

  const body = useMemo(() => ({
    ...(name !== instance.name ? { name } : {}),
    ...(homeMode !== instance.homeMode ? { homeMode } : {}),
    ...(portMode !== instance.portMode ? { portMode } : {}),
    ...(portMode === "fixed" && port ? { port: Number(port) } : {}),
    account: account === "" ? null : account,
  }), [name, homeMode, portMode, port, account, instance]);

  return (
    <Modal title="编辑实例" onClose={onClose}>
      <form onSubmit={async (event) => {
        event.preventDefault();
        setBusy(true);
        try {
          await instancesApi.update(instance.id, body as never);
          toast.success("已保存");
          await onSaved();
        } catch (e) {
          toast.error(e);
          setBusy(false);
        }
      }}>
        <Field label="名称（重命名会移动实例目录）">
          <input className="input" value={name} onChange={(e) => setName(e.target.value)} required />
        </Field>
        <Field label="home 模式">
          <select className="input" value={homeMode} onChange={(e) => setHomeMode(e.target.value as never)}>
            <option value="isolated">isolated（独立）</option>
            <option value="version_shared">version_shared（同版本共享）</option>
            <option value="global">global（全局共享）</option>
          </select>
        </Field>
        <Field label="端口模式">
          <select className="input" value={portMode} onChange={(e) => setPortMode(e.target.value as never)}>
            <option value="auto">auto（3081–4081 自动分配）</option>
            <option value="fixed">fixed（固定端口）</option>
          </select>
        </Field>
        {portMode === "fixed" && (
          <Field label="固定端口">
            <input className="input" type="number" value={port}
              onChange={(e) => setPort(e.target.value)} />
          </Field>
        )}
        <Field label="账户 key" hint="留空表示启动时不注入账户。格式：vendorId 或 vendorId|label。">
          <input className="input" value={account} onChange={(e) => setAccount(e.target.value)} />
        </Field>
        <div className="modal-actions">
          <button type="button" className="btn" onClick={onClose}>取消</button>
          <button className="btn btn-primary" disabled={busy}>{busy ? "保存中…" : "保存"}</button>
        </div>
      </form>
    </Modal>
  );
}

/// Pulls the array out of `{key: [...]}` or answers [] — the list endpoints
/// differ in envelope between planes.
export function extractList(data: Record<string, unknown> | null, key: string): unknown[] {
  if (!data) return [];
  const value = data[key];
  if (Array.isArray(value)) return value;
  for (const candidate of Object.values(data)) {
    if (Array.isArray(candidate)) return candidate;
  }
  return [];
}
