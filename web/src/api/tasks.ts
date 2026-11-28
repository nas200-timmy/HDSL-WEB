// /api/tasks/* (TasksApiServlet) — the async work behind installs/launches.
// Progress also streams on the `tasks` WS topic as {"type":"task", …}.

import { api, seg } from "../lib/http";
import type { TaskInfo } from "./types";

export const tasksApi = {
  list: () => api.get<{ tasks: TaskInfo[] } | TaskInfo[]>("api/tasks"),

  get: (id: string) => api.get<TaskInfo>(`api/tasks/${seg(id)}`),

  cancel: (id: string) => api.post<{ ok: boolean }>(`api/tasks/${seg(id)}/cancel`, {}),

  approve: (id: string, allow: boolean) =>
    api.post<{ ok: boolean }>(`api/tasks/${seg(id)}/approve`, { allow }),
};
