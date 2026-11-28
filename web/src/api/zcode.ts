// /api/zcode/* (ZcodeApiServlet) — the experimental ZCode category: its own
// release directory, source builds and instances, separate from the brands.

import { api, seg } from "../lib/http";
import type { TerminalOpenResult } from "./types";

export const zcodeApi = {
  releases: () => api.get<Record<string, unknown>>("api/zcode/releases"),
  dist: () => api.get<Record<string, unknown>>("api/zcode/dist"),
  build: () => api.get<Record<string, unknown>>("api/zcode/build"),
  buildLog: (tail = 200) =>
    api.get<Record<string, unknown>>(`api/zcode/build/log?tail=${tail}`),
  startBuild: (body?: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/zcode/build", body ?? {}),

  instances: () => api.get<Record<string, unknown>>("api/zcode/instances"),
  createInstance: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/zcode/instances", body),
  instance: (id: string) => api.get<Record<string, unknown>>(`api/zcode/instances/${seg(id)}`),
  updateInstance: (id: string, body: Record<string, unknown>) =>
    api.patch<Record<string, unknown>>(`api/zcode/instances/${seg(id)}`, body),
  deleteInstance: (id: string) =>
    api.del<{ ok: boolean }>(`api/zcode/instances/${seg(id)}`),
  launch: (id: string) =>
    api.post<Record<string, unknown>>(`api/zcode/instances/${seg(id)}/launch`, {}),
  stop: (id: string) =>
    api.post<Record<string, unknown>>(`api/zcode/instances/${seg(id)}/stop`, {}),
  open: (id: string) => api.get<{ url: string }>(`api/zcode/instances/${seg(id)}/open`),
  logs: (id: string, tail = 400) =>
    api.get<Record<string, unknown>>(`api/zcode/instances/${seg(id)}/logs?tail=${tail}`),
  plugins: (id: string) =>
    api.get<Record<string, unknown>>(`api/zcode/instances/${seg(id)}/plugins`),
  terminal: (id: string) =>
    api.post<TerminalOpenResult>(`api/zcode/instances/${seg(id)}/terminal`, {}),
};
