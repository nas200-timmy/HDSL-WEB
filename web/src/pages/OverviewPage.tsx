import { useEffect, useState } from "react";
import { Link } from "react-router-dom";
import { instancesApi, systemApi, tasksApi, brandsApi } from "../api";
import type { BrandCapability, DshInstance, SystemSnapshot, TaskInfo } from "../api/types";
import { useAsync } from "../lib/hooks";
import { useEvents } from "../state/events";
import { useSession } from "../state/session";
import { useToast } from "../state/toast";
import { errorMessage } from "../lib/http";
import { httpUrl } from "../lib/base";
import { formatBytes, formatPercent, formatUptime, timeAgo } from "../lib/format";
import { Badge, Button, Card, EmptyState, PageHeader, Progress, Spinner, StateBadge } from "../components/ui";
import { Icon } from "../components/Icon";
import { TerminalDialog } from "../components/TerminalDialog";

function Stat({
  icon,
  label,
  value,
  sub,
  percent,
}: {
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
      {percent != null && <div className="stat-ring" style={{ "--pct": `${Math.round(Math.max(0, Math.min(1, percent)) * 360)}deg` } as React.CSSProperties} />}
    </div>
  );
}

export function OverviewPage() {
  const { healthVersion } = useSession();
  const toast = useToast();
  const { tasks, connected, on } = useEvents();
  const [busy, setBusy] = useState<string | null>(null);
  const [terminalFor, setTerminalFor] = useState<DshInstance | null>(null);

  const instances = useAsync(() => instancesApi.list().then((r) => r.instances), []);
  const stats = useAsync(() => systemApi.stats(), []);
  const taskList = useAsync(() => tasksApi.list(), []);
  const brands = useAsync(() => brandsApi.capabilities(), []);
  const info = useAsync(() => systemApi.info(), []);

  // Live state changes: refresh the list a beat after the event.
  useEffect(
    () =>
      on((event) => {
        const type = String(event.type ?? "");
        if (type === "instance-state" || type.startsWith("instance-")) void instances.refresh();
      }),
    [on, instances.refresh],
  );

  const list = instances.data ?? [];
  const running = list.filter((item) => item.state === "RUNNING");
  const snapshot = stats.data?.snapshot ?? null;
  const taskRows = mergeTasks(taskList.data, tasks);

  const act = async (id: string, action: "launch" | "stop" | "open") => {
    setBusy(`${id}:${action}`);
    try {
      if (action === "launch") {
        await instancesApi.launch(id);
      } else if (action === "stop") {
        await instancesApi.stop(id);
      } else {
        const target = list.find((item) => item.id === id);
        window.open(target?.url ?? httpUrl(`i/${encodeURIComponent(id)}/`), "_blank", "noopener");
      }
      await instances.refresh();
    } catch (error) {
      toast.push(errorMessage(error), "error");
    } finally {
      setBusy(null);
    }
  };

  return (
    <>
      <PageHeader
        eyebrow={<>面板 v{healthVersion ?? "…"} · {connected ? "实时" : "轮询"}</>}
        title="控制台总览"
        description={info.data ? `监听 ${info.data.bindHost ?? "?"}:${info.data.port ?? "?"} · ${info.data.https ? "HTTPS" : "HTTP"} · 运行 ${formatUptime(snapshot?.panel.uptimeSec)}` : "面板、实例与运行环境的即时状态。"}
        actions={
          <>
            <Button variant="ghost" icon="refresh" onClick={() => { void instances.refresh(); void stats.refresh(); }}>刷新</Button>
            <Link className="btn btn-primary btn-md" to="/instances">
              <Icon name="plus" size={18} /><span>新建实例</span>
            </Link>
          </>
        }
      />

      <section className="hero">
        <div className="hero-copy">
          <span className="hero-kicker">
            <span className={`pulse ${connected ? "on" : ""}`} />
            {running.length > 0 ? `${running.length} 个实例正在运行` : "当前没有运行中的实例"}
          </span>
          <h2>{list.length > 0 ? "接着上次的进度继续。" : "从第一个 dsh 实例开始。"}</h2>
          <p>
            {list.length > 0
              ? "启动实例后，面板会把它的网页挂到同一个域名下；终端、日志与会话都在实例详情里。"
              : "实例有独立的 home 与端口；建好后可以一键启动、打开网页或进入原地终端。"}
          </p>
          <div className="hero-actions">
            {list.length > 0 ? (
              <Button
                variant="primary"
                icon="play"
                onClick={() => {
                  const target = running[0] ?? list[0];
                  if (target) void act(target.id, target.state === "RUNNING" ? "open" : "launch");
                }}
              >
                {running.length > 0 ? "打开运行中的实例" : "启动第一个实例"}
              </Button>
            ) : (
              <Link className="btn btn-primary btn-md" to="/instances">
                <Icon name="plus" size={18} /><span>创建实例</span>
              </Link>
            )}
            <Link className="btn btn-ghost btn-md" to="/brands">
              <Icon name="hexagon" size={18} /><span>管理品牌实例</span>
            </Link>
          </div>
        </div>
        <div className="hero-orbs" aria-hidden="true">
          <span className="orb orb-a" />
          <span className="orb orb-b" />
        </div>
      </section>

      <section className="stats-grid">
        <Stat
          icon="cpu"
          label="CPU"
          value={snapshot ? formatPercent(snapshot.cpu.load) : "—"}
          sub={snapshot ? `${snapshot.cpu.count} 核${snapshot.cpu.quotaCores > 0 ? ` · 配额 ${snapshot.cpu.quotaCores.toFixed(1)}` : ""}` : undefined}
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
          value={`${running.length} / ${list.length}`}
          sub={list.length > 0 ? "运行中 / 总数" : "还没有实例"}
          percent={list.length > 0 ? running.length / list.length : 0}
        />
      </section>

      <div className="grid-2">
        <Card
          title="dsh 实例"
          subtitle="启动、停止与快速进入"
          actions={<Link className="link" to="/instances">全部 <Icon name="chevronRight" size={14} /></Link>}
          bodyClassName="flush"
        >
          {instances.loading && !instances.data ? (
            <Spinner label="读取实例…" />
          ) : instances.error ? (
            <EmptyState icon="error" title="实例列表读取失败" description={instances.error} action={<Button onClick={() => void instances.refresh()}>重试</Button>} />
          ) : list.length === 0 ? (
            <EmptyState icon="server" title="还没有实例" description="创建一个实例，面板会负责安装、端口与启动。" action={<Link className="btn btn-primary btn-md" to="/instances"><Icon name="plus" size={18} /><span>新建实例</span></Link>} />
          ) : (
            <ul className="instance-list">
              {list.slice(0, 6).map((instance) => (
                <li key={instance.id} className="instance-row">
                  <div className={`instance-icon state-${instance.state.toLowerCase()}`}>
                    <Icon name="server" size={18} />
                  </div>
                  <div className="instance-main">
                    <div className="instance-name">
                      <Link to={`/instances/${encodeURIComponent(instance.id)}`}>{instance.name}</Link>
                      <StateBadge state={instance.state} />
                    </div>
                    <div className="instance-meta">
                      <span className="mono">{instance.id}</span>
                      <span>{instance.version}</span>
                      <span>{instance.port ? `:${instance.port}` : "端口待分配"}</span>
                    </div>
                  </div>
                  <div className="instance-actions">
                    {instance.state === "RUNNING" ? (
                      <>
                        <Button variant="primary" size="sm" icon="external" onClick={() => void act(instance.id, "open")}>打开</Button>
                        <Button variant="ghost" size="sm" icon="stop" loading={busy === `${instance.id}:stop`} onClick={() => void act(instance.id, "stop")}>停止</Button>
                      </>
                    ) : (
                      <Button variant="tonal" size="sm" icon="play" loading={busy === `${instance.id}:launch`} onClick={() => void act(instance.id, "launch")}>启动</Button>
                    )}
                    <Button variant="ghost" size="sm" icon="terminal" onClick={() => setTerminalFor(instance)}>终端</Button>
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

      <Card title="面板坐标" bodyClassName="coords">
        <Coord label="版本" value={healthVersion ?? "—"} />
        <Coord label="Java" value={String(info.data?.java ?? "—")} />
        <Coord label="数据目录" value={String(info.data?.dataDir ?? "—")} mono />
        <Coord label="公网地址" value={String(info.data?.publicBaseUrl || "未配置")} mono />
        <Coord label="面板进程" value={snapshot ? `${formatBytes(snapshot.panel.rssBytes)} · ${snapshot.panel.threads} 线程` : "—"} />
        <Coord label="最近更新" value={timeAgo(snapshot?.at)} />
      </Card>

      <TerminalDialog
        open={terminalFor != null}
        title={terminalFor ? `${terminalFor.name} · 终端` : "终端"}
        subtitle={terminalFor ? `${terminalFor.id} · ${terminalFor.version}` : undefined}
        onClose={() => setTerminalFor(null)}
        openTerminal={() => instancesApi.terminal(terminalFor!.id)}
      />
    </>
  );
}

function Coord({ label, value, mono }: { label: string; value: string; mono?: boolean }) {
  return (
    <div className="coord">
      <span>{label}</span>
      <strong className={mono ? "mono" : ""}>{value}</strong>
    </div>
  );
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
