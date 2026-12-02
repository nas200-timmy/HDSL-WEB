// Studio 队列页——简化版，展示任务队列

import { useEffect, useState } from "react";
import { useStudio } from "../StudioContext";
import { fmtCents, type Job } from "../studioApi";

const STATE_LABEL: Record<string, string> = {
  QUEUED: "排队中",
  RUNNING: "运行中",
  COMPLETED: "已完成",
  FAILED: "失败",
  CANCELLED: "已取消",
  AWAITING_APPROVAL: "待审批",
};

export default function StudioQueuePage() {
  const { api } = useStudio();
  const [jobs, setJobs] = useState<Job[]>([]);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    const load = () => {
      api.get<Job[]>("jobs?limit=50")
        .then(setJobs)
        .catch(() => {})
        .finally(() => setLoading(false));
    };
    load();
    const es = new EventSource(api.assetUrl("api/job-events/anything?topic=jobs"));
    es.onmessage = () => load();
    return () => es.close();
  }, [api]);

  const cancel = async (id: string) => {
    try {
      await api.post(`jobs/${id}/cancel`);
    } catch { /* 忽略 */ }
  };

  if (loading) return <div style={{ padding: 16 }}>加载中...</div>;
  if (jobs.length === 0) return <div style={{ padding: 16 }}>队列为空</div>;

  return (
    <div style={{ padding: 16 }}>
      <table style={{ width: "100%", borderCollapse: "collapse", fontSize: 13 }}>
        <thead>
          <tr style={{ borderBottom: "2px solid var(--monet-outline-variant, #ccc)", textAlign: "left" }}>
            <th style={{ padding: 8 }}>状态</th>
            <th style={{ padding: 8 }}>类型</th>
            <th style={{ padding: 8 }}>模型</th>
            <th style={{ padding: 8 }}>费用</th>
            <th style={{ padding: 8 }}>操作</th>
          </tr>
        </thead>
        <tbody>
          {jobs.map((j) => (
            <tr key={j.id} style={{ borderBottom: "1px solid var(--monet-outline-variant, #ccc)" }}>
              <td style={{ padding: 8 }}>
                <span style={{
                  padding: "2px 8px",
                  borderRadius: 4,
                  fontSize: 12,
                  background: j.state === "COMPLETED" ? "var(--monet-primary-container, #c8e6c9)" :
                    j.state === "FAILED" ? "var(--monet-error-container, #ffcdd2)" :
                    "var(--monet-surface-container, #f5f5f5)",
                }}>
                  {STATE_LABEL[j.state] ?? j.state}
                </span>
              </td>
              <td style={{ padding: 8 }}>{j.kind}</td>
              <td style={{ padding: 8 }}>{j.model}</td>
              <td style={{ padding: 8, fontFamily: "monospace" }}>
                {j.costActual != null ? fmtCents(j.costActual) : fmtCents(j.costEstimate)}
              </td>
              <td style={{ padding: 8 }}>
                {(j.state === "QUEUED" || j.state === "RUNNING") && (
                  <button onClick={() => cancel(j.id)} style={{
                    padding: "4px 8px",
                    fontSize: 12,
                    border: "1px solid var(--monet-error)",
                    color: "var(--monet-error)",
                    background: "transparent",
                    borderRadius: 4,
                    cursor: "pointer",
                  }}>
                    取消
                  </button>
                )}
                {j.errorMessage && (
                  <span title={j.errorMessage} style={{ color: "var(--monet-error)", fontSize: 12 }}>
                    ⚠ 错误
                  </span>
                )}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
