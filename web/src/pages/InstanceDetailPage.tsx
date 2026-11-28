import { useEffect, useMemo, useRef, useState } from "react";
import { Link, useNavigate, useParams } from "react-router-dom";
import { accountsApi, instancesApi } from "../api";
import type { Account, DshInstance, TaskInfo } from "../api/types";
import type { AsyncState } from "../lib/hooks";
import { useAsync } from "../lib/hooks";
import { useEvents } from "../state/events";
import { useToast } from "../state/toast";
import { errorMessage } from "../lib/http";
import { httpUrl } from "../lib/base";
import { formatBytes, formatUptime, timeAgo } from "../lib/format";
import {
  Badge, Button, Card, EmptyState, Field, IconButton, Modal, PageHeader, Progress, Spinner, StateBadge, Tabs, Toggle,
} from "../components/ui";
import { Icon } from "../components/Icon";
import { TerminalDialog } from "../components/TerminalDialog";

type TabId = "overview" | "logs" | "sessions" | "skills" | "plugins" | "workspaces";

export function InstanceDetailPage() {
  const { id = "" } = useParams();
  const navigate = useNavigate();
  const toast = useToast();
  const { on } = useEvents();
  const [tab, setTab] = useState<TabId>("overview");
  const [terminalOpen, setTerminalOpen] = useState(false);
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [deleteOpen, setDeleteOpen] = useState(false);
  const [busy, setBusy] = useState<string | null>(null);

  const instance = useAsync(() => instancesApi.get(id), [id]);
  const sessions = useAsync(() => instancesApi.sessions(id), [id]);
  const skills = useAsync(() => instancesApi.skills(id), [id]);
  const tuiPlugins = useAsync(() => instancesApi.tuiPlugins(id), [id]);
  const workspaces = useAsync(() => instancesApi.workspaces(id), [id]);
  const accounts = useAsync(() => accountsApi.list().then((r) => r.accounts), []);

  useEffect(
    () =>
      on((event) => {
        if (event.type === "instance-state" && event.instance === id) void instance.refresh();
        if (event.type === "instance-updated" || event.type === "instance-created") void instance.refresh();
      }),
    [on, id, instance.refresh],
  );

  if (instance.loading && !instance.data) return <Spinner label="读取实例…" />;
  if (instance.error  && !instance.data) {
    return (
      <EmptyState
        icon="error"
        title="实例读取失败"
        description={instance.error}
        action={<Button onClick={() => void instance.refresh()}>重试</Button>}
      />
    );
  }
  const data = instance.data!;

  const act = async (action: "launch" | "stop" | "open" | "export") => {
    setBusy(action);
    try {
      if (action === "launch") await instancesApi.launch(data.id);
      if (action === "stop") await instancesApi.stop(data.id);
      if (action === "open") {
        window.open(data.url ?? httpUrl(`i/${encodeURIComponent(data.id)}/`), "_blank", "noopener");
        return;
      }
      if (action === "export") {
        await instancesApi.exportInstance(data.id, { includeSessions: true });
        toast.push("导出任务已创建，完成后到任务页下载", "success");
      }
      await instance.refresh();
    } catch (error) {
      toast.push(errorMessage(error), "error");
    } finally {
      setBusy(null);
    }
  };

  return (
    <>
      <div className="crumbs">
        <Link to="/instances"><Icon name="arrowLeft" size={15} /> 实例</Link>
        <Icon name="chevronRight" size={14} />
        <span className="mono">{data.id}</span>
      </div>

      <PageHeader
        eyebrow={<span className="mono">{data.id}</span>}
        title={<span className="title-with-state">{data.name} <StateBadge state={data.state} /></span>}
        description={`${data.version} · ${data.homeMode} home · 端口 ${data.port ?? "待分配"}${data.uptimeSec != null ? ` · 已运行 ${formatUptime(data.uptimeSec)}` : ""}`}
        actions={
          <>
            {data.state === "RUNNING" ? (
              <>
                <Button variant="primary" icon="external" onClick={() => void act("open")}>打开</Button>
                <Button variant="ghost" icon="stop" loading={busy === "stop"} onClick={() => void act("stop")}>停止</Button>
              </>
            ) : (
              <Button variant="primary" icon="play" loading={busy === "launch"} onClick={() => void act("launch")}>
                {data.state === "INSTALLING" ? "安装中…" : "启动"}
              </Button>
            )}
            <Button variant="tonal" icon="terminal" onClick={() => setTerminalOpen(true)}>终端</Button>
            <IconButton icon="settings" label="实例设置" onClick={() => setSettingsOpen(true)} />
            <IconButton icon="trash" label="删除实例" onClick={() => setDeleteOpen(true)} />
          </>
        }
      />

      {data.error && (
        <div className="note note-error">
          <Icon name="error" size={16} />
          <span>{data.error}</span>
        </div>
      )}

      <Tabs
        value={tab}
        onChange={setTab}
        items={[
          { id: "overview", label: "概况", icon: "info" },
          { id: "logs", label: "日志", icon: "activity" },
          { id: "sessions", label: "会话", icon: "chat" },
          { id: "skills", label: "技能", icon: "spark" },
          { id: "plugins", label: "TUI 插件", icon: "puzzle" },
          { id: "workspaces", label: "工作区", icon: "folder" },
        ]}
      />

      {tab === "overview" && (
        <div className="grid-2">
          <Card title="运行时">
            <dl className="kv">
              <dt>版本</dt><dd className="mono">{data.version}</dd>
              <dt>状态</dt><dd><StateBadge state={data.state} /></dd>
              <dt>端口</dt><dd className="mono">{data.port ?? "—"} <span className="muted">({data.portMode})</span></dd>
              <dt>Home 模式</dt><dd>{data.homeMode}</dd>
              <dt>Node</dt><dd>{data.nodeResolved ? `${data.nodeResolved.version ?? "—"} · ${data.nodeResolved.source}${data.nodeResolved.compatible ? "" : " · 不兼容"}` : "—"}</dd>
              <dt>账户</dt><dd>{data.account ?? "未指定"}</dd>
              <dt>图标</dt><dd>{data.icon}</dd>
            </dl>
          </Card>
          <Card title="操作">
            <div className="action-grid">
              <Button icon="folder" onClick={() => toast.push("“浏览目录”为桌面功能，容器部署下不可用", "info")}>浏览目录</Button>
              <Button icon="upload" loading={busy === "export"} onClick={() => void act("export")}>导出实例</Button>
              <Button icon="refresh" onClick={() => void instance.refresh()}>刷新状态</Button>
              <Button icon="terminal" variant="tonal" onClick={() => setTerminalOpen(true)}>进入终端</Button>
            </div>
            <div className="note note-info">
              <Icon name="info" size={16} />
              <span>终端与网页共用同一份实例 home；关掉页面只是 detach，agent 会继续运行。</span>
            </div>
          </Card>
        </div>
      )}

      {tab === "logs" && <LogsTab instance={data} />}

      {tab === "sessions" && (
        <ListCard
          state={sessions}
          icon="chat"
          emptyTitle="还没有会话"
          emptyDescription="在实例的网页或终端里开始一次会话后，这里会列出来。"
          render={(raw) => {
            const rows = (raw.sessions as SessionRow[]) ?? [];
            return rows.length === 0 ? null : (
              <ul className="simple-list">
                {rows.map((row) => (
                  <li key={row.id}>
                    <div className="list-icon"><Icon name="chat" size={17} /></div>
                    <div className="list-main">
                      <div className="list-title">{row.title || row.id}</div>
                      <div className="list-sub">
                        <span className="mono">{row.id}</span>
                        {row.workspaceSlug && <span>{row.workspaceSlug}</span>}
                        <span>{timeAgo(row.updatedAt)}</span>
                        {row.sizeBytes != null && <span>{formatBytes(row.sizeBytes)}</span>}
                      </div>
                    </div>
                    {row.locked && <Badge tone="warning">使用中</Badge>}
                  </li>
                ))}
              </ul>
            );
          }}
        />
      )}

      {tab === "skills" && (
        <ListCard
          state={skills}
          icon="spark"
          emptyTitle="还没有技能包"
          emptyDescription="把技能安装到实例 home 后，dsh 会在会话里调用它们。"
          render={(raw) => {
            const rows = (raw.skills as SkillRow[]) ?? [];
            return rows.length === 0 ? null : (
              <ul className="simple-list">
                {rows.map((row) => (
                  <li key={row.id}>
                    <div className="list-icon"><Icon name="spark" size={17} /></div>
                    <div className="list-main">
                      <div className="list-title">{row.name || row.id}</div>
                      <div className="list-sub">
                        {row.description && <span>{row.description}</span>}
                        <span className="mono">{row.id}</span>
                        {row.sizeBytes != null && <span>{formatBytes(row.sizeBytes)}</span>}
                      </div>
                    </div>
                    <Badge tone={row.enabled ? "success" : "muted"}>{row.enabled ? "已启用" : "已停用"}</Badge>
                    {row.bundle && <Badge tone="accent">内置</Badge>}
                  </li>
                ))}
              </ul>
            );
          }}
        />
      )}

      {tab === "plugins" && (
        <ListCard
          state={tuiPlugins}
          icon="puzzle"
          emptyTitle="没有可用的 TUI 插件"
          emptyDescription="插件目录由面板内置；没有终端插件时，实例无法进入原地终端。"
          render={(raw) => {
            const rows = (raw.plugins as TuiPluginRow[]) ?? [];
            return rows.length === 0 ? null : (
              <ul className="simple-list">
                {rows.map((row) => (
                  <li key={row.packageName}>
                    <div className={`list-icon ${row.installed ? "ok" : ""}`}><Icon name="terminal" size={17} /></div>
                    <div className="list-main">
                      <div className="list-title">
                        {row.packageName}
                        {row.active && <Badge tone="success">当前终端</Badge>}
                        {row.outdated && <Badge tone="warning">可更新</Badge>}
                      </div>
                      <div className="list-sub">
                        <span>{row.kind === "terminal" ? "终端插件" : "能力插件"}</span>
                        <span>profile: {row.profile}</span>
                        {row.installedVersion && <span className="mono">v{row.installedVersion}</span>}
                        {!row.fitsHost && <span className="error-text">与当前版本不匹配</span>}
                        {row.installed && !row.filesPresent && <span className="error-text">声明存在但文件缺失</span>}
                        {row.requiresDsh && <span>需要 dsh {row.requiresDsh}</span>}
                      </div>
                    </div>
                    <Badge tone={row.installed ? "success" : "muted"}>{row.installed ? "已安装" : "未安装"}</Badge>
                  </li>
                ))}
              </ul>
            );
          }}
        />
      )}

      {tab === "workspaces" && (
        <ListCard
          state={workspaces}
          icon="folder"
          emptyTitle="还没有工作区"
          emptyDescription="dsh 会话按工作区归类；有会话后这里会出现目录。"
          render={(raw) => {
            const rows = (raw.workspaces as WorkspaceRow[]) ?? [];
            return rows.length === 0 ? null : (
              <ul className="simple-list">
                {rows.map((row) => (
                  <li key={row.id}>
                    <div className="list-icon"><Icon name="folder" size={17} /></div>
                    <div className="list-main">
                      <div className="list-title">{row.name || row.id}</div>
                      <div className="list-sub">
                        {row.path && <span className="mono truncate">{row.path}</span>}
                        <span>{row.sessionCount ?? 0} 个会话</span>
                        <span>{timeAgo(row.updatedAt)}</span>
                      </div>
                    </div>
                  </li>
                ))}
              </ul>
            );
          }}
        />
      )}

      <TerminalDialog
        open={terminalOpen}
        title={`${data.name} · 终端`}
        subtitle={`${data.id} · ${data.version}`}
        onClose={() => setTerminalOpen(false)}
        openTerminal={() => instancesApi.terminal(data.id)}
      />

      <SettingsModal
        open={settingsOpen}
        instance={data}
        accounts={accounts.data ?? []}
        onClose={() => setSettingsOpen(false)}
        onSaved={async () => {
          setSettingsOpen(false);
          await instance.refresh();
        }}
      />

      <Modal
        open={deleteOpen}
        title="删除实例"
        subtitle="实例目录与 home 会一起删除，无法恢复。"
        onClose={() => setDeleteOpen(false)}
        footer={
          <>
            <Button variant="ghost" onClick={() => setDeleteOpen(false)}>取消</Button>
            <Button
              variant="danger"
              onClick={async () => {
                try {
                  await instancesApi.remove(data.id);
                  toast.push("实例已删除", "success");
                  navigate("/instances");
                } catch (error) {
                  toast.push(errorMessage(error), "error");
                }
              }}
            >
              删除
            </Button>
          </>
        }
      >
        <p>确定删除 <strong>{data.name}</strong> 吗？</p>
      </Modal>
    </>
  );
}

function LogsTab({ instance }: { instance: DshInstance }) {
  const { on } = useEvents();
  const [lines, setLines] = useState<string[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const boxRef = useRef<HTMLPreElement | null>(null);

  useEffect(() => {
    let cancelled = false;
    setLoading(true);
    instancesApi
      .logs(instance.id, 500)
      .then((answer) => {
        if (cancelled) return;
        const value = Array.isArray(answer.lines) ? answer.lines : typeof answer.log === "string" ? answer.log.split("\n") : [];
        setLines(value);
      })
      .catch((e) => !cancelled && setError(errorMessage(e)))
      .finally(() => !cancelled && setLoading(false));
    return () => {
      cancelled = true;
    };
  }, [instance.id]);

  useEffect(
    () =>
      on((event) => {
        if (event.type !== "log" || event.instance !== instance.id) return;
        const line = typeof event.line === "string" ? event.line : "";
        setLines((current) => [...current.slice(-1999), line]);
      }),
    [on, instance.id],
  );

  useEffect(() => {
    const box = boxRef.current;
    if (box) box.scrollTop = box.scrollHeight;
  }, [lines]);

  return (
    <Card
      title="实时日志"
      subtitle="WS 事件流；打开页面后只显示新行，初始为最近 500 行"
      actions={<Badge tone={instance.state === "RUNNING" ? "success" : "muted"} dot>{instance.state === "RUNNING" ? "跟随中" : "未运行"}</Badge>}
      bodyClassName="flush"
    >
      {loading ? <Spinner label="读取日志…" /> : error ? <EmptyState icon="error" title="读取失败" description={error} /> : (
        <pre className="log-view tall" ref={boxRef}>{lines.join("\n") || "暂无日志"}</pre>
      )}
    </Card>
  );
}

interface SessionRow { id: string; title?: string; workspaceSlug?: string; updatedAt?: string; sizeBytes?: number; locked?: boolean }
interface SkillRow { id: string; name?: string; description?: string; enabled?: boolean; bundle?: boolean; sizeBytes?: number }
interface TuiPluginRow { packageName: string; profile: string; kind: string; installed: boolean; filesPresent?: boolean; bundled?: boolean; fitsHost?: boolean; requiresDsh?: string; installedVersion?: string; outdated?: boolean; active?: boolean }
interface WorkspaceRow { id: string; name?: string; path?: string; updatedAt?: string; sessionCount?: number }

function ListCard({
  state,
  icon,
  emptyTitle,
  emptyDescription,
  render,
}: {
  state: AsyncState<Record<string, unknown>>;
  icon: string;
  emptyTitle: string;
  emptyDescription: string;
  render: (raw: Record<string, unknown>) => React.ReactNode;
}) {
  return (
    <Card bodyClassName="flush">
      {state.loading && !state.data ? (
        <Spinner label="读取中…" />
      ) : state.error ? (
        <EmptyState icon="error" title="读取失败" description={state.error} action={<Button onClick={() => void state.refresh()}>重试</Button>} />
      ) : (
        render(state.data ?? {}) ?? (
          <EmptyState icon={icon} title={emptyTitle} description={emptyDescription} />
        )
      )}
    </Card>
  );
}

function SettingsModal({
  open,
  instance,
  accounts,
  onClose,
  onSaved,
}: {
  open: boolean;
  instance: DshInstance;
  accounts: Account[];
  onClose: () => void;
  onSaved: () => Promise<void>;
}) {
  const toast = useToast();
  const [name, setName] = useState(instance.name);
  const [homeMode, setHomeMode] = useState(instance.homeMode);
  const [portMode, setPortMode] = useState(instance.portMode);
  const [account, setAccount] = useState(instance.account ?? "");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!open) return;
    setName(instance.name);
    setHomeMode(instance.homeMode);
    setPortMode(instance.portMode);
    setAccount(instance.account ?? "");
    setError(null);
  }, [open, instance]);

  const save = async () => {
    setBusy(true);
    setError(null);
    try {
      await instancesApi.update(instance.id, {
        name: name.trim(),
        homeMode,
        portMode,
        account: account || null,
      });
      toast.push("实例设置已保存", "success");
      await onSaved();
    } catch (e) {
      setError(errorMessage(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <Modal
      open={open}
      title="实例设置"
      subtitle="改名、home 模式、端口与供应商账户"
      onClose={onClose}
      footer={
        <>
          <Button variant="ghost" onClick={onClose}>取消</Button>
          <Button variant="primary" loading={busy} onClick={() => void save()}>保存</Button>
        </>
      }
    >
      <div className="form-grid">
        <Field label="名称"><input className="input" value={name} onChange={(event) => setName(event.target.value)} /></Field>
        <Field label="Home 模式">
          <select className="input" value={homeMode} onChange={(event) => setHomeMode(event.target.value)}>
            <option value="isolated">独立（isolated）</option>
            <option value="version_shared">按版本共享（version_shared）</option>
            <option value="global">全局（global）</option>
            <option value="custom">自定义（custom）</option>
          </select>
        </Field>
        <Field label="端口模式">
          <select className="input" value={portMode} onChange={(event) => setPortMode(event.target.value)}>
            <option value="auto">自动（auto）</option>
            <option value="global">跟随全局（global）</option>
            <option value="fixed">固定（fixed）</option>
          </select>
        </Field>
        <Field label="供应商账户">
          <select className="input" value={account} onChange={(event) => setAccount(event.target.value)}>
            <option value="">不指定</option>
            {accounts.map((item) => <option key={item.name} value={item.name}>{item.name}</option>)}
          </select>
        </Field>
      </div>
      {error && <div className="field-error">{error}</div>}
    </Modal>
  );
}
