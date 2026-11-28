// The task centre: every async job (installs, launches, exports…), live
// progress from the `tasks` WS topic, cancel and the build-script approval.

import React, { useCallback, useEffect, useState } from "react";
import { Link } from "react-router-dom";
import { tasksApi } from "../api";
import type { TaskInfo } from "../api/types";
import { Empty, ErrorNote, Progress, Spinner, StateBadge } from "../components/ui";
import { useToast } from "../state/toast";
import { useBusEvents } from "../state/gateway";

const STATE_LABEL: Record<string, string> = {
  running: "RUNNING",
  done: "STOPPED",
  failed: "FAILED",
  cancelled: "STOPPED",
  waiting_approval: "INSTALLING",
};

export function TasksPage() {
  const toast = useToast();
  const [tasks, setTasks] = useState<TaskInfo[] | null>(null);
  const [error, setError] = useState<unknown>(null);

  const reload = useCallback(async () => {
    try {
      const answer = await tasksApi.list();
      const list = Array.isArray(answer) ? answer : answer.tasks ?? [];
      // Merge live WS updates may be newer than the REST snapshot; a refetch
      // after every event keeps one source of truth.
      setTasks(list);
      setError(null);
    } catch (e) {
      setError(e);
    }
  }, []);

  useEffect(() => { void reload(); }, [reload]);

  useBusEvents((event) => {
    if (event.type === "task") {
      void reload();
    }
  });

  const act = async (action: () => Promise<unknown>, message: string) => {
    try {
      await action();
      toast.success(message);
      await reload();
    } catch (e) {
      toast.error(e);
    }
  };

  return (
    <div className="page">
      <div className="page-head">
        <h1>任务</h1>
        <span className="spacer" />
        <button className="btn" onClick={() => void reload()}>刷新</button>
      </div>
      {error != null && <ErrorNote error={error} onRetry={() => void reload()} />}
      {!tasks && !error && <Spinner label="加载任务…" />}
      {tasks && tasks.length === 0 && <Empty>没有任务。安装、启动、导出都会出现在这里。</Empty>}

      {tasks && tasks.length > 0 && (
        <div className="table-wrap">
          <table className="table">
            <thead>
              <tr>
                <th>任务</th><th>实例</th><th>状态</th><th>进度</th><th />
              </tr>
            </thead>
            <tbody>
              {tasks.map((task) => (
                <tr key={task.id}>
                  <td>
                    <code>{task.kind}</code>
                    {task.message && <div className="hint">{task.message}</div>}
                    {task.error && <div className="error-note">{task.error}</div>}
                  </td>
                  <td>
                    {task.instance
                      ? <Link to={`/instances/${encodeURIComponent(task.instance)}`}>{task.instance}</Link>
                      : "—"}
                  </td>
                  <td>
                    <StateBadge state={STATE_LABEL[task.state] ?? task.state} />
                    {task.stage && <div className="hint">{task.stage}</div>}
                  </td>
                  <td style={{ minWidth: 160 }}>
                    {(task.state === "running" || task.state === "waiting_approval")
                      ? <Progress fraction={task.fraction} label={task.message ?? undefined} />
                      : task.state}
                  </td>
                  <td>
                    <div className="row-tight">
                      {task.state === "waiting_approval" && task.approval && (
                        <>
                          <button
                            className="btn btn-sm btn-primary"
                            onClick={() => void act(
                              () => tasksApi.approve(task.id, true), "已批准")}
                          >
                            批准
                          </button>
                          <button
                            className="btn btn-sm"
                            onClick={() => void act(
                              () => tasksApi.approve(task.id, false), "已拒绝")}
                          >
                            拒绝
                          </button>
                        </>
                      )}
                      {(task.state === "running" || task.state === "waiting_approval") && (
                        <button
                          className="btn btn-sm btn-danger"
                          onClick={() => void act(() => tasksApi.cancel(task.id), "已取消")}
                        >
                          取消
                        </button>
                      )}
                    </div>
                    {task.approval && task.state === "waiting_approval" && (
                      <div className="hint" style={{ marginTop: 4 }}>
                        请求：{JSON.stringify(task.approval)}
                      </div>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}
