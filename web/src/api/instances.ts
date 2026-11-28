import { api, seg } from "../lib/http";
import type { DshInstance, TaskInfo, TerminalOpenResult } from "./types";

export interface CreateInstanceBody {
  name: string;
  version: string;
  homeMode?: "global" | "isolated" | "version_shared";
  portMode?: "auto" | "fixed" | "global";
  port?: number;
  autoInstall?: boolean;
}

export interface UpdateInstanceBody {
  name?: string;
  homeMode?: string;
  portMode?: string;
  port?: number;
  autoPort?: boolean;
  account?: string | null;
}

export interface VersionEntry {
  version: string;
  time?: string;
  channel?: string;
  installable?: boolean;
}

export const instancesApi = {
  list: (signal?: AbortSignal) => api.get<{ instances: DshInstance[] }>("api/instances", signal),
  get: (id: string) => api.get<DshInstance>(`api/instances/${seg(id)}`),

  create: (body: CreateInstanceBody) =>
    api.post<{ instance: DshInstance; installTaskId?: string }>("api/instances", body),

  update: (id: string, body: UpdateInstanceBody) =>
    api.patch<DshInstance>(`api/instances/${seg(id)}`, body),

  remove: (id: string) => api.del<{ ok: boolean }>(`api/instances/${seg(id)}`),

  install: (id: string, version?: string) =>
    api.post<{ taskId: string }>(`api/instances/${seg(id)}/install`, version ? { version } : {}),

  launch: (id: string, opts?: { autoInstall?: boolean }) =>
    api.post<{ state: string; taskId?: string }>(`api/instances/${seg(id)}/launch`, opts ?? {}),

  stop: (id: string) => api.post<{ state: string }>(`api/instances/${seg(id)}/stop`, {}),

  logs: (id: string, tail = 400) =>
    api.get<{ lines?: string[]; log?: string; [key: string]: unknown }>(
      `api/instances/${seg(id)}/logs?tail=${tail}`,
    ),

  open: (id: string) => api.get<{ url: string }>(`api/instances/${seg(id)}/open`),

  terminal: (id: string, resume?: string) =>
    api.post<TerminalOpenResult>(
      `api/instances/${seg(id)}/terminal${resume ? `?resume=${encodeURIComponent(resume)}` : ""}`,
      {},
    ),

  plugins: (id: string) => api.get<Record<string, unknown>>(`api/instances/${seg(id)}/plugins`),

  tuiPlugins: (id: string) => api.get<Record<string, unknown>>(`api/instances/${seg(id)}/tui-plugins`),

  sessions: (id: string) => api.get<Record<string, unknown>>(`api/instances/${seg(id)}/sessions`),

  workspaces: (id: string) => api.get<Record<string, unknown>>(`api/instances/${seg(id)}/workspaces`),

  skills: (id: string) => api.get<Record<string, unknown>>(`api/instances/${seg(id)}/skills`),

  exportInstance: (id: string, body?: { name?: string; includeSessions?: boolean }) =>
    api.post<{ taskId: string }>(`api/instances/${seg(id)}/export`, body ?? {}),
};

export const versionsApi = {
  list: () => api.get<{ versions: VersionEntry[] }>("api/versions"),
};
