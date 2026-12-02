// Studio 队列页——面板样式的任务列表：筛选、状态、进度、审批操作。

import { useEffect, useState } from "react";
import { useStudio } from "../StudioContext";
import { fmtCents, type Job } from "../studioApi";
import { CancelIcon, CheckCircleIcon, ErrorIcon, KeepIcon, ArrowForwardIcon } from "../../components/icons";

type Filter = "all" | "active" | "completed" | "failed";

const STATE: Record<string, { label: string; icon: React.ReactNode; color: string }> = {
  QUEUED: { label: "排队中", icon: <KeepIcon size={14} />, color: "var(--monet-on-surface-variant)" },
  RUNNING: { label: "运行中", icon: <ArrowForwardIcon size={14} />, color: "var(--monet-primary)" },
  DONE: { label: "已完成", icon: <CheckCircleIcon size={14} />, color: "var(--monet-primary)" },
  FAILED: { label: "失败", icon: <ErrorIcon size={14} />, color: "var(--monet-error)" },
  CANCELLED: { label: "已取消", icon: <CancelIcon size={14} />, color: "var(--monet-on-surface-variant)" },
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

export default function StudioQueuePage() {
  const { api } = useStudio();
  const [jobs, setJobs] = useState<Job[]>([]);
  const [loading, setLoading] = useState(true);
  const [filter, setFilter] = useState<Filter>("all");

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

  const act = async (path: string) => {
    try {
      await api.post(path);
      loadJobs();
    } catch {
      /* 同上 */
    }
  };

  const stats = {
    total: jobs.length,
    active: jobs.filter((j) => ["QUEUED", "RUNNING", "AWAITING_APPROVAL"].includes(j.state)).length,
    completed: jobs.filter((j) => j.state === "DONE" || j.state === "COMPLETED").length,
    failed: jobs.filter((j) => j.state === "FAILED").length,
  };

  const visible = jobs.filter((j) => {
    if (filter === "active") return ["QUEUED", "RUNNING", "AWAITING_APPROVAL"].includes(j.state);
    if (filter === "completed") return j.state === "DONE" || j.state === "COMPLETED";
    if (filter === "failed") return j.state === "FAILED";
    return true;
  });

  return (
    <div style={{ display: "flex", flexDirection: "column", height: "100%", minHeight: 0 }}>
      <div className="studio-filter-row">
        <button className={`btn btn-text${filter === "all" ? " is-active" : ""}`} onClick={() => setFilter("all")}>
          全部 ({stats.total})
        </button>
        <button className={`btn btn-text${filter === "active" ? " is-active" : ""}`} onClick={() => setFilter("active")}>
          进行中 ({stats.active})
        </button>
        <button className={`btn btn-text${filter === "completed" ? " is-active" : ""}`} onClick={() => setFilter("completed")}>
          已完成 ({stats.completed})
        </button>
        <button className={`btn btn-text${filter === "failed" ? " is-active" : ""}`} onClick={() => setFilter("failed")}>
          失败 ({stats.failed})
        </button>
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
            return (
              <div key={job.id} className="studio-job-card">
                <div className="studio-job-head">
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
                </div>
              </div>
            );
          })
        )}
      </div>
    </div>
  );
}
