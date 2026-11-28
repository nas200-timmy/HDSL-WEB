// /api/instances/* (InstancesApiServlet) — the dsh instance plane.

import { api, seg } from "../lib/http";
import type { DshInstance, TaskInfo, TerminalOpenResult } from "./types";

export interface CreateInstanceBody {
  name: string;
  version: string;
  homeMode?: "global" | "isolated" | "version_shared";
  portMode?: "auto" | "fixed" | "global";
  port?: number;
  gameDirectoryId?: string;
  autoInstall?: boolean;
  workspace?: string;
}

export interface UpdateInstanceBody {
  name?: string;
  homeMode?: "global" | "isolated" | "version_shared";
  portMode?: "auto" | "fixed" | "global";
  port?: number;
  autoPort?: boolean;
  account?: string | null;
}

export const instancesApi = {
  list: (signal?: AbortSignal) =>
    api.get<{ instances: DshInstance[] }>("api/instances", signal),

  get: (id: string) => api.get<DshInstance>(`api/instances/${seg(id)}`),

  create: (body: CreateInstanceBody) =>
    api.post<{ instance: DshInstance; installTaskId?: string }>("api/instances", body),

  update: (id: string, body: UpdateInstanceBody) =>
    api.patch<DshInstance>(`api/instances/${seg(id)}`, body),

  remove: (id: string) => api.del<{ ok: boolean }>(`api/instances/${seg(id)}`),

  install: (id: string, version?: string) =>
    api.post<{ taskId: string }>(`api/instances/${seg(id)}/install`, version ? { version } : {}),

  launch: (id: string, opts?: { autoInstall?: boolean; host?: string }) =>
    api.post<{ state: string; taskId?: string }>(`api/instances/${seg(id)}/launch`, opts ?? {}),

  stop: (id: string) =>
    api.post<{ state: string }>(`api/instances/${seg(id)}/stop`, {}),

  logs: (id: string, tail = 400) =>
    api.get<{ lines?: string[]; log?: string; [key: string]: unknown }>(
      `api/instances/${seg(id)}/logs?tail=${tail}`),

  /// The running instance's web entry: `{url}` under /i/<id>/, session-gated.
  open: (id: string) => api.get<{ url: string }>(`api/instances/${seg(id)}/open`),

  reveal: (id: string, target?: "home" | "workspace" | "log") =>
    api.post<Record<string, unknown>>(
      `api/instances/${seg(id)}/reveal${target ? `?target=${target}` : ""}`, {}),

  /// Opens (or re-attaches to) the instance's TUI; answer carries the WS path
  /// `/ws/terminal/<ticket>`. `resume` re-enters a previous dsh session.
  terminal: (id: string, resume?: string) =>
    api.post<TerminalOpenResult>(
      `api/instances/${seg(id)}/terminal${resume ? `?resume=${encodeURIComponent(resume)}` : ""}`, {}),

  closeTerminal: (id: string) =>
    api.del<{ ok: boolean; killed: boolean }>(`api/instances/${seg(id)}/terminal`),

  plugins: (id: string) =>
    api.get<Record<string, unknown>>(`api/instances/${seg(id)}/plugins`),

  installPlugins: (id: string, specs: string[]) =>
    api.post<{ taskId: string }>(`api/instances/${seg(id)}/plugins/install`, { specs }),

  removePlugins: (id: string, specs: string[]) =>
    api.post<{ taskId: string }>(`api/instances/${seg(id)}/plugins/remove`, { specs }),

  uploadLocalPlugin: (id: string, file: File) => {
    const form = new FormData();
    form.append("file", file);
    return api.form<{ taskId: string }>(`api/instances/${seg(id)}/plugins/local`, form);
  },

  tuiPlugins: (id: string) =>
    api.get<Record<string, unknown>>(`api/instances/${seg(id)}/tui-plugins`),

  installTuiPlugin: (id: string, pkg: string) =>
    api.post<{ taskId: string }>(`api/instances/${seg(id)}/tui-plugins/install`, { package: pkg }),

  removeTuiPlugin: (id: string, pkg: string) =>
    api.post<{ taskId: string }>(`api/instances/${seg(id)}/tui-plugins/remove`, { package: pkg }),

  exportInstance: (id: string, body?: { name?: string; includeSessions?: boolean }) =>
    api.post<{ taskId: string }>(`api/instances/${seg(id)}/export`, body ?? {}),

  sessions: (id: string) =>
    api.get<Record<string, unknown>>(`api/instances/${seg(id)}/sessions`),

  exportSessions: (id: string, sessionIds: string[]) =>
    api.post<{ taskId: string }>(`api/instances/${seg(id)}/sessions/export`, { sessionIds }),

  workspaces: (id: string) =>
    api.get<Record<string, unknown>>(`api/instances/${seg(id)}/workspaces`),

  skills: (id: string) =>
    api.get<Record<string, unknown>>(`api/instances/${seg(id)}/skills`),

  installSkill: (id: string, source: string) =>
    api.post<{ taskId: string }>(`api/instances/${seg(id)}/skills/install`, { source }),

  removeSkill: (id: string, skillId: string) =>
    api.del<{ ok?: boolean }>(`api/instances/${seg(id)}/skills/${seg(skillId)}`),
};

export type { TaskInfo };
