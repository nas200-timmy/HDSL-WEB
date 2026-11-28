// Transcode (default-off third-party module): feature gate + terms, the
// queue snapshot with live `transcode:queue` events, and the managed ffmpeg
// runtime ledger. The full batch workbench is deliberately out of scope for
// this rewrite — this page wires the plane's read/action core faithfully.

import React, { useCallback, useEffect, useState } from "react";
import { Link } from "react-router-dom";
import { transcodeApi } from "../api";
import { ErrorNote, Progress, Spinner } from "../components/ui";
import { useToast } from "../state/toast";
import { useBusEvents } from "../state/gateway";

export function TranscodePage() {
  const toast = useToast();
  const [feature, setFeature] = useState<Record<string, unknown> | null>(null);
  const [queue, setQueue] = useState<Record<string, unknown> | null>(null);
  const [runtime, setRuntime] = useState<Record<string, unknown> | null>(null);
  const [error, setError] = useState<unknown>(null);

  const reload = useCallback(async () => {
    try {
      const answer = await transcodeApi.feature();
      setFeature(answer);
      if (answer && answer.enabled) {
        transcodeApi.queue().then(setQueue).catch(() => undefined);
        transcodeApi.runtime().then(setRuntime).catch(() => undefined);
      }
      setError(null);
    } catch (e) {
      setError(e);
    }
  }, []);

  useEffect(() => { void reload(); }, [reload]);

  useBusEvents((event) => {
    if (event.type === "transcode-queue" || event.type === "transcode-job") {
      transcodeApi.queue().then(setQueue).catch(() => undefined);
    }
  });

  if (error) {
    return (
      <div className="page">
        <h1>转码</h1>
        <ErrorNote error={error} onRetry={() => void reload()} />
      </div>
    );
  }
  if (!feature) {
    return <div className="page"><h1>转码</h1><Spinner label="检查转码模块…" /></div>;
  }

  const enabled = Boolean(feature.enabled);

  return (
    <div className="page">
      <div className="page-head">
        <h1>转码</h1>
        {enabled
          ? <span className="badge badge-ok">已开启</span>
          : <span className="badge badge-idle">默认关闭</span>}
      </div>

      {!enabled && (
        <div className="card">
          <h2>第三方功能</h2>
          <p className="hint">
            转码是同一容器里的第三方功能：开启需要开发者提权并阅读须知。
            开启后可以在面板里批量编码、硬件加速（QSV → VAAPI → CPU 逐档降级）与 GPU 监控。
          </p>
          <div className="card-actions">
            <button
              className="btn btn-primary"
              onClick={async () => {
                try {
                  await transcodeApi.enable({ acknowledged: true });
                  toast.success("转码已开启");
                  await reload();
                } catch (e) {
                  toast.error(e);
                }
              }}
            >
              开启转码
            </button>
          </div>
        </div>
      )}

      {enabled && (
        <>
          <div className="card" style={{ marginBottom: 14 }}>
            <h2>受控 ffmpeg 运行时</h2>
            {!runtime ? <Spinner /> : (
              <pre className="log-view" style={{ height: 220 }}>
                {JSON.stringify(runtime, null, 2)}
              </pre>
            )}
            <div className="card-actions">
              <Link className="btn btn-sm" to="/tasks">安装 / 切换任务</Link>
            </div>
          </div>

          <div className="card">
            <h2>队列</h2>
            {!queue ? <Spinner /> : (
              <>
                <QueueTable queue={queue} />
                <div className="card-actions">
                  <button className="btn btn-sm" onClick={async () => {
                    try { setQueue(await transcodeApi.startQueue()); } catch (e) { toast.error(e); }
                  }}>开始</button>
                  <button className="btn btn-sm" onClick={async () => {
                    try { setQueue(await transcodeApi.pauseQueue()); } catch (e) { toast.error(e); }
                  }}>暂停</button>
                  <button className="btn btn-sm btn-danger" onClick={async () => {
                    try { setQueue(await transcodeApi.stopQueue()); } catch (e) { toast.error(e); }
                  }}>全部停止</button>
                  <button className="btn btn-sm" onClick={async () => {
                    try { setQueue(await transcodeApi.clearQueue()); } catch (e) { toast.error(e); }
                  }}>清理已完成</button>
                </div>
              </>
            )}
          </div>
        </>
      )}
    </div>
  );
}

function QueueTable({ queue }: { queue: Record<string, unknown> }) {
  const jobs = (Array.isArray(queue.jobs) ? queue.jobs : []) as Record<string, unknown>[];
  if (jobs.length === 0) {
    return <p className="hint">队列是空的。批量工作台会在这里排入作业。</p>;
  }
  return (
    <div className="table-wrap">
      <table className="table">
        <thead><tr><th>作业</th><th>状态</th><th>进度</th></tr></thead>
        <tbody>
          {jobs.map((job, index) => (
            <tr key={String(job.id ?? index)}>
              <td><code>{String(job.name ?? job.input ?? job.id ?? index)}</code></td>
              <td>{String(job.state ?? "—")}</td>
              <td style={{ minWidth: 160 }}>
                <Progress fraction={Number(job.fraction ?? job.progress ?? 0)} />
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
