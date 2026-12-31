// 应急工作台右侧「转码队列」面板：状态/轮询 hook + 纯展示组件，从主工作台拆出。
// 与面板转码队列共享同一后端接口（页签激活时每 2s 轮询，切走即停）。

import { useCallback, useEffect, useRef, useState } from "react";
import { withBase } from "../base";
import {
  transcodeFileName,
  transcodePresetLabel,
  transcodeProgressPercent,
  type TranscodeQueueJob,
  type TranscodeQueueSnapshot,
} from "./transcodeQueue";

export interface TranscodeQueueController {
  queue: TranscodeQueueSnapshot | null;
  disabled: boolean;
  busy: string | null;
  error: string | null;
  post: (key: string, path: string, body?: unknown) => Promise<void>;
  removeJob: (id: string) => Promise<void>;
  enableFeature: () => Promise<void>;
}

export function useTranscodeQueue(active: boolean): TranscodeQueueController {
  const [queue, setQueue] = useState<TranscodeQueueSnapshot | null>(null);
  const [disabled, setDisabled] = useState(false);
  const [busy, setBusy] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  // 2s 定时轮询与手动操作后的立即刷新可能交错返回，只接受最新一次请求结果。
  const loadSeqRef = useRef(0);

  const loadTranscodeQueue = useCallback(async () => {
    const seq = ++loadSeqRef.current;
    try {
      const res = await fetch(withBase("api/transcode/queue"), {
        credentials: "same-origin",
        cache: "no-store",
      });
      if (seq !== loadSeqRef.current) return;
      if (res.status === 404) {
        setDisabled(true);
        setQueue(null);
        return;
      }
      if (!res.ok) throw new Error("HTTP " + res.status);
      const data = (await res.json()) as TranscodeQueueSnapshot;
      if (seq !== loadSeqRef.current) return;
      setQueue(data);
      setDisabled(false);
      setError(null);
    } catch (e) {
      if (seq !== loadSeqRef.current) return;
      setError(e instanceof Error ? e.message : "读取转码队列失败");
    }
  }, []);

  useEffect(() => {
    if (!active) return;
    void loadTranscodeQueue();
    const timer = window.setInterval(() => void loadTranscodeQueue(), 2000);
    return () => window.clearInterval(timer);
  }, [active, loadTranscodeQueue]);

  const post = useCallback(async (key: string, path: string, body?: unknown) => {
    setBusy(key);
    setError(null);
    try {
      const res = await fetch(withBase("api/transcode" + path), {
        method: "POST",
        credentials: "same-origin",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(body ?? {}),
      });
      if (!res.ok) {
        const txt = await res.text();
        let msg: unknown = "HTTP " + res.status;
        try { const j = JSON.parse(txt); if (j.error) msg = j.message || j.error; } catch { /* keep */ }
        setError(typeof msg === "string" ? msg : txt.slice(0, 200));
      }
      await loadTranscodeQueue();
    } catch (e) {
      setError(e instanceof Error ? e.message : "操作失败");
    } finally {
      setBusy(null);
    }
  }, [loadTranscodeQueue]);

  const removeJob = useCallback(async (id: string) => {
    setBusy(id);
    setError(null);
    try {
      const res = await fetch(withBase("api/transcode/queue/action"), {
        method: "POST",
        credentials: "same-origin",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ action: "remove", ids: [id] }),
      });
      if (!res.ok) {
        setError("移除任务失败：HTTP " + res.status);
      }
      await loadTranscodeQueue();
    } catch (e) {
      setError(e instanceof Error ? e.message : "移除任务失败");
    } finally {
      setBusy(null);
    }
  }, [loadTranscodeQueue]);

  const enableFeature = useCallback(async () => {
    setBusy("enable");
    setError(null);
    try {
      const featureRes = await fetch(withBase("api/transcode/feature"), { credentials: "same-origin" });
      const feature = await featureRes.json() as { terms?: { version: number; text: string; hash?: string } };
      const termsRes = await fetch(withBase("api/transcode/terms"), { credentials: "same-origin" });
      const terms = await termsRes.json() as { version: number; sha256?: string; hash?: string; text: string };
      let hash = terms.sha256 || terms.hash || feature.terms?.hash || "";
      if (!hash) {
        const bytes = new TextEncoder().encode(terms.text || "");
        const digest = await crypto.subtle.digest("SHA-256", bytes);
        hash = Array.from(new Uint8Array(digest)).map((b) => b.toString(16).padStart(2, "0")).join("");
      }
      await post("enable", "/feature/enable", {
        termsAcknowledged: true,
        sawDeclineOption: true,
        termsVersion: terms.version || feature.terms?.version || 1,
        termsTextHash: hash,
        uiVersion: "rescue-sidebar",
      });
    } catch (e) {
      setError(e instanceof Error ? e.message : "开启转码失败");
      setBusy(null);
    }
  }, [post]);

  return { queue, disabled, busy, error, post, removeJob, enableFeature };
}

export function TranscodeQueuePanel({ controller }: { controller: TranscodeQueueController }) {
  const { queue, disabled, busy, error, post, removeJob, enableFeature } = controller;
  return (
    <div className="rw-transcode-panel">
      {disabled ? (
        <div className="rw-task-card">
          <div className="rw-task-head"><b>转码功能未开启</b></div>
          <div className="rw-empty-small" style={{ margin: "6px 0" }}>
            开启后可在此查看队列进度，也可让应急 Agent 帮你配置预设、排障和入队。
          </div>
          <button className="btn btn-raised" disabled={busy === "enable"} onClick={() => void enableFeature()}>
            {busy === "enable" ? "开启中…" : "开启转码功能"}
          </button>
        </div>
      ) : (
        <>
          <div className="rw-task-card" style={{ padding: "8px 10px" }}>
            <div className="rw-task-head">
              <b>队列：{queue?.runState ?? "加载中"}</b>
              <span className="rw-mono" style={{ fontSize: 11 }}>
                {queue?.runtime?.version || ""}
              </span>
            </div>
            <div className="rw-agent-card-foot" style={{ marginTop: 6 }}>
              <button className="btn btn-outline rw-agent-open" disabled={busy !== null} onClick={() => void post("start_q", "/queue/start")}>启动队列</button>
              <button className="btn btn-outline rw-agent-open" disabled={busy !== null} onClick={() => void post("pause_q", "/queue/pause")}>暂停调度</button>
              <button className="btn btn-outline rw-agent-open" disabled={busy !== null} onClick={() => void post("clear_q", "/queue/clear")}>清理已完成</button>
            </div>
          </div>
          {error && <div className="rw-form-warn" style={{ color: "var(--monet-error)", fontSize: 12 }}>{error}</div>}
          {!queue || queue.jobs.length === 0 ? (
            <div className="rw-empty-small" style={{ marginTop: 12 }}>
              队列暂无任务。可以让 Agent「帮我把媒体库里的某文件夹转成 H.265」，或点击左侧「文件」查看素材。
            </div>
          ) : queue.jobs.map((job: TranscodeQueueJob) => {
            const st = String(job.state).toLowerCase();
            const pct = transcodeProgressPercent(job);
            const itemBusy = busy === job.id;
            return (
              <div key={job.id} className="rw-task-card">
                <div className="rw-task-head">
                  <b title={job.input}>{transcodeFileName(job.input, job.tool || job.id)}</b>
                  <span className={`rw-tag ${st === "running" ? "on" : ""}`}>{st}</span>
                </div>
                <div className="rw-mono rw-task-cmd" title={job.output}>预设：{transcodePresetLabel(job)} → {transcodeFileName(job.output, "—")}</div>
                {pct !== null && (
                  <div style={{ height: 5, borderRadius: 4, background: "var(--monet-surface-container-high)", margin: "6px 0", overflow: "hidden" }}>
                    <div style={{ width: `${pct}%`, height: "100%", background: "var(--monet-primary)", transition: "width .4s" }} />
                  </div>
                )}
                <div className="rw-mono" style={{ fontSize: 11, color: "var(--monet-on-surface-variant)" }}>
                  {pct !== null ? `${pct}% ` : ""}{job.speed && job.speed > 0 ? `${job.speed.toFixed(2)}x ` : ""}{job.message || job.error || ""}
                </div>
                {(job.caps?.pause || job.caps?.resume || job.caps?.stop || job.caps?.remove || st === "failed" || st === "cancelled") && (
                  <div className="rw-agent-card-foot" style={{ marginTop: 6 }}>
                    {job.caps?.pause && <button className="btn btn-outline rw-agent-open" disabled={itemBusy} onClick={() => void post(job.id, `/queue/jobs/${job.id}/pause`)}>暂停</button>}
                    {job.caps?.resume && <button className="btn btn-outline rw-agent-open" disabled={itemBusy} onClick={() => void post(job.id, `/queue/jobs/${job.id}/resume`)}>继续</button>}
                    {job.caps?.stop && <button className="btn btn-outline rw-agent-open" disabled={itemBusy} onClick={() => void post(job.id, `/queue/jobs/${job.id}/cancel`)}>停止</button>}
                    {(st === "failed" || st === "cancelled" || st === "done") && <button className="btn btn-outline rw-agent-open" disabled={itemBusy} onClick={() => void post(job.id, `/queue/jobs/${job.id}/retry`)}>重试</button>}
                    {job.caps?.remove && <button className="btn btn-outline rw-agent-open" disabled={itemBusy} onClick={() => void removeJob(job.id)}>移除</button>}
                  </div>
                )}
              </div>
            );
          })}
        </>
      )}
    </div>
  );
}
