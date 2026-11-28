// Overview: live system metrics, the panel's coordinates, instance and task
// summaries with quick jumps.

import React, { useEffect, useState } from "react";
import { Link } from "react-router-dom";
import { instancesApi, systemApi, tasksApi } from "../api";
import { authApi } from "../api";
import type { DshInstance, HealthInfo, SystemInfo, SystemSnapshot, TaskInfo } from "../api/types";
import { StateBadge, Spinner, ErrorNote } from "../components/ui";
import { formatBytes, formatPercent, formatUptime } from "../lib/format";
import { useBusEvents } from "../state/gateway";

export function HomePage() {
  const [health, setHealth] = useState<HealthInfo | null>(null);
  const [info, setInfo] = useState<SystemInfo | null>(null);
  const [snapshot, setSnapshot] = useState<SystemSnapshot | null>(null);
  const [statsError, setStatsError] = useState<unknown>(null);
  const [instances, setInstances] = useState<DshInstance[] | null>(null);
  const [tasks, setTasks] = useState<TaskInfo[] | null>(null);
  const [, bump] = useState(0);

  useEffect(() => {
    authApi.health().then(setHealth).catch(() => undefined);
    systemApi.info().then(setInfo).catch(() => undefined);
    instancesApi.list()
      .then((answer) => setInstances(answer.instances))
      .catch(() => setInstances(null));
    tasksApi.list()
      .then((answer) => setTasks(Array.isArray(answer) ? answer : answer.tasks ?? []))
      .catch(() => setTasks(null));
    const timer = window.setInterval(() => {
      systemApi.stats()
        .then((answer) => {
          setSnapshot(answer.snapshot);
          setStatsError(null);
        })
        .catch(setStatsError);
    }, 3000);
    return () => window.clearInterval(timer);
  }, []);

  // Live instance/task updates straight off the bus.
  useBusEvents((event) => {
    if (event.type === "instance-state" || event.type === "instance-created"
      || event.type === "instance-updated" || event.type === "instance-deleted") {
      instancesApi.list()
        .then((answer) => setInstances(answer.instances))
        .catch(() => undefined);
    }
    if (event.type === "task") {
      bump((n) => n + 1);
    }
  });

  const running = instances?.filter((instance) => instance.state === "RUNNING").length ?? 0;
  const activeTasks = tasks?.filter((task) =>
    task.state === "running" || task.state === "waiting_approval").length ?? 0;

  return (
    <div className="page">
      <div className="page-head">
        <h1>总览</h1>
        {health && <span className="badge badge-ok">v{health.version} · Java {health.java}</span>}
        {health && <span className="hint">面板已运行 {formatUptime(health.uptimeSec)}</span>}
      </div>

      {statsError != null && <ErrorNote error={statsError} />}

      <div className="stat-grid">
        <div className="stat">
          <div className="stat-value">
            {snapshot ? formatPercent(snapshot.cpu.load) : <Spinner />}
          </div>
          <div className="stat-label">
            CPU 负载{snapshot ? ` · ${snapshot.cpu.count} 核` : ""}
          </div>
        </div>
        <div className="stat">
          <div className="stat-value">
            {snapshot ? formatBytes(snapshot.memory.usedBytes) : <Spinner />}
          </div>
          <div className="stat-label">
            内存占用{snapshot ? ` / ${formatBytes(snapshot.memory.totalBytes)}` : ""}
          </div>
        </div>
        <div className="stat">
          <div className="stat-value">{snapshot ? formatBytes(snapshot.panel.rssBytes) : <Spinner />}</div>
          <div className="stat-label">面板进程 RSS · {snapshot?.panel.threads ?? "—"} 线程</div>
        </div>
        <div className="stat">
          <div className="stat-value">{running} / {instances?.length ?? "—"}</div>
          <div className="stat-label">运行中的 dsh 实例</div>
        </div>
        <div className="stat">
          <div className="stat-value">{activeTasks}</div>
          <div className="stat-label">进行中的任务</div>
        </div>
      </div>

      {snapshot && snapshot.gpus.length > 0 && (
        <div className="card" style={{ marginTop: 14 }}>
          <h2>GPU</h2>
          <div className="stat-grid">
            {snapshot.gpus.map((gpu) => (
              <div className="stat" key={`${gpu.index}-${gpu.name}`}>
                <div className="stat-value">{formatPercent(gpu.utilization)}</div>
                <div className="stat-label">
                  {gpu.name || `GPU ${gpu.index}`} · {formatBytes(gpu.memoryUsedBytes)}/
                  {formatBytes(gpu.memoryTotalBytes)}
                  {gpu.temperatureC > 0 ? ` · ${gpu.temperatureC.toFixed(0)}°C` : ""}
                </div>
              </div>
            ))}
          </div>
        </div>
      )}

      <div className="cards" style={{ marginTop: 14 }}>
        <div className="card">
          <h2>dsh 实例</h2>
          {!instances ? (
            <Spinner label="加载中…" />
          ) : instances.length === 0 ? (
            <p className="hint">还没有实例。<Link to="/instances">创建一个</Link>。</p>
          ) : (
            <table className="table">
              <tbody>
                {instances.slice(0, 6).map((instance) => (
                  <tr key={instance.id}>
                    <td><Link to={`/instances/${encodeURIComponent(instance.id)}`}>{instance.name}</Link></td>
                    <td>{instance.version}</td>
                    <td><StateBadge state={String(instance.state)} /></td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
          {instances && instances.length > 6 && (
            <p className="hint"><Link to="/instances">全部 {instances.length} 个实例…</Link></p>
          )}
        </div>

        <div className="card">
          <h2>面板坐标</h2>
          {!info ? (
            <Spinner label="加载中…" />
          ) : (
            <dl className="kv">
              <dt>监听</dt>
              <dd>{String(info.bindHost ?? "?")}:{String(info.port ?? "?")}</dd>
              <dt>HTTPS</dt>
              <dd>{info.https ? "已启用" : "未启用（明文）"}</dd>
              <dt>挂载路径</dt>
              <dd>{info.basePath ? String(info.basePath) : "/（根路径）"}</dd>
              <dt>数据目录</dt>
              <dd>{String(info.dataDir ?? "—")}</dd>
              <dt>对外地址</dt>
              <dd>{String(info.publicBaseUrl ?? "—")}</dd>
              <dt>操作系统</dt>
              <dd>{snapshot ? `${snapshot.host.os} · ${snapshot.host.environment}` : "—"}</dd>
            </dl>
          )}
          <div className="card-actions">
            <Link className="btn btn-sm" to="/doctor">运行体检</Link>
            <Link className="btn btn-sm" to="/settings">设置</Link>
          </div>
        </div>
      </div>
    </div>
  );
}
