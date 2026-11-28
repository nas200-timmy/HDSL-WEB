import { useEffect, useMemo, useState } from "react";
import { tasksApi } from "../api";
import type { TaskInfo } from "../api/types";
import { useAsync } from "../lib/hooks";
import { useEvents } from "../state/events";
import { useToast } from "../state/toast";
import { errorMessage } from "../lib/http";
import { Badge, Button, Card, EmptyState, PageHeader, Progress, Spinner } from "../components/ui";
import { Icon } from "../components/Icon";

const stateTone: Record<string, "success" | "danger" | "accent" | "warning" | "muted"> = {
  running: "accent",
  succeeded: "success",
  failed: "danger",
  cancelled: "muted",
  waiting_approval: "warning",
  queued: "muted",
};

export function TasksPage() {
  const toast = useToast();
  const { tasks: live, on } = useEvents();
  const [busy, setBusy] = useState<string | null>(null);
  const tasks = useAsync(() => tasksApi.list(), []);

  useEffect(
    () =>
      on((event) => {
        if (event.type === "task") void tasks.refresh();
      }),
    [on, tasks.refresh],
  );

  const rows = useMemo(() => {
    const raw = tasks.data;
    const list = Array.isArray(raw) ? raw : raw?.tasks ?? [];
    const merged = new Map(list.map((task) => [task.id, task]));
    live.forEach((task, id) => {
    const known = merged.get(id);
    merged.set(id, { ...known, ...task, kind: known?.kind ?? task.kind });
  });
    return [...merged.values()].sort((a, b) => (a.id < b.id ? 1 : -1));
  }, [tasks.data, live]);

  const cancel = async (task: TaskInfo) => {
    setBusy(`${task.id}:cancel`);
    try {
      await tasksApi.cancel(task.id);
      toast.push("已请求取消任务", "info");
      await tasks.refresh();
    } catch (error) {
      toast.push(errorMessage(error), "error");
    } finally {
      setBusy(null);
    }
  };

  const approve = async (task: TaskInfo, allow: boolean) => {
    setBusy(`${task.id}:approve`);
    try {
      await tasksApi.approve(task.id, allow);
      toast.push(allow ? "已同意构建脚本" : "已拒绝构建脚本", allow ? "success" : "warning");
      await tasks.refresh();
    } catch (error) {
      toast.push(errorMessage(error), "error");
    } finally {
      setBusy(null);
    }
  };

  return (
    <>
      <PageHeader
        title="任务"
        description="安装、下载、构建与导出都走同一套任务队列；进度同时通过 WS 推送。"
        actions={<Button variant="ghost" icon="refresh" onClick={() => void tasks.refresh()} loading={tasks.loading}>刷新</Button>}
      />

      <Card bodyClassName="flush">
        {tasks.loading && !tasks.data ? (
          <Spinner label="读取任务…" />
        ) : tasks.error ? (
          <EmptyState icon="error" title="任务读取失败" description={tasks.error} action={<Button onClick={() => void tasks.refresh()}>重试</Button>} />
        ) : rows.length === 0 ? (
          <EmptyState icon="clock" title="没有任务" description="安装版本、创建实例或导出时，任务会出现在这里。" />
        ) : (
          <ul className="task-cards">
            {rows.map((task) => (
              <li key={task.id} className="task-card">
                <div className="task-card-head">
                  <div>
                    <span className="task-kind">{task.kind}</span>
                    <span className="mono task-id">{task.id.slice(0, 8)}</span>
                  </div>
                  <Badge tone={stateTone[task.state] ?? "muted"} dot>{task.state}</Badge>
                </div>
                <div className="task-card-body">
                  <div className="task-message">{task.message || (task.instance ? `实例 ${task.instance}` : "—")}</div>
                  {task.stage && <div className="task-stage">{task.stage}{task.stageFraction != null && task.stageFraction >= 0 ? ` · ${Math.round(task.stageFraction * 100)}%` : ""}</div>}
                  <Progress value={task.fraction} indeterminate={task.state === "running" && task.fraction < 0} />
                  {task.error && <div className="field-error">{task.error}</div>}
                  {task.approval && (
                    <div className="note note-warning">
                      <Icon name="warning" size={16} />
                      <div>
                        <strong>需要确认：{task.approval.kind}</strong>
                        {Array.isArray(task.approval.keys) && (
                          <ul className="approval-keys">
                            {task.approval.keys.map((key) => <li key={key} className="mono">{key}</li>)}
                          </ul>
                        )}
                        <div className="approval-actions">
                          <Button size="sm" variant="ghost" loading={busy === `${task.id}:approve`} onClick={() => void approve(task, false)}>拒绝</Button>
                          <Button size="sm" variant="primary" loading={busy === `${task.id}:approve`} onClick={() => void approve(task, true)}>允许并继续</Button>
                        </div>
                      </div>
                    </div>
                  )}
                </div>
                <div className="task-card-foot">
                  {task.instance && <span className="mono">实例 {task.instance}</span>}
                  {(task.state === "running" || task.state === "waiting_approval" || task.state === "queued") && (
                    <Button size="sm" variant="ghost" icon="stop" loading={busy === `${task.id}:cancel`} onClick={() => void cancel(task)}>取消</Button>
                  )}
                </div>
              </li>
            ))}
          </ul>
        )}
      </Card>
    </>
  );
}
