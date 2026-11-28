import { useState } from "react";
import { systemApi } from "../api";
import type { SystemSnapshot } from "../api/types";
import { useAsync, useInterval } from "../lib/hooks";
import { formatBytes, formatPercent, formatRate, formatUptime, timeAgo } from "../lib/format";
import { Badge, Card, EmptyState, PageHeader, Progress, Spinner } from "../components/ui";
import { Icon } from "../components/Icon";

export function SystemPage() {
  const [pause, setPause] = useState(false);
  const stats = useAsync(() => systemApi.stats(60), []);
  useInterval(() => !pause && void stats.refresh(), pause ? null : 3000);

  const snapshot = stats.data?.snapshot ?? null;
  const history = stats.data?.history ?? [];

  return (
    <>
      <PageHeader
        title="系统监控"
        description={snapshot ? `${snapshot.host.os} · ${snapshot.host.environment} · 采样 ${snapshot.intervalMs} ms` : "CPU、内存、磁盘、网络与 GPU 的即时快照。"}
        actions={
          <button type="button" className={`toggle-chip ${pause ? "on" : ""}`} onClick={() => setPause((value) => !value)}>
            <Icon name={pause ? "play" : "clock"} size={15} />
            {pause ? "继续采样" : "暂停"}
          </button>
        }
      />

      {stats.loading && !snapshot ? (
        <Spinner label="正在采样…" />
      ) : stats.error ? (
        <EmptyState icon="error" title="采样失败" description={stats.error} />
      ) : !snapshot ? (
        <EmptyState icon="activity" title="还没有采样" description="面板刚启动时指标需要一轮采样才有值。" />
      ) : (
        <>
          <section className="stats-grid">
            <Metric icon="cpu" label="CPU" value={formatPercent(snapshot.cpu.load)} sub={`${snapshot.cpu.count} 逻辑核心${snapshot.cpu.quotaCores > 0 ? ` · 配额 ${snapshot.cpu.quotaCores.toFixed(1)} 核` : ""}`} percent={snapshot.cpu.load} />
            <Metric icon="database" label="内存" value={formatBytes(snapshot.memory.usedBytes)} sub={`共 ${formatBytes(snapshot.memory.totalBytes)} · 可用 ${formatBytes(snapshot.memory.availableBytes)}`} percent={snapshot.memory.usedBytes / Math.max(1, snapshot.memory.totalBytes)} />
            <Metric icon="folder" label="数据盘" value={snapshot.mounts[0] ? formatBytes(snapshot.mounts[0].usedBytes) : "—"} sub={snapshot.mounts[0] ? `共 ${formatBytes(snapshot.mounts[0].totalBytes)}` : "—"} percent={snapshot.mounts[0] ? snapshot.mounts[0].usedBytes / Math.max(1, snapshot.mounts[0].totalBytes) : 0} />
            <Metric icon="gpu" label="GPU" value={snapshot.gpus[0] ? formatPercent(snapshot.gpus[0].utilization) : "无"} sub={snapshot.gpus[0]?.name ?? "没有可读的 GPU"} percent={snapshot.gpus[0] ? snapshot.gpus[0].utilization : 0} />
          </section>

          <div className="grid-2">
            <Card title="CPU" subtitle={`负载 ${snapshot.cpu.loadAverage.map((v) => v.toFixed(2)).join(" / ") || "不可用"}`}>
              {snapshot.capabilities.perCore && snapshot.cpu.cores.length > 0 ? (
                <div className="core-grid">
                  {snapshot.cpu.cores.map((core, index) => (
                    <div key={index} className="core">
                      <span className="core-label">core {index}</span>
                      <div className="core-bar"><span style={{ width: `${Math.max(2, core * 100)}%` }} /></div>
                      <span className="core-value">{Math.round(core * 100)}%</span>
                    </div>
                  ))}
                </div>
              ) : (
                <p className="muted">这个宿主不提供分核心数据。</p>
              )}
              <div className="sparkline">
                {history.slice(-40).map((item, index) => (
                  <span key={index} title={`${formatPercent(item.cpu.load)} · ${timeAgo(item.at)}`} style={{ height: `${Math.max(4, item.cpu.load * 100)}%` }} />
                ))}
              </div>
            </Card>

            <Card title="内存与面板进程">
              <div className="meter-row">
                <span>已用</span>
                <div className="meter"><span style={{ width: `${(snapshot.memory.usedBytes / Math.max(1, snapshot.memory.totalBytes)) * 100}%` }} /></div>
                <strong>{formatPercent(snapshot.memory.usedBytes / Math.max(1, snapshot.memory.totalBytes))}</strong>
              </div>
              <dl className="kv">
                <dt>总量</dt><dd>{formatBytes(snapshot.memory.totalBytes)}</dd>
                <dt>可用</dt><dd>{formatBytes(snapshot.memory.availableBytes)}</dd>
                <dt>面板 RSS</dt><dd>{formatBytes(snapshot.panel.rssBytes)}</dd>
                <dt>面板线程</dt><dd>{snapshot.panel.threads}</dd>
                <dt>面板运行</dt><dd>{formatUptime(snapshot.panel.uptimeSec)}</dd>
                <dt>面板 CPU</dt><dd>{formatPercent(snapshot.panel.cpuLoad)}</dd>
              </dl>
            </Card>
          </div>

          <div className="grid-2">
            <Card title="磁盘" subtitle="挂载点占用与设备吞吐" bodyClassName="flush">
              {snapshot.mounts.length === 0 && snapshot.disks.length === 0 ? (
                <EmptyState icon="database" title="没有磁盘数据" />
              ) : (
                <ul className="simple-list">
                  {snapshot.mounts.map((mount) => (
                    <li key={mount.path}>
                      <div className="list-icon"><Icon name="folder" size={16} /></div>
                      <div className="list-main">
                        <div className="list-title mono">{mount.path}</div>
                        <div className="meter"><span style={{ width: `${(mount.usedBytes / Math.max(1, mount.totalBytes)) * 100}%` }} /></div>
                        <div className="list-sub"><span>{formatBytes(mount.usedBytes)} / {formatBytes(mount.totalBytes)}</span></div>
                      </div>
                      <Badge tone="muted">{formatPercent(mount.usedBytes / Math.max(1, mount.totalBytes))}</Badge>
                    </li>
                  ))}
                  {snapshot.disks.map((disk) => (
                    <li key={disk.name}>
                      <div className="list-icon"><Icon name="database" size={16} /></div>
                      <div className="list-main">
                        <div className="list-title mono">{disk.name}</div>
                        <div className="list-sub"><span>读 {formatRate(disk.readBytesPerSec)}</span><span>写 {formatRate(disk.writeBytesPerSec)}</span></div>
                      </div>
                    </li>
                  ))}
                </ul>
              )}
            </Card>

            <Card title="网络" subtitle="按接口统计" bodyClassName="flush">
              {!snapshot.capabilities.network || snapshot.networks.length === 0 ? (
                <EmptyState icon="network" title="没有网络速率" description="这个宿主没有提供 per-interface 统计。" />
              ) : (
                <ul className="simple-list">
                  {snapshot.networks.map((network) => (
                    <li key={network.name}>
                      <div className="list-icon"><Icon name="network" size={16} /></div>
                      <div className="list-main">
                        <div className="list-title mono">{network.name}</div>
                        <div className="list-sub"><span>↓ {formatRate(network.rxBytesPerSec)}</span><span>↑ {formatRate(network.txBytesPerSec)}</span></div>
                      </div>
                    </li>
                  ))}
                </ul>
              )}
            </Card>
          </div>

          {snapshot.gpus.length > 0 && (
            <Card title="GPU" subtitle="利用率、显存与编解码器">
              <div className="gpu-grid">
                {snapshot.gpus.map((gpu) => (
                  <article key={gpu.index} className="gpu-card">
                    <div className="gpu-head">
                      <Icon name="gpu" size={18} />
                      <strong>{gpu.name}</strong>
                      <Badge tone="muted">{gpu.vendor} · {gpu.backend}</Badge>
                    </div>
                    <div className="meter-row"><span>负载</span><div className="meter"><span style={{ width: `${Math.max(0, gpu.utilization) * 100}%` }} /></div><strong>{formatPercent(gpu.utilization)}</strong></div>
                    <div className="meter-row"><span>显存</span><div className="meter"><span style={{ width: `${(Math.max(0, gpu.memoryUsedBytes) / Math.max(1, gpu.memoryTotalBytes)) * 100}%` }} /></div><strong>{formatBytes(gpu.memoryUsedBytes)} / {formatBytes(gpu.memoryTotalBytes)}</strong></div>
                    <div className="gpu-meta">
                      <span>编码 {formatPercent(gpu.encoderUtilization)}</span>
                      <span>解码 {formatPercent(gpu.decoderUtilization)}</span>
                      <span>{gpu.temperatureC > 0 ? `${gpu.temperatureC}°C` : "温度 —"}</span>
                      <span>{gpu.powerW > 0 ? `${gpu.powerW} W` : "功耗 —"}</span>
                    </div>
                  </article>
                ))}
              </div>
            </Card>
          )}

          <Card title="采样" subtitle={`快照时间 ${timeAgo(snapshot.at)} · ${history.length} 个历史点`}>
            <div className="capability-row">
              <Badge tone={snapshot.capabilities.perCore ? "success" : "muted"}>分核心</Badge>
              <Badge tone={snapshot.capabilities.diskIo ? "success" : "muted"}>磁盘 IO</Badge>
              <Badge tone={snapshot.capabilities.network ? "success" : "muted"}>网络</Badge>
              <Badge tone={snapshot.capabilities.gpu ? "success" : "muted"}>GPU</Badge>
            </div>
          </Card>
        </>
      )}
    </>
  );
}

function Metric({ icon, label, value, sub, percent }: { icon: string; label: string; value: string; sub?: string; percent?: number }) {
  return (
    <div className="stat-card">
      <div className="stat-icon"><Icon name={icon} size={20} /></div>
      <div className="stat-copy">
        <span className="stat-label">{label}</span>
        <strong className="stat-value">{value}</strong>
        {sub && <span className="stat-sub">{sub}</span>}
      </div>
      {percent != null && (
        <span className="stat-ring" style={{ "--pct": `${Math.round(Math.max(0, Math.min(1, percent)) * 360)}deg` } as React.CSSProperties}>
          <span />
        </span>
      )}
    </div>
  );
}
