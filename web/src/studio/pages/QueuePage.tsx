// Studio 队列页——复用面板样式，专注任务管理

import { useEffect, useState } from "react";
import { useStudio } from "../StudioContext";
import { fmtCents, type Job } from "../studioApi";
import { CancelIcon, CheckCircleIcon, ErrorIcon, KeepIcon, ArrowForwardIcon } from "../../components/icons";

const STATE_CONFIG: Record<string, { label: string; icon: React.ReactNode; color: string }> = {
  QUEUED: { label: "排队中", icon: <KeepIcon size={14} />, color: "var(--monet-on-surface-variant)" },
  RUNNING: { label: "运行中", icon: <ArrowForwardIcon size={14} />, color: "var(--monet-primary)" },
  COMPLETED: { label: "已完成", icon: <CheckCircleIcon size={14} />, color: "var(--monet-primary)" },
  FAILED: { label: "失败", icon: <ErrorIcon size={14} />, color: "var(--monet-error)" },
  CANCELLED: { label: "已取消", icon: <CancelIcon size={14} />, color: "var(--monet-on-surface-variant)" },
  AWAITING_APPROVAL: { label: "待审批", icon: <KeepIcon size={14} />, color: "var(--monet-tertiary)" },
};

export default function StudioQueuePage() {
  const { api } = useStudio();
  const [jobs, setJobs] = useState<Job[]>([]);
  const [loading, setLoading] = useState(true);
  const [filter, setFilter] = useState<"all" | "active" | "completed" | "failed">("all");

  useEffect(() => {
    loadJobs();
    const es = new EventSource(api.assetUrl("api/job-events/anything?topic=jobs"));
    es.onmessage = () => loadJobs();
    return () => es.close();
  }, [api]);

  const loadJobs = async () => {
    try {
      const list = await api.get<Job[]>("jobs?limit=100");
      setJobs(list);
    } catch {
      setJobs([]);
    } finally {
      setLoading(false);
    }
  };

  const cancel = async (id: string) => {
    if (!confirm("确定取消这个任务？")) return;
    try {
      await api.post(`jobs/${id}/cancel`);
      loadJobs();
    } catch { /* 忽略 */ }
  };

  const approve = async (id: string) => {
    try {
      await api.post(`jobs/${id}/approve`);
      loadJobs();
    } catch { /* 忽略 */ }
  };

  const reject = async (id: string) => {
    try {
      await api.post(`jobs/${id}/reject`);
      loadJobs();
    } catch { /* 忽略 */ }
  };

  // 过滤
  const filteredJobs = jobs.filter((j) => {
    if (filter === "active") return ["QUEUED", "RUNNING", "AWAITING_APPROVAL"].includes(j.state);
    if (filter === "completed") return j.state === "COMPLETED";
    if (filter === "failed") return j.state === "FAILED";
    return true;
  });

  // 统计
  const stats = {
    total: jobs.length,
    active: jobs.filter((j) => ["QUEUED", "RUNNING", "AWAITING_APPROVAL"].includes(j.state)).length,
    completed: jobs.filter((j) => j.state === "COMPLETED").length,
    failed: jobs.filter((j) => j.state === "FAILED").length,
  };

  return (
    <div style={{ display: "flex", flexDirection: "column", height: "100%" }}>
      {/* 工具栏 */}
      <div style={{
        padding: "12px 16px",
        borderBottom: "1px solid var(--monet-outline-variant)",
        display: "flex",
        gap: 8,
        alignItems: "center",
      }}>
        <button
          className={`btn btn-text${filter === "all" ? " is-active" : ""}`}
          onClick={() => setFilter("all")}
        >
          全部 ({stats.total})
        </button>
        <button
          className={`btn btn-text${filter === "active" ? " is-active" : ""}`}
          onClick={() => setFilter("active")}
        >
          进行中 ({stats.active})
        </button>
        <button
          className={`btn btn-text${filter === "completed" ? " is-active" : ""}`}
          onClick={() => setFilter("completed")}
        >
          已完成 ({stats.completed})
        </button>
        <button
          className={`btn btn-text${filter === "failed" ? " is-active" : ""}`}
          onClick={() => setFilter("failed")}
        >
          失败 ({stats.failed})
        </button>
      </div>

      {/* 任务列表 */}
      <div style={{ flex: 1, overflow: "auto" }}>
        {loading ? (
          <div className="loading-block" />
        ) : filteredJobs.length === 0 ? (
          <div style={{ textAlign: "center", padding: 48, color: "var(--monet-on-surface-variant)" }}>
            <KeepIcon size={48} style={{ opacity: 0.3 }} />
            <p>暂无任务</p>
            <p style={{ fontSize: 13 }}>生成的任务会出现在这里</p>
          </div>
        ) : (
          <div style={{ padding: 16 }}>
            {filteredJobs.map((j) => {
              const config = STATE_CONFIG[j.state] ?? STATE_CONFIG.QUEUED;
              return (
                <div
                  key={j.id}
                  className="job-card"
                  style={{
                    padding: 16,
                    marginBottom: 12,
                    border: "1px solid var(--monet-outline-variant)",
                    borderRadius: 8,
                    background: "var(--monet-surface)",
                  }}
                >
                  <div style={{ display: "flex", alignItems: "center", gap: 12, marginBottom: 8 }}>
                    <span style={{ color: config.color, display: "flex", alignItems: "center", gap: 4 }}>
                      {config.icon}
                      {config.label}
                    </span>
                    <span style={{ flex: 1 }} />
                    <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                      {new Date(j.createdAt).toLocaleTimeString()}
                    </span>
                  </div>
                  <div style={{ fontSize: 13, marginBottom: 8 }}>
                    <div style={{ display: "flex", gap: 16, marginBottom: 4 }}>
                      <span>
                        <span style={{ color: "var(--monet-on-surface-variant)" }}>类型：</span>
                        {j.kind === "T2I" ? "文生图" : j.kind === "T2V" ? "文生视频" : j.kind}
                      </span>
                      <span>
                        <span style={{ color: "var(--monet-on-surface-variant)" }}>模型：</span>
                        {j.model}
                      </span>
                    </div>
                    <div style={{ display: "flex", gap: 16 }}>
                      <span>
                        <span style={{ color: "var(--monet-on-surface-variant)" }}>费用：</span>
                        <span style={{ fontFamily: "monospace" }}>
                          {j.costActual != null ? fmtCents(j.costActual) : fmtCents(j.costEstimate)}
                        </span>
                      </span>
                      {j.attempts > 1 && (
                        <span>
                          <span style={{ color: "var(--monet-on-surface-variant)" }}>重试：</span>
                          {j.attempts} 次
                        </span>
                      )}
                    </div>
                  </div>
                  {/* 进度条 */}
                  {j.state === "RUNNING" && j.progress > 0 && (
                    <div style={{
                      height: 4,
                      background: "var(--monet-surface-container-high)",
                      borderRadius: 2,
                      overflow: "hidden",
                      marginBottom: 8,
                    }}>
                      <div
                        style={{
                          height: "100%",
                          width: `${j.progress * 100}%`,
                          background: "var(--monet-primary)",
                          transition: "width 0.3s",
                        }}
                      />
                    </div>
                  )}
                  {/* 错误信息 */}
                  {j.errorMessage && (
                    <div style={{
                      padding: 8,
                      background: "var(--monet-error-container, rgba(255,0,0,0.1))",
                      borderRadius: 4,
                      fontSize: 12,
                      color: "var(--monet-error)",
                      marginBottom: 8,
                    }}>
                      {j.errorMessage}
                    </div>
                  )}
                  {/* 操作按钮 */}
                  <div style={{ display: "flex", gap: 8 }}>
                    {(j.state === "QUEUED" || j.state === "RUNNING") && (
                      <button className="btn btn-text btn-danger" onClick={() => cancel(j.id)}>
                        <CancelIcon size={14} /> 取消
                      </button>
                    )}
                    {j.state === "AWAITING_APPROVAL" && (
                      <>
                        <button className="btn btn-text" onClick={() => approve(j.id)}>
                          <CheckCircleIcon size={14} /> 批准
                        </button>
                        <button className="btn btn-text btn-danger" onClick={() => reject(j.id)}>
                          <CancelIcon size={14} /> 拒绝
                        </button>
                      </>
                    )}
                  </div>
                </div>
              );
            })}
          </div>
        )}
      </div>
    </div>
  );
}
