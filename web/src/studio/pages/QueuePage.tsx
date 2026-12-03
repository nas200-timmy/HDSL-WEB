// Studio 队列页——面板样式的任务列表：筛选、状态、进度、审批操作，
// 以及终态任务的单条/批量删除与「清空失败 / 清空已完成」。
// 删除只解除 job 记录：产物素材独立存在，不跟着任务消失。

import { useEffect, useState } from "react";
import { ConfirmDialog } from "../../components/Dialog";
import { StudioSecondary, useStudio } from "../StudioContext";
import { fmtCents, type Job } from "../studioApi";
import {
  CancelIcon, CheckCircleIcon, DeleteIcon, ErrorIcon, KeepIcon, ArrowForwardIcon,
} from "../../components/icons";

type Filter = "all" | "active" | "completed" | "failed";

/// 只有终态任务能删：运行中/排队中/待审批必须先取消，避免删到半截任务。
const TERMINAL = new Set(["DONE", "COMPLETED", "FAILED", "BLOCKED", "CANCELLED", "REJECTED"]);

function isTerminal(state: string): boolean {
  return TERMINAL.has(state);
}

const STATE: Record<string, { label: string; icon: React.ReactNode; color: string }> = {
  QUEUED: { label: "排队中", icon: <KeepIcon size={14} />, color: "var(--monet-on-surface-variant)" },
  RUNNING: { label: "运行中", icon: <ArrowForwardIcon size={14} />, color: "var(--monet-primary)" },
  DONE: { label: "已完成", icon: <CheckCircleIcon size={14} />, color: "var(--monet-primary)" },
  FAILED: { label: "失败", icon: <ErrorIcon size={14} />, color: "var(--monet-error)" },
  BLOCKED: { label: "审核拒绝", icon: <ErrorIcon size={14} />, color: "var(--monet-error)" },
  CANCELLED: { label: "已取消", icon: <CancelIcon size={14} />, color: "var(--monet-on-surface-variant)" },
  REJECTED: { label: "已拒绝", icon: <CancelIcon size={14} />, color: "var(--monet-on-surface-variant)" },
  AWAITING_APPROVAL: { label: "待审批", icon: <KeepIcon size={14} />, color: "var(--monet-warning, #b26a00)" },
};

const KIND: Record<string, string> = {
  T2I: "文生图",
  T2V: "文生视频",
  I2V: "图生视频",
  FLF2V: "首尾帧",
  INPAINT: "局部重绘",
  TTS: "语音合成",
};

interface Confirmation {
  title: string;
  message: string;
  confirmLabel: string;
  run: () => Promise<void>;
}

export default function StudioQueuePage() {
  const { api } = useStudio();
  const [jobs, setJobs] = useState<Job[]>([]);
  const [loading, setLoading] = useState(true);
  const [filter, setFilter] = useState<Filter>("all");
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [confirm, setConfirm] = useState<Confirmation | null>(null);
  const [busy, setBusy] = useState(false);

  const loadJobs = () => {
    api
      .get<Job[]>("jobs?limit=100")
      .then((list) => setJobs(Array.isArray(list) ? list : []))
      .catch(() => setJobs([]))
      .finally(() => setLoading(false));
  };

  useEffect(() => {
    loadJobs();
    let source: EventSource | null = null;
    try {
      source = new EventSource(api.assetUrl("api/job-events/anything?topic=jobs"));
      source.onmessage = () => loadJobs();
    } catch {
      /* 实例未起时页面自身报错 */
    }
    return () => source?.close();
  }, [api]);

  // 任务被删除/过滤后，别让选择集里残留幽灵 id。
  useEffect(() => {
    const alive = new Set(jobs.map((job) => job.id));
    setSelected((prev) => {
      if ([...prev].every((id) => alive.has(id))) return prev;
      return new Set([...prev].filter((id) => alive.has(id)));
    });
  }, [jobs]);

  const act = async (path: string) => {
    setError(null);
    try {
      await api.post(path);
      loadJobs();
    } catch (e) {
      setError(`操作失败：${(e as Error).message}`);
    }
  };

  const stats = {
    total: jobs.length,
    active: jobs.filter((j) => ["QUEUED", "RUNNING", "AWAITING_APPROVAL"].includes(j.state)).length,
    completed: jobs.filter((j) => j.state === "DONE" || j.state === "COMPLETED").length,
    failed: jobs.filter((j) => j.state === "FAILED" || j.state === "BLOCKED").length,
  };

  const visible = jobs.filter((j) => {
    if (filter === "active") return ["QUEUED", "RUNNING", "AWAITING_APPROVAL"].includes(j.state);
    if (filter === "completed") return j.state === "DONE" || j.state === "COMPLETED";
    if (filter === "failed") return j.state === "FAILED" || j.state === "BLOCKED";
    return true;
  });
  const selectable = visible.filter((job) => isTerminal(job.state));
  const allSelected = selectable.length > 0
    && selectable.every((job) => selected.has(job.id));

  const selectAll = () => {
    setSelected((prev) => new Set([...prev, ...selectable.map((job) => job.id)]));
  };

  const invertSelection = () => {
    setSelected((prev) => {
      const next = new Set(prev);
      for (const job of selectable) {
        if (next.has(job.id)) next.delete(job.id);
        else next.add(job.id);
      }
      return next;
    });
  };

  const askDeleteOne = (job: Job) => {
    setConfirm({
      title: "删除任务",
      confirmLabel: "删除",
      message: `删除这条${STATE[job.state]?.label ?? job.state}任务？只移除任务记录，`
        + "已生成的产物素材会保留在素材库。",
      run: async () => {
        await api.delete(`jobs/${job.id}`);
        setSelected((prev) => {
          const next = new Set(prev);
          next.delete(job.id);
          return next;
        });
        setNotice("已删除 1 条任务，产物素材保留。");
      },
    });
  };

  const askDeleteSelected = () => {
    const ids = [...selected];
    if (ids.length === 0) return;
    setConfirm({
      title: `删除 ${ids.length} 条任务`,
      confirmLabel: "删除",
      message: `删除选中的 ${ids.length} 条终态任务？只移除任务记录，`
        + "产物素材会保留在素材库。",
      run: async () => {
        const result = await api.post<{ deleted?: number }>("jobs/purge", { ids });
        setSelected(new Set());
        setNotice(`已删除 ${result?.deleted ?? ids.length} 条任务，产物素材保留。`);
      },
    });
  };

  const askClear = (label: string, states: string[], emptyHint: string) => {
    setConfirm({
      title: `清空${label}任务`,
      confirmLabel: "清空",
      message: `清空全部${label}任务？只移除任务记录，产物素材会保留在素材库。此操作不可撤销。`,
      run: async () => {
        const result = await api.post<{ deleted?: number }>("jobs/purge", { states });
        const deleted = result?.deleted ?? 0;
        setSelected(new Set());
        if (deleted === 0) setNotice(emptyHint);
        else setNotice(`已清空 ${deleted} 条${label}任务，产物素材保留。`);
      },
    });
  };

  const runConfirmation = async () => {
    if (!confirm) return;
    setBusy(true);
    setError(null);
    setNotice(null);
    try {
      await confirm.run();
    } catch (e) {
      setError(`${confirm.title}失败：${(e as Error).message}`);
    } finally {
      setBusy(false);
      setConfirm(null);
      loadJobs();
    }
  };

  const FILTERS: { key: Filter; label: string; count: number }[] = [
    { key: "all", label: "全部", count: stats.total },
    { key: "active", label: "进行中", count: stats.active },
    { key: "completed", label: "已完成", count: stats.completed },
    { key: "failed", label: "失败", count: stats.failed },
  ];

  return (
    <>
      <StudioSecondary>
        <div className="studio-secondary-panel">
          <div className="studio-secondary-section">
            <div className="studio-secondary-label">任务状态</div>
            {FILTERS.map((entry) => (
              <button
                key={entry.key}
                type="button"
                className={`studio-side-item${filter === entry.key ? " is-active" : ""}`}
                aria-pressed={filter === entry.key}
                onClick={() => setFilter(entry.key)}
              >
                <span>{entry.label}</span>
                <span className="studio-side-count">{entry.count}</span>
              </button>
            ))}
          </div>
          <div className="studio-secondary-hint">
            只删除任务记录，产物素材保留在素材库。
          </div>
        </div>
      </StudioSecondary>

      <div className="studio-queue">
        <div className="studio-filter-row studio-queue-actions">
        <button
          className="btn btn-text"
          onClick={selectAll}
          disabled={selectable.length === 0 || allSelected}
          title="选中当前列表里的全部终态任务"
        >
          全选
        </button>
        <button
          className="btn btn-text"
          onClick={invertSelection}
          disabled={selectable.length === 0}
          title="反选当前列表里的终态任务"
        >
          反选
        </button>
        <button
          className="btn btn-text danger"
          onClick={askDeleteSelected}
          disabled={selected.size === 0}
        >
          <DeleteIcon size={14} /> 删除所选 ({selected.size})
        </button>
        <span className="spacer" />
        <button
          className="btn btn-text"
          onClick={() => askClear("失败", ["FAILED", "BLOCKED"], "没有可清空的失败任务。")}
        >
          清空失败
        </button>
        <button
          className="btn btn-text"
          onClick={() => askClear("已完成", ["DONE"], "没有可清空的已完成任务。")}
        >
          清空已完成
        </button>
      </div>

      <div className="studio-note-wrap">
        {error && <div className="studio-note is-error" role="alert">{error}</div>}
        {notice && <div className="studio-note is-ok">{notice}</div>}
      </div>

      <div style={{ flex: 1, minHeight: 0, overflow: "auto", padding: 16 }}>
        {loading ? (
          <div className="studio-loading"><span className="spinner" />加载中…</div>
        ) : visible.length === 0 ? (
          <div className="chat-session-empty" style={{ paddingTop: 64 }}>
            <span className="chat-session-empty-icon">
              <KeepIcon size={40} />
            </span>
            <span>暂无任务</span>
            <span className="chat-session-empty-hint">生成的任务会出现在这里，可取消、批准或重试。</span>
          </div>
        ) : (
          visible.map((job) => {
            const state = STATE[job.state] ?? STATE.QUEUED;
            const terminal = isTerminal(job.state);
            return (
              <div key={job.id} className={`studio-job-card${selected.has(job.id) ? " is-selected" : ""}`}>
                <div className="studio-job-head">
                  {terminal && (
                    <label className="studio-job-check" title="选择这条任务">
                      <input
                        type="checkbox"
                        checked={selected.has(job.id)}
                        aria-label={`选择任务 ${job.id}`}
                        onChange={(event) => {
                          setSelected((prev) => {
                            const next = new Set(prev);
                            if (event.target.checked) next.add(job.id);
                            else next.delete(job.id);
                            return next;
                          });
                        }}
                      />
                    </label>
                  )}
                  <span className="studio-job-state" style={{ color: state.color }}>
                    {state.icon}
                    {state.label}
                  </span>
                  <span className="studio-job-time">{new Date(job.createdAt).toLocaleString()}</span>
                </div>

                <div className="studio-job-facts">
                  <span><span className="label">类型：</span>{KIND[job.kind] ?? job.kind}</span>
                  <span><span className="label">模型：</span>{job.model}</span>
                  <span>
                    <span className="label">费用：</span>
                    <span className="studio-price">{job.costActual != null ? fmtCents(job.costActual) : fmtCents(job.costEstimate)}</span>
                  </span>
                  {job.attempts > 1 && <span><span className="label">重试：</span>{job.attempts} 次</span>}
                </div>

                {job.state === "RUNNING" && job.progress > 0 && (
                  <div className="studio-job-progress">
                    <span style={{ width: `${Math.round(job.progress * 100)}%` }} />
                  </div>
                )}

                {job.errorMessage && <div className="studio-job-error">{job.errorMessage}</div>}

                <div className="studio-job-actions">
                  {(job.state === "QUEUED" || job.state === "RUNNING") && (
                    <button className="btn btn-text danger" onClick={() => void act(`jobs/${job.id}/cancel`)}>
                      <CancelIcon size={14} /> 取消
                    </button>
                  )}
                  {job.state === "AWAITING_APPROVAL" && (
                    <>
                      <button className="btn btn-text" onClick={() => void act(`jobs/${job.id}/approve`)}>
                        <CheckCircleIcon size={14} /> 批准
                      </button>
                      <button className="btn btn-text danger" onClick={() => void act(`jobs/${job.id}/reject`)}>
                        <CancelIcon size={14} /> 拒绝
                      </button>
                    </>
                  )}
                  {terminal && (
                    <button className="btn btn-text danger" onClick={() => askDeleteOne(job)}>
                      <DeleteIcon size={14} /> 删除任务
                    </button>
                  )}
                </div>
              </div>
            );
          })
        )}
      </div>

      <ConfirmDialog
        open={confirm != null}
        title={confirm?.title ?? ""}
        message={confirm?.message ?? ""}
        confirmLabel={confirm?.confirmLabel ?? "删除"}
        danger
        busy={busy}
        onConfirm={() => void runConfirmation()}
        onCancel={() => {
          if (!busy) setConfirm(null);
        }}
      />
      </div>
    </>
  );
}
