import { useEffect, useState } from "react";
import { createPortal } from "react-dom";
import { Link, useNavigate } from "react-router-dom";
import { brandsApi, instancesApi, systemApi, tasksApi } from "../api";
import type { BrandCapability, DshInstance, SystemSnapshot, TaskInfo } from "../api/types";
import { useAsync } from "../lib/hooks";
import { useCurrentInstance } from "../state/current";
import { useEvents } from "../state/events";
import { useSession } from "../state/session";
import { useToast } from "../state/toast";
import { errorMessage } from "../lib/http";
import { httpUrl } from "../lib/base";
import { formatBytes, formatPercent, formatUptime, timeAgo } from "../lib/format";
import {
  Badge, Button, Card, EmptyState, PageHeader, Progress, Spinner, StateBadge,
} from "../components/ui";
import { Icon } from "../components/Icon";
import { TerminalDialog } from "../components/TerminalDialog";

function Stat({ icon, label, value, sub, percent }: {
  icon: string;
  label: string;
  value: string;
  sub?: string;
  percent?: number;
}) {
  return (
    <div className="stat-card">
      <div className="stat-icon"><Icon name={icon} size={20} /></div>
      <div className="stat-copy">
        <span className="stat-label">{label}</span>
        <strong className="stat-value">{value}</strong>
        {sub && <span className="stat-sub">{sub}</span>}
      </div>
      {percent != null && (
        <div className="stat-ring" style={{ "--pct": `${Math.round(Math.max(0, Math.min(1, percent)) * 360)}deg` } as React.CSSProperties} />
      )}
    </div>
  );
}

export function OverviewPage() {
  const { healthVersion } = useSession();
  const toast = useToast();
  const { tasks, connected, on } = useEvents();
  const current = useCurrentInstance();
  const navigate = useNavigate();
  const [terminalOpen, setTerminalOpen] = useState(false);
  const [menuOpen, setMenuOpen] = useState(false);
  const [busy, setBusy] = useState<string | null>(null);

  const stats = useAsync(() => systemApi.stats(), []);
  const taskList = useAsync(() => tasksApi.list(), []);
  const brands = useAsync(() => brandsApi.capabilities(), []);
  const info = useAsync(() => systemApi.info(), []);

  useEffect(
    () =>
      on((event) => {
        const type = String(event.type ?? "");
        if (type === "instance-state" || type.startsWith("instance-")) {
          void current.refresh();
          void stats.refresh();
        }
      }),
    [on, current.refresh, stats.refresh],
  );

  const snapshot = stats.data?.snapshot ?? null;
  const taskRows = mergeTasks(taskList.data, tasks);
  const currentTask = current.current ? tasks.get(current.current.id) : undefined;
  const instance = current.current;

  const act = async (target: DshInstance, action: "launch" | "stop" | "open") => {
    setBusy(`${target.id}:${action}`);
    try {
      if (action === "launch") await instancesApi.launch(target.id);
      else if (action === "stop") await instancesApi.stop(target.id);
      else {
        window.open(target.url ?? httpUrl(`i/${encodeURIComponent(target.id)}/`), "_blank", "noopener");
        return;
      }
      await current.refresh();
    } catch (error) {
      toast.push(errorMessage(error), "error");
    } finally {
      setBusy(null);
    }
  };

  const launchLabel = !instance
    ? "安装新实例"
    : instance.state === "RUNNING"
      ? "打开 dsh"
      : instance.state === "STARTING" || instance.state === "INSTALLING"
        ? "启动中…"
        : "启动实例";

  const launch = () => {
    if (!instance) {
      navigate("/instances?create=1");
      return;
    }
    if (instance.state === "RUNNING") current.open();
    else if (instance.state !== "STARTING" && instance.state !== "INSTALLING") void current.launch();
  };

  return (
    <>
      {createPortal(
        <div
          className="home-wallpaper"
          aria-hidden="true"
          style={{ backgroundImage: `url("${httpUrl("assets-img/wallpapers/2021-08-26.jpg")}")` }}
        />,
        document.body,
      )}

      <PageHeader
        eyebrow={<>Hello DeepSeek! Launcher · 面板 v{healthVersion ?? "…"} · {connected ? "实时" : "轮询"}</>}
        title="主页"
        description={info.data
          ? `监听 ${info.data.bindHost ?? "?"}:${info.data.port ?? "?"} · ${info.data.https ? "HTTPS" : "HTTP"} · 面板已运行 ${formatUptime(snapshot?.panel.uptimeSec)}`
          : "当前实例、运行状态与常用入口。"}
        actions={
          <>
            <Button variant="ghost" icon="refresh" onClick={() => { void current.refresh(); void stats.refresh(); }}>
              刷新
            </Button>
            <Link className="btn btn-primary btn-md" to="/instances?create=1">
              <Icon name="plus" size={18} /><span>安装新实例</span>
            </Link>
          </>
        }
      />

      <section className={`home-stage ${instance ? "" : "is-empty"}`}>
        <div className="home-stage-main">
          <span className="home-stage-kicker">
            <span className={`pulse ${connected ? "on" : ""}`} />
            {instance ? "当前实例" : "还没有实例"}
          </span>
          <div className="home-stage-title">
            <h2>{instance ? instance.name : "从第一个 dsh 实例开始"}</h2>
            {instance && <StateBadge state={instance.state} />}
          </div>
          <p>
            {instance
              ? `${instance.version} · 端口 ${instance.port ?? "待分配"} · ${instance.account ?? "未指定账户"}`
              : "实例有独立的 home 与端口；建好后可以一键启动、打开网页或进入原地终端。"}
          </p>
          <div className="home-stage-actions">
            {instance ? (
              <>
                {instance.state === "RUNNING" ? (
                  <>
                    <Button variant="primary" icon="external" onClick={current.open}>打开 dsh</Button>
                    <Button variant="ghost" icon="stop" loading={busy === `${instance.id}:stop`} onClick={() => void act(instance, "stop")}>
                      停止
                    </Button>
                  </>
                ) : (
                  <Button
                    variant="primary"
                    icon="play"
                    loading={busy === `${instance.id}:launch` || instance.state === "STARTING" || instance.state === "INSTALLING"}
                    onClick={() => void act(instance, "launch")}
                  >
                    {instance.state === "STARTING" || instance.state === "INSTALLING" ? "启动中…" : "启动实例"}
                  </Button>
                )}
                <Button variant="tonal" icon="terminal" onClick={() => setTerminalOpen(true)}>终端</Button>
                <Link className="btn btn-ghost btn-md" to={`/instances/${encodeURIComponent(instance.id)}`}>
                  <Icon name="settings" size={18} /><span>实例管理</span>
                </Link>
              </>
            ) : (
              <Link className="btn btn-primary btn-md" to="/instances?create=1">
                <Icon name="plus" size={18} /><span>安装新实例</span>
              </Link>
            )}
          </div>
        </div>
        {instance && (
          <div className="home-stage-meta">
            <div><span>版本</span><strong className="mono">{instance.version}</strong></div>
            <div><span>端口</span><strong className="mono">{instance.port ?? "—"}</strong></div>
            <div><span>运行时长</span><strong>{instance.uptimeSec != null ? formatUptime(instance.uptimeSec) : "—"}</strong></div>
            <div><span>状态</span><strong>{stateLabel(instance.state)}</strong></div>
            {currentTask && (
              <div className="home-stage-task">
                <span>{currentTask.message ?? currentTask.stage ?? "任务进行中"}</span>
                <Progress value={currentTask.fraction} indeterminate={currentTask.fraction < 0} />
              </div>
            )}
          </div>
        )}
      </section>

      <section className="stats-grid">
        <Stat
          icon="cpu"
          label="CPU"
          value={snapshot ? formatPercent(snapshot.cpu.load) : "—"}
          sub={snapshot ? `${snapshot.cpu.count} 核` : undefined}
          percent={snapshot ? snapshot.cpu.load : undefined}
        />
        <Stat
          icon="database"
          label="内存"
          value={snapshot ? formatBytes(snapshot.memory.usedBytes) : "—"}
          sub={snapshot ? `共 ${formatBytes(snapshot.memory.totalBytes)}` : undefined}
          percent={snapshot ? snapshot.memory.usedBytes / Math.max(1, snapshot.memory.totalBytes) : undefined}
        />
        <Stat
          icon="folder"
          label="数据盘"
          value={snapshot?.mounts[0] ? formatBytes(snapshot.mounts[0].usedBytes) : "—"}
          sub={snapshot?.mounts[0] ? `${snapshot.mounts[0].path} · 共 ${formatBytes(snapshot.mounts[0].totalBytes)}` : undefined}
          percent={snapshot?.mounts[0] ? snapshot.mounts[0].usedBytes / Math.max(1, snapshot.mounts[0].totalBytes) : undefined}
        />
        <Stat
          icon="server"
          label="实例"
          value={`${current.runningCount} / ${current.instances.length}`}
          sub={current.instances.length > 0 ? "运行中 / 总数" : "还没有实例"}
          percent={current.instances.length > 0 ? current.runningCount / current.instances.length : 0}
        />
      </section>

      <div className="grid-2">
        <Card
          title="实例列表"
          subtitle="启动、停止与快速进入"
          actions={<Link className="link" to="/instances">全部 <Icon name="chevronRight" size={14} /></Link>}
          bodyClassName="flush"
        >
          {current.loading && current.instances.length === 0 ? (
            <Spinner label="读取实例…" />
          ) : current.instances.length === 0 ? (
            <EmptyState
              icon="server"
              title="还没有实例"
              description="创建一个实例，面板会负责安装、端口与启动。"
              action={<Link className="btn btn-primary btn-md" to="/instances?create=1"><Icon name="plus" size={18} /><span>安装新实例</span></Link>}
            />
          ) : (
            <ul className="instance-list">
              {current.instances.map((item) => (
                <li key={item.id} className={`instance-row ${item.id === instance?.id ? "current" : ""}`}>
                  <div className={`instance-icon state-${item.state.toLowerCase()}`}>
                    <Icon name="server" size={18} />
                  </div>
                  <div className="instance-main">
                    <div className="instance-name">
                      <Link to={`/instances/${encodeURIComponent(item.id)}`}>{item.name}</Link>
                      <StateBadge state={item.state} />
                      {item.id === instance?.id && <Badge tone="accent">当前</Badge>}
                    </div>
                    <div className="instance-meta">
                      <span className="mono">{item.id}</span>
                      <span>{item.version}</span>
                      <span>{item.port ? `:${item.port}` : "端口待分配"}</span>
                    </div>
                  </div>
                  <div className="instance-actions">
                    {item.state === "RUNNING" ? (
                      <>
                        <Button variant="primary" size="sm" icon="external" onClick={() => void act(item, "open")}>打开</Button>
                        <Button variant="ghost" size="sm" icon="stop" loading={busy === `${item.id}:stop`} onClick={() => void act(item, "stop")}>停止</Button>
                      </>
                    ) : (
                      <Button variant="tonal" size="sm" icon="play" loading={busy === `${item.id}:launch`} onClick={() => void act(item, "launch")}>启动</Button>
                    )}
                    <Button variant="ghost" size="sm" icon="terminal" onClick={() => { current.select(item.id); setTerminalOpen(true); }}>终端</Button>
                  </div>
                </li>
              ))}
            </ul>
          )}
        </Card>

        <div className="stack">
          <Card title="最近任务" subtitle="安装、下载与构建" actions={<Link className="link" to="/tasks">全部 <Icon name="chevronRight" size={14} /></Link>} bodyClassName="flush">
            {taskRows.length === 0 ? (
              <EmptyState icon="clock" title="没有进行中的任务" description="安装版本或启动实例时，进度会出现在这里。" />
            ) : (
              <ul className="task-list">
                {taskRows.slice(0, 5).map((task) => (
                  <li key={task.id}>
                    <div className="task-line">
                      <span className="task-kind">{task.kind}</span>
                      <Badge tone={task.state === "failed" ? "danger" : task.state === "succeeded" ? "success" : "accent"}>{task.state}</Badge>
                    </div>
                    <div className="task-message">{task.message || task.instance || task.id}</div>
                    {(task.fraction >= 0 || task.state === "running") && <Progress value={task.fraction} indeterminate={task.state === "running" && task.fraction < 0} />}
                  </li>
                ))}
              </ul>
            )}
          </Card>

          <Card title="品牌能力" subtitle="本机可安装的第三方 agent" actions={<Link className="link" to="/brands">管理 <Icon name="chevronRight" size={14} /></Link>} bodyClassName="flush">
            {brands.loading ? (
              <Spinner />
            ) : (
              <div className="brand-chips">
                {(brands.data?.brands ?? []).map((brand: BrandCapability) => (
                  <Link key={brand.id} to={`/brands/${encodeURIComponent(brand.id)}`} className={`brand-chip ${brand.installable ? "" : "disabled"}`}>
                    <span className="brand-chip-name">{brand.id}</span>
                    <span className="brand-chip-meta">
                      {brand.web && "网页"}{brand.web && brand.terminal && " · "}{brand.terminal && "终端"}
                      {!brand.installable && " · 不可用"}
                    </span>
                  </Link>
                ))}
              </div>
            )}
          </Card>
        </div>
      </div>

      {createPortal(
      <div className="launch-pane">
        <button type="button" className="launch-main" onClick={launch} disabled={current.busy != null}>
          <span className="launch-icon">
            <Icon name={!instance ? "plus" : instance.state === "RUNNING" ? "external" : "play"} size={20} />
          </span>
          <span className="launch-copy">
            <strong>{launchLabel}</strong>
            <small>{instance ? `${instance.name} · v${instance.version}` : "选一个版本创建实例"}</small>
          </span>
          {currentTask && currentTask.fraction >= 0 && (
            <span className="launch-progress"><Progress value={currentTask.fraction} /></span>
          )}
        </button>
        <button
          type="button"
          className="launch-arrow"
          aria-label="选择实例"
          aria-expanded={menuOpen}
          onClick={() => setMenuOpen((open) => !open)}
        >
          <Icon name={menuOpen ? "chevronDown" : "chevronRight"} size={17} />
        </button>
        {menuOpen && (
          <div className="launch-pop">
            <div className="launch-pop-title">选择当前实例</div>
            {current.instances.length === 0 && <p className="muted small">还没有实例。</p>}
            {current.instances.map((item) => (
              <button
                key={item.id}
                type="button"
                className={`launch-pop-item ${item.id === instance?.id ? "active" : ""}`}
                onClick={() => { current.select(item.id); setMenuOpen(false); }}
              >
                <span className={`state-dot state-${item.state.toLowerCase()}`} />
                <span className="launch-pop-name">{item.name}</span>
                <span className="muted mono">v{item.version}</span>
              </button>
            ))}
            <Link to="/instances?create=1" className="launch-pop-add" onClick={() => setMenuOpen(false)}>
              <Icon name="plus" size={15} /> 安装新实例
            </Link>
          </div>
        )}
      </div>,
      document.body,
      )}

      <TerminalDialog
        open={terminalOpen && instance != null}
        title={instance ? `${instance.name} · 终端` : "终端"}
        subtitle={instance ? `${instance.id} · ${instance.version}` : undefined}
        onClose={() => setTerminalOpen(false)}
        openTerminal={() => instancesApi.terminal(instance!.id)}
      />
    </>
  );
}

function stateLabel(state: string): string {
  const labels: Record<string, string> = {
    RUNNING: "运行中",
    STARTING: "启动中",
    STOPPING: "停止中",
    INSTALLING: "安装中",
    STOPPED: "已停止",
    NOT_INSTALLED: "未安装",
    FAILED: "失败",
  };
  return labels[state.toUpperCase()] ?? state;
}

function mergeTasks(raw: { tasks: TaskInfo[] } | TaskInfo[] | null, live: Map<string, TaskInfo>): TaskInfo[] {
  const list = Array.isArray(raw) ? raw : raw?.tasks ?? [];
  const merged = new Map(list.map((task) => [task.id, task]));
  live.forEach((task, id) => {
    const known = merged.get(id);
    merged.set(id, { ...known, ...task, kind: known?.kind ?? task.kind });
  });
  return [...merged.values()].sort((a, b) => (b.id > a.id ? 1 : -1));
}
