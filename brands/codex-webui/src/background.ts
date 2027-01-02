// This store is local to one page. Progress events never update the chat tree.
export type Kind = "image" | "preview" | "session" | "connection" | "upload" | "download";
type Details = {
  kind: Kind;
  name: string;
  stage: string;
  loaded?: number;
  total?: number;
  queued?: boolean;
  cancel?: () => void;
};
export type Task = Details & {
  id: number;
  start: number;
  transferAt?: number;
  end?: number;
  outcome?: "done" | "failed" | "cancelled";
};
let nextId = 0;
let snapshot: Task[] = [];
const listeners = new Set<() => void>();
export const readTasks = () => snapshot;
export function subscribeTasks(listener: () => void) {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}
function publish(next: Task[]) {
  snapshot = next;
  for (const fn of listeners) fn();
}
export function startTask(details: Details) {
  const id = ++nextId;
  let current: Task = { ...details, id, start: performance.now() };
  publish([current, ...snapshot]);
  const update = (patch: Partial<Details>) => {
    if (current.end != null) return;
    current = { ...current, ...patch };
    if (patch.loaded != null && current.transferAt == null) current.transferAt = performance.now();
    publish(snapshot.map((item) => (item.id === id ? current : item)));
  };
  const finish = (outcome: Task["outcome"] = "done", stage?: string) => {
    if (current.end != null) return;
    current = {
      ...current,
      end: performance.now(),
      outcome,
      cancel: undefined,
      stage: stage ?? current.stage,
    };
    const rest = snapshot.filter((t) => t.id !== id);
    publish([...rest.filter((t) => !t.end), current, ...rest.filter((t) => t.end).slice(0, 5)]);
  };
  return { id, update, finish };
}
export type TaskHandle = ReturnType<typeof startTask>;
export const pageId = Array.from(crypto.getRandomValues(new Uint8Array(12)), (b) =>
  b.toString(16).padStart(2, "0"),
).join("");
