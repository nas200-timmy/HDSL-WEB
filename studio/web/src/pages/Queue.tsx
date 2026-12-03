import { useEffect, useState } from "react";
import { api, fmtCents, Job } from "../api";
import { Button, Empty, Table, Td, Th, useToast } from "../components/ui";

const STATE_LABEL: Record<string, string> = {
  AWAITING_APPROVAL: "待审批",
  QUEUED: "排队中",
  RUNNING: "运行中",
  DONE: "完成",
  FAILED: "失败",
  BLOCKED: "已拦截",
  CANCELLED: "已取消",
  REJECTED: "已拒绝",
  UNKNOWN: "未知",
};

// 队列页：状态、进度、取消、审批门（docs/studio.md §4.4）。
export default function Queue() {
  const toast = useToast();
  const [jobs, setJobs] = useState<Job[]>([]);

  const load = () => api.get<Job[]>("jobs?limit=100").then(setJobs).catch(() => {});

  useEffect(() => {
    load();
    const es = new EventSource("api/job-events/anything?topic=jobs");
    es.onmessage = () => load();
    return () => es.close();
  }, []);

  const act = async (id: string, action: "cancel" | "approve" | "reject") => {
    try {
      await api.post(`jobs/${id}/${action}`);
      toast(
        action === "cancel" ? "info" : "ok",
        action === "cancel" ? "已取消" : action === "approve" ? "已批准" : "已拒绝"
      );
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "操作失败");
    }
    load();
  };

  return (
    <div className="page">
      <Table>
        <thead>
          <tr>
            <Th>任务</Th>
            <Th>状态</Th>
            <Th>进度</Th>
            <Th>花费</Th>
            <Th></Th>
          </tr>
        </thead>
        <tbody>
          {jobs.map((j) => (
            <tr key={j.id}>
              <Td>
                <div className="mono text-xs">
                  {j.kind} · {j.provider}/{j.model}
                </div>
                <div
                  className="dim text-xs truncate"
                >
                  {(() => {
                    try {
                      return JSON.parse(j.requestJson).prompt ?? "";
                    } catch {
                      return "";
                    }
                  })()}
                </div>
              </Td>
              <Td>
                <StateBadge state={j.state} error={j.errorMessage} />
                {j.errorMessage && (
                  <div
                    className="text-xs"
                    style={{ color: "var(--st-accent)", maxWidth: 320, wordBreak: "break-all" }}
                    title={j.errorMessage}
                  >
                    {j.errorMessage.length > 300
                      ? `${j.errorMessage.slice(0, 300)}…`
                      : j.errorMessage}
                  </div>
                )}
              </Td>
              <Td className="mono text-xs">
                {j.state === "RUNNING" ? `${Math.round(j.progress * 100)}%` : ""}
                {j.queuePosition != null && j.state === "QUEUED" ? `#${j.queuePosition}` : ""}
              </Td>
              <Td className="price text-xs">{fmtCents(j.costActual ?? j.costEstimate)}</Td>
              <Td align="right">
                {j.state === "AWAITING_APPROVAL" && (
                  <>
                    <Button size="sm" variant="primary" className="mr-2" onClick={() => act(j.id, "approve")}>
                      批准
                    </Button>
                    <Button size="sm" variant="danger" onClick={() => act(j.id, "reject")}>
                      拒绝
                    </Button>
                  </>
                )}
                {(j.state === "QUEUED" || j.state === "RUNNING") && (
                  <Button size="sm" onClick={() => act(j.id, "cancel")}>
                    取消
                  </Button>
                )}
              </Td>
            </tr>
          ))}
        </tbody>
      </Table>
      {jobs.length === 0 && <Empty>队列是空的。</Empty>}
    </div>
  );
}

function StateBadge({ state, error }: { state: string; error: string | null }) {
  const cls =
    state === "DONE"
      ? "is-done"
      : state === "FAILED" || state === "BLOCKED"
        ? "is-bad"
        : state === "AWAITING_APPROVAL"
          ? "is-wait"
          : "is-idle";
  return (
    <span className={`state-badge ${cls}`} title={error ?? undefined}>
      {STATE_LABEL[state] ?? state}
    </span>
  );
}
